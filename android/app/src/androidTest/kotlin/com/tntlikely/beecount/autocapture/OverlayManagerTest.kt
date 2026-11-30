package com.tntlikely.beecount.autocapture

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tntlikely.beecount.R
import com.tntlikely.beecount.autocapture.capture.CaptureEventBus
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
class OverlayManagerTest {

    private lateinit var appContext: Context
    private var savedAutoPrefs: Map<String, *>? = null
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        appContext = instrumentation.targetContext.applicationContext
        val prefs = appContext.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        savedAutoPrefs = prefs.all.toMap()
        prefs.edit().clear().commit()
        CaptureEventBus.testModeEnabled = true
        AutoCaptureManager.init(appContext)
        instrumentation.runOnMainSync {
            AutoCaptureManager.dismissOverlay()
        }
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync {
            AutoCaptureManager.dismissOverlay()
        }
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
    fun autoConfirmsAfterCountdownCompletes() {
        val host = FakeOverlayWindowHost()
        val manager = AutoRecordOverlayManager(
            context = appContext,
            windowHost = host,
            countdownDurationMs = 220L,
        )
        val confirmedLatch = CountDownLatch(1)
        val confirmedRef = AtomicReference<ParsedTransaction?>()
        manager.onConfirm = { tx ->
            confirmedRef.set(tx)
            confirmedLatch.countDown()
        }

        val sample = sampleExpense()
        instrumentation.runOnMainSync {
            assertTrue(manager.show(sample))
            assertEquals(OverlayState.COUNTDOWN, manager.state)
            assertEquals(1, host.attachedViews.size)
            assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, host.lastParams?.type)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                assertEquals(0, host.lastParams?.fitInsetsTypes)
            }
            val hint = manager.activeViewForTesting!!
                .findViewById<TextView>(R.id.overlay_status_hint).text.toString()
            assertTrue("Expected countdown text, got: $hint", hint.contains("s"))
        }

        assertTrue("Expected countdown to auto-confirm", confirmedLatch.await(2, TimeUnit.SECONDS))
        assertEquals("瑞幸咖啡", confirmedRef.get()?.merchant)
        assertEquals(18.50, confirmedRef.get()?.amount ?: 0.0, 0.001)
        instrumentation.runOnMainSync {
            assertEquals(OverlayState.IDLE, manager.state)
            assertTrue(host.attachedViews.isEmpty())
        }
    }

    @Test
    fun touchAnywherePausesCountdownAndSwitchesToManualConfirm() {
        val host = FakeOverlayWindowHost()
        val manager = AutoRecordOverlayManager(
            context = appContext,
            windowHost = host,
            countdownDurationMs = 200L,
        )
        val confirmedLatch = CountDownLatch(1)
        val confirmedRef = AtomicReference<ParsedTransaction?>()
        manager.onConfirm = { tx ->
            confirmedRef.set(tx)
            confirmedLatch.countDown()
        }

        instrumentation.runOnMainSync {
            assertTrue(manager.show(sampleExpense()))
            val root = manager.activeViewForTesting!!
            layoutForTest(root, host.lastParams!!.width)

            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 80f, 40f, 0)
            root.dispatchTouchEvent(down)
            down.recycle()

            assertEquals(OverlayState.PAUSED_MANUAL, manager.state)
            assertEquals(View.GONE, root.findViewById<View>(R.id.overlay_progress_track).visibility)
            assertEquals(View.VISIBLE, root.findViewById<View>(R.id.overlay_manual_actions).visibility)
        }

        // Wait longer than countdown to prove auto-confirm stays paused.
        assertFalse(confirmedLatch.await(450, TimeUnit.MILLISECONDS))
        assertEquals(OverlayState.PAUSED_MANUAL, manager.state)

        instrumentation.runOnMainSync {
            val root = manager.activeViewForTesting!!
            root.findViewById<View>(R.id.overlay_btn_confirm).performClick()
        }

        assertTrue(confirmedLatch.await(1, TimeUnit.SECONDS))
        assertEquals("瑞幸咖啡", confirmedRef.get()?.merchant)
        instrumentation.runOnMainSync {
            assertFalse(manager.isShowing)
            assertTrue(host.attachedViews.isEmpty())
        }
    }

    @Test
    fun categoryAndAccountChipsSwitchValuesBeforeConfirm() {
        val host = FakeOverlayWindowHost()
        val manager = AutoRecordOverlayManager(
            context = appContext,
            windowHost = host,
            countdownDurationMs = 3_500L,
        )
        val confirmedRef = AtomicReference<ParsedTransaction?>()
        val confirmedLatch = CountDownLatch(1)
        manager.onConfirm = { tx ->
            confirmedRef.set(tx)
            confirmedLatch.countDown()
        }

        instrumentation.runOnMainSync {
            assertTrue(manager.show(sampleExpense()))
            val root = manager.activeViewForTesting!!
            val catChip = root.findViewById<TextView>(R.id.overlay_category_chip)
            val acctChip = root.findViewById<TextView>(R.id.overlay_account_chip)
            val pickerContainer = root.findViewById<LinearLayout>(R.id.overlay_picker_container)
            val pickerScroll = root.findViewById<View>(R.id.overlay_picker_scroll)

            catChip.performClick()
            assertEquals(OverlayState.PAUSED_MANUAL, manager.state)
            assertEquals(View.VISIBLE, pickerScroll.visibility)
            val transportChip = (0 until pickerContainer.childCount)
                .map { pickerContainer.getChildAt(it) as TextView }
                .first { it.text == "交通" }
            transportChip.performClick()
            assertEquals("交通 ▾", catChip.text.toString())
            assertEquals(View.GONE, pickerScroll.visibility)

            acctChip.performClick()
            assertEquals(View.VISIBLE, pickerScroll.visibility)
            val alipayChip = (0 until pickerContainer.childCount)
                .map { pickerContainer.getChildAt(it) as TextView }
                .first { it.text == "支付宝" }
            alipayChip.performClick()
            assertEquals("支付宝 ▾", acctChip.text.toString())

            root.findViewById<View>(R.id.overlay_btn_confirm).performClick()
        }

        assertTrue(confirmedLatch.await(1, TimeUnit.SECONDS))
        assertEquals("交通", confirmedRef.get()?.categoryHint)
        assertEquals("支付宝", confirmedRef.get()?.accountHint)
    }

    @Test
    fun horizontalSwipeDismissesWithoutConfirming() {
        val host = FakeOverlayWindowHost()
        val manager = AutoRecordOverlayManager(
            context = appContext,
            windowHost = host,
            countdownDurationMs = 3_500L,
        )
        val confirmedLatch = CountDownLatch(1)
        val dismissedLatch = CountDownLatch(1)
        val dismissReason = AtomicReference<String?>()
        manager.onConfirm = { confirmedLatch.countDown() }
        manager.onDismiss = { reason ->
            dismissReason.set(reason)
            dismissedLatch.countDown()
        }

        instrumentation.runOnMainSync {
            assertTrue(manager.show(sampleExpense()))
            val root = manager.activeViewForTesting!!
            val width = host.lastParams!!.width
            layoutForTest(root, width)

            val t0 = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 120f, 50f, 0)
            root.dispatchTouchEvent(down)
            down.recycle()

            val move1 = MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_MOVE, 200f, 50f, 0)
            root.dispatchTouchEvent(move1)
            move1.recycle()

            val move2 = MotionEvent.obtain(t0, t0 + 32, MotionEvent.ACTION_MOVE, 120f + width * 0.55f, 50f, 0)
            root.dispatchTouchEvent(move2)
            move2.recycle()
            assertTrue("Expected window X offset update during swipe", (host.lastParams?.x ?: 0) > 0)

            val up = MotionEvent.obtain(t0, t0 + 48, MotionEvent.ACTION_UP, 120f + width * 0.55f, 50f, 0)
            root.dispatchTouchEvent(up)
            up.recycle()
        }

        assertTrue("Expected swipe dismiss callback", dismissedLatch.await(2, TimeUnit.SECONDS))
        assertEquals("swipe_dismiss", dismissReason.get())
        assertFalse("Swipe dismiss must not trigger confirm", confirmedLatch.await(200, TimeUnit.MILLISECONDS))
        instrumentation.runOnMainSync {
            assertFalse(manager.isShowing)
            assertTrue(host.attachedViews.isEmpty())
        }
    }

    @Test
    fun shortHorizontalDragSnapsBackToCenterAndStaysManual() {
        val host = FakeOverlayWindowHost()
        val manager = AutoRecordOverlayManager(
            context = appContext,
            windowHost = host,
            countdownDurationMs = 3_500L,
        )
        val dismissedLatch = CountDownLatch(1)
        manager.onDismiss = { dismissedLatch.countDown() }

        instrumentation.runOnMainSync {
            assertTrue(manager.show(sampleExpense()))
            val root = manager.activeViewForTesting!!
            val width = host.lastParams!!.width
            layoutForTest(root, width)

            val t0 = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 120f, 50f, 0)
            root.dispatchTouchEvent(down)
            down.recycle()

            val move = MotionEvent.obtain(t0, t0 + 180, MotionEvent.ACTION_MOVE, 165f, 50f, 0)
            root.dispatchTouchEvent(move)
            move.recycle()

            val move2 = MotionEvent.obtain(t0, t0 + 360, MotionEvent.ACTION_MOVE, 185f, 50f, 0)
            root.dispatchTouchEvent(move2)
            move2.recycle()

            val up = MotionEvent.obtain(t0, t0 + 540, MotionEvent.ACTION_UP, 185f, 50f, 0)
            root.dispatchTouchEvent(up)
            up.recycle()
        }

        assertFalse("Short slow drag must not dismiss", dismissedLatch.await(400, TimeUnit.MILLISECONDS))
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            assertTrue(manager.isShowing)
            assertEquals(OverlayState.PAUSED_MANUAL, manager.state)
            assertEquals(0, host.lastParams?.x)
            manager.dismiss("test_cleanup")
        }
    }

    @Test
    fun adaptsLightAndDarkThemesAndPreventsDuplicateWindows() {
        val host = FakeOverlayWindowHost()
        val manager = AutoRecordOverlayManager(
            context = appContext,
            windowHost = host,
            countdownDurationMs = 3_500L,
        )

        instrumentation.runOnMainSync {
            manager.nightModeOverride = false
            assertTrue(manager.show(sampleExpense()))
            val lightRoot = manager.activeViewForTesting!!
            val lightMerchant = lightRoot.findViewById<TextView>(R.id.overlay_merchant)
            val lightCardBg = lightRoot.findViewById<View>(R.id.overlay_card_root).background as GradientDrawable
            assertEquals(Color.parseColor("#111827"), lightMerchant.currentTextColor)
            assertEquals(Color.WHITE, lightCardBg.color?.defaultColor)

            // Showing a second transaction replaces the first instead of stacking two windows.
            manager.nightModeOverride = true
            assertTrue(
                manager.show(
                    sampleExpense().copy(
                        type = ParsedTransaction.TYPE_INCOME,
                        amount = 100.0,
                        merchant = "张三转账",
                        categoryHint = "收红包",
                    ),
                ),
            )
            assertEquals(1, host.attachedViews.size)
            assertEquals(2, host.addCount)
            assertEquals(1, host.removeCount)

            val darkRoot = manager.activeViewForTesting!!
            val darkMerchant = darkRoot.findViewById<TextView>(R.id.overlay_merchant)
            val darkAmount = darkRoot.findViewById<TextView>(R.id.overlay_amount)
            val darkCardBg = darkRoot.findViewById<View>(R.id.overlay_card_root).background as GradientDrawable
            assertEquals(Color.WHITE, darkMerchant.currentTextColor)
            assertEquals(Color.parseColor("#1C1C1E"), darkCardBg.color?.defaultColor)
            assertEquals("+¥100.00", darkAmount.text.toString())

            manager.destroy()
            assertFalse(manager.isShowing)
            assertTrue(host.attachedViews.isEmpty())
            assertEquals(2, host.removeCount)
        }
    }

    @Test
    fun typeSwitchTransferAccountsTagMultiSelectAndInlineEditorWorkEndToEnd() {
        val host = FakeOverlayWindowHost()
        val manager = AutoRecordOverlayManager(
            context = appContext,
            windowHost = host,
            countdownDurationMs = 3_500L,
        )
        val confirmedRef = AtomicReference<ParsedTransaction?>()
        val confirmedLatch = CountDownLatch(1)
        manager.onConfirm = { tx ->
            confirmedRef.set(tx)
            confirmedLatch.countDown()
        }

        instrumentation.runOnMainSync {
            assertTrue(manager.show(sampleExpense().copy(tags = listOf("瑞幸"))))
            val root = manager.activeViewForTesting!!
            val typeChip = root.findViewById<TextView>(R.id.overlay_type_chip)
            val catChip = root.findViewById<TextView>(R.id.overlay_category_chip)
            val acctChip = root.findViewById<TextView>(R.id.overlay_account_chip)
            val toAcctChip = root.findViewById<TextView>(R.id.overlay_to_account_chip)
            val tagChip = root.findViewById<TextView>(R.id.overlay_tag_chip)
            val pickerContainer = root.findViewById<LinearLayout>(R.id.overlay_picker_container)
            val pickerScroll = root.findViewById<View>(R.id.overlay_picker_scroll)
            val editorPanel = root.findViewById<View>(R.id.overlay_editor_panel)
            val amountEdit = root.findViewById<EditText>(R.id.overlay_edit_amount)
            val noteEdit = root.findViewById<EditText>(R.id.overlay_edit_note)
            val errorView = root.findViewById<TextView>(R.id.overlay_editor_error)

            val transferLabel = appContext.getString(R.string.auto_capture_overlay_type_transfer)
            val unsetToLabel = appContext.getString(R.string.auto_capture_overlay_to_account_unset)
            val fromWechat = appContext.getString(R.string.auto_capture_overlay_from_prefix, "微信")
            val toUnset = appContext.getString(R.string.auto_capture_overlay_to_prefix, unsetToLabel)
            val toAlipay = appContext.getString(R.string.auto_capture_overlay_to_prefix, "支付宝")
            val doneLabel = appContext.getString(R.string.auto_capture_overlay_tag_done)

            // 1. Switch type -> transfer
            typeChip.performClick()
            assertEquals(View.VISIBLE, pickerScroll.visibility)
            (0 until pickerContainer.childCount)
                .map { pickerContainer.getChildAt(it) as TextView }
                .first { it.text.toString() == transferLabel }
                .performClick()
            assertEquals("$transferLabel ▾", typeChip.text.toString())
            assertEquals(View.GONE, catChip.visibility)
            assertEquals(View.VISIBLE, toAcctChip.visibility)
            assertEquals("$fromWechat ▾", acctChip.text.toString())
            assertEquals("$toUnset ▾", toAcctChip.text.toString())
            assertEquals("¥18.50", root.findViewById<TextView>(R.id.overlay_amount).text.toString())

            // Pick target account -> 支付宝
            toAcctChip.performClick()
            (0 until pickerContainer.childCount)
                .map { pickerContainer.getChildAt(it) as TextView }
                .first { it.text.toString() == "支付宝" }
                .performClick()
            assertEquals("$toAlipay ▾", toAcctChip.text.toString())

            // 2. Multi-select tags without closing picker until Done/完成
            tagChip.performClick()
            assertEquals(View.VISIBLE, pickerScroll.visibility)
            (0 until pickerContainer.childCount)
                .map { pickerContainer.getChildAt(it) as TextView }
                .first { it.text.toString() == "#出差" }
                .performClick()
            assertEquals(View.VISIBLE, pickerScroll.visibility)
            assertEquals("#瑞幸 #出差", tagChip.text.toString())
            (0 until pickerContainer.childCount)
                .map { pickerContainer.getChildAt(it) as TextView }
                .first { it.text.toString() == doneLabel }
                .performClick()
            assertEquals(View.GONE, pickerScroll.visibility)

            // 3. Inline amount & note edit toggles FLAG_NOT_FOCUSABLE and validates > 0
            assertTrue((host.lastParams!!.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0)
            root.findViewById<View>(R.id.overlay_btn_edit).performClick()
            assertEquals(View.VISIBLE, editorPanel.visibility)
            assertEquals(0, host.lastParams!!.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)

            amountEdit.setText("0")
            root.findViewById<View>(R.id.overlay_btn_apply_edit).performClick()
            assertEquals(View.VISIBLE, errorView.visibility)
            assertEquals(View.VISIBLE, editorPanel.visibility)

            amountEdit.setText("520.50")
            noteEdit.setText("支付宝转入备用金")
            root.findViewById<View>(R.id.overlay_btn_apply_edit).performClick()
            assertEquals(View.GONE, editorPanel.visibility)
            assertTrue((host.lastParams!!.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0)
            assertEquals("¥520.50", root.findViewById<TextView>(R.id.overlay_amount).text.toString())
            assertEquals("支付宝转入备用金", root.findViewById<TextView>(R.id.overlay_merchant).text.toString())

            root.findViewById<View>(R.id.overlay_btn_confirm).performClick()
        }

        assertTrue(confirmedLatch.await(1, TimeUnit.SECONDS))
        val confirmed = confirmedRef.get()!!
        assertEquals(ParsedTransaction.TYPE_TRANSFER, confirmed.type)
        assertEquals(520.50, confirmed.amount, 0.001)
        assertEquals("支付宝转入备用金", confirmed.note)
        assertEquals("微信", confirmed.accountHint)
        assertEquals("支付宝", confirmed.toAccountHint)
        assertEquals(listOf("瑞幸", "出差"), confirmed.tags)
    }

    @Test
    fun fullEditorButtonDetachesWithoutConfirmingAndBuildsDeepLinkUri() {
        val host = FakeOverlayWindowHost()
        val manager = AutoRecordOverlayManager(
            context = appContext,
            windowHost = host,
            countdownDurationMs = 3_500L,
        )
        val confirmedLatch = CountDownLatch(1)
        val fullEditorRef = AtomicReference<ParsedTransaction?>()
        manager.onConfirm = { confirmedLatch.countDown() }
        manager.onOpenFullEditor = { tx -> fullEditorRef.set(tx) }

        instrumentation.runOnMainSync {
            manager.nightModeOverride = true
            assertTrue(
                manager.show(
                    ParsedTransaction(
                        type = ParsedTransaction.TYPE_TRANSFER,
                        amount = 300.0,
                        merchant = "微信 → 招行(6688)",
                        accountHint = "微信",
                        toAccountHint = "招行信用卡",
                        categoryHint = ParsedTransaction.TRANSFER_CATEGORY,
                        note = "卡内周转",
                        tags = listOf("周转"),
                    ),
                ),
            )
            val root = manager.activeViewForTesting!!
            val narrowWidth = (320 * appContext.resources.displayMetrics.density).toInt()
            layoutForTest(root, narrowWidth)
            root.dispatchTouchEvent(MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, 20f, 20f, 0))
            layoutForTest(root, narrowWidth)
            val fullBtn = root.findViewById<TextView>(R.id.overlay_btn_full_editor)
            assertEquals(View.VISIBLE, fullBtn.visibility)
            assertTrue(fullBtn.measuredWidth > 0)
            fullBtn.performClick()
            assertFalse(manager.isShowing)
            assertTrue(host.attachedViews.isEmpty())
        }

        assertFalse(confirmedLatch.await(150, TimeUnit.MILLISECONDS))
        val draft = fullEditorRef.get()!!
        val uri = AutoCaptureManager.buildFullEditorUri(draft)
        assertEquals("beecount", uri.scheme)
        assertEquals("new", uri.host)
        assertEquals("transfer", uri.getQueryParameter("type"))
        assertEquals("300.00", uri.getQueryParameter("amount"))
        assertEquals("卡内周转", uri.getQueryParameter("note"))
        assertEquals("微信", uri.getQueryParameter("account"))
        assertEquals("招行信用卡", uri.getQueryParameter("to_account"))
        assertEquals("周转", uri.getQueryParameter("tags"))
        assertEquals(null, uri.getQueryParameter("category"))
    }

    @Test
    fun testRealWindowManagerIntegrationWhenPermissionAvailable() {
        if (!AutoCaptureManager.showTestOverlay()) {
            // Without SYSTEM_ALERT_WINDOW granted on device, manager must safely skip without crash.
            assertFalse(AutoCaptureManager.isOverlayShowing())
            return
        }
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            assertTrue(AutoCaptureManager.isOverlayShowing())
            AutoCaptureManager.dismissOverlay()
            assertFalse(AutoCaptureManager.isOverlayShowing())
        }
    }

    private fun layoutForTest(view: View, widthPx: Int) {
        val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(widthSpec, heightSpec)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun sampleExpense() = ParsedTransaction(
        type = ParsedTransaction.TYPE_EXPENSE,
        amount = 18.50,
        merchant = "瑞幸咖啡",
        accountHint = "微信",
        categoryHint = "餐饮",
        note = "瑞幸咖啡",
        confidence = 0.9f,
    )

    private class FakeOverlayWindowHost : OverlayWindowHost {
        val attachedViews = mutableListOf<View>()
        var lastParams: WindowManager.LayoutParams? = null
        var addCount = 0
        var removeCount = 0

        override fun canDrawOverlays(context: Context): Boolean = true

        override fun getTopSafeInsetPx(context: Context): Int = 80

        override fun getScreenWidthPx(context: Context): Int = 1080

        override fun addView(view: View, params: WindowManager.LayoutParams) {
            addCount += 1
            lastParams = params
            attachedViews.add(view)
        }

        override fun updateViewLayout(view: View, params: WindowManager.LayoutParams) {
            assertNotNull(view)
            lastParams = params
        }

        override fun removeView(view: View) {
            if (attachedViews.remove(view)) {
                removeCount += 1
            }
        }
    }
}