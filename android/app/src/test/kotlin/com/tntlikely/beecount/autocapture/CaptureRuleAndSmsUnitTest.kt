package com.tntlikely.beecount.autocapture

import com.tntlikely.beecount.autocapture.capture.CaptureSource
import com.tntlikely.beecount.autocapture.capture.PaymentAccessibilityService
import com.tntlikely.beecount.autocapture.capture.PaymentNotificationService
import com.tntlikely.beecount.autocapture.capture.SlidingWindowCaptureBus
import com.tntlikely.beecount.autocapture.capture.SmsTransactionReceiver
import com.tntlikely.beecount.autocapture.parser.RegexTransactionParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureRuleAndSmsUnitTest {

    @Test
    fun customRulesRoundTripSerializationAndMalformedHandling() {
        val rules = listOf(
            CustomCaptureRule(
                id = "r1",
                name = "拼多多消费",
                packageName = "com.xunmeng.pinduoduo",
                channel = CustomCaptureRule.CHANNEL_BOTH,
                keywords = listOf("付款成功", "拼单完成"),
                amountRegex = """实付[¥￥]?([0-9]+\.?[0-9]{0,2})""",
                merchantRegex = """商家[:：]\s*([^\n]+)""",
                accountHint = "微信",
                enabled = true,
            ),
            CustomCaptureRule(
                id = "r2",
                name = "地方银行兜底",
                packageName = "*",
                channel = CustomCaptureRule.CHANNEL_NOTIFICATION,
                keywords = listOf("贵宾账户支出"),
                enabled = false,
            ),
        )
        val json = AutoCaptureSettings.serializeCustomRules(rules)
        val decoded = AutoCaptureSettings.parseCustomRules(json)
        assertEquals(rules, decoded)

        assertTrue(AutoCaptureSettings.parseCustomRules("[]").isEmpty())
        assertTrue(AutoCaptureSettings.parseCustomRules("{broken").isEmpty())
    }

    @Test
    fun dynamicAccessibilityTargetsRespectMasterBuiltInsAndCustomRules() {
        val rules = listOf(
            CustomCaptureRule(
                id = "pdd",
                name = "拼多多",
                packageName = "com.xunmeng.pinduoduo",
                channel = CustomCaptureRule.CHANNEL_ACCESSIBILITY,
                enabled = true,
            ),
            CustomCaptureRule(
                id = "notifOnly",
                name = "仅通知",
                packageName = "com.example.bank",
                channel = CustomCaptureRule.CHANNEL_NOTIFICATION,
                enabled = true,
            ),
            CustomCaptureRule(
                id = "wildcard",
                name = "通配通知",
                packageName = "*",
                channel = CustomCaptureRule.CHANNEL_NOTIFICATION,
                enabled = true,
            ),
            CustomCaptureRule(
                id = "disabled",
                name = "停用",
                packageName = "com.taobao.taobao",
                channel = CustomCaptureRule.CHANNEL_BOTH,
                enabled = false,
            ),
        )

        val targets = AutoCaptureSettings.computeAccessibilityTargetPackages(
            masterEnabled = true,
            enabledSources = setOf("com.tencent.mm", AutoCaptureSettings.SOURCE_BANK_NOTIFICATIONS),
            customRules = rules,
        )
        assertEquals(setOf("com.tencent.mm", "com.xunmeng.pinduoduo"), targets)

        val offTargets = AutoCaptureSettings.computeAccessibilityTargetPackages(
            masterEnabled = false,
            enabledSources = setOf("com.tencent.mm"),
            customRules = rules,
        )
        assertTrue(offTargets.isEmpty())
    }

    @Test
    fun splitAmountLinesAndUiRevampKeywordsAreCapturedCleanly() {
        val splitText = "付款完成\n瑞幸咖啡\n¥\n18\n.50\n零钱"
        assertEquals(1850L, SlidingWindowCaptureBus.extractPrimaryAmountCents(splitText))

        val a11yEvent = PaymentAccessibilityService.buildQualifiedEvent(
            packageName = "com.tencent.mm",
            visibleText = splitText,
            timestampMs = 100L,
        )
        assertNotNull(a11yEvent)
        assertEquals(1850L, a11yEvent!!.amountCents)

        val parsed = RegexTransactionParser.parse(splitText, packageName = "com.tencent.mm")
        assertEquals(18.50, parsed.amount, 0.001)
        assertEquals("瑞幸咖啡", parsed.merchant)
        assertEquals("餐饮", parsed.categoryHint)
    }

    @Test
    fun customRulesUnlockNewPackagesKeywordsAndRegexExtraction() {
        val pddRule = CustomCaptureRule(
            id = "pdd",
            name = "拼多多",
            packageName = "com.xunmeng.pinduoduo",
            channel = CustomCaptureRule.CHANNEL_BOTH,
            keywords = listOf("拼单已成"),
            amountRegex = """实付[¥￥]?([0-9]+(?:\.[0-9]{1,2})?)""",
            merchantRegex = """店铺[:：]\s*([^\n]+)""",
            accountHint = "拼多多钱包",
            enabled = true,
        )
        val screenText = "拼单已成\n店铺: 三只松鼠旗舰店\n原价39.90\n实付¥29.90"
        val event = PaymentAccessibilityService.buildQualifiedEvent(
            packageName = "com.xunmeng.pinduoduo",
            visibleText = screenText,
            timestampMs = 500L,
            allowedPackages = setOf("com.tencent.mm", "com.xunmeng.pinduoduo"),
            customRules = listOf(pddRule),
        )
        assertNotNull(event)
        assertEquals(2990L, event!!.amountCents)

        val parsed = AutoCaptureManager.parse(
            rawText = screenText,
            packageName = "com.xunmeng.pinduoduo",
            customRules = listOf(pddRule),
        )
        assertEquals(29.90, parsed.amount, 0.001)
        assertEquals("三只松鼠旗舰店", parsed.merchant)
        assertEquals("拼多多钱包", parsed.accountHint)
        assertEquals(RegexTransactionParser.CONFIDENCE_COMPLETE, parsed.confidence, 0.001f)
    }

    @Test
    fun notificationAndSmsRulesExtendCaptureWhileBlockingNoise() {
        val bankRule = CustomCaptureRule(
            id = "local-bank",
            name = "地方银行",
            packageName = "*",
            channel = CustomCaptureRule.CHANNEL_NOTIFICATION,
            keywords = listOf("贵宾账户支出"),
            enabled = true,
        )

        // Custom notification rule allows non-standard package and custom phrase
        val customNotif = PaymentNotificationService.buildQualifiedEvent(
            packageName = "com.custom.wallet",
            title = "消息提醒",
            body = "贵宾账户支出 45.20元",
            timestampMs = 100L,
            customRules = listOf(bankRule),
        )
        assertNotNull(customNotif)
        assertEquals(4520L, customNotif!!.amountCents)

        // WeChat friend chat MUST remain blocked even if a WeChat custom rule exists
        val wechatRule = CustomCaptureRule(
            id = "wx-new",
            name = "新版微信",
            packageName = "com.tencent.mm",
            channel = CustomCaptureRule.CHANNEL_BOTH,
            keywords = listOf("新版支付成功"),
            enabled = true,
        )
        assertNull(
            PaymentNotificationService.buildQualifiedEvent(
                packageName = "com.tencent.mm",
                title = "张三",
                body = "我刚才消费18.50元",
                timestampMs = 100L,
                customRules = listOf(wechatRule),
            ),
        )

        // SMS broadcast capture
        val bankSms = SmsTransactionReceiver.buildQualifiedEvent(
            sender = "95555",
            body = "【招商银行】您尾号6688信用卡11月28日消费18.50元人民币，可用额度10000元。",
            timestampMs = 200L,
        )
        assertNotNull(bankSms)
        assertEquals(CaptureSource.SMS, bankSms!!.source)
        assertEquals(1850L, bankSms.amountCents)

        // Personal SMS without financial context & OTP SMS remain ignored
        assertNull(
            SmsTransactionReceiver.buildQualifiedEvent(
                sender = "13800138000",
                body = "我今天在楼下消费18.50元",
                timestampMs = 200L,
            ),
        )
        assertNull(
            SmsTransactionReceiver.buildQualifiedEvent(
                sender = "95555",
                body = "【招商银行】验证码123456，请勿泄露。",
                timestampMs = 200L,
            ),
        )

        // Custom SMS rule captures non-standard bank SMS
        val customSms = SmsTransactionReceiver.buildQualifiedEvent(
            sender = "10690001",
            body = "贵宾账户支出 88.00元",
            timestampMs = 300L,
            customRules = listOf(bankRule),
        )
        assertNotNull(customSms)
        assertEquals(8800L, customSms!!.amountCents)
    }
}
