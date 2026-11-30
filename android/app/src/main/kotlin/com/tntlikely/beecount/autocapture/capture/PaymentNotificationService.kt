package com.tntlikely.beecount.autocapture.capture

import android.app.Notification
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.tntlikely.beecount.autocapture.AutoCaptureManager
import com.tntlikely.beecount.autocapture.AutoCaptureSettings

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

        val primaryBody = if (bigText.length >= text.length && bigText.isNotEmpty()) bigText else text
        val combinedBody = listOf(primaryBody, subText)
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n")

        if (title.isEmpty() && combinedBody.isEmpty()) return

        val event = buildQualifiedEvent(
            packageName = pkg,
            title = title,
            body = combinedBody,
            timestampMs = SystemClock.elapsedRealtime(),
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
            "bankcomm",
            "abchina",
            "boc",
            "pingan",
            "spdb",
            "cebbank",
            "citic",
            "cib",
            "psbc",
            "cmbc",
            "hxb",
            "cgb",
            "unionpay",
            "bank",
        )

        private val WECHAT_PAYMENT_CONTEXT = listOf(
            "微信支付",
            "微信收款",
            "服务通知",
            "免密支付",
            "自动扣款",
            "支付凭证",
        )

        private val FINANCIAL_CONTEXT_KEYWORDS = listOf(
            "银行",
            "信用卡",
            "储蓄卡",
            "借记卡",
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
            "账户",
        )

        private val EXECUTED_TRANSACTION_KEYWORDS = listOf(
            "消费",
            "支出",
            "付款",
            "支付",
            "扣款",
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
            "收款",
            "入账",
            "到账",
        )

        private val EXCLUDED_KEYWORDS = listOf(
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

        fun isRelevantPaymentNotification(
            packageName: String,
            title: String,
            body: String,
        ): Boolean {
            val combined = listOf(title.trim(), body.trim())
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            if (combined.isBlank()) return false

            if (EXCLUDED_KEYWORDS.any { combined.contains(it) }) return false
            if (!EXECUTED_TRANSACTION_KEYWORDS.any { combined.contains(it) }) return false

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
        ): RawPaymentEvent? {
            if (!isRelevantPaymentNotification(packageName, title, body)) return null
            val combined = listOf(title.trim(), body.trim())
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            val amountCents = CaptureEventBus.extractPrimaryAmountCents(combined) ?: return null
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