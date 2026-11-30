package com.tntlikely.beecount.autocapture

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import com.tntlikely.beecount.autocapture.capture.CaptureEventBus
import com.tntlikely.beecount.autocapture.capture.CaptureSource
import com.tntlikely.beecount.autocapture.capture.PaymentAccessibilityService
import com.tntlikely.beecount.autocapture.capture.PaymentNotificationService
import com.tntlikely.beecount.autocapture.capture.SlidingWindowCaptureBus
import com.tntlikely.beecount.autocapture.overlay.AutoRecordOverlayManager
import com.tntlikely.beecount.autocapture.overlay.OverlayPresentationHelper

data class CustomCaptureRule(
    val id: String,
    val name: String,
    val packageName: String,
    val channel: String = CHANNEL_BOTH,
    val keywords: List<String> = emptyList(),
    val amountRegex: String = "",
    val merchantRegex: String = "",
    val accountHint: String = "",
    val enabled: Boolean = true,
) {
    fun toMap(): Map<String, Any> = mapOf(
        "id" to id,
        "name" to name,
        "packageName" to packageName,
        "channel" to channel,
        "keywords" to keywords,
        "amountRegex" to amountRegex,
        "merchantRegex" to merchantRegex,
        "accountHint" to accountHint,
        "enabled" to enabled,
    )

    fun matchesChannel(source: CaptureSource): Boolean = when (source) {
        CaptureSource.ACCESSIBILITY ->
            channel == CHANNEL_ACCESSIBILITY || channel == CHANNEL_BOTH
        CaptureSource.NOTIFICATION, CaptureSource.SMS ->
            channel == CHANNEL_NOTIFICATION || channel == CHANNEL_BOTH
    }

    fun matchesSource(pkg: String, source: CaptureSource): Boolean {
        if (!enabled || !matchesChannel(source)) return false
        return matchesPackage(pkg, source)
    }

    fun matchesPackage(pkg: String, source: CaptureSource? = null): Boolean {
        if (packageName.isBlank()) return false
        if (source == CaptureSource.ACCESSIBILITY) {
            return packageName != WILDCARD_PACKAGE && packageName == pkg
        }
        if (packageName == WILDCARD_PACKAGE) return true
        if (packageName == pkg) return true
        if (!pkg.startsWith("sms:")) return false
        val sender = pkg.removePrefix("sms:")
        return packageName == AutoCaptureSettings.SOURCE_SMS_BROADCAST || sender == packageName
    }

    companion object {
        const val CHANNEL_ACCESSIBILITY = "accessibility"
        const val CHANNEL_NOTIFICATION = "notification"
        const val CHANNEL_BOTH = "both"
        const val WILDCARD_PACKAGE = "*"

        fun normalizeChannel(raw: String?): String = when (raw?.trim()?.lowercase()) {
            CHANNEL_ACCESSIBILITY -> CHANNEL_ACCESSIBILITY
            CHANNEL_NOTIFICATION -> CHANNEL_NOTIFICATION
            else -> CHANNEL_BOTH
        }

        fun compileRegexOrNull(pattern: String): Regex? {
            val trimmed = pattern.trim()
            if (trimmed.isEmpty()) return null
            return try {
                Regex(trimmed)
            } catch (_: Throwable) {
                null
            }
        }

        fun extractAmountCents(text: String, rules: List<CustomCaptureRule>): Long? {
            val normalized = SlidingWindowCaptureBus.normalizeSplitAmountText(text)
            for (rule in rules) {
                if (!rule.enabled) continue
                val regex = compileRegexOrNull(rule.amountRegex) ?: continue
                val match = regex.find(normalized) ?: continue
                val candidate = match.groupValues.drop(1).firstOrNull { it.isNotBlank() }
                    ?: match.value
                SlidingWindowCaptureBus.parseDecimalToCents(candidate)?.let { return it }
            }
            return null
        }

        fun extractMerchant(text: String, rules: List<CustomCaptureRule>): String? {
            val normalized = SlidingWindowCaptureBus.normalizeSplitAmountText(text)
            for (rule in rules) {
                if (!rule.enabled) continue
                val regex = compileRegexOrNull(rule.merchantRegex) ?: continue
                val match = regex.find(normalized) ?: continue
                val candidate = (match.groupValues.drop(1).firstOrNull { it.isNotBlank() }
                    ?: match.value).trim()
                if (candidate.isNotEmpty()) {
                    return candidate.take(32)
                }
            }
            return null
        }
    }
}

