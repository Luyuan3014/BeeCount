package com.tntlikely.beecount.autocapture.capture

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.tntlikely.beecount.autocapture.AutoCaptureManager
import com.tntlikely.beecount.autocapture.AutoCaptureSettings

class PaymentAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingRunnable: Runnable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        AutoCaptureManager.init(applicationContext)
        CaptureEventBus.logLifecycle(CHANNEL_NAME, "Service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val currentEvent = event ?: return
        val eventType = currentEvent.eventType
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }

        val eventPackage = currentEvent.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        if (eventPackage !in MONITORED_PACKAGES || !AutoCaptureSettings.isCaptureAllowed(applicationContext, eventPackage, CaptureSource.ACCESSIBILITY)) {
            return
        }

        scheduleDebouncedCapture(eventPackage)
    }

    override fun onInterrupt() {
        clearPendingCapture()
        CaptureEventBus.logLifecycle(CHANNEL_NAME, "Service interrupted")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        clearPendingCapture()
        CaptureEventBus.logLifecycle(CHANNEL_NAME, "Service unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearPendingCapture()
        super.onDestroy()
    }

    private fun scheduleDebouncedCapture(packageName: String) {
        clearPendingCapture()
        val runnable = Runnable {
            pendingRunnable = null
            captureActiveWindow(packageName)
        }
        pendingRunnable = runnable
        mainHandler.postDelayed(runnable, DEBOUNCE_DELAY_MS)
    }

    private fun clearPendingCapture() {
        pendingRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRunnable = null
    }

    private fun captureActiveWindow(expectedPackage: String) {
        val root = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        } ?: return

        val rootPackage = root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: expectedPackage
        if (rootPackage !in MONITORED_PACKAGES || !AutoCaptureSettings.isCaptureAllowed(applicationContext, rootPackage, CaptureSource.ACCESSIBILITY)) {
            return
        }

        val visibleLines = ArrayList<String>(24)
        val counter = intArrayOf(0)
        try {
            collectVisibleText(root, depth = 0, nodeCounter = counter, out = visibleLines)
        } catch (t: Throwable) {
            CaptureEventBus.logSkip(CHANNEL_NAME, rootPackage, "traversal_error:${t.javaClass.simpleName}")
            return
        }

        if (visibleLines.isEmpty()) return
        val combinedText = visibleLines.joinToString("\n")
        val event = buildQualifiedEvent(
            packageName = rootPackage,
            visibleText = combinedText,
            timestampMs = SystemClock.elapsedRealtime(),
        )
        if (event == null) {
            CaptureEventBus.logSkip(CHANNEL_NAME, rootPackage, "missing_keyword_or_amount")
            return
        }

        CaptureEventBus.publish(event)
    }

    private fun collectVisibleText(
        node: AccessibilityNodeInfo?,
        depth: Int,
        nodeCounter: IntArray,
        out: MutableList<String>,
    ) {
        if (node == null || depth > MAX_DEPTH || nodeCounter[0] >= MAX_NODES) return
        nodeCounter[0]++

        val visible = try {
            node.isVisibleToUser
        } catch (_: IllegalStateException) {
            false
        }
        if (!visible) return

        val className = node.className?.toString().orEmpty()
        if (className.contains("EditText")) return

        val candidate = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }

        if (candidate != null && out.lastOrNull() != candidate) {
            out.add(candidate)
        }

        val childCount = try {
            node.childCount
        } catch (_: IllegalStateException) {
            0
        }
        for (index in 0 until childCount) {
            if (nodeCounter[0] >= MAX_NODES) break
            val child = try {
                node.getChild(index)
            } catch (_: IllegalStateException) {
                null
            } ?: continue

            try {
                collectVisibleText(child, depth + 1, nodeCounter, out)
            } finally {
                recycleNodeSafely(child)
            }
        }
    }

    private fun recycleNodeSafely(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                @Suppress("DEPRECATION")
                node.recycle()
            } catch (_: IllegalStateException) {
                // Ignore nodes already recycled by the framework.
            }
        }
    }

    companion object {
        private const val CHANNEL_NAME = "A11Y"
        const val DEBOUNCE_DELAY_MS = 300L
        private const val MAX_DEPTH = 32
        private const val MAX_NODES = 500

        val MONITORED_PACKAGES = setOf(
            "com.tencent.mm",
            "com.eg.android.AlipayGphone",
            "com.unionpay",
            "com.sankuai.meituan",
            "com.jingdong.app.mall",
        )

        private val SUCCESS_KEYWORDS = listOf(
            "支付成功",
            "付款成功",
            "交易成功",
            "收款成功",
            "已支付",
            "支付完成",
            "免密支付成功",
            "自动扣款成功",
            "扣款成功",
            "消费成功",
            "订单已完成支付",
        )

        private val FAILURE_OR_PENDING_KEYWORDS = listOf(
            "支付失败",
            "付款失败",
            "交易关闭",
            "未支付",
            "已取消",
        )

        fun isQualifyingPaymentScreen(visibleText: String): Boolean {
            if (visibleText.isBlank()) return false
            if (FAILURE_OR_PENDING_KEYWORDS.any { visibleText.contains(it) }) return false
            return SUCCESS_KEYWORDS.any { visibleText.contains(it) }
        }

        fun buildQualifiedEvent(
            packageName: String,
            visibleText: String,
            timestampMs: Long,
        ): RawPaymentEvent? {
            if (packageName !in MONITORED_PACKAGES) return null
            if (!isQualifyingPaymentScreen(visibleText)) return null
            val amountCents = CaptureEventBus.extractPrimaryAmountCents(visibleText) ?: return null
            return RawPaymentEvent(
                source = CaptureSource.ACCESSIBILITY,
                packageName = packageName,
                rawText = visibleText,
                title = null,
                amountCents = amountCents,
                timestampMs = timestampMs,
            )
        }
    }
}