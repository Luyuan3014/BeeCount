package com.tntlikely.beecount.autocapture

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import com.tntlikely.beecount.autocapture.capture.CaptureSource
import com.tntlikely.beecount.autocapture.capture.PaymentAccessibilityService
import com.tntlikely.beecount.autocapture.capture.PaymentNotificationService
import com.tntlikely.beecount.autocapture.overlay.AutoRecordOverlayManager
import com.tntlikely.beecount.autocapture.overlay.OverlayPresentationHelper

data class AutoCaptureConfigState(
    val masterEnabled: Boolean,
    val autoConfirmEnabled: Boolean,
    val monitoredPackages: List<String>,
) {
    fun toMap(): Map<String, Any> = mapOf(
        "masterEnabled" to masterEnabled,
        "autoConfirmEnabled" to autoConfirmEnabled,
        "monitoredPackages" to monitoredPackages,
    )
}

object AutoCaptureSettings {
    const val KEY_MASTER_ENABLED = "master_enabled"
    const val KEY_AUTO_CONFIRM_ENABLED = "auto_confirm_enabled"
    const val KEY_MONITORED_PACKAGES = "monitored_packages_json"
    const val SOURCE_BANK_NOTIFICATIONS = "bank_notifications"

    const val PERM_ACCESSIBILITY = "accessibility"
    const val PERM_NOTIFICATION = "notification"
    const val PERM_OVERLAY = "overlay"
    const val PERM_BATTERY = "battery"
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
    )

    @Volatile
    private var cachedRawJson: String? = null

    @Volatile
    private var cachedParsedSources: Set<String> = DEFAULT_MONITORED_SOURCES.toSet()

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

    internal fun normalizeMonitoredList(raw: Iterable<*>?): List<String> {
        if (raw == null) return DEFAULT_MONITORED_SOURCES
        val seen = LinkedHashSet<String>()
        for (item in raw) {
            val value = (item as? String)?.trim().orEmpty()
            if (value.isNotEmpty()) seen.add(value)
        }
        return seen.toList()
    }

    internal fun isSourceAllowed(
        masterEnabled: Boolean,
        enabledSources: Set<String>,
        packageName: String,
        source: CaptureSource,
    ): Boolean {
        if (!masterEnabled) return false
        return if (packageName in PAYMENT_APP_PACKAGES) {
            packageName in enabledSources
        } else {
            source == CaptureSource.NOTIFICATION && SOURCE_BANK_NOTIFICATIONS in enabledSources
        }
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

    fun isCaptureAllowed(context: Context, packageName: String, source: CaptureSource): Boolean {
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        val master = prefs.getBoolean(KEY_MASTER_ENABLED, true)
        if (!master) return false
        val enabledSources = parseMonitoredSourcesCached(prefs.getString(KEY_MONITORED_PACKAGES, null))
        return isSourceAllowed(
            masterEnabled = true,
            enabledSources = enabledSources,
            packageName = packageName,
            source = source,
        )
    }

    fun loadState(context: Context): AutoCaptureConfigState {
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        val master = prefs.getBoolean(KEY_MASTER_ENABLED, true)
        val autoConfirm = prefs.getBoolean(KEY_AUTO_CONFIRM_ENABLED, true)
        val rawJson = prefs.getString(KEY_MONITORED_PACKAGES, null)
        val sources = parseMonitoredSourcesCached(rawJson).toList()
        return AutoCaptureConfigState(
            masterEnabled = master,
            autoConfirmEnabled = autoConfirm,
            monitoredPackages = sources,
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
        val json = monitored.joinToString(prefix = "[", postfix = "]") { "\"${it.replace("\\", "\\\\").replace("\"", "\\\"")}\"" }
        val prefs = context.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        val ok = prefs.edit()
            .putBoolean(KEY_MASTER_ENABLED, master)
            .putBoolean(KEY_AUTO_CONFIRM_ENABLED, autoConfirm)
            .putString(KEY_MONITORED_PACKAGES, json)
            .commit()
        if (!ok) return null
        cachedRawJson = json
        cachedParsedSources = monitored.toSet()
        return AutoCaptureConfigState(
            masterEnabled = master,
            autoConfirmEnabled = autoConfirm,
            monitoredPackages = monitored,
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
            PERM_APP_INFO -> listOf(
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
}
