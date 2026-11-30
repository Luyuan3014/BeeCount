package com.tntlikely.beecount.autocapture.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Telephony
import com.tntlikely.beecount.autocapture.AutoCaptureManager
import com.tntlikely.beecount.autocapture.AutoCaptureSettings
import com.tntlikely.beecount.autocapture.CustomCaptureRule

class SmsTransactionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val safeContext = context?.applicationContext ?: return
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!AutoCaptureSettings.isSmsCaptureAllowed(safeContext)) return

        AutoCaptureManager.init(safeContext)
        val messages = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (_: Throwable) {
            null
        } ?: return
        if (messages.isEmpty()) return

        val groupedBodies = LinkedHashMap<String, StringBuilder>()
        for (sms in messages) {
            val sender = sms.displayOriginatingAddress?.trim().orEmpty()
            val bodyPart = sms.displayMessageBody.orEmpty()
            if (bodyPart.isBlank()) continue
            groupedBodies.getOrPut(sender) { StringBuilder() }.append(bodyPart)
        }

        val now = SystemClock.elapsedRealtime()
        for ((sender, bodyBuilder) in groupedBodies) {
            val body = bodyBuilder.toString().trim()
            if (body.isEmpty()) continue
            val syntheticPkg = syntheticPackageForSender(sender)
            val rules = AutoCaptureSettings.getEnabledRulesFor(
                safeContext,
                syntheticPkg,
                CaptureSource.SMS,
            )
            val event = buildQualifiedEvent(
                sender = sender,
                body = body,
                timestampMs = now,
                customRules = rules,
            )
            if (event == null) {
                CaptureEventBus.logSkip(CHANNEL_NAME, syntheticPkg, "non_payment_sms")
                continue
            }
            CaptureEventBus.publish(event)
        }
    }

    companion object {
        private const val CHANNEL_NAME = "SMS"
        private val BANK_SHORTCODE_REGEX = Regex("^(?:955\\d{2}|956\\d{2}|106[59]\\d+)$")

        internal fun syntheticPackageForSender(sender: String): String {
            val clean = sender.trim()
            return if (clean.isEmpty()) "sms" else "sms:$clean"
        }

        fun isRelevantBankSms(
            sender: String,
            body: String,
            customRules: List<CustomCaptureRule> = emptyList(),
        ): Boolean {
            val combined = listOf(sender.trim(), body.trim())
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            if (combined.isBlank()) return false
            if (PaymentNotificationService.containsExcludedKeyword(combined)) return false

            val syntheticPkg = syntheticPackageForSender(sender)
            val matchingRules = customRules.filter {
                it.matchesSource(syntheticPkg, CaptureSource.SMS)
            }
            val ruleKeywords = matchingRules.flatMap { it.keywords }.filter { it.isNotBlank() }
            if (ruleKeywords.any { combined.contains(it, ignoreCase = true) }) {
                return true
            }

            if (!PaymentNotificationService.EXECUTED_TRANSACTION_KEYWORDS.any { combined.contains(it) }) {
                return false
            }
            val cleanSender = sender.trim()
            val hasBankContext = PaymentNotificationService.FINANCIAL_CONTEXT_KEYWORDS.any {
                combined.contains(it)
            } || BANK_SHORTCODE_REGEX.matches(cleanSender) || cleanSender.contains("银行")
            return hasBankContext
        }

        fun buildQualifiedEvent(
            sender: String,
            body: String,
            timestampMs: Long,
            customRules: List<CustomCaptureRule> = emptyList(),
        ): RawPaymentEvent? {
            if (!isRelevantBankSms(sender, body, customRules)) return null
            val cleanSender = sender.trim()
            val cleanBody = body.trim()
            val combined = listOf(cleanSender, cleanBody)
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            val syntheticPkg = syntheticPackageForSender(cleanSender)
            val matchingRules = customRules.filter {
                it.matchesSource(syntheticPkg, CaptureSource.SMS)
            }
            val amountCents = CustomCaptureRule.extractAmountCents(combined, matchingRules)
                ?: CaptureEventBus.extractPrimaryAmountCents(combined)
                ?: return null
            return RawPaymentEvent(
                source = CaptureSource.SMS,
                packageName = syntheticPkg,
                rawText = combined,
                title = cleanSender.ifBlank { null },
                amountCents = amountCents,
                timestampMs = timestampMs,
            )
        }
    }
}