data class AutoCaptureConfigState(
    val masterEnabled: Boolean,
    val autoConfirmEnabled: Boolean,
    val monitoredPackages: List<String>,
    val customRules: List<CustomCaptureRule> = emptyList(),
) {
    fun toMap(): Map<String, Any> = mapOf(
        "masterEnabled" to masterEnabled,
        "autoConfirmEnabled" to autoConfirmEnabled,
        "monitoredPackages" to monitoredPackages,
        "customRules" to customRules.map { it.toMap() },
    )
}

object AutoCaptureSettings {
    const val KEY_MASTER_ENABLED = "master_enabled"
    const val KEY_AUTO_CONFIRM_ENABLED = "auto_confirm_enabled"
    const val KEY_MONITORED_PACKAGES = "monitored_packages_json"
    const val KEY_CUSTOM_RULES = "custom_capture_rules_json"
    const val KEY_AUTO_TAGS_ENABLED = "auto_tags_enabled"
    const val SOURCE_BANK_NOTIFICATIONS = "bank_notifications"
    const val SOURCE_SMS_BROADCAST = "sms_broadcast"

    const val PERM_ACCESSIBILITY = "accessibility"
    const val PERM_NOTIFICATION = "notification"
    const val PERM_OVERLAY = "overlay"
    const val PERM_BATTERY = "battery"
    const val PERM_SMS = "sms"
    const val PERM_APP_INFO = "app_info"

    val PAYMENT_APP_PACKAGES = setOf(
        "com.tencent.mm",
        "com.eg.android.AlipayGphone",
        "com.unionpay",
        "com.sankuai.meituan",
        "com.jingdong.app.mall",
    )

    val DEFAULT_MONITORED_SOURCES = listOf(
        "com.tencent.mm",
        "com.eg.android.AlipayGphone",
        "com.unionpay",
        "com.sankuai.meituan",
        "com.jingdong.app.mall",
        SOURCE_BANK_NOTIFICATIONS,
        SOURCE_SMS_BROADCAST,
    )

    @Volatile
    internal var onAccessibilityConfigChanged: (() -> Unit)? = null

    @Volatile
    private var cachedRawJson: String? = null

    @Volatile
    private var cachedParsedSources: Set<String> = DEFAULT_MONITORED_SOURCES.toSet()

    @Volatile
    private var cachedRulesJson: String? = null

    @Volatile
    private var cachedParsedRules: List<CustomCaptureRule> = emptyList()

    internal fun parseMonitoredSources(json: String?): Set<String> {
        if (json == null) return DEFAULT_MONITORED_SOURCES.toSet()
        return OverlayPresentationHelper.parseCachedListOrNull(json)?.toSet()
            ?: DEFAULT_MONITORED_SOURCES.toSet()
    }

    private fun parseMonitoredSourcesCached(json: String?): Set<String> {
        if (json == null) return DEFAULT_MONITORED_SOURCES.toSet()
        if (json == cachedRawJson) return cachedParsedSources
        val parsed = parseMonitoredSources(json)
        cachedRawJson = json
        cachedParsedSources = parsed
        return parsed
    }

