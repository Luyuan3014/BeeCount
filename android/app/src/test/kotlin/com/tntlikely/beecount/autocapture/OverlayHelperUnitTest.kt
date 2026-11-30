package com.tntlikely.beecount.autocapture

import com.tntlikely.beecount.autocapture.overlay.AutoRecordOverlayManager
import com.tntlikely.beecount.autocapture.overlay.OverlayPresentationHelper
import com.tntlikely.beecount.autocapture.parser.ParsedTransaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class OverlayHelperUnitTest {

    @Test
    fun formatsSignedExpenseAndIncomeAmounts() {
        assertEquals(
            "-¥18.50",
            OverlayPresentationHelper.formatSignedAmount(ParsedTransaction.TYPE_EXPENSE, 18.5),
        )
        assertEquals(
            "+¥100.00",
            OverlayPresentationHelper.formatSignedAmount(ParsedTransaction.TYPE_INCOME, -100.0),
        )
        assertEquals(
            "¥500.00",
            OverlayPresentationHelper.formatSignedAmount(ParsedTransaction.TYPE_TRANSFER, 500.0),
        )
        assertEquals("⇄", OverlayPresentationHelper.categoryBadgeSymbol("转账", ParsedTransaction.TYPE_TRANSFER))
        assertEquals("+标签", OverlayPresentationHelper.formatTagChipLabel(emptyList(), "+标签"))
        assertEquals("#瑞幸", OverlayPresentationHelper.formatTagChipLabel(listOf("瑞幸"), "+标签"))
        assertEquals("#瑞幸 #外卖", OverlayPresentationHelper.formatTagChipLabel(listOf("瑞幸", "外卖"), "+标签"))
        assertEquals("#瑞幸 +2", OverlayPresentationHelper.formatTagChipLabel(listOf("瑞幸", "外卖", "工作"), "+标签"))
    }

    @Test
    fun mergesParsedHintIntoOptionsWithoutDuplicates() {
        val merged = OverlayPresentationHelper.mergeOptions(
            current = "招商银行储蓄卡(6688)",
            cached = listOf("微信", "支付宝", "招商银行储蓄卡(6688)"),
            defaults = OverlayPresentationHelper.DEFAULT_ACCOUNTS,
        )
        assertEquals(listOf("招商银行储蓄卡(6688)", "微信", "支付宝"), merged)

        val fallback = OverlayPresentationHelper.mergeOptions(
            current = "",
            cached = emptyList(),
            defaults = OverlayPresentationHelper.DEFAULT_EXPENSE_CATEGORIES,
        )
        assertTrue(fallback.contains("餐饮"))
        assertTrue(fallback.contains("交通"))
    }

    @Test
    fun parsesCachedJsonListsSafely() {
        assertEquals(
            listOf("餐饮", "交通"),
            OverlayPresentationHelper.parseCachedList("""["餐饮", " 交通 ", ""]"""),
        )
        assertTrue(OverlayPresentationHelper.parseCachedList("not-json").isEmpty())
    }

    @Test
    fun evaluatesSwipeDismissThresholdAndDefaultCountdown() {
        assertEquals(3_500L, AutoRecordOverlayManager.DEFAULT_COUNTDOWN_MS)
        assertFalse(
            OverlayPresentationHelper.shouldDismissOnSwipe(
                dxPx = 80f,
                velocityXPxPerSec = 100f,
                cardWidthPx = 400,
                flingThresholdPxPerSec = 1400f,
            ),
        )
        assertTrue(
            OverlayPresentationHelper.shouldDismissOnSwipe(
                dxPx = -150f,
                velocityXPxPerSec = -200f,
                cardWidthPx = 400,
                flingThresholdPxPerSec = 1400f,
            ),
        )
        assertTrue(
            OverlayPresentationHelper.shouldDismissOnSwipe(
                dxPx = 30f,
                velocityXPxPerSec = 1500f,
                cardWidthPx = 400,
                flingThresholdPxPerSec = 1400f,
            ),
        )
    }

    @Test
    fun parsesTestOverlayArgsWithSafeDefaults() {
        val defaultTx = AutoCaptureManager.parseTestOverlayArgs(null)
        assertEquals(ParsedTransaction.TYPE_EXPENSE, defaultTx.type)
        assertEquals(18.50, defaultTx.amount, 0.001)
        assertEquals("瑞幸咖啡", defaultTx.merchant)
        assertEquals("餐饮", defaultTx.categoryHint)
        assertEquals("微信", defaultTx.accountHint)

        val customTx = AutoCaptureManager.parseTestOverlayArgs(
            mapOf(
                "type" to "income",
                "amount" to -88.8,
                "merchant" to "淘宝退款",
                "categoryName" to "退款",
                "accountName" to "支付宝",
            ),
        )
        assertEquals(ParsedTransaction.TYPE_INCOME, customTx.type)
        assertEquals(88.8, customTx.amount, 0.001)
        assertEquals("淘宝退款", customTx.merchant)
        assertEquals("退款", customTx.categoryHint)
        assertEquals("支付宝", customTx.accountHint)

        val transferTx = AutoCaptureManager.parseTestOverlayArgs(
            mapOf(
                "type" to "transfer",
                "amount" to 500.0,
                "merchant" to "零钱提现",
                "accountName" to "微信",
                "toAccountName" to "招商银行(6688)",
                "tags" to listOf("周转", "提现"),
            ),
        )
        assertEquals(ParsedTransaction.TYPE_TRANSFER, transferTx.type)
        assertEquals(500.0, transferTx.amount, 0.001)
        assertEquals("转账", transferTx.categoryHint)
        assertEquals("微信", transferTx.accountHint)
        assertEquals("招商银行(6688)", transferTx.toAccountHint)
        assertEquals(listOf("周转", "提现"), transferTx.tags)
    }

    @Test
    fun resolvesAppLocaleOverSystemLocaleAndLocalizesHints() {
        assertEquals(
            Locale.SIMPLIFIED_CHINESE,
            OverlayPresentationHelper.resolveOverlayLocale("zh", null, listOf(Locale.US)),
        )
        assertEquals(
            Locale("zh", "TW"),
            OverlayPresentationHelper.resolveOverlayLocale("zh", "TW", listOf(Locale.US)),
        )
        assertEquals(
            Locale.ENGLISH,
            OverlayPresentationHelper.resolveOverlayLocale("en", null, listOf(Locale.SIMPLIFIED_CHINESE)),
        )
        assertEquals(
            Locale.ENGLISH,
            OverlayPresentationHelper.resolveOverlayLocale("ko", null, listOf(Locale.SIMPLIFIED_CHINESE)),
        )
        assertEquals(
            Locale.ENGLISH,
            OverlayPresentationHelper.resolveOverlayLocale(null, null, listOf(Locale.US)),
        )
        assertEquals(
            Locale("zh", "TW"),
            OverlayPresentationHelper.resolveOverlayLocale(null, null, listOf(Locale("zh", "HK"))),
        )

        assertEquals("Dining", OverlayPresentationHelper.localizeCategory("餐饮", emptyList(), Locale.ENGLISH))
        assertEquals("餐飲", OverlayPresentationHelper.localizeCategory("餐饮", emptyList(), Locale("zh", "TW")))
        assertEquals("Dining", OverlayPresentationHelper.localizeCategory("餐饮", listOf("Dining", "Transport"), Locale.SIMPLIFIED_CHINESE))
        assertEquals("WeChat", OverlayPresentationHelper.localizeAccount("微信", emptyList(), Locale.ENGLISH))
        assertEquals("支付寶", OverlayPresentationHelper.localizeAccount("支付宝", emptyList(), Locale("zh", "TW")))
        assertEquals(listOf("Luckin", "Daily"), OverlayPresentationHelper.localizeTags(listOf("瑞幸", "日常"), emptyList(), Locale.ENGLISH))
        assertEquals("☕", OverlayPresentationHelper.categoryBadgeSymbol("Dining"))
        assertEquals("🚕", OverlayPresentationHelper.categoryBadgeSymbol("Transport"))
        assertEquals("⇄", OverlayPresentationHelper.categoryBadgeSymbol("Transfer", ParsedTransaction.TYPE_TRANSFER))
    }
}