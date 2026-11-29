package com.tntlikely.beecount.autocapture

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.tntlikely.beecount.autocapture.capture.CaptureEventBus
import com.tntlikely.beecount.autocapture.capture.RawPaymentEvent
import com.tntlikely.beecount.autocapture.capture.SlidingWindowCaptureBus
import com.tntlikely.beecount.autocapture.overlay.AutoRecordOverlayManager
import com.tntlikely.beecount.autocapture.parser.ParsedTransaction
import com.tntlikely.beecount.autocapture.parser.RegexTransactionParser
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

typealias AiFallbackInvoker = (
    rawText: String,
    packageName: String,
    callback: (Map<String, Any?>?) -> Unit,
) -> Unit

object AutoCaptureManager {

    const val CHANNEL_NAME = "com.tntlikely.beecount/auto_capture"
    const val METHOD_PARSE_RAW_PAYMENT_TEXT = "parseRawPaymentText"
    const val METHOD_TRIGGER_TEST_OVERLAY = "triggerTestOverlay"
    const val METHOD_DISMISS_OVERLAY = "dismissOverlay"
    const val METHOD_HAS_OVERLAY_PERMISSION = "hasOverlayPermission"
    const val AI_FALLBACK_THRESHOLD = 0.7f
    const val AI_TIMEOUT_MS = 3_000L

    private const val MODULE_TAG = "PARSER"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var methodChannel: MethodChannel? = null

    @Volatile
    private var boundMessenger: BinaryMessenger? = null

    @Volatile
    var lastParsedTransaction: ParsedTransaction? = null
        private set

    @Volatile
    var overlayEnabled: Boolean = true

    @Volatile
    var onTransactionConfirmed: ((ParsedTransaction) -> Unit)? = null

    @Volatile
    private var overlayManager: AutoRecordOverlayManager? = null