    internal fun parseCustomRules(json: String?): List<CustomCaptureRule> {
        if (json.isNullOrBlank()) return emptyList()
        val parsed = SimpleJsonReader(json).readArrayOrNull() ?: return emptyList()
        val rules = ArrayList<CustomCaptureRule>(parsed.size)
        val seenIds = HashSet<String>()
        for ((index, item) in parsed.withIndex()) {
            val map = item as? Map<*, *> ?: continue
            val rule = ruleFromMap(map, fallbackIndex = index) ?: continue
            if (seenIds.add(rule.id)) {
                rules.add(rule)
            }
        }
        return rules
    }

    private fun parseCustomRulesCached(json: String?): List<CustomCaptureRule> {
        if (json == null) return emptyList()
        if (json == cachedRulesJson) return cachedParsedRules
        val parsed = parseCustomRules(json)
        cachedRulesJson = json
        cachedParsedRules = parsed
        return parsed
    }

    internal fun serializeCustomRules(rules: List<CustomCaptureRule>): String {
        return rules.joinToString(prefix = "[", postfix = "]") { rule ->
            val kwJson = rule.keywords.joinToString(prefix = "[", postfix = "]") { quoteJson(it) }
            buildString {
                append('{')
                append("\"id\":").append(quoteJson(rule.id)).append(',')
                append("\"name\":").append(quoteJson(rule.name)).append(',')
                append("\"packageName\":").append(quoteJson(rule.packageName)).append(',')
                append("\"channel\":").append(quoteJson(rule.channel)).append(',')
                append("\"keywords\":").append(kwJson).append(',')
                append("\"amountRegex\":").append(quoteJson(rule.amountRegex)).append(',')
                append("\"merchantRegex\":").append(quoteJson(rule.merchantRegex)).append(',')
                append("\"accountHint\":").append(quoteJson(rule.accountHint)).append(',')
                append("\"enabled\":").append(rule.enabled)
                append('}')
            }
        }
    }

    private fun ruleFromMap(map: Map<*, *>, fallbackIndex: Int): CustomCaptureRule? {
        val pkg = (map["packageName"] as? String)?.trim().orEmpty()
        val name = (map["name"] as? String)?.trim().orEmpty()
        if (pkg.isEmpty() || name.isEmpty()) return null
        val channel = CustomCaptureRule.normalizeChannel(map["channel"] as? String)
        if (channel == CustomCaptureRule.CHANNEL_ACCESSIBILITY && pkg == CustomCaptureRule.WILDCARD_PACKAGE) {
            return null
        }
        val rawId = (map["id"] as? String)?.trim().orEmpty()
        val id = rawId.ifEmpty { "rule_${fallbackIndex}_$pkg" }
        val keywords = (map["keywords"] as? Iterable<*>)
            ?.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            ?.distinct()
            .orEmpty()
        val amountRegex = (map["amountRegex"] as? String)?.trim().orEmpty()
        val merchantRegex = (map["merchantRegex"] as? String)?.trim().orEmpty()
        val accountHint = (map["accountHint"] as? String)?.trim().orEmpty()
        val enabled = map["enabled"] as? Boolean ?: true
        return CustomCaptureRule(
            id = id,
            name = name,
            packageName = pkg,
            channel = channel,
            keywords = keywords,
            amountRegex = amountRegex,
            merchantRegex = merchantRegex,
            accountHint = accountHint,
            enabled = enabled,
        )
    }

    internal fun normalizeMonitoredList(raw: Iterable<*>?): List<String> {
        if (raw == null) return DEFAULT_MONITORED_SOURCES
        val seen = LinkedHashSet<String>()
        for (item in raw) {
            val value = (item as? String)?.trim().orEmpty()
            if (value.isNotEmpty()) seen.add(value)
        }
        return seen.toList()
    }

    internal fun normalizeCustomRules(raw: Iterable<*>?): List<CustomCaptureRule> {
        if (raw == null) return emptyList()
        val result = ArrayList<CustomCaptureRule>()
        val seenIds = HashSet<String>()
        for ((index, item) in raw.withIndex()) {
            val map = item as? Map<*, *> ?: continue
            val rule = ruleFromMap(map, fallbackIndex = index) ?: continue
            if (seenIds.add(rule.id)) {
                result.add(rule)
            }
        }
        return result
    }

