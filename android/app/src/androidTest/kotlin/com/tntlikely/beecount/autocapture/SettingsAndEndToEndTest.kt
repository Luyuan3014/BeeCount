package com.tntlikely.beecount.autocapture

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tntlikely.beecount.R
import com.tntlikely.beecount.autocapture.capture.CaptureEventBus
import com.tntlikely.beecount.autocapture.capture.CaptureSource
import android.view.WindowManager
import com.tntlikely.beecount.autocapture.overlay.AutoRecordOverlayManager
import com.tntlikely.beecount.autocapture.overlay.OverlayState
import com.tntlikely.beecount.autocapture.overlay.OverlayWindowHost
import com.tntlikely.beecount.autocapture.parser.ParsedTransaction
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class SettingsAndEndToEndTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val appContext: Context = instrumentation.targetContext.applicationContext
    private var savedAutoPrefs: Map<String, *>? = null

    @Before
    fun setUp() {
        val prefs = appContext.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        savedAutoPrefs = prefs.all.toMap()
        prefs.edit().clear().commit()
        CaptureEventBus.configureTestMode(appContext)
        AutoCaptureManager.init(appContext)
        AutoCaptureManager.autoPersistOnConfirm = true
        AutoCaptureManager.onTransactionConfirmed = null
        AutoCaptureManager.onTransactionPersisted = null
        instrumentation.runOnMainSync {
            AutoCaptureManager.dismissOverlay()
        }
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync {
            AutoCaptureManager.dismissOverlay()
        }
        AutoCaptureManager.onTransactionConfirmed = null
        AutoCaptureManager.onTransactionPersisted = null
        AutoCaptureManager.autoPersistOnConfirm = true
        val prefs = appContext.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit().clear()
        savedAutoPrefs?.forEach { (k, v) ->
            when (v) {
                is String -> editor.putString(k, v)
                is Boolean -> editor.putBoolean(k, v)
                is Int -> editor.putInt(k, v)
                is Long -> editor.putLong(k, v)
                is Float -> editor.putFloat(k, v)
            }
        }
        editor.commit()
    }

    @Test
    fun settingsPersistAndGateCaptureSourcesAccurately() {
        val defaults = AutoCaptureSettings.loadState(appContext)
        assertTrue(defaults.masterEnabled)
        assertTrue(defaults.autoConfirmEnabled)
        assertTrue(defaults.monitoredPackages.containsAll(AutoCaptureSettings.DEFAULT_MONITORED_SOURCES))

        val saved = AutoCaptureSettings.saveFromArgs(
            appContext,
            mapOf(
                "masterEnabled" to true,
                "autoConfirmEnabled" to false,
                "monitoredPackages" to listOf("com.tencent.mm"),
            ),
        )
        assertNotNull(saved)
        assertFalse(saved!!.autoConfirmEnabled)
        assertEquals(listOf("com.tencent.mm"), saved.monitoredPackages)

        assertTrue(AutoCaptureSettings.isCaptureAllowed(appContext, "com.tencent.mm", CaptureSource.ACCESSIBILITY))
        assertFalse(AutoCaptureSettings.isCaptureAllowed(appContext, "com.eg.android.AlipayGphone", CaptureSource.ACCESSIBILITY))
        assertFalse(AutoCaptureSettings.isCaptureAllowed(appContext, "com.cmbchina.pb", CaptureSource.NOTIFICATION))

        // Empty list must remain empty rather than falling back to defaults.
        AutoCaptureSettings.saveFromArgs(
            appContext,
            mapOf(
                "masterEnabled" to false,
                "autoConfirmEnabled" to true,
                "monitoredPackages" to emptyList<String>(),
            ),
        )
        val reloaded = AutoCaptureSettings.loadState(appContext)
        assertFalse(reloaded.masterEnabled)
        assertTrue(reloaded.autoConfirmEnabled)
        assertTrue(reloaded.monitoredPackages.isEmpty())
        assertFalse(AutoCaptureSettings.isCaptureAllowed(appContext, "com.tencent.mm", CaptureSource.ACCESSIBILITY))

        AutoCaptureSettings.saveFromArgs(
            appContext,
            mapOf(
                "masterEnabled" to true,
                "customRules" to listOf(
                    mapOf(
                        "id" to "pdd-e2e",
                        "name" to "拼多多",
                        "packageName" to "com.xunmeng.pinduoduo",
                        "channel" to "both",
                        "keywords" to listOf("付款成功"),
                        "enabled" to true,
                    ),
                ),
            ),
        )
        assertTrue(AutoCaptureSettings.isCaptureAllowed(appContext, "com.xunmeng.pinduoduo", CaptureSource.ACCESSIBILITY))
        assertTrue(AutoCaptureSettings.getAccessibilityTargetPackages(appContext).contains("com.xunmeng.pinduoduo"))
    }

    @Test
    fun checkPermissionsReportsCompleteSnapshot() {
        val perms = AutoCaptureSettings.checkPermissions(appContext)
        assertTrue(perms.containsKey(AutoCaptureSettings.PERM_ACCESSIBILITY))
        assertTrue(perms.containsKey(AutoCaptureSettings.PERM_NOTIFICATION))
        assertTrue(perms.containsKey(AutoCaptureSettings.PERM_OVERLAY))
        assertTrue(perms.containsKey(AutoCaptureSettings.PERM_BATTERY))
        assertTrue(perms.containsKey(AutoCaptureSettings.PERM_SMS))
        assertEquals(Build.VERSION.SDK_INT, perms["sdkInt"])
    }

    @Test
    fun simulatedPaymentRunsParseOverlayAndPersistenceEndToEnd() {
        AutoCaptureSettings.saveFromArgs(
            appContext,
            mapOf(
                "masterEnabled" to true,
                "autoConfirmEnabled" to false,
                "monitoredPackages" to AutoCaptureSettings.DEFAULT_MONITORED_SOURCES,
            ),
        )
        AutoCaptureManager.init(appContext)

        val host = TestOverlayHost()
        val overlay = AutoRecordOverlayManager(
            context = appContext,
            windowHost = host,
            countdownDurationMs = 200L,
        ).apply {
            autoConfirmEnabled = AutoCaptureSettings.isAutoConfirmEnabled(appContext)
        }

        val parsed = AutoCaptureManager.parse(
            rawText = "微信支付：您已向瑞幸咖啡付款18.50元",
            packageName = "com.tencent.mm",
            title = "微信支付",
        )
        assertEquals(ParsedTransaction.TYPE_EXPENSE, parsed.type)
        assertEquals(18.50, parsed.amount, 0.001)
        assertEquals("瑞幸咖啡", parsed.merchant)
        assertEquals("餐饮", parsed.categoryHint)
        assertEquals("微信", parsed.accountHint)

        val persistedLatch = CountDownLatch(1)
        val persistedPayload = AtomicReference<Map<String, Any>>()
        overlay.onConfirm = { tx ->
            val ok = AutoCaptureManager.persistTransaction(
                transaction = tx,
                commitInvoker = { payload, cb ->
                    persistedPayload.set(payload)
                    cb(true)
                },
                fallbackInvoker = { false },
            )
            if (ok) persistedLatch.countDown()
        }

        instrumentation.runOnMainSync {
            assertTrue(overlay.show(parsed))
            assertEquals(OverlayState.PAUSED_MANUAL, overlay.state)
            val root = overlay.activeViewForTesting!!
            assertEquals(View.VISIBLE, root.findViewById<View>(R.id.overlay_manual_actions).visibility)
            root.findViewById<View>(R.id.overlay_btn_confirm).performClick()
        }

        assertTrue("Expected end-to-end confirm + persist", persistedLatch.await(2, TimeUnit.SECONDS))
        assertEquals("瑞幸咖啡", persistedPayload.get()["merchant"])
        assertEquals(18.50, persistedPayload.get()["amount"] as Double, 0.001)
    }

    private class TestOverlayHost : OverlayWindowHost {
        private var currentView: View? = null
        override fun canDrawOverlays(context: Context): Boolean = true
        override fun getTopSafeInsetPx(context: Context): Int = 80
        override fun getScreenWidthPx(context: Context): Int = 1080
        override fun addView(view: View, params: WindowManager.LayoutParams) { currentView = view }
        override fun updateViewLayout(view: View, params: WindowManager.LayoutParams) {}
        override fun removeView(view: View) { if (currentView === view) currentView = null }
    }
}