    private val busRegistered = AtomicBoolean(false)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val workerExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BeeCountAutoCaptureParser").apply { isDaemon = true }
    }

    private val busListener: (RawPaymentEvent) -> Unit = { event ->
        workerExecutor.execute {
            val parsed = parse(
                rawText = event.rawText,
                packageName = event.packageName,
                title = event.title,
            )
            lastParsedTransaction = parsed
            logParseResult(event.packageName, parsed)
            if (overlayEnabled && parsed.amount > 0.0) {
                overlayManager?.show(parsed)
            }
        }
    }

    fun init(context: Context) {
        val safeAppContext = context.applicationContext
        appContext = safeAppContext
        CaptureEventBus.configureTestMode(safeAppContext)
        if (overlayManager == null) {
            synchronized(this) {
                if (overlayManager == null) {
                    overlayManager = AutoRecordOverlayManager(safeAppContext).apply {
                        onConfirm = { tx -> onTransactionConfirmed?.invoke(tx) }
                    }
                }
            }
        }
        if (busRegistered.compareAndSet(false, true)) {
            CaptureEventBus.addListener(busListener)
            CaptureEventBus.logLifecycle(MODULE_TAG, "AutoCaptureManager initialized")
        }
    }

    fun attachFlutterEngine(context: Context, messenger: BinaryMessenger) {
        init(context)
        val channel = MethodChannel(messenger, CHANNEL_NAME)
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                METHOD_TRIGGER_TEST_OVERLAY -> result.success(showTestOverlay(parseTestOverlayArgs(call.arguments)))
                METHOD_DISMISS_OVERLAY -> {
                    dismissOverlay()
                    result.success(true)
                }
                METHOD_HAS_OVERLAY_PERMISSION -> {
                    result.success(overlayManager?.canDrawOverlays() == true)
                }
                else -> result.notImplemented()
            }
        }
        boundMessenger = messenger
        methodChannel = channel
        CaptureEventBus.logLifecycle(MODULE_TAG, "FlutterEngine bridge attached")
    }

    fun detachFlutterEngine(messenger: BinaryMessenger? = null) {
        if (messenger != null && boundMessenger !== messenger) {
            return
        }
        methodChannel?.setMethodCallHandler(null)
        methodChannel = null
        boundMessenger = null
        CaptureEventBus.logLifecycle(MODULE_TAG, "FlutterEngine bridge detached")
    }

    internal fun parseTestOverlayArgs(arguments: Any?): ParsedTransaction {
        val args = arguments as? Map<*, *> ?: return defaultTestTransaction()
        val rawAmount = (args["amount"] as? Number)?.toDouble()
        val amount = if (rawAmount != null && rawAmount.isFinite() && abs(rawAmount) > 0.0) {
            abs(rawAmount)
        } else {
            18.50
        }
        val rawType = (args["type"] as? String)?.trim()?.lowercase()
        val type = if (rawType == ParsedTransaction.TYPE_INCOME) {
            ParsedTransaction.TYPE_INCOME
        } else {
            ParsedTransaction.TYPE_EXPENSE
        }
        val merchant = (args["merchant"] as? String)?.trim()?.ifEmpty { null } ?: "瑞幸咖啡"
        val category = (args["categoryName"] as? String)?.trim()?.ifEmpty { null } ?: "餐饮"
        val account = (args["accountName"] as? String)?.trim()?.ifEmpty { null } ?: "微信"
        val note = (args["note"] as? String)?.trim()?.ifEmpty { null } ?: merchant
        return ParsedTransaction(
            type = type,
            amount = amount,
            merchant = merchant,
            accountHint = account,
            categoryHint = category,
            note = note,
            confidence = 0.9f,
        )
    }

    private fun defaultTestTransaction() = ParsedTransaction(
        type = ParsedTransaction.TYPE_EXPENSE,
        amount = 18.50,
        merchant = "瑞幸咖啡",
        accountHint = "微信",
        categoryHint = "餐饮",
        note = "瑞幸咖啡",
        confidence = 0.9f,
    )

    fun showTestOverlay(
        transaction: ParsedTransaction = defaultTestTransaction(),
    ): Boolean {
        val ctx = appContext ?: return false
        init(ctx)
        return overlayManager?.show(transaction) == true
    }

    fun dismissOverlay() {
        overlayManager?.dismiss("manager_dismiss")
    }

    fun isOverlayShowing(): Boolean = overlayManager?.isShowing == true

    fun isFlutterEngineAlive(): Boolean = methodChannel != null

    fun parseAsync(
        rawText: String,
        packageName: String,
        title: String? = null,
        timeoutMs: Long = AI_TIMEOUT_MS,
        aiFallbackInvoker: AiFallbackInvoker? = null,
        callback: (ParsedTransaction) -> Unit,
    ) {
        workerExecutor.execute {
            val result = parse(
                rawText = rawText,
                packageName = packageName,
                title = title,
                timeoutMs = timeoutMs,
                aiFallbackInvoker = aiFallbackInvoker,
            )
            callback(result)
        }
    }

    fun parse(
        rawText: String,
        packageName: String,
        title: String? = null,
        timeoutMs: Long = AI_TIMEOUT_MS,
        aiFallbackInvoker: AiFallbackInvoker? = null,
    ): ParsedTransaction {
        val regexResult = RegexTransactionParser.parse(
            rawText = rawText,
            packageName = packageName,
            title = title,
        )

        if (regexResult.confidence >= AI_FALLBACK_THRESHOLD) {
            return regexResult
        }

        val invoker = aiFallbackInvoker ?: buildChannelInvoker(methodChannel)
        if (invoker == null) {
            logParseNote("fallback=regex reason=engine_not_alive pkg=$packageName")
            return regexResult
        }

        // Guard against blocking the Android main thread when waiting for MethodChannel main-looper delivery.
        if (aiFallbackInvoker == null && Looper.myLooper() == Looper.getMainLooper()) {
            logParseNote("fallback=regex reason=main_thread_guard pkg=$packageName")
            return regexResult
        }

        val aiMap = invokeWithTimeout(
            rawText = rawText,
            packageName = packageName,
            timeoutMs = timeoutMs,
            invoker = invoker,
        ) ?: return regexResult

        return mergeAiResult(regexResult, aiMap)
    }

    private fun buildChannelInvoker(channel: MethodChannel?): AiFallbackInvoker? {
        if (channel == null) return null
        return { rawText, packageName, callback ->
            mainHandler.post {
                val activeChannel = methodChannel
                if (activeChannel !== channel) {
                    callback(null)
                    return@post
                }
                try {
                    activeChannel.invokeMethod(
                        METHOD_PARSE_RAW_PAYMENT_TEXT,
                        mapOf(
                            "rawText" to rawText,
                            "packageName" to packageName,
                        ),
                        object : MethodChannel.Result {
                            override fun success(result: Any?) {
                                @Suppress("UNCHECKED_CAST")
                                callback(result as? Map<String, Any?>)
                            }

                            override fun error(
                                errorCode: String,
                                errorMessage: String?,
                                errorDetails: Any?,
                            ) {
                                logParseNote("fallback=regex reason=channel_error:$errorCode")
                                callback(null)
                            }

                            override fun notImplemented() {
                                logParseNote("fallback=regex reason=channel_not_implemented")
                                callback(null)
                            }
                        },
                    )
                } catch (t: Throwable) {
                    logParseNote("fallback=regex reason=invoke_exception:${t.javaClass.simpleName}")
                    callback(null)
                }
            }
        }
    }

    private fun invokeWithTimeout(
        rawText: String,
        packageName: String,
        timeoutMs: Long,
        invoker: AiFallbackInvoker,
    ): Map<String, Any?>? {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Map<String, Any?>?>(null)
        val finished = AtomicBoolean(false)

        try {
            invoker(rawText, packageName) { response ->
                if (finished.compareAndSet(false, true)) {
                    resultRef.set(response)
                    latch.countDown()
                }
            }
        } catch (t: Throwable) {
            logParseNote("fallback=regex reason=ai_dispatch_error:${t.javaClass.simpleName}")
            return null
        }

        val completedInTime = try {
            latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (!completedInTime) {
            finished.set(true)
            logParseNote("fallback=regex reason=ai_timeout_${timeoutMs}ms pkg=$packageName")
            return null
        }

        val response = resultRef.get()
        if (response == null) {
            logParseNote("fallback=regex reason=ai_empty_result pkg=$packageName")
        }
        return response
    }

    internal fun mergeAiResult(
        regexFallback: ParsedTransaction,
        aiMap: Map<String, Any?>,
    ): ParsedTransaction {
        val rawAmount = (aiMap["amount"] as? Number)?.toDouble()
        val validAiAmount = if (rawAmount != null && rawAmount.isFinite() && abs(rawAmount) > 0.0) {
            abs(rawAmount)
        } else {
            null
        }
        val finalAmount = validAiAmount ?: regexFallback.amount
        if (finalAmount <= 0.0) {
            return regexFallback
        }

        val aiType = (aiMap["type"] as? String)?.trim()?.lowercase()
        val finalType = when (aiType) {
            ParsedTransaction.TYPE_INCOME -> ParsedTransaction.TYPE_INCOME
            ParsedTransaction.TYPE_EXPENSE -> ParsedTransaction.TYPE_EXPENSE
            else -> regexFallback.type
        }

        val aiMerchant = (aiMap["merchant"] as? String)?.trim().orEmpty()
        val aiNote = (aiMap["note"] as? String)?.trim().orEmpty()
        val aiCategory = (aiMap["categoryName"] as? String)?.trim().orEmpty()
        val aiAccount = (aiMap["accountName"] as? String)?.trim().orEmpty()

        val finalMerchant = aiMerchant.ifEmpty { aiNote }.ifEmpty { regexFallback.merchant }
        val finalNote = aiNote.ifEmpty { finalMerchant }.ifEmpty { regexFallback.note }
        val finalCategory = aiCategory.ifEmpty { regexFallback.categoryHint }
        val finalAccount = aiAccount.ifEmpty { regexFallback.accountHint }

        val boostedConfidence = if (validAiAmount != null || finalMerchant.isNotEmpty()) {
            0.85f
        } else {
            regexFallback.confidence
        }

        return ParsedTransaction(
            type = finalType,
            amount = finalAmount,
            merchant = finalMerchant,
            accountHint = finalAccount,
            categoryHint = finalCategory,
            note = finalNote,
            confidence = boostedConfidence,
        )
    }

    private fun logParseResult(packageName: String, parsed: ParsedTransaction) {
        logParseNote(
            "pkg=$packageName type=${parsed.type} amount=${parsed.amount} " +
                "merchant=\"${parsed.merchant}\" category=\"${parsed.categoryHint}\" " +
                "account=\"${parsed.accountHint}\" confidence=${parsed.confidence}",
        )
    }

    private fun logParseNote(message: String) {
        if (!CaptureEventBus.testModeEnabled) return
        try {
            Log.i(SlidingWindowCaptureBus.TAG, "[PARSE] $message")
        } catch (_: RuntimeException) {
            // Ignore in pure JVM tests.
        }
    }
}
