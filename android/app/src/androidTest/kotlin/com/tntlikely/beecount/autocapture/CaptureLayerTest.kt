package com.tntlikely.beecount.autocapture

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tntlikely.beecount.autocapture.capture.CaptureEventBus
import com.tntlikely.beecount.autocapture.capture.CaptureSource
import com.tntlikely.beecount.autocapture.capture.PaymentAccessibilityService
import com.tntlikely.beecount.autocapture.capture.PaymentNotificationService
import com.tntlikely.beecount.autocapture.capture.RawPaymentEvent
import com.tntlikely.beecount.autocapture.capture.SlidingWindowCaptureBus
import com.tntlikely.beecount.autocapture.capture.SmsTransactionReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureLayerTest {

    @Test
    fun extractsPrimaryAmountWithoutConfusingBalanceCardOrTime() {
        assertEquals(
            1850L,
            SlidingWindowCaptureBus.extractPrimaryAmountCents("支付成功\n瑞幸咖啡\n￥\n18.50\n零钱"),
        )
        assertEquals(
            123450L,
            SlidingWindowCaptureBus.extractPrimaryAmountCents("支付宝付款成功 ¥1,234.50"),
        )
        assertEquals(
            5200L,
            SlidingWindowCaptureBus.extractPrimaryAmountCents(
                "您尾号8848储蓄卡11月28日19:30消费支出52.00元，可用余额2,345.67元。",
            ),
        )
        assertEquals(
            1850L,
            SlidingWindowCaptureBus.extractPrimaryAmountCents("原价20.00元 优惠¥2.00 实付¥18.50"),
        )
        assertEquals(
            1850L,
            SlidingWindowCaptureBus.extractPrimaryAmountCents("支付成功\n18.50"),
        )
        assertEquals(
            1850L,
            SlidingWindowCaptureBus.extractPrimaryAmountCents("付款完成\n瑞幸咖啡\n¥\n18\n.50\n零钱"),
        )
        assertNull(
            SlidingWindowCaptureBus.extractPrimaryAmountCents("您尾号8848卡11月28日19:30登录网银"),
        )
    }

    @Test
    fun slidingWindowDeduplicatesSameAmountAcrossChannelsWithin15Seconds() {
        var fakeClockMs = 1_000L
        val logged = mutableListOf<String>()
        val bus = SlidingWindowCaptureBus(
            windowMs = 15_000L,
            clock = { fakeClockMs },
            logger = { _, message -> logged.add(message) },
        )
        bus.testModeEnabled = true

        val emitted = mutableListOf<RawPaymentEvent>()
        bus.addListener { emitted.add(it) }

        val a11yEvent = PaymentAccessibilityService.buildQualifiedEvent(
            packageName = "com.sankuai.meituan",
            visibleText = "支付成功\n瑞幸咖啡\n￥18.50",
            timestampMs = fakeClockMs,
        )
        assertNotNull(a11yEvent)
        assertTrue(bus.publish(a11yEvent!!))

        // 2 seconds later, WeChat Pay notification arrives for the same 18.50 purchase
        fakeClockMs += 2_000L
        val notifSameAmount = PaymentNotificationService.buildQualifiedEvent(
            packageName = "com.tencent.mm",
            title = "微信支付",
            body = "你已向瑞幸咖啡付款18.50元",
            timestampMs = fakeClockMs,
        )
        assertNotNull(notifSameAmount)
        assertFalse(bus.publish(notifSameAmount!!))

        // Different amount within 15s is accepted
        fakeClockMs += 1_000L
        val notifDifferentAmount = PaymentNotificationService.buildQualifiedEvent(
            packageName = "com.eg.android.AlipayGphone",
            title = "支付宝通知",
            body = "自动扣款：iCloud 6.00元",
            timestampMs = fakeClockMs,
        )
        assertNotNull(notifDifferentAmount)
        assertTrue(bus.publish(notifDifferentAmount!!))

        // After 15s sliding window passes from first event, 18.50 is accepted again
        fakeClockMs = 16_000L
        assertTrue(bus.publish(notifSameAmount))

        assertEquals(3, emitted.size)
        assertTrue(logged.any { it.contains("[CAPTURE]") })
        assertTrue(logged.any { it.contains("[DEDUP]") })
    }

    @Test
    fun accessibilityAndNotificationFiltersRejectNoiseAndEmitRealLogcatInTestMode() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        CaptureEventBus.configureTestMode(context)
        assertTrue(CaptureEventBus.testModeEnabled)

        // Accessibility filter checks
        assertNull(
            PaymentAccessibilityService.buildQualifiedEvent(
                packageName = "com.example.other",
                visibleText = "支付成功 ￥18.50",
                timestampMs = 100L,
            ),
        )
        assertNull(
            PaymentAccessibilityService.buildQualifiedEvent(
                packageName = "com.tencent.mm",
                visibleText = "支付失败 ￥18.50",
                timestampMs = 100L,
            ),
        )
        assertNull(
            PaymentAccessibilityService.buildQualifiedEvent(
                packageName = "com.eg.android.AlipayGphone",
                visibleText = "待支付 ￥18.50",
                timestampMs = 100L,
            ),
        )

        // Notification filter checks
        assertNull(
            PaymentNotificationService.buildQualifiedEvent(
                packageName = "com.tencent.mm",
                title = "张三",
                body = "我刚才在瑞幸咖啡消费18.50元",
                timestampMs = 100L,
            ),
        )
        assertNull(
            PaymentNotificationService.buildQualifiedEvent(
                packageName = "com.cmbchina.pb",
                title = "招商银行",
                body = "您的11月信用卡账单已出，本期应还5200.00元",
                timestampMs = 100L,
            ),
        )
        val bankEvent = PaymentNotificationService.buildQualifiedEvent(
            packageName = "com.android.mms",
            title = "95555",
            body = "【招商银行】您尾号6688信用卡11月28日19:30消费18.50元人民币，可用额度10000元。",
            timestampMs = 200L,
        )
        assertNotNull(bankEvent)
        assertEquals(1850L, bankEvent!!.amountCents)
        val smsEvent = SmsTransactionReceiver.buildQualifiedEvent(
            sender = "95555",
            body = "【招商银行】您尾号6688信用卡消费18.50元人民币。",
            timestampMs = 210L,
        )
        assertNotNull(smsEvent)
        assertEquals(CaptureSource.SMS, smsEvent!!.source)
        assertEquals(CaptureSource.NOTIFICATION, bankEvent.source)

        // Exercise real singleton Logcat output for Gate 1 verification
        val uniqueCents = 2345L
        val event1 = RawPaymentEvent(
            source = CaptureSource.ACCESSIBILITY,
            packageName = "com.tencent.mm",
            rawText = "支付成功\n麦当劳\n￥23.45",
            amountCents = uniqueCents,
            timestampMs = 1000L,
        )
        val event2 = RawPaymentEvent(
            source = CaptureSource.NOTIFICATION,
            packageName = "com.tencent.mm",
            rawText = "微信支付：付款23.45元",
            title = "微信支付",
            amountCents = uniqueCents,
            timestampMs = 1500L,
        )
        assertTrue(CaptureEventBus.publish(event1))
        assertFalse(CaptureEventBus.publish(event2))
        Log.i(SlidingWindowCaptureBus.TAG, "[GATE1-TEST] verified capture & dedup pipeline")
    }
}