    internal fun isSourceAllowed(
        masterEnabled: Boolean,
        enabledSources: Set<String>,
        packageName: String,
        source: CaptureSource,
        customRules: List<CustomCaptureRule> = emptyList(),
    ): Boolean {
        if (!masterEnabled) return false
        if (customRules.any { it.matchesSource(packageName, source) }) return true
        return when (source) {
            CaptureSource.ACCESSIBILITY ->
                packageName in PAYMENT_APP_PACKAGES && packageName in enabledSources
            CaptureSource.NOTIFICATION ->
                if (packageName in PAYMENT_APP_PACKAGES) {
                    packageName in enabledSources
                } else {
                    SOURCE_BANK_NOTIFICATIONS in enabledSources
                }
            CaptureSource.SMS ->
                SOURCE_SMS_BROADCAST in enabledSources
        }
    }

    internal fun computeAccessibilityTargetPackages(
        masterEnabled: Boolean,
        enabledSources: Set<String>,
        customRules: List<CustomCaptureRule>,
    ): Set<String> {
        if (!masterEnabled) return emptySet()
        val targets = LinkedHashSet<String>()
        for (pkg in PAYMENT_APP_PACKAGES) {
            if (pkg in enabledSources) targets.add(pkg)
        }
        for (rule in customRules) {
            if (rule.enabled &&
                rule.packageName != CustomCaptureRule.WILDCARD_PACKAGE &&
                rule.matchesChannel(CaptureSource.ACCESSIBILITY)
            ) {
                targets.add(rule.packageName)
            }
        }
        return targets
    }

    internal fun isServiceEnabledInList(
        settingValue: String?,
        packageName: String,
        serviceClassName: String,
    ): Boolean {
        if (settingValue.isNullOrBlank()) return false
        return settingValue.split(':').any { raw ->
            val parts = raw.trim().split('/', limit = 2)
            if (parts.size != 2) return@any false
            val entryPkg = parts[0].trim()
            val entryCls = parts[1].trim()
            if (entryPkg != packageName) return@any false
            if (entryCls == serviceClassName) return@any true
            // Handles both standard relative names and applicationIdSuffix (.custom) packages.
            entryCls.startsWith(".") && (
                "$packageName$entryCls" == serviceClassName ||
                    (serviceClassName.endsWith(entryCls) && packageName.startsWith(serviceClassName.removeSuffix(entryCls)))
                )
        }
    }

