package com.tntlikely.beecount.autocapture

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tntlikely.beecount.autocapture.capture.CaptureEventBus
import com.tntlikely.beecount.autocapture.capture.CaptureSource
import com.tntlikely.beecount.autocapture.capture.RawPaymentEvent
import com.tntlikely.beecount.autocapture.capture.SlidingWindowCaptureBus
import com.tntlikely.beecount.autocapture.parser.ParsedTransaction
import com.tntlikely.beecount.autocapture.parser.RegexTransactionParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class ParserEngineTest {

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        AutoCaptureManager.init(context)
        AutoCaptureManager.detachFlutterEngine()
        AutoCaptureManager.autoPersistOnConfirm = false
    }

    @After
    fun tearDown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AutoCaptureManager.dismissOverlay()
        }
        AutoCaptureManager.autoPersistOnConfirm = true
    }

    @Test
    fun parsesWeChatPayFormatsAccurately() {
        val a11y = RegexTransactionParser.parse(
            rawText = "完成\n支付成功\n瑞幸咖啡\n￥18.50\n付款方式\n零钱",
            packageName = "com.tencent.mm",
        )
        assertEquals(ParsedTransaction.TYPE_EXPENSE, a11y.type)
        assertEquals(18.50, a11y.amount, 0.001)
        assertEquals("瑞幸咖啡", a11y.merchant)
        assertEquals("微信", a11y.accountHint)
        assertEquals("餐饮", a11y.categoryHint)
        assertEquals(0.9f, a11y.confidence, 0.001f)

        val voucher = RegexTransactionParser.parse(
            rawText = "微信支付凭证\n付款金额 ¥35.00\n收款方\n麦当劳中国\n支付方式\n招商银行储蓄卡(6688)",
            packageName = "com.tencent.mm",
        )
        assertEquals(ParsedTransaction.TYPE_EXPENSE, voucher.type)
        assertEquals(35.00, voucher.amount, 0.001)
        assertEquals("麦当劳中国", voucher.merchant)
        assertEquals("招商银行储蓄卡(6688)", voucher.accountHint)
        assertEquals("餐饮", voucher.categoryHint)
        assertEquals(0.9f, voucher.confidence, 0.001f)

        val notif = RegexTransactionParser.parse(
            rawText = "微信支付\n你已向滴滴出行付款26.80元",
            packageName = "com.tencent.mm",
        )
        assertEquals(ParsedTransaction.TYPE_EXPENSE, notif.type)
        assertEquals(26.80, notif.amount, 0.001)
        assertEquals("滴滴出行", notif.merchant)
        assertEquals("微信", notif.accountHint)
        assertEquals("交通", notif.categoryHint)
        assertEquals(0.9f, notif.confidence, 0.001f)

        val income = RegexTransactionParser.parse(
            rawText = "微信收款助手\n微信收款到账100.00元\n来自：张三",
            packageName = "com.tencent.mm",
        )
        assertEquals(ParsedTransaction.TYPE_INCOME, income.type)
        assertEquals(100.00, income.amount, 0.001)
        assertEquals("张三", income.merchant)
        assertEquals(0.9f, income.confidence, 0.001f)
    }

    @Test
    fun parsesAlipayAndUnionPayAndBankFormatsAccurately() {
        val alipayNotif = RegexTransactionParser.parse(
            rawText = "支付宝通知\n你已成功付款25.80元给星巴克",
            packageName = "com.eg.android.AlipayGphone",
        )
        assertEquals(ParsedTransaction.TYPE_EXPENSE, alipayNotif.type)
        assertEquals(25.80, alipayNotif.amount, 0.001)
        assertEquals("星巴克", alipayNotif.merchant)
        assertEquals("支付宝", alipayNotif.accountHint)
        assertEquals("餐饮", alipayNotif.categoryHint)
        assertEquals(0.9f, alipayNotif.confidence, 0.001f)

        val alipayScreen = RegexTransactionParser.parse(
            rawText = "支付宝\n支付成功\n19.90元\n已优惠2.00元\n蜜雪冰城\n付款方式\n花呗",
            packageName = "com.eg.android.AlipayGphone",
        )
        assertEquals(ParsedTransaction.TYPE_EXPENSE, alipayScreen.type)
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
            rawText = "云闪付\n您在沃尔玛超市消费128.50元",
            packageName = "com.unionpay",
        )
        assertEquals(128.50, unionPay.amount, 0.001)
        assertEquals("沃尔玛超市", unionPay.merchant)
        assertEquals("云闪付", unionPay.accountHint)
        assertEquals("购物", unionPay.categoryHint)
        assertEquals(0.9f, unionPay.confidence, 0.001f)

        val unionPayCard = RegexTransactionParser.parse(
            rawText = "云闪付交易提醒\n您尾号8899银行卡于11月28日在盒马鲜生消费88.00元",
            packageName = "com.unionpay",
        )
        assertEquals(88.00, unionPayCard.amount, 0.001)
        assertEquals("盒马鲜生", unionPayCard.merchant)
        assertEquals("银行卡(8899)", unionPayCard.accountHint)
        assertEquals("购物", unionPayCard.categoryHint)
        assertEquals(0.9f, unionPayCard.confidence, 0.001f)

        val icbc = RegexTransactionParser.parse(
            rawText = "【工商银行】您尾号4321卡11月28日快捷支付(京东商城)支出99.00元",
            packageName = "com.android.mms",
        )
        assertEquals(99.00, icbc.amount, 0.001)
        assertEquals("京东商城", icbc.merchant)
        assertEquals("工商银行(4321)", icbc.accountHint)
        assertEquals("购物", icbc.categoryHint)
        assertEquals(0.9f, icbc.confidence, 0.001f)

        val cmbSalary = RegexTransactionParser.parse(
            rawText = "【招商银行】您尾号1234储蓄卡11月28日入账工资15000.00元",
            packageName = "com.android.mms",
        )
        assertEquals(ParsedTransaction.TYPE_INCOME, cmbSalary.type)
        assertEquals(15000.00, cmbSalary.amount, 0.001)
        assertEquals("招商银行储蓄卡(1234)", cmbSalary.accountHint)
        assertEquals("工资", cmbSalary.categoryHint)
    }

    @Test
    fun categoryDictionaryMapsCommonMerchants() {
        val cases = listOf(
            "北京协和医院" to "医疗",
            "中国移动话费充值" to "通讯",
            "国家电网电费" to "住房",
            "优衣库门店" to "服饰",
            "顺丰速运" to "快递",
            "万达影城" to "娱乐",
        )
        for ((merchant, expectedCategory) in cases) {
            val parsed = RegexTransactionParser.parse(
                rawText = "支付成功\n$merchant\n￥50.00",
                packageName = "com.tencent.mm",
            )
            assertEquals("Category mismatch for $merchant", expectedCategory, parsed.categoryHint)
            assertEquals(0.9f, parsed.confidence, 0.001f)
        }
    }

    @Test
    fun hybridEngineHandlesFastPathAiFallbackTimeoutAndBusIntegration() {
        // 1. High confidence (>= 0.7f) skips AI fallback completely
        var aiCalledOnHighConfidence = false
        val fastResult = AutoCaptureManager.parse(
            rawText = "微信支付\n你已向瑞幸咖啡付款18.50元",
            packageName = "com.tencent.mm",
            aiFallbackInvoker = { _, _, cb ->
                aiCalledOnHighConfidence = true
                cb(null)
            },
        )
        assertFalse(aiCalledOnHighConfidence)
        assertEquals(18.50, fastResult.amount, 0.001)
        assertEquals("瑞幸咖啡", fastResult.merchant)

        // 2. Missing merchant triggers low confidence (< 0.7f) and falls back cleanly when engine detached
        val lowConfidenceText = "【招商银行】您尾号6688信用卡11月28日19:30消费18.50元人民币，可用额度10000元。"
        val regexOnly = RegexTransactionParser.parse(lowConfidenceText, "com.android.mms")
        assertTrue(regexOnly.confidence < AutoCaptureManager.AI_FALLBACK_THRESHOLD)
        assertEquals(18.50, regexOnly.amount, 0.001)
        assertEquals("招商银行信用卡(6688)", regexOnly.accountHint)

        val noEngineResult = AutoCaptureManager.parse(
            rawText = lowConfidenceText,
            packageName = "com.android.mms",
        )
        assertEquals(18.50, noEngineResult.amount, 0.001)
        assertEquals("招商银行信用卡(6688)", noEngineResult.accountHint)

        // 3. Low confidence merges structured JSON when AI returns in time
        val aiEnhanced = AutoCaptureManager.parse(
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
        assertEquals(18.50, aiEnhanced.amount, 0.001)
        assertEquals("便利蜂", aiEnhanced.merchant)
        assertEquals("餐饮", aiEnhanced.categoryHint)
        assertEquals("招商银行信用卡(6688)", aiEnhanced.accountHint)
        assertTrue(aiEnhanced.confidence >= AutoCaptureManager.AI_FALLBACK_THRESHOLD)

        // 4. Timeout protection (3000ms) downgrades cleanly to local regex result
        val startMs = SystemClock.elapsedRealtime()
        val timedOutResult = AutoCaptureManager.parse(
            rawText = lowConfidenceText,
            packageName = "com.android.mms",
            timeoutMs = AutoCaptureManager.AI_TIMEOUT_MS,
            aiFallbackInvoker = { _, _, cb ->
                thread(isDaemon = true) {
                    Thread.sleep(3_600L)
                    cb(
                        mapOf(
                            "type" to "expense",
                            "amount" to 999.0,
                            "merchant" to "不应生效",
                            "categoryName" to "娱乐",
                        ),
                    )
                }
            },
        )
        val elapsedMs = SystemClock.elapsedRealtime() - startMs
        assertTrue("Expected timeout near 3000ms, got ${elapsedMs}ms", elapsedMs in 2_800L..3_500L)
        assertEquals(18.50, timedOutResult.amount, 0.001)
        assertEquals("", timedOutResult.merchant)
        assertEquals("招商银行信用卡(6688)", timedOutResult.accountHint)

        // 5. Real CaptureEventBus -> AutoCaptureManager pipeline + Logcat check
        val latch = CountDownLatch(1)
        val parsedHolder = arrayOfNulls<ParsedTransaction>(1)
        AutoCaptureManager.parseAsync(
            rawText = "支付宝通知\n你已成功付款42.00元给盒马鲜生",
            packageName = "com.eg.android.AlipayGphone",
        ) { parsed ->
            parsedHolder[0] = parsed
            latch.countDown()
        }
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertNotNull(parsedHolder[0])
        assertEquals("盒马鲜生", parsedHolder[0]!!.merchant)
        assertEquals("购物", parsedHolder[0]!!.categoryHint)

        val uniqueEvent = RawPaymentEvent(
            source = CaptureSource.NOTIFICATION,
            packageName = "com.eg.android.AlipayGphone",
            rawText = "支付宝通知\n你已成功付款56.78元给麦当劳",
            title = "支付宝通知",
            amountCents = 5678L,
            timestampMs = SystemClock.elapsedRealtime(),
        )
        assertTrue(CaptureEventBus.publish(uniqueEvent))
        Thread.sleep(250L)
        assertEquals("麦当劳", AutoCaptureManager.lastParsedTransaction?.merchant)
        Log.i(SlidingWindowCaptureBus.TAG, "[GATE2-TEST] verified hybrid parser & timeout fallback")
    }
}
