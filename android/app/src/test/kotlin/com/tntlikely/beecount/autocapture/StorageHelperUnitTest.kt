package com.tntlikely.beecount.autocapture

import com.tntlikely.beecount.autocapture.parser.ParsedTransaction
import com.tntlikely.beecount.autocapture.storage.NativeSqliteFallbackWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class StorageHelperUnitTest {

    @Test
    fun accountHintMatchesExactCardSuffixFuzzyAndAlias() {
        val accounts = listOf(
            NativeSqliteFallbackWriter.AccountRow(
                id = 1L,
                name = "微信零钱",
                type = "wechat",
                currency = "CNY",
                bankName = null,
                cardLastFour = null,
            ),
            NativeSqliteFallbackWriter.AccountRow(
                id = 2L,
                name = "支付宝",
                type = "alipay",
                currency = "CNY",
                bankName = null,
                cardLastFour = null,
            ),
            NativeSqliteFallbackWriter.AccountRow(
                id = 3L,
                name = "招行主卡",
                type = "credit_card",
                currency = "CNY",
                bankName = "招商银行",
                cardLastFour = "6688",
            ),
            NativeSqliteFallbackWriter.AccountRow(
                id = 4L,
                name = "工行工资卡",
                type = "debit_card",
                currency = "CNY",
                bankName = "工商银行",
                cardLastFour = "6688",
            ),
        )

        assertEquals(1L, NativeSqliteFallbackWriter.matchAccountByHint(accounts, "微信零钱")?.id)
        assertEquals(1L, NativeSqliteFallbackWriter.matchAccountByHint(accounts, "微信支付")?.id)
        assertEquals(2L, NativeSqliteFallbackWriter.matchAccountByHint(accounts, "花呗")?.id)
        assertEquals(3L, NativeSqliteFallbackWriter.matchAccountByHint(accounts, "招商银行信用卡(6688)")?.id)
        assertEquals(4L, NativeSqliteFallbackWriter.matchAccountByHint(accounts, "工商银行储蓄卡尾号6688")?.id)
        assertNull(NativeSqliteFallbackWriter.matchAccountByHint(accounts, "未知银行"))
    }

    @Test
    fun persistTransactionRoutesToForegroundOrFallsBackOnFailureAndTimeout() {
        val sample = ParsedTransaction(
            type = ParsedTransaction.TYPE_EXPENSE,
            amount = 18.50,
            merchant = "瑞幸咖啡",
            accountHint = "微信",
            categoryHint = "餐饮",
            note = "瑞幸咖啡",
            confidence = 0.9f,
        )

        // 1. Foreground channel succeeds -> SQLite fallback must NOT be called
        var fallbackCalled = false
        val fgSuccess = AutoCaptureManager.persistTransaction(
            transaction = sample,
            commitInvoker = { payload, cb ->
                assertEquals(18.50, payload["amount"])
                assertEquals("瑞幸咖啡", payload["merchant"])
                cb(true)
            },
            fallbackInvoker = {
                fallbackCalled = true
                true
            },
        )
        assertTrue(fgSuccess)
        assertFalse(fallbackCalled)

        // 2. Foreground channel returns false -> falls back to SQLite writer
        var fallbackTx: ParsedTransaction? = null
        val fgFailedFallback = AutoCaptureManager.persistTransaction(
            transaction = sample,
            commitInvoker = { _, cb -> cb(false) },
            fallbackInvoker = { tx ->
                fallbackTx = tx
                true
            },
        )
        assertTrue(fgFailedFallback)
        assertEquals("瑞幸咖啡", fallbackTx?.merchant)

        // 3. Foreground channel times out -> falls back to SQLite writer cleanly
        var timedOutFallbackCalled = false
        val timeoutFallback = AutoCaptureManager.persistTransaction(
            transaction = sample,
            timeoutMs = 80L,
            commitInvoker = { _, cb ->
                thread(isDaemon = true) {
                    Thread.sleep(300L)
                    cb(true)
                }
            },
            fallbackInvoker = {
                timedOutFallbackCalled = true
                true
            },
        )
        assertTrue(timeoutFallback)
        assertTrue(timedOutFallbackCalled)

        // 4. Invalid zero amount is rejected without calling fallback
        var invalidFallbackCalled = false
        assertFalse(
            AutoCaptureManager.persistTransaction(
                transaction = sample.copy(amount = 0.0),
                commitInvoker = { _, cb -> cb(true) },
                fallbackInvoker = {
                    invalidFallbackCalled = true
                    true
                },
            ),
        )
        assertFalse(invalidFallbackCalled)

        val transferSample = ParsedTransaction(
            type = ParsedTransaction.TYPE_TRANSFER,
            amount = 500.0,
            merchant = "微信 → 招行(6688)",
            accountHint = "微信",
            toAccountHint = "招商银行(6688)",
            categoryHint = ParsedTransaction.TRANSFER_CATEGORY,
            note = "零钱提现",
            tags = listOf("周转"),
            confidence = 0.9f,
        )
        val transferCommitted = AutoCaptureManager.persistTransaction(
            transaction = transferSample,
            commitInvoker = { payload, cb ->
                assertEquals("transfer", payload["type"])
                assertEquals("招商银行(6688)", payload["toAccountName"])
                assertEquals(listOf("周转"), payload["tags"])
                cb(true)
            },
            fallbackInvoker = { false },
        )
        assertTrue(transferCommitted)
    }
}