    fun isMasterEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_MASTER_ENABLED, true)
    }

    fun isAutoConfirmEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AUTO_CONFIRM_ENABLED, true)
    }

    fun isAutoTagsEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AUTO_TAGS_ENABLED, true)
    }

    fun loadKnownTags(context: Context): List<String> {
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        return OverlayPresentationHelper.parseCachedList(
            prefs.getString(AutoRecordOverlayManager.KEY_TAGS, null),
        )
    }

    fun loadCustomRules(context: Context): List<CustomCaptureRule> {
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        return parseCustomRulesCached(prefs.getString(KEY_CUSTOM_RULES, null))
    }

    fun getEnabledRulesFor(
        context: Context,
        packageName: String,
        source: CaptureSource,
    ): List<CustomCaptureRule> {
        return loadCustomRules(context).filter { it.matchesSource(packageName, source) }
    }

    fun getAccessibilityTargetPackages(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        val master = prefs.getBoolean(KEY_MASTER_ENABLED, true)
        val enabledSources = parseMonitoredSourcesCached(prefs.getString(KEY_MONITORED_PACKAGES, null))
        val customRules = parseCustomRulesCached(prefs.getString(KEY_CUSTOM_RULES, null))
        return computeAccessibilityTargetPackages(master, enabledSources, customRules)
    }

    fun isCaptureAllowed(context: Context, packageName: String, source: CaptureSource): Boolean {
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        val master = prefs.getBoolean(KEY_MASTER_ENABLED, true)
        if (!master) return false
        val enabledSources = parseMonitoredSourcesCached(prefs.getString(KEY_MONITORED_PACKAGES, null))
        val customRules = parseCustomRulesCached(prefs.getString(KEY_CUSTOM_RULES, null))
        return isSourceAllowed(
            masterEnabled = true,
            enabledSources = enabledSources,
            packageName = packageName,
            source = source,
            customRules = customRules,
        )
    }

    fun hasSmsPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECEIVE_SMS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isSmsCaptureAllowed(context: Context): Boolean {
        if (!hasSmsPermission(context)) return false
        return isCaptureAllowed(context, SOURCE_SMS_BROADCAST, CaptureSource.SMS)
    }

    fun loadState(context: Context): AutoCaptureConfigState {
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        val master = prefs.getBoolean(KEY_MASTER_ENABLED, true)
        val autoConfirm = prefs.getBoolean(KEY_AUTO_CONFIRM_ENABLED, true)
        val rawJson = prefs.getString(KEY_MONITORED_PACKAGES, null)
        val sources = parseMonitoredSourcesCached(rawJson).toList()
        val rules = parseCustomRulesCached(prefs.getString(KEY_CUSTOM_RULES, null))
        return AutoCaptureConfigState(
            masterEnabled = master,
            autoConfirmEnabled = autoConfirm,
            monitoredPackages = sources,
            customRules = rules,
        )
    }

    fun saveFromArgs(context: Context, arguments: Any?): AutoCaptureConfigState? {
        val args = arguments as? Map<*, *> ?: return null
        val current = loadState(context)
        val master = args["masterEnabled"] as? Boolean ?: current.masterEnabled
        val autoConfirm = args["autoConfirmEnabled"] as? Boolean ?: current.autoConfirmEnabled
        val monitored = if (args.containsKey("monitoredPackages")) {
            normalizeMonitoredList(args["monitoredPackages"] as? Iterable<*>)
        } else {
            current.monitoredPackages
        }
        val customRules = if (args.containsKey("customRules")) {
            normalizeCustomRules(args["customRules"] as? Iterable<*>)
        } else {
            current.customRules
        }
        val json = monitored.joinToString(prefix = "[", postfix = "]") { quoteJson(it) }
        val rulesJson = serializeCustomRules(customRules)
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        val ok = prefs.edit()
            .putBoolean(KEY_MASTER_ENABLED, master)
            .putBoolean(KEY_AUTO_CONFIRM_ENABLED, autoConfirm)
            .putString(KEY_MONITORED_PACKAGES, json)
            .putString(KEY_CUSTOM_RULES, rulesJson)
            .commit()
        if (!ok) return null
        cachedRawJson = json
        cachedParsedSources = monitored.toSet()
        cachedRulesJson = rulesJson
        cachedParsedRules = customRules
        onAccessibilityConfigChanged?.invoke()
        return AutoCaptureConfigState(
            masterEnabled = master,
            autoConfirmEnabled = autoConfirm,
            monitoredPackages = monitored,
            customRules = customRules,
        )
    }

    fun isAccessibilityEnabled(context: Context): Boolean {
        val expectedCls = PaymentAccessibilityService::class.java.name
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val activeMatch = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            ?.any { info ->
                val svc = info.resolveInfo?.serviceInfo
                svc != null && svc.packageName == context.packageName && svc.name == expectedCls
            } == true
        if (activeMatch) return true

        val masterFlag = try {
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        } catch (_: Throwable) {
            false
        }
        if (!masterFlag) return false

        val enabledServices = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        } catch (_: Throwable) {
            null
        }
        return isServiceEnabledInList(enabledServices, context.packageName, expectedCls)
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val component = ComponentName(context, PaymentNotificationService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null && nm.isNotificationListenerAccessGranted(component)) {
                return true
            }
        }
        val flat = try {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        } catch (_: Throwable) {
            null
        }
        return isServiceEnabledInList(flat, context.packageName, PaymentNotificationService::class.java.name)
    }

    fun isOverlayEnabled(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun checkPermissions(context: Context): Map<String, Any> = mapOf(
        PERM_ACCESSIBILITY to isAccessibilityEnabled(context),
        PERM_NOTIFICATION to isNotificationListenerEnabled(context),
        PERM_OVERLAY to isOverlayEnabled(context),
        PERM_BATTERY to isIgnoringBatteryOptimizations(context),
        PERM_SMS to hasSmsPermission(context),
        "sdkInt" to Build.VERSION.SDK_INT,
    )

    fun openPermissionSetting(context: Context, permissionKey: String): Boolean {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val candidates: List<Intent> = when (permissionKey) {
            PERM_ACCESSIBILITY -> listOf(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            )
            PERM_NOTIFICATION -> listOf(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            )
            PERM_OVERLAY -> listOf(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri),
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
            )
            PERM_BATTERY -> if (!isIgnoringBatteryOptimizations(context)) {
                listOf(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri),
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
                )
            } else {
                listOf(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
                )
            }
            PERM_SMS, PERM_APP_INFO -> listOf(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
                Intent(Settings.ACTION_SETTINGS),
            )
            else -> return false
        }

        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        return false
    }

    private fun quoteJson(raw: String): String {
        val sb = StringBuilder(raw.length + 4)
        sb.append('"')
        for (ch in raw) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private class SimpleJsonReader(private val input: String) {
        private var pos = 0

        fun readArrayOrNull(): List<Any?>? {
            return try {
                skipWhitespace()
                if (pos >= input.length || input[pos] != '[') return null
                val list = readArray()
                skipWhitespace()
                if (pos == input.length) list else null
            } catch (_: Throwable) {
                null
            }
        }

        private fun readValue(): Any? {
            skipWhitespace()
            if (pos >= input.length) throw IllegalStateException("EOF")
            return when (input[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> expectLiteral("true", true)
                'f' -> expectLiteral("false", false)
                'n' -> expectLiteral("null", null)
                else -> throw IllegalStateException("Unexpected char at $pos")
            }
        }

        private fun readObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (pos < input.length) {
                skipWhitespace()
                if (input[pos] != '"') throw IllegalStateException("Expected key")
                val key = readString()
                skipWhitespace()
                if (pos >= input.length || input[pos] != ':') throw IllegalStateException("Expected ':'")
                pos++
                map[key] = readValue()
                skipWhitespace()
                if (pos < input.length && input[pos] == ',') {
                    pos++
                } else if (pos < input.length && input[pos] == '}') {
                    pos++
                    return map
                } else {
                    throw IllegalStateException("Expected ',' or '}'")
                }
            }
            throw IllegalStateException("Unterminated object")
        }

        private fun readArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (pos < input.length) {
                list.add(readValue())
                skipWhitespace()
                if (pos < input.length && input[pos] == ',') {
                    pos++
                } else if (pos < input.length && input[pos] == ']') {
                    pos++
                    return list
                } else {
                    throw IllegalStateException("Expected ',' or ']'")
                }
            }
            throw IllegalStateException("Unterminated array")
        }

        private fun readString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                if (ch == '"') return sb.toString()
                if (ch == '\\') {
                    if (pos >= input.length) throw IllegalStateException("Unterminated escape")
                    when (val esc = input[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (pos + 4 > input.length) throw IllegalStateException("Bad unicode")
                            sb.append(input.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw IllegalStateException("Unterminated string")
        }

        private fun <T> expectLiteral(literal: String, value: T): T {
            if (!input.startsWith(literal, pos)) throw IllegalStateException("Expected $literal")
            pos += literal.length
            return value
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) pos++
        }
    }
}
