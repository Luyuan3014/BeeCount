package com.tntlikely.beecount.autocapture

import com.tntlikely.beecount.autocapture.parser.ParsedTransaction
import com.tntlikely.beecount.autocapture.parser.RegexTransactionParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class ParserEngineUnitTest {

    @Test
    fun parsesWeChatAlipayUnionPayAndBankFormats() {
        val wechatA11y = RegexTransactionParser.parse(
            rawText = "完成\n支付成功\n瑞幸咖啡\n￥18.50\n付款方式\n零钱",
            packageName = "com.tencent.mm",
        )
        assertEquals(ParsedTransaction.TYPE_EXPENSE, wechatA11y.type)
        assertEquals(18.50, wechatA11y.amount, 0.001)
        assertEquals("瑞幸咖啡", wechatA11y.merchant)
        assertEquals("微信", wechatA11y.accountHint)
        assertEquals("餐饮", wechatA11y.categoryHint)
        assertEquals(0.9f, wechatA11y.confidence, 0.001f)

        val wechatVoucher = RegexTransactionParser.parse(
            rawText = "微信支付凭证\n付款金额 ¥35.00\n收款方\n麦当劳中国\n支付方式\n招商银行储蓄卡(6688)",
            packageName = "com.tencent.mm",
        )
        assertEquals(35.00, wechatVoucher.amount, 0.001)
        assertEquals("麦当劳中国", wechatVoucher.merchant)
        assertEquals("招商银行储蓄卡(6688)", wechatVoucher.accountHint)
        assertEquals("餐饮", wechatVoucher.categoryHint)
        assertEquals(0.9f, wechatVoucher.confidence, 0.001f)

        val alipayScreen = RegexTransactionParser.parse(
            rawText = "支付宝\n支付成功\n19.90元\n已优惠2.00元\n蜜雪冰城\n付款方式\n花呗",
            packageName = "com.eg.android.AlipayGphone",
        )
        assertEquals(19.90, alipayScreen.amount, 0.001)
        assertEquals("蜜雪冰城", alipayScreen.merchant)
        assertEquals("花呗", alipayScreen.accountHint)
        assertEquals("餐饮", alipayScreen.categoryHint)
        assertEquals(0.9f, alipayScreen.confidence, 0.001f)

        val alipayAuto = RegexTransactionParser.parse(
            rawText = "支付宝通知\n自动扣款：iCloud 6.00元",
            packageName = "com.eg.android.AlipayGphone",
        )
        assertEquals(6.00, alipayAuto.amount, 0.001)
        assertEquals("iCloud", alipayAuto.merchant)
        assertEquals("娱乐", alipayAuto.categoryHint)
        assertEquals(0.9f, alipayAuto.confidence, 0.001f)

        val alipayRefund = RegexTransactionParser.parse(
            rawText = "支付宝通知\n退款成功\n瑞幸咖啡退款18.50元已退回花呗",
            packageName = "com.eg.android.AlipayGphone",
        )
        assertEquals(ParsedTransaction.TYPE_INCOME, alipayRefund.type)
        assertEquals(18.50, alipayRefund.amount, 0.001)
        assertEquals("瑞幸咖啡", alipayRefund.merchant)
        assertEquals("花呗", alipayRefund.accountHint)
        assertEquals("退款", alipayRefund.categoryHint)
        assertEquals(0.9f, alipayRefund.confidence, 0.001f)

        val unionPay = RegexTransactionParser.parse(
            rawText = "云闪付交易提醒\n您尾号8899银行卡于11月28日在盒马鲜生消费88.00元",
            packageName = "com.unionpay",
        )
        assertEquals(88.00, unionPay.amount, 0.001)
        assertEquals("盒马鲜生", unionPay.merchant)
        assertEquals("银行卡(8899)", unionPay.accountHint)
        assertEquals("购物", unionPay.categoryHint)
        assertEquals(0.9f, unionPay.confidence, 0.001f)

        val englishSimulated = RegexTransactionParser.parse(
            rawText = "WeChat Pay: Paid ¥18.50 to Luckin Coffee",
            packageName = "com.tencent.mm",
            title = "WeChat Pay",
        )
        assertEquals(ParsedTransaction.TYPE_EXPENSE, englishSimulated.type)
        assertEquals(18.50, englishSimulated.amount, 0.001)
        assertEquals("Luckin Coffee", englishSimulated.merchant)
        assertEquals("微信", englishSimulated.accountHint)
        assertEquals("餐饮", englishSimulated.categoryHint)
        assertEquals(listOf("瑞幸"), englishSimulated.tags)
        assertEquals(0.9f, englishSimulated.confidence, 0.001f)

        val wechatNoMerchant = RegexTransactionParser.parse(
            rawText = "【微信支付】消费18.50元",
            packageName = "com.tencent.mm",
        )
        assertEquals(18.50, wechatNoMerchant.amount, 0.001)
        assertEquals("", wechatNoMerchant.merchant)
        assertTrue(wechatNoMerchant.confidence < AutoCaptureManager.AI_FALLBACK_THRESHOLD)
    }

    @Test
    fun hybridParserHandlesFastPathAiMergeAndTimeoutFallback() {
        var called = false
        val fast = AutoCaptureManager.parse(
            rawText = "微信支付\n你已向滴滴出行付款26.80元",
            packageName = "com.tencent.mm",
            aiFallbackInvoker = { _, _, cb ->
                called = true
                cb(null)
            },
        )
        assertFalse(called)
        assertEquals("滴滴出行", fast.merchant)
        assertEquals("交通", fast.categoryHint)

        val lowConfidenceText = "【招商银行】您尾号6688信用卡11月28日19:30消费18.50元人民币，可用额度10000元。"
        val merged = AutoCaptureManager.parse(
            rawText = lowConfidenceText,
            packageName = "com.android.mms",
            aiFallbackInvoker = { _, _, cb ->
                cb(
                    mapOf(
                        "type" to "expense",
                        "amount" to 18.50,
                        "merchant" to "便利蜂",
                        "categoryName" to "餐饮",
                        "accountName" to "",
                        "note" to "便利蜂",
                    ),
                )
            },
        )
        assertEquals("便利蜂", merged.merchant)
        assertEquals("餐饮", merged.categoryHint)
        assertEquals("招商银行信用卡(6688)", merged.accountHint)
        assertTrue(merged.confidence >= AutoCaptureManager.AI_FALLBACK_THRESHOLD)

        val start = System.currentTimeMillis()
        val downgraded = AutoCaptureManager.parse(
            rawText = lowConfidenceText,
            packageName = "com.android.mms",
            timeoutMs = AutoCaptureManager.AI_TIMEOUT_MS,
            aiFallbackInvoker = { _, _, cb ->
                thread(isDaemon = true) {
                    Thread.sleep(3_500L)
                    cb(mapOf("type" to "expense", "amount" to 999.0, "merchant" to "超时结果"))
                }
            },
        )
        val elapsed = System.currentTimeMillis() - start
        assertTrue("Expected ~3000ms timeout, got ${elapsed}ms", elapsed in 2_800L..3_500L)
        assertEquals(18.50, downgraded.amount, 0.001)
        assertEquals("", downgraded.merchant)
        assertEquals("招商银行信用卡(6688)", downgraded.accountHint)
    }

    @Test
    fun parsesTransfersTagsAndAiTransferMerge() {
        val explicitMove = RegexTransactionParser.parse(
            rawText = "从微信零钱转出500.00元到招商银行(6688)",
            packageName = "com.tencent.mm",
        )
        assertEquals(ParsedTransaction.TYPE_TRANSFER, explicitMove.type)
        assertEquals(500.0, explicitMove.amount, 0.001)
        assertEquals("转账", explicitMove.categoryHint)
        assertEquals("微信", explicitMove.accountHint)
        assertEquals("招商银行(6688)", explicitMove.toAccountHint)
        assertEquals(RegexTransactionParser.CONFIDENCE_COMPLETE, explicitMove.confidence, 0.001f)

        val yuebaoMove = RegexTransactionParser.parse(
            rawText = "支付宝\n转入余额宝 1000.00元",
            packageName = "com.eg.android.AlipayGphone",
        )
        assertEquals(ParsedTransaction.TYPE_TRANSFER, yuebaoMove.type)
        assertEquals("支付宝", yuebaoMove.accountHint)
        assertEquals("余额宝", yuebaoMove.toAccountHint)

        val withdraw = RegexTransactionParser.parse(
            rawText = "微信零钱提现到招商银行尾号6688 200.00元",
            packageName = "com.tencent.mm",
        )
        assertEquals(ParsedTransaction.TYPE_TRANSFER, withdraw.type)
        assertEquals("微信", withdraw.accountHint)
        assertEquals("招商银行(6688)", withdraw.toAccountHint)

        val repayment = RegexTransactionParser.parse(
            rawText = "支付宝\n花呗自动还款 1200.00元",
            packageName = "com.eg.android.AlipayGphone",
        )
        assertEquals(ParsedTransaction.TYPE_TRANSFER, repayment.type)
        assertEquals("支付宝", repayment.accountHint)
        assertEquals("花呗", repayment.toAccountHint)

        val tagged = RegexTransactionParser.parse(
            rawText = "瑞幸咖啡\n￥18.50\n加班餐",
            packageName = "com.tencent.mm",
            knownTags = listOf("加班餐", "通勤"),
            autoTagsEnabled = true,
        )
        assertTrue(tagged.tags.contains("加班餐"))
        assertTrue(tagged.tags.contains("瑞幸"))

        val tagsDisabled = RegexTransactionParser.parse(
            rawText = "瑞幸咖啡\n￥18.50\n加班餐",
            packageName = "com.tencent.mm",
            knownTags = listOf("加班餐"),
            autoTagsEnabled = false,
        )
        assertTrue(tagsDisabled.tags.isEmpty())

        val aiTransfer = AutoCaptureManager.mergeAiResult(
            regexFallback = ParsedTransaction(amount = 300.0),
            aiMap = mapOf(
                "type" to "transfer",
                "amount" to 300.0,
                "accountName" to "微信",
                "toAccountName" to "招商银行(6688)",
                "tags" to listOf("周转"),
                "note" to "卡内周转",
            ),
        )
        assertEquals(ParsedTransaction.TYPE_TRANSFER, aiTransfer.type)
        assertEquals("转账", aiTransfer.categoryHint)
        assertEquals("微信", aiTransfer.accountHint)
        assertEquals("招商银行(6688)", aiTransfer.toAccountHint)
        assertEquals(listOf("周转"), aiTransfer.tags)
    }
}
