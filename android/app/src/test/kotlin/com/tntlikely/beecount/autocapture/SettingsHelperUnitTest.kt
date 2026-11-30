package com.tntlikely.beecount.autocapture

import com.tntlikely.beecount.autocapture.capture.CaptureSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsHelperUnitTest {

    @Test
    fun parseMonitoredSourcesHandlesDefaultEmptyAndMalformedInputs() {
        assertEquals(
            AutoCaptureSettings.DEFAULT_MONITORED_SOURCES.toSet(),
            AutoCaptureSettings.parseMonitoredSources(null),
        )
        assertTrue(AutoCaptureSettings.parseMonitoredSources("[]").isEmpty())
        assertEquals(
            setOf("com.tencent.mm", AutoCaptureSettings.SOURCE_BANK_NOTIFICATIONS),
            AutoCaptureSettings.parseMonitoredSources(
                """[" com.tencent.mm ", "", "bank_notifications", "com.tencent.mm"]""",
            ),
        )
        assertEquals(
            AutoCaptureSettings.DEFAULT_MONITORED_SOURCES.toSet(),
            AutoCaptureSettings.parseMonitoredSources("{broken"),
        )
    }

    @Test
    fun isSourceAllowedEnforcesMasterSwitchAndPackageSelection() {
        val enabled = setOf("com.tencent.mm", AutoCaptureSettings.SOURCE_BANK_NOTIFICATIONS)
        assertFalse(
            AutoCaptureSettings.isSourceAllowed(
                masterEnabled = false,
                enabledSources = enabled,
                packageName = "com.tencent.mm",
                source = CaptureSource.ACCESSIBILITY,
            ),
        )
        assertTrue(
            AutoCaptureSettings.isSourceAllowed(
                masterEnabled = true,
                enabledSources = enabled,
                packageName = "com.tencent.mm",
                source = CaptureSource.ACCESSIBILITY,
            ),
        )
        assertFalse(
            AutoCaptureSettings.isSourceAllowed(
                masterEnabled = true,
                enabledSources = enabled,
                packageName = "com.eg.android.AlipayGphone",
                source = CaptureSource.NOTIFICATION,
            ),
        )
        assertTrue(
            AutoCaptureSettings.isSourceAllowed(
                masterEnabled = true,
                enabledSources = enabled,
                packageName = "com.cmbchina.pb",
                source = CaptureSource.NOTIFICATION,
            ),
        )
        assertFalse(
            AutoCaptureSettings.isSourceAllowed(
                masterEnabled = true,
                enabledSources = enabled,
                packageName = "com.cmbchina.pb",
                source = CaptureSource.ACCESSIBILITY,
            ),
        )
    }

    @Test
    fun isServiceEnabledInListMatchesFullAndShortComponentNames() {
        val pkg = "com.tntlikely.beecount.custom"
        val cls = "com.tntlikely.beecount.autocapture.capture.PaymentAccessibilityService"
        assertTrue(
            AutoCaptureSettings.isServiceEnabledInList(
                settingValue = "com.other/.Svc:$pkg/$cls",
                packageName = pkg,
                serviceClassName = cls,
            ),
        )
        assertTrue(
            AutoCaptureSettings.isServiceEnabledInList(
                settingValue = "com.tntlikely.beecount.custom/.autocapture.capture.PaymentAccessibilityService",
                packageName = pkg,
                serviceClassName = "com.tntlikely.beecount.custom.autocapture.capture.PaymentAccessibilityService",
            ),
        )
        assertTrue(
            AutoCaptureSettings.isServiceEnabledInList(
                settingValue = "$pkg/.autocapture.capture.PaymentAccessibilityService",
                packageName = pkg,
                serviceClassName = cls,
            ),
        )
        assertFalse(
            AutoCaptureSettings.isServiceEnabledInList(
                settingValue = "com.tntlikely.beecount/$cls",
                packageName = pkg,
                serviceClassName = cls,
            ),
        )
        assertFalse(
            AutoCaptureSettings.isServiceEnabledInList(
                settingValue = null,
                packageName = pkg,
                serviceClassName = cls,
            ),
        )
    }
}