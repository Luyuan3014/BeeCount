package com.tntlikely.beecount.autocapture.capture

import android.app.Notification
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.tntlikely.beecount.autocapture.AutoCaptureManager
import com.tntlikely.beecount.autocapture.AutoCaptureSettings
import com.tntlikely.beecount.autocapture.CustomCaptureRule

class PaymentNotificationService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        AutoCaptureManager.init(applicationContext)
        CaptureEventBus.logLifecycle(CHANNEL_NAME, "Listener connected")
    }

    override fun onListenerDisconnected() {
        CaptureEventBus.logLifecycle(CHANNEL_NAME, "Listener disconnected")
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val statusBarNotification = sbn ?: return
        val pkg = statusBarNotification.packageName?.takeIf { it.isNotBlank() } ?: return
        if (pkg == packageName) return
        if (!AutoCaptureSettings.isCaptureAllowed(applicationContext, pkg, CaptureSource.NOTIFICATION)) return

        val notification = statusBarNotification.notification ?: return
        val blockedFlags = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_GROUP_SUMMARY
        if ((notification.flags and blockedFlags) != 0) return

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()

        val primaryBody = if (bigText.length >= text.length) bigText else text
        val combinedBody = listOf(primaryBody, subText)
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n")
        if (combinedBody.isBlank() && title.isBlank()) return

        val matchingRules = AutoCaptureSettings.getEnabledRulesFor(
            applicationContext,
            pkg,
            CaptureSource.NOTIFICATION,
        )
        val event = buildQualifiedEvent(
            packageName = pkg,
            title = title,
            body = combinedBody,
            timestampMs = SystemClock.elapsedRealtime(),
            customRules = matchingRules,
        )
        if (event == null) {
            CaptureEventBus.logSkip(CHANNEL_NAME, pkg, "non_payment_notification")
            return
        }

        CaptureEventBus.publish(event)
    }

    companion object {
        private const val CHANNEL_NAME = "NOTIF"

        private val PAYMENT_APP_PACKAGES = setOf(
            "com.tencent.mm",
            "com.eg.android.AlipayGphone",
            "com.unionpay",
            "com.sankuai.meituan",
            "com.jingdong.app.mall",
        )

        private val BANK_PACKAGE_HINTS = listOf(
            "icbc",
            "ccb",
            "chinamworld",
            "cmb",
            "cmbchina",
            "bankcomm",
            "bocom",
            "abchina",
            "boc",
            "bochk",
            "pingan",
            "spdb",
            "cebbank",
            "citic",
            "cib",
            "psbc",
            "cmbc",
            "hxb",
            "cgb",
            "srcb",
            "bosc",
            "hsbc",
            "citibank",
            "unionpay",
            "bank",
            "sms",
            "mms",
            "messaging",
            "telecom",
        )

        private val WECHAT_PAYMENT_CONTEXT = listOf(
            "微信支付",
            "微信收款",
            "服务通知",
            "免密支付",
            "自动扣款",
            "支付凭证",
        )

        internal val FINANCIAL_CONTEXT_KEYWORDS = listOf(
            "银行",
            "手机银行",
            "信用卡",
            "储蓄卡",
            "借记卡",
            "银联卡",
            "活期账户",
            "尾号",
            "动账",
            "银联",
            "云闪付",
            "微信支付",
            "支付宝",
            "花呗",
            "白条",
            "财付通",
            "美团支付",
            "京东支付",
            "快捷支付",
            "网银",
            "网银转账",
            "账户",
            "账户余额",
        )

        internal val EXECUTED_TRANSACTION_KEYWORDS = listOf(
            "消费",
            "消费人民币",
            "支出",
            "支出人民币",
            "付款",
            "支付",
            "扣款",
            "扣费",
            "自动扣款",
            "免密支付",
            "代扣",
            "已支付",
            "交易金额",
            "快捷支付",
            "POS消费",
            "网银消费",
            "银联消费",
            "转出",
            "转入",
            "转账",
            "提现",
            "充值",
            "还款",
            "收款",
            "入账",
            "入账人民币",
            "到账",
        )

        internal val EXCLUDED_KEYWORDS = listOf(
            "验证码",
            "动态码",
            "校验码",
            "登录密码",
            "最高可借",
            "预授信",
            "授信额度",
            "账单已出",
            "本期应还",
            "最低还款",
            "还款提醒",
            "待支付",
            "即将扣款",
            "支付失败",
            "付款失败",
            "交易失败",
            "交易关闭",
            "缴费提醒",
        )

        internal fun containsExcludedKeyword(text: String): Boolean =
            EXCLUDED_KEYWORDS.any { text.contains(it) }

        fun isRelevantPaymentNotification(
            packageName: String,
            title: String,
            body: String,
            customRules: List<CustomCaptureRule> = emptyList(),
        ): Boolean {
            val combined = listOf(title.trim(), body.trim())
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            if (combined.isBlank()) return false

            if (containsExcludedKeyword(combined)) return false

            val matchingRules = customRules.filter {
                it.matchesSource(packageName, CaptureSource.NOTIFICATION)
            }
            val ruleKeywords = matchingRules.flatMap { it.keywords }.filter { it.isNotBlank() }
            if (ruleKeywords.any { combined.contains(it, ignoreCase = true) }) {
                return true
            }

            if (!EXECUTED_TRANSACTION_KEYWORDS.any { combined.contains(it) }) return false

            val hasExplicitPackageRule = matchingRules.any {
                it.packageName != CustomCaptureRule.WILDCARD_PACKAGE && packageName != "com.tencent.mm"
            }
            if (hasExplicitPackageRule) return true

            if (packageName == "com.tencent.mm") {
                val hasWechatPayHeader = WECHAT_PAYMENT_CONTEXT.any {
                    title.contains(it) || body.contains(it)
                }
                if (!hasWechatPayHeader) return false
            } else if (packageName !in PAYMENT_APP_PACKAGES) {
                val pkgLower = packageName.lowercase()
                val looksLikeBankPackage = BANK_PACKAGE_HINTS.any { pkgLower.contains(it) }
                val hasFinancialContext = FINANCIAL_CONTEXT_KEYWORDS.any { combined.contains(it) }
                if (!looksLikeBankPackage && !hasFinancialContext) return false
            }

            return true
        }

        fun buildQualifiedEvent(
            packageName: String,
            title: String,
            body: String,
            timestampMs: Long,
            customRules: List<CustomCaptureRule> = emptyList(),
        ): RawPaymentEvent? {
            if (!isRelevantPaymentNotification(packageName, title, body, customRules)) return null
            val combined = listOf(title.trim(), body.trim())
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            val matchingRules = customRules.filter {
                it.matchesSource(packageName, CaptureSource.NOTIFICATION)
            }
            val amountCents = CustomCaptureRule.extractAmountCents(combined, matchingRules)
                ?: CaptureEventBus.extractPrimaryAmountCents(combined)
                ?: return null
            return RawPaymentEvent(
                source = CaptureSource.NOTIFICATION,
                packageName = packageName,
                rawText = combined,
                title = title.ifBlank { null },
                amountCents = amountCents,
                timestampMs = timestampMs,
            )
        }
    }
}
