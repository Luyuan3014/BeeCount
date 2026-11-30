package com.tntlikely.beecount.autocapture.capture

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
import java.util.Locale

enum class CaptureSource {
    ACCESSIBILITY,
    NOTIFICATION,
    SMS,
}

data class RawPaymentEvent(
    val source: CaptureSource,
    val packageName: String,
    val rawText: String,
    val title: String? = null,
    val amountCents: Long,
    val timestampMs: Long,
) {
    val amountYuan: Double
        get() = amountCents / 100.0
}

class SlidingWindowCaptureBus(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val logger: (level: Int, message: String) -> Unit = ::defaultAndroidLog,
) {
    private val lock = Any()
    private val recentFingerprints = LinkedHashMap<String, Long>()
    private val listeners = CopyOnWriteArrayList<(RawPaymentEvent) -> Unit>()

    @Volatile
    var testModeEnabled: Boolean = false

    fun configureTestMode(context: Context) {
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        testModeEnabled = isDebuggable
    }

    fun addListener(listener: (RawPaymentEvent) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (RawPaymentEvent) -> Unit) {
        listeners.remove(listener)
    }

    fun clearForTesting() {
        synchronized(lock) {
            recentFingerprints.clear()
        }
        listeners.clear()
    }

    fun publish(event: RawPaymentEvent): Boolean {
        val now = clock()
        val fingerprint = "amount:${event.amountCents}"
        var duplicateAgeMs: Long? = null

        synchronized(lock) {
            evictExpiredLocked(now)
            val existingAt = recentFingerprints[fingerprint]
            if (existingAt != null && now - existingAt < windowMs) {
                duplicateAgeMs = now - existingAt
            } else {
                recentFingerprints[fingerprint] = now
            }
        }

        if (duplicateAgeMs != null) {
            logTest(
                Log.INFO,
                "[DEDUP] dropped source=${event.source} pkg=${event.packageName} " +
                    "amount=${formatCents(event.amountCents)} ageMs=$duplicateAgeMs windowMs=$windowMs",
            )
            return false
        }

        val snippet = event.rawText.replace('\n', ' ').trim().take(120)
        logTest(
            Log.INFO,
            "[CAPTURE] accepted source=${event.source} pkg=${event.packageName} " +
                "amount=${formatCents(event.amountCents)} text=\"$snippet\"",
        )

        for (listener in listeners) {
            try {
                listener(event)
            } catch (t: Throwable) {
                logger(Log.ERROR, "[BUS] listener error: ${t.message}")
            }
        }
        return true
    }

    internal fun logSkip(channel: String, packageName: String, reason: String) {
        logTest(Log.DEBUG, "[SKIP][$channel] pkg=$packageName reason=$reason")
    }

    internal fun logLifecycle(channel: String, message: String) {
        logTest(Log.INFO, "[$channel] $message")
    }

    private fun evictExpiredLocked(now: Long) {
        val iterator = recentFingerprints.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value >= windowMs) {
                iterator.remove()
            }
        }
    }

    private fun logTest(level: Int, message: String) {
        if (!testModeEnabled) return
        logger(level, message)
    }

    companion object {
        const val TAG = "BeeCountAutoCapture"
        const val DEFAULT_WINDOW_MS = 15_000L
        private const val MAX_AMOUNT_CENTS = 100_000_000_00L

        private val ACTION_AMOUNT_REGEX = Regex(
            "(?:实付款|实付|付款|支付|消费|支出|扣款|自动扣款|免密支付|代扣|已付|交易金额|消费金额|金额|转账|收款|入账|到账)" +
                "\\s*[:：]?\\s*(?:人民币|RMB|CNY|[¥￥$])?\\s*([0-9]{1,3}(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?|[0-9]+(?:\\.[0-9]{1,2})?)\\s*(元)?",
        )
        private val CURRENCY_SYMBOL_REGEX = Regex(
            "([¥￥$])\\s*([0-9]{1,3}(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?|[0-9]+(?:\\.[0-9]{1,2})?)",
        )
        private val YUAN_SUFFIX_REGEX = Regex(
            "([0-9]{1,3}(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?|[0-9]+(?:\\.[0-9]{1,2})?)\\s*元",
        )
        private val STANDALONE_DECIMAL_REGEX = Regex(
            "(?:^|[\\s\\n])([0-9]{1,6}\\.[0-9]{2})(?=$|[\\s\\n])",
        )
        private val NON_TRANSACTION_PREFIX_REGEX = Regex(
            "(?:可用余额|当前余额|账户余额|余额|总余额|总额|限额|额度|已优惠|优惠|立减|折扣|减免|满减|红包|抵扣|原价|积分)\\s*[:：]?\\s*$",
        )
        private val NON_MONEY_SUFFIX_CHARS = setOf('年', '月', '日', '时', '分', '秒', ':', '-', '/', '号', '折', '%', '个', '笔', '次', '天')
        private val SPLIT_CURRENCY_NEWLINE_REGEX = Regex("([¥￥$])\\s*[\\r\\n]+\\s*([0-9])")
        private val SPLIT_DECIMAL_NEWLINE_REGEX = Regex(
            "([0-9]{1,3}(?:,[0-9]{3})*|[0-9]+)\\s*[\\r\\n]+\\s*(\\.[0-9]{1,2})(?=\\s*(?:$|元|[\\r\\n]))",
        )
        private val SPLIT_YUAN_NEWLINE_REGEX = Regex("([0-9]+\\.[0-9]{1,2})\\s*[\\r\\n]+\\s*(元)")

        fun normalizeSplitAmountText(raw: String): String {
            if (raw.isBlank()) return raw
            var normalized = SPLIT_CURRENCY_NEWLINE_REGEX.replace(raw, "$1$2")
            normalized = SPLIT_DECIMAL_NEWLINE_REGEX.replace(normalized, "$1$2")
            return SPLIT_YUAN_NEWLINE_REGEX.replace(normalized, "$1$2")
        }

        fun extractPrimaryAmountCents(rawText: String): Long? {
            if (rawText.isBlank()) return null
            val text = normalizeSplitAmountText(rawText)

            for (match in ACTION_AMOUNT_REGEX.findAll(text)) {
                val matchedWhole = match.value
                val numberGroup = match.groupValues[1]
                val hasYuan = match.groupValues[2].isNotEmpty()
                val hasCurrency = matchedWhole.contains('¥') ||
                    matchedWhole.contains('￥') ||
                    matchedWhole.contains('$') ||
                    matchedWhole.contains("人民币") ||
                    matchedWhole.contains("RMB") ||
                    matchedWhole.contains("CNY")
                val hasDecimal = numberGroup.contains('.')
                if (!hasDecimal && !hasCurrency && !hasYuan) continue

                val afterIndex = match.range.last + 1
                val nextChar = text.getOrNull(afterIndex)
                if (!hasYuan && nextChar != null && nextChar in NON_MONEY_SUFFIX_CHARS) continue

                parseDecimalToCents(numberGroup)?.let { return it }
            }

            for (match in CURRENCY_SYMBOL_REGEX.findAll(text)) {
                val prefix = text.substring(maxOf(0, match.range.first - 12), match.range.first)
                if (NON_TRANSACTION_PREFIX_REGEX.containsMatchIn(prefix)) continue
                parseDecimalToCents(match.groupValues[2])?.let { return it }
            }

            for (match in YUAN_SUFFIX_REGEX.findAll(text)) {
                val prefix = text.substring(maxOf(0, match.range.first - 12), match.range.first)
                if (NON_TRANSACTION_PREFIX_REGEX.containsMatchIn(prefix)) continue
                parseDecimalToCents(match.groupValues[1])?.let { return it }
            }

            for (match in STANDALONE_DECIMAL_REGEX.findAll(text)) {
                val groupRange = match.groups[1]?.range ?: continue
                val prefix = text.substring(maxOf(0, groupRange.first - 12), groupRange.first)
                if (NON_TRANSACTION_PREFIX_REGEX.containsMatchIn(prefix)) continue
                parseDecimalToCents(match.groupValues[1])?.let { return it }
            }

            return null
        }

        internal fun parseDecimalToCents(rawNumber: String): Long? {
            val cleaned = rawNumber.replace(",", "").trim()
            if (cleaned.isEmpty()) return null
            val parts = cleaned.split('.')
            if (parts.size > 2) return null

            val yuanPart = parts[0]
            if (yuanPart.isEmpty() || yuanPart.length > 8 || !yuanPart.all { it.isDigit() }) {
                return null
            }

            val yuan = yuanPart.toLongOrNull() ?: return null
            val centsPart = when (parts.size) {
                1 -> 0L
                2 -> {
                    val frac = parts[1]
                    if (frac.isEmpty() || frac.length > 2 || !frac.all { it.isDigit() }) return null
                    when (frac.length) {
                        1 -> frac.toLong() * 10L
                        else -> frac.toLong()
                    }
                }
                else -> return null
            }

            val total = yuan * 100L + centsPart
            if (total <= 0L || total > MAX_AMOUNT_CENTS) return null
            return total
        }

        internal fun formatCents(cents: Long): String {
            return String.format(Locale.US, "%d.%02d", cents / 100L, cents % 100L)
        }

        private fun defaultAndroidLog(level: Int, message: String) {
            try {
                Log.println(level, TAG, message)
            } catch (_: RuntimeException) {
                // Allow pure JVM tests when android.util.Log is stubbed.
            }
        }
    }
}

object CaptureEventBus {
    private val defaultBus = SlidingWindowCaptureBus()

    var testModeEnabled: Boolean
        get() = defaultBus.testModeEnabled
        set(value) {
            defaultBus.testModeEnabled = value
        }

    fun configureTestMode(context: Context) {
        defaultBus.configureTestMode(context)
    }

    fun publish(event: RawPaymentEvent): Boolean = defaultBus.publish(event)

    fun addListener(listener: (RawPaymentEvent) -> Unit) = defaultBus.addListener(listener)

    fun removeListener(listener: (RawPaymentEvent) -> Unit) = defaultBus.removeListener(listener)

    fun extractPrimaryAmountCents(text: String): Long? =
        SlidingWindowCaptureBus.extractPrimaryAmountCents(text)

    internal fun logSkip(channel: String, packageName: String, reason: String) =
        defaultBus.logSkip(channel, packageName, reason)

    internal fun logLifecycle(channel: String, message: String) =
        defaultBus.logLifecycle(channel, message)
}