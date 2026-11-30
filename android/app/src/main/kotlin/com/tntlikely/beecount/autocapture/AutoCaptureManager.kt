package com.tntlikely.beecount.autocapture

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import java.util.Locale
import android.os.Looper
import android.util.Log
import com.tntlikely.beecount.autocapture.capture.CaptureEventBus
import com.tntlikely.beecount.autocapture.capture.RawPaymentEvent
import com.tntlikely.beecount.autocapture.capture.SlidingWindowCaptureBus
import com.tntlikely.beecount.autocapture.overlay.AutoRecordOverlayManager
import com.tntlikely.beecount.autocapture.parser.ParsedTransaction
import com.tntlikely.beecount.autocapture.parser.RegexTransactionParser
import com.tntlikely.beecount.autocapture.storage.NativeSqliteFallbackWriter
import org.json.JSONArray
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

typealias AiFallbackInvoker = (
    rawText: String,
    packageName: String,
    callback: (Map<String, Any?>?) -> Unit,
) -> Unit

typealias CommitChannelInvoker = (
    payload: Map<String, Any>,
    callback: (Boolean) -> Unit,
) -> Unit

typealias NativeFallbackWriterInvoker = (
    transaction: ParsedTransaction,
) -> Boolean

object AutoCaptureManager {

    const val CHANNEL_NAME = "com.tntlikely.beecount/auto_capture"
    const val METHOD_PARSE_RAW_PAYMENT_TEXT = "parseRawPaymentText"
    const val METHOD_COMMIT_AUTO_TRANSACTION = "commitAutoTransaction"
    const val METHOD_GET_METADATA_SNAPSHOT = "getMetadataSnapshot"
    const val METHOD_TRIGGER_TEST_OVERLAY = "triggerTestOverlay"
    const val METHOD_DISMISS_OVERLAY = "dismissOverlay"
    const val METHOD_HAS_OVERLAY_PERMISSION = "hasOverlayPermission"
    const val METHOD_CHECK_PERMISSIONS = "checkPermissions"
    const val METHOD_OPEN_PERMISSION_SETTING = "openPermissionSetting"
    const val METHOD_GET_SETTINGS = "getSettings"
    const val METHOD_UPDATE_SETTINGS = "updateSettings"
    const val AI_FALLBACK_THRESHOLD = 0.7f
    const val AI_TIMEOUT_MS = 3_000L
    const val COMMIT_TIMEOUT_MS = 5_000L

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
    var autoPersistOnConfirm: Boolean = true

    @Volatile
    var onTransactionConfirmed: ((ParsedTransaction) -> Unit)? = null

    @Volatile
    var onTransactionPersisted: ((ParsedTransaction, Boolean) -> Unit)? = null

    @Volatile
    var onOpenFullEditorRequested: ((ParsedTransaction, Uri) -> Unit)? = null

    @Volatile
    private var overlayManager: AutoRecordOverlayManager? = null

    private val busRegistered = AtomicBoolean(false)
    private val testOverlayGeneration = AtomicLong(0L)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val workerExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BeeCountAutoCaptureParser").apply { isDaemon = true }
    }

    private val busListener: (RawPaymentEvent) -> Unit = { event ->
        val ctx = appContext
        if (ctx == null || AutoCaptureSettings.isMasterEnabled(ctx)) {
            workerExecutor.execute {
                val parsed = parse(
                    rawText = event.rawText,
                    packageName = event.packageName,
                    title = event.title,
                )
                lastParsedTransaction = parsed
                logParseResult(event.packageName, parsed)
                if (overlayEnabled && parsed.amount > 0.0) {
                    if (ctx != null) {
                        overlayManager?.autoConfirmEnabled = AutoCaptureSettings.isAutoConfirmEnabled(ctx)
                    }
                    overlayManager?.show(parsed)
                }
            }
        }
    }

    fun init(context: Context) {
        val safeAppContext = context.applicationContext
        appContext = safeAppContext
        CaptureEventBus.configureTestMode(safeAppContext)
        val autoConfirm = AutoCaptureSettings.isAutoConfirmEnabled(safeAppContext)
        if (overlayManager == null) {
            synchronized(this) {
                if (overlayManager == null) {
                    overlayManager = AutoRecordOverlayManager(safeAppContext).apply {
                        autoConfirmEnabled = autoConfirm
                        onConfirm = { tx ->
                            onTransactionConfirmed?.invoke(tx)
                            if (autoPersistOnConfirm) {
                                persistTransactionAsync(tx) { persisted ->
                                    onTransactionPersisted?.invoke(tx, persisted)
                                }
                            }
                        }
                        onOpenFullEditor = { tx ->
                            openFullEditor(safeAppContext, tx)
                        }
                    }
                }
            }
        }
        overlayManager?.autoConfirmEnabled = autoConfirm
        if (busRegistered.compareAndSet(false, true)) {
            CaptureEventBus.addListener(busListener)
            CaptureEventBus.logLifecycle(MODULE_TAG, "AutoCaptureManager initialized")
        }
    }

    fun attachFlutterEngine(context: Context, messenger: BinaryMessenger) {
        init(context)
        val safeAppContext = context.applicationContext
        val channel = MethodChannel(messenger, CHANNEL_NAME)
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                METHOD_TRIGGER_TEST_OVERLAY -> handleSimulatePayment(call.arguments, result)
                METHOD_DISMISS_OVERLAY -> {
                    val onlyTest = (call.arguments as? Map<*, *>)?.get("onlyTest") == true
                    if (onlyTest) {
                        dismissTestOverlay("flutter_test_closed")
                    } else {
                        dismissOverlay()
                    }
                    result.success(true)
                }
                METHOD_HAS_OVERLAY_PERMISSION -> {
                    result.success(overlayManager?.canDrawOverlays() == true)
                }
                METHOD_GET_METADATA_SNAPSHOT -> {
                    result.success(cacheMetadataSnapshot(safeAppContext, call.arguments))
                }
                METHOD_CHECK_PERMISSIONS -> {
                    result.success(AutoCaptureSettings.checkPermissions(safeAppContext))
                }
                METHOD_OPEN_PERMISSION_SETTING -> {
                    val perm = when (val args = call.arguments) {
                        is String -> args
                        is Map<*, *> -> args["permission"] as? String
                        else -> null
                    }
                    result.success(perm != null && AutoCaptureSettings.openPermissionSetting(safeAppContext, perm))
                }
                METHOD_GET_SETTINGS -> {
                    result.success(AutoCaptureSettings.loadState(safeAppContext).toMap())
                }
                METHOD_UPDATE_SETTINGS -> {
                    val saved = AutoCaptureSettings.saveFromArgs(safeAppContext, call.arguments)
                    if (saved != null) {
                        overlayManager?.autoConfirmEnabled = saved.autoConfirmEnabled
                        result.success(true)
                    } else {
                        result.success(false)
                    }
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
        val type = when (rawType) {
            ParsedTransaction.TYPE_INCOME -> ParsedTransaction.TYPE_INCOME
            ParsedTransaction.TYPE_TRANSFER -> ParsedTransaction.TYPE_TRANSFER
            else -> ParsedTransaction.TYPE_EXPENSE
        }
        val merchant = (args["merchant"] as? String)?.trim()?.ifEmpty { null } ?: "瑞幸咖啡"
        val category = (args["categoryName"] as? String)?.trim()?.ifEmpty { null }
            ?: if (type == ParsedTransaction.TYPE_TRANSFER) ParsedTransaction.TRANSFER_CATEGORY else "餐饮"
        val account = (args["accountName"] as? String)?.trim()?.ifEmpty { null } ?: "微信"
        val toAccount = (args["toAccountName"] as? String)?.trim().orEmpty()
        val note = (args["note"] as? String)?.trim()?.ifEmpty { null } ?: merchant
        val tags = extractStringList(args["tags"])
        return ParsedTransaction(
            type = type,
            amount = amount,
            merchant = merchant,
            accountHint = account,
            toAccountHint = toAccount,
            categoryHint = category,
            note = note,
            tags = tags,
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

    private fun handleSimulatePayment(arguments: Any?, result: MethodChannel.Result) {
        val args = arguments as? Map<*, *>
        val rawText = (args?.get("rawText") as? String)?.trim().orEmpty()
        val simulatePipeline = args?.get("simulatePipeline") as? Boolean == true
        if (rawText.isEmpty() && !simulatePipeline) {
            result.success(showTestOverlay(parseTestOverlayArgs(arguments)))
            return
        }

        val ctx = appContext
        if (ctx != null) {
            init(ctx)
        }
        if (overlayManager?.canDrawOverlays() != true) {
            result.success(false)
            return
        }

        val effectiveText = rawText.ifEmpty { "微信支付：您已向瑞幸咖啡付款18.50元" }
        val packageName = (args?.get("packageName") as? String)?.trim().orEmpty().ifEmpty { "com.tencent.mm" }
        val title = (args?.get("title") as? String)?.trim()?.ifEmpty { null } ?: "微信支付"

        val testGen = testOverlayGeneration.get()
        workerExecutor.execute {
            val parsed = parse(
                rawText = effectiveText,
                packageName = packageName,
                title = title,
            )
            lastParsedTransaction = parsed
            logParseResult(packageName, parsed)
            mainHandler.post {
                if (testGen != testOverlayGeneration.get()) {
                    result.success(false)
                    return@post
                }
                if (ctx != null) {
                    overlayManager?.autoConfirmEnabled = AutoCaptureSettings.isAutoConfirmEnabled(ctx)
                }
                val shown = parsed.amount > 0.0 && (overlayManager?.show(parsed, isTestOverlay = true) == true)
                result.success(shown)
            }
        }
    }

    fun showTestOverlay(
        transaction: ParsedTransaction = defaultTestTransaction(),
    ): Boolean {
        val ctx = appContext ?: return false
        init(ctx)
        return overlayManager?.show(transaction, isTestOverlay = true) == true
    }

    fun dismissOverlay() {
        testOverlayGeneration.incrementAndGet()
        overlayManager?.dismiss("manager_dismiss")
    }

    fun dismissTestOverlay(reason: String = "test_context_closed") {
        testOverlayGeneration.incrementAndGet()
        overlayManager?.dismissIfTest(reason)
    }

    fun isOverlayShowing(): Boolean = overlayManager?.isShowing == true

    fun isFlutterEngineAlive(): Boolean = methodChannel != null

    fun parseAsync(
        rawText: String,
        packageName: String,
        title: String? = null,
        timeoutMs: Long = AI_TIMEOUT_MS,
        aiFallbackInvoker: AiFallbackInvoker? = null,
        customRules: List<CustomCaptureRule> = emptyList(),
        knownTags: List<String> = emptyList(),
        autoTagsEnabled: Boolean? = null,
        callback: (ParsedTransaction) -> Unit,
    ) {
        workerExecutor.execute {
            val result = parse(
                rawText = rawText,
                packageName = packageName,
                title = title,
                timeoutMs = timeoutMs,
                aiFallbackInvoker = aiFallbackInvoker,
                customRules = customRules,
                knownTags = knownTags,
                autoTagsEnabled = autoTagsEnabled,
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
        customRules: List<CustomCaptureRule> = emptyList(),
        knownTags: List<String> = emptyList(),
        autoTagsEnabled: Boolean? = null,
    ): ParsedTransaction {
        val ctx = appContext
        val activeRules = if (customRules.isNotEmpty()) {
            customRules
        } else {
            ctx?.let { AutoCaptureSettings.loadCustomRules(it) }.orEmpty()
        }
        val activeKnownTags = if (knownTags.isNotEmpty()) {
            knownTags
        } else {
            ctx?.let { AutoCaptureSettings.loadKnownTags(it) }.orEmpty()
        }
        val activeAutoTags = autoTagsEnabled ?: (ctx?.let { AutoCaptureSettings.isAutoTagsEnabled(it) } ?: true)
        val regexResult = RegexTransactionParser.parse(
            rawText = rawText,
            packageName = packageName,
            title = title,
            customRules = activeRules,
            knownTags = activeKnownTags,
            autoTagsEnabled = activeAutoTags,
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
            ParsedTransaction.TYPE_TRANSFER -> ParsedTransaction.TYPE_TRANSFER
            ParsedTransaction.TYPE_EXPENSE -> ParsedTransaction.TYPE_EXPENSE
            else -> regexFallback.type
        }

        val aiMerchant = (aiMap["merchant"] as? String)?.trim().orEmpty()
        val aiNote = (aiMap["note"] as? String)?.trim().orEmpty()
        val aiCategory = (aiMap["categoryName"] as? String)?.trim().orEmpty()
        val aiAccount = (aiMap["accountName"] as? String)?.trim().orEmpty()
        val aiToAccount = (aiMap["toAccountName"] as? String)?.trim().orEmpty()
        val aiTags = extractStringList(aiMap["tags"])

        val finalAccount = aiAccount.ifEmpty { regexFallback.accountHint }
        val finalToAccount = if (finalType == ParsedTransaction.TYPE_TRANSFER) {
            val candidate = aiToAccount.ifEmpty { regexFallback.toAccountHint }
            if (candidate.equals(finalAccount, ignoreCase = true)) "" else candidate
        } else {
            ""
        }
        val finalMerchant = aiMerchant.ifEmpty { aiNote }.ifEmpty { regexFallback.merchant }.ifEmpty {
            if (finalType == ParsedTransaction.TYPE_TRANSFER && finalAccount.isNotBlank() && finalToAccount.isNotBlank()) {
                "$finalAccount → $finalToAccount"
            } else {
                ""
            }
        }
        val finalNote = aiNote.ifEmpty { finalMerchant }.ifEmpty { regexFallback.note }
        val finalCategory = if (finalType == ParsedTransaction.TYPE_TRANSFER) {
            ParsedTransaction.TRANSFER_CATEGORY
        } else {
            aiCategory.ifEmpty { regexFallback.categoryHint }
        }
        val mergedTags = LinkedHashSet<String>().apply {
            addAll(regexFallback.tags)
            addAll(aiTags)
        }.take(3)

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
            toAccountHint = finalToAccount,
            categoryHint = finalCategory,
            note = finalNote,
            tags = mergedTags,
            confidence = boostedConfidence,
        )
    }

    fun persistTransactionAsync(
        transaction: ParsedTransaction,
        timeoutMs: Long = COMMIT_TIMEOUT_MS,
        commitInvoker: CommitChannelInvoker? = null,
        fallbackInvoker: NativeFallbackWriterInvoker? = null,
        callback: ((Boolean) -> Unit)? = null,
    ) {
        workerExecutor.execute {
            val persisted = persistTransaction(
                transaction = transaction,
                timeoutMs = timeoutMs,
                commitInvoker = commitInvoker,
                fallbackInvoker = fallbackInvoker,
            )
            callback?.invoke(persisted)
        }
    }

    fun persistTransaction(
        transaction: ParsedTransaction,
        timeoutMs: Long = COMMIT_TIMEOUT_MS,
        commitInvoker: CommitChannelInvoker? = null,
        fallbackInvoker: NativeFallbackWriterInvoker? = null,
    ): Boolean {
        if (!transaction.amount.isFinite() || transaction.amount <= 0.0) {
            logPersistNote("skip=true reason=invalid_amount amount=${transaction.amount}")
            return false
        }

        val activeChannel = methodChannel
        val channelCommitter = commitInvoker ?: buildCommitInvoker(activeChannel)
        if (channelCommitter != null) {
            val canAwaitOnCurrentThread = commitInvoker != null ||
                Looper.myLooper() != Looper.getMainLooper()
            if (canAwaitOnCurrentThread) {
                val committed = invokeCommitWithTimeout(
                    payload = transaction.toChannelMap(),
                    timeoutMs = timeoutMs,
                    invoker = channelCommitter,
                )
                if (committed) {
                    logPersistNote("mode=flutter_channel amount=${transaction.amount} merchant=\"${transaction.merchant}\"")
                    return true
                }
                logPersistNote("fallback=sqlite reason=channel_failed_or_timeout amount=${transaction.amount}")
            } else {
                logPersistNote("fallback=sqlite reason=main_thread_guard amount=${transaction.amount}")
            }
        } else {
            logPersistNote("mode=native_sqlite_fallback reason=engine_not_alive amount=${transaction.amount}")
        }

        val fallback = fallbackInvoker ?: appContext?.let { ctx ->
            { tx: ParsedTransaction -> NativeSqliteFallbackWriter(ctx).insertTransaction(tx) }
        } ?: return false

        val ok = fallback(transaction)
        logPersistNote("mode=native_sqlite_fallback success=$ok amount=${transaction.amount}")
        return ok
    }

    internal fun cacheMetadataSnapshot(context: Context, arguments: Any?): Boolean {
        val args = arguments as? Map<*, *> ?: return false
        val expenseCategories = extractStringList(args["expenseCategories"])
        val incomeCategories = extractStringList(args["incomeCategories"])
        val accounts = extractStringList(args["accounts"])
        val tags = extractStringList(args["tags"])
        val autoTagsEnabled = args["autoTagsEnabled"] as? Boolean ?: true
        val tracksCloudChanges = args["tracksCloudChanges"] as? Boolean ?: false

        val prefs = context.getSharedPreferences(
            AutoRecordOverlayManager.PREFS_NAME,
            Context.MODE_PRIVATE,
        )
        val committed = prefs.edit()
            .putString(AutoRecordOverlayManager.KEY_EXPENSE_CATEGORIES, JSONArray(expenseCategories).toString())
            .putString(AutoRecordOverlayManager.KEY_INCOME_CATEGORIES, JSONArray(incomeCategories).toString())
            .putString(AutoRecordOverlayManager.KEY_ACCOUNTS, JSONArray(accounts).toString())
            .putString(AutoRecordOverlayManager.KEY_TAGS, JSONArray(tags).toString())
            .putBoolean(AutoCaptureSettings.KEY_AUTO_TAGS_ENABLED, autoTagsEnabled)
            .putBoolean(NativeSqliteFallbackWriter.KEY_TRACKS_CLOUD_CHANGES, tracksCloudChanges)
            .commit()
        logPersistNote(
            "metadata_synced expense=${expenseCategories.size} income=${incomeCategories.size} " +
                "accounts=${accounts.size} tags=${tags.size} autoTags=$autoTagsEnabled " +
                "tracksCloud=$tracksCloudChanges committed=$committed",
        )
        return committed
    }

    private fun extractStringList(raw: Any?): List<String> {
        val items = raw as? List<*> ?: return emptyList()
        val seen = LinkedHashSet<String>()
        for (item in items) {
            val clean = (item as? String)?.trim().orEmpty()
            if (clean.isNotEmpty()) {
                seen.add(clean)
            }
        }
        return seen.toList()
    }

    private fun buildCommitInvoker(channel: MethodChannel?): CommitChannelInvoker? {
        if (channel == null) return null
        return { payload, callback ->
            mainHandler.post {
                val activeChannel = methodChannel
                if (activeChannel !== channel) {
                    callback(false)
                    return@post
                }
                try {
                    activeChannel.invokeMethod(
                        METHOD_COMMIT_AUTO_TRANSACTION,
                        payload,
                        object : MethodChannel.Result {
                            override fun success(result: Any?) {
                                callback(result == true)
                            }

                            override fun error(
                                errorCode: String,
                                errorMessage: String?,
                                errorDetails: Any?,
                            ) {
                                logPersistNote("channel_commit_error=$errorCode")
                                callback(false)
                            }

                            override fun notImplemented() {
                                logPersistNote("channel_commit_not_implemented")
                                callback(false)
                            }
                        },
                    )
                } catch (t: Throwable) {
                    logPersistNote("channel_commit_exception=${t.javaClass.simpleName}")
                    callback(false)
                }
            }
        }
    }

    private fun invokeCommitWithTimeout(
        payload: Map<String, Any>,
        timeoutMs: Long,
        invoker: CommitChannelInvoker,
    ): Boolean {
        val latch = CountDownLatch(1)
        val committed = AtomicBoolean(false)
        val finished = AtomicBoolean(false)

        try {
            invoker(payload) { ok ->
                if (finished.compareAndSet(false, true)) {
                    committed.set(ok)
                    latch.countDown()
                }
            }
        } catch (t: Throwable) {
            logPersistNote("commit_dispatch_error=${t.javaClass.simpleName}")
            return false
        }

        val completedInTime = try {
            latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (!completedInTime) {
            finished.set(true)
            logPersistNote("commit_timeout_${timeoutMs}ms")
            return false
        }
        return committed.get()
    }

    private fun logPersistNote(message: String) {
        if (!CaptureEventBus.testModeEnabled) return
        try {
            Log.i(SlidingWindowCaptureBus.TAG, "[PERSIST] $message")
        } catch (_: RuntimeException) {
            // Ignore in pure JVM tests.
        }
    }

    internal fun buildFullEditorUri(transaction: ParsedTransaction): Uri {
        val builder = Uri.Builder()
            .scheme("beecount")
            .authority("new")
            .appendQueryParameter("type", transaction.type)
        if (transaction.amount.isFinite() && abs(transaction.amount) > 0.0) {
            builder.appendQueryParameter(
                "amount",
                String.format(Locale.US, "%.2f", abs(transaction.amount)),
            )
        }
        val note = transaction.note.trim().ifEmpty { transaction.merchant.trim() }
        if (note.isNotEmpty()) {
            builder.appendQueryParameter("note", note)
        }
        if (transaction.type != ParsedTransaction.TYPE_TRANSFER &&
            transaction.categoryHint.isNotBlank()
        ) {
            builder.appendQueryParameter("category", transaction.categoryHint.trim())
        }
        val fromAccount = transaction.accountHint.trim()
        if (fromAccount.isNotEmpty() &&
            fromAccount != "默认账户" &&
            fromAccount != "預設帳戶" &&
            fromAccount != "Default Account"
        ) {
            builder.appendQueryParameter("account", fromAccount)
        }
        val toAccount = transaction.toAccountHint.trim()
        if (transaction.type == ParsedTransaction.TYPE_TRANSFER &&
            toAccount.isNotEmpty() &&
            toAccount != "转入账户" &&
            toAccount != "轉入帳戶" &&
            toAccount != "To account"
        ) {
            builder.appendQueryParameter("to_account", toAccount)
        }
        if (transaction.tags.isNotEmpty()) {
            builder.appendQueryParameter("tags", transaction.tags.joinToString(","))
        }
        return builder.build()
    }

    internal fun openFullEditor(context: Context, transaction: ParsedTransaction): Boolean {
        val uri = buildFullEditorUri(transaction)
        onOpenFullEditorRequested?.let { hook ->
            hook(transaction, uri)
            return true
        }
        return try {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
            logParseNote("open_full_editor uri=$uri")
            true
        } catch (t: Throwable) {
            logParseNote("open_full_editor_failed=${t.javaClass.simpleName}")
            false
        }
    }

    private fun logParseResult(packageName: String, parsed: ParsedTransaction) {
        logParseNote(
            "pkg=$packageName type=${parsed.type} amount=${parsed.amount} " +
                "merchant=\"${parsed.merchant}\" category=\"${parsed.categoryHint}\" " +
                "account=\"${parsed.accountHint}\" toAccount=\"${parsed.toAccountHint}\" " +
                "tags=${parsed.tags} confidence=${parsed.confidence}",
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
