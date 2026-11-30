package com.tntlikely.beecount.autocapture.storage

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.tntlikely.beecount.autocapture.capture.CaptureEventBus
import com.tntlikely.beecount.autocapture.capture.SlidingWindowCaptureBus
import com.tntlikely.beecount.autocapture.overlay.OverlayPresentationHelper
import com.tntlikely.beecount.autocapture.parser.ParsedTransaction
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/**
 * Direct SQLite fallback writer used when the Flutter engine is not attached
 * (e.g., app background-killed while accessibility/notification listeners stay alive).
 *
 * Strictly mirrors BeeCount Drift schemaVersion = 37 defined in AUDIT_NOTES.md.
 */
class NativeSqliteFallbackWriter internal constructor(
    private val context: Context,
    private val dbFileProvider: () -> File,
    private val flutterPrefsProvider: () -> SharedPreferences,
    private val autoCapturePrefsProvider: () -> SharedPreferences,
    private val clockMillis: () -> Long,
) {
    constructor(context: Context) : this(
        context = context.applicationContext,
        dbFileProvider = {
            File(context.applicationContext.getDir("flutter", Context.MODE_PRIVATE), DB_FILE_NAME)
        },
        flutterPrefsProvider = {
            context.applicationContext.getSharedPreferences(FLUTTER_PREFS_NAME, Context.MODE_PRIVATE)
        },
        autoCapturePrefsProvider = {
            context.applicationContext.getSharedPreferences(AUTO_CAPTURE_PREFS_NAME, Context.MODE_PRIVATE)
        },
        clockMillis = { System.currentTimeMillis() },
    )

    internal data class LedgerTarget(
        val id: Long,
        val currency: String,
    )

    internal data class CategoryRow(
        val id: Long,
        val name: String,
        val parentId: Long?,
    )

    internal data class AccountRow(
        val id: Long,
        val name: String,
        val type: String,
        val currency: String,
        val bankName: String?,
        val cardLastFour: String?,
    )

    fun insertTransaction(transaction: ParsedTransaction): Boolean {
        val rawAmount = transaction.amount
        if (!rawAmount.isFinite() || rawAmount <= 0.0) {
            logWarn("skip invalid amount=$rawAmount")
            return false
        }

        val dbFile = dbFileProvider()
        if (!dbFile.exists() || dbFile.length() == 0L) {
            logWarn("database missing at ${dbFile.absolutePath}, skip native fallback")
            return false
        }

        val flutterPrefs = flutterPrefsProvider()
        val autoPrefs = autoCapturePrefsProvider()
        val amount = abs(rawAmount)
        val type = when (transaction.type) {
            ParsedTransaction.TYPE_INCOME -> ParsedTransaction.TYPE_INCOME
            ParsedTransaction.TYPE_TRANSFER -> ParsedTransaction.TYPE_TRANSFER
            else -> ParsedTransaction.TYPE_EXPENSE
        }
        val effectiveNote = transaction.note.trim().ifEmpty { transaction.merchant.trim() }
        val normalizedNote = effectiveNote.ifEmpty { null }
        val nowMillis = clockMillis()
        val nowSeconds = nowMillis / 1000L

        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            )
            db.rawQuery("PRAGMA busy_timeout = 3000", null).use { it.moveToFirst() }

            db.beginTransaction()
            try {
                val ledger = resolveLedger(db, flutterPrefs)
                if (ledger == null) {
                    logWarn("no ledger found in sqlite, abort fallback write")
                    return false
                }

                if (isDuplicateWithinWindow(db, ledger.id, type, amount, effectiveNote, nowSeconds)) {
                    logInfo(
                        "dedup_skipped window=${DEDUP_WINDOW_SECONDS}s ledger=${ledger.id} " +
                            "amount=$amount note=\"$effectiveNote\"",
                    )
                    db.setTransactionSuccessful()
                    return true
                }

                val categoryId = if (type == ParsedTransaction.TYPE_TRANSFER) {
                    resolveTransferCategoryId(db)
                } else {
                    resolveCategoryId(
                        db = db,
                        kind = type,
                        categoryHint = transaction.categoryHint,
                        merchant = transaction.merchant,
                        note = effectiveNote,
                    )
                }

                val accountEnabled = readBooleanPref(flutterPrefs, KEY_ACCOUNT_FEATURE_ENABLED, true)
                val matchedAccount = if (accountEnabled) {
                    resolveAccount(
                        db = db,
                        flutterPrefs = flutterPrefs,
                        type = type,
                        accountHint = transaction.accountHint,
                        ledgerCurrency = ledger.currency,
                        allowDefaultFallback = type != ParsedTransaction.TYPE_TRANSFER,
                    )
                } else {
                    null
                }

                val txCurrency = matchedAccount?.currency
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.uppercase(Locale.ROOT)
                    ?: ledger.currency

                val matchedToAccount = if (accountEnabled && type == ParsedTransaction.TYPE_TRANSFER) {
                    resolveTransferToAccount(
                        db = db,
                        toAccountHint = transaction.toAccountHint,
                        fromAccount = matchedAccount,
                        expectedCurrency = txCurrency,
                    )
                } else {
                    null
                }

                val nativeAmount = resolveNativeAmount(
                    db = db,
                    amount = amount,
                    txCurrency = txCurrency,
                    ledgerBase = ledger.currency,
                )

                val syncId = UUID.randomUUID().toString()
                val values = ContentValues().apply {
                    put("ledger_id", ledger.id)
                    put("type", type)
                    put("amount", amount)
                    if (categoryId != null) put("category_id", categoryId) else putNull("category_id")
                    if (matchedAccount != null) put("account_id", matchedAccount.id) else putNull("account_id")
                    if (matchedToAccount != null) put("to_account_id", matchedToAccount.id) else putNull("to_account_id")
                    put("happened_at", nowSeconds)
                    if (normalizedNote != null) put("note", normalizedNote) else putNull("note")
                    putNull("recurring_id")
                    put("sync_id", syncId)
                    put("exclude_from_stats", 0)
                    put("exclude_from_budget", 0)
                    put("currency_code", txCurrency)
                    put("native_amount", nativeAmount)
                }

                val insertedId = db.insertOrThrow("transactions", null, values)
                if (insertedId <= 0L) {
                    logWarn("sqlite insert returned invalid rowId=$insertedId")
                    return false
                }

                val tracksCloud = autoPrefs.getBoolean(KEY_TRACKS_CLOUD_CHANGES, false)
                attachTagsIfPresent(
                    db = db,
                    transactionId = insertedId,
                    rawTags = transaction.tags,
                    tracksCloud = tracksCloud,
                    nowMillis = nowMillis,
                    nowSeconds = nowSeconds,
                )

                if (tracksCloud) {
                    recordCloudLocalChange(
                        db = db,
                        entityType = "transaction",
                        entityId = insertedId,
                        entitySyncId = syncId,
                        ledgerId = ledger.id,
                        nowMillis = nowMillis,
                        nowSeconds = nowSeconds,
                    )
                }

                db.setTransactionSuccessful()

                val committedFlag = flutterPrefs.edit()
                    .putBoolean(KEY_HAS_PENDING_NATIVE_WRITES, true)
                    .commit()
                if (!committedFlag) {
                    logWarn("failed to commit $KEY_HAS_PENDING_NATIVE_WRITES flag")
                }

                logInfo(
                    "inserted id=$insertedId ledger=${ledger.id} type=$type amount=$amount " +
                        "catId=$categoryId acctId=${matchedAccount?.id} currency=$txCurrency",
                )
                return true
            } finally {
                if (db.inTransaction()) {
                    db.endTransaction()
                }
            }
        } catch (t: Throwable) {
            logWarn("native fallback insert failed: ${t.javaClass.simpleName}: ${t.message}")
            return false
        } finally {
            try {
                db?.close()
            } catch (_: Throwable) {
                // Ignore close error.
            }
        }
    }

    private fun resolveLedger(db: SQLiteDatabase, flutterPrefs: SharedPreferences): LedgerTarget? {
        val preferredId = readLongPref(flutterPrefs, KEY_CURRENT_LEDGER_ID) ?: 1L
        db.rawQuery(
            "SELECT id, currency FROM ledgers WHERE id = ? LIMIT 1",
            arrayOf(preferredId.toString()),
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                val currency = cursor.getString(1)?.trim().orEmpty().ifEmpty { "CNY" }
                    .uppercase(Locale.ROOT)
                return LedgerTarget(id = id, currency = currency)
            }
        }

        db.rawQuery(
            "SELECT id, currency FROM ledgers ORDER BY id ASC LIMIT 1",
            null,
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                val currency = cursor.getString(1)?.trim().orEmpty().ifEmpty { "CNY" }
                    .uppercase(Locale.ROOT)
                return LedgerTarget(id = id, currency = currency)
            }
        }
        return null
    }

    private fun isDuplicateWithinWindow(
        db: SQLiteDatabase,
        ledgerId: Long,
        type: String,
        amount: Double,
        effectiveNote: String,
        nowSeconds: Long,
    ): Boolean {
        val cutoffSeconds = nowSeconds - DEDUP_WINDOW_SECONDS
        db.rawQuery(
            """
            SELECT amount, note FROM transactions
            WHERE ledger_id = ? AND type = ? AND happened_at >= ?
            """.trimIndent(),
            arrayOf(ledgerId.toString(), type, cutoffSeconds.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val existingAmount = cursor.getDouble(0)
                val existingNote = cursor.getString(1)?.trim().orEmpty()
                if (abs(existingAmount - amount) < AMOUNT_EPSILON && existingNote == effectiveNote) {
                    return true
                }
            }
        }
        return false
    }

    private fun resolveCategoryId(
        db: SQLiteDatabase,
        kind: String,
        categoryHint: String,
        merchant: String,
        note: String,
    ): Long? {
        val allRows = ArrayList<CategoryRow>()
        db.rawQuery(
            "SELECT id, name, parent_id FROM categories WHERE kind = ? ORDER BY sort_order ASC, id ASC",
            arrayOf(kind),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val parentId = if (cursor.isNull(2)) null else cursor.getLong(2)
                allRows.add(
                    CategoryRow(
                        id = cursor.getLong(0),
                        name = cursor.getString(1).orEmpty(),
                        parentId = parentId,
                    ),
                )
            }
        }
        if (allRows.isEmpty()) return null

        val parentIds = allRows.mapNotNull { it.parentId }.toHashSet()
        val usable = allRows.filter { it.id !in parentIds }
        if (usable.isEmpty()) return allRows.first().id

        val hint = categoryHint.trim()
        if (hint.isNotEmpty()) {
            val hintLower = hint.lowercase(Locale.ROOT)
            usable.firstOrNull { it.name.trim().lowercase(Locale.ROOT) == hintLower }
                ?.let { return it.id }

            val matchingParent = allRows.firstOrNull {
                it.parentId == null && it.name.trim().lowercase(Locale.ROOT) == hintLower
            }
            if (matchingParent != null) {
                usable.firstOrNull { it.parentId == matchingParent.id }
                    ?.let { return it.id }
            }

            val synonyms = OverlayPresentationHelper.categorySynonyms(hint)
            if (synonyms.isNotEmpty()) {
                usable.firstOrNull { it.name.trim().lowercase(Locale.ROOT) in synonyms }
                    ?.let { return it.id }
                val synonymParent = allRows.firstOrNull {
                    it.parentId == null && it.name.trim().lowercase(Locale.ROOT) in synonyms
                }
                if (synonymParent != null) {
                    usable.firstOrNull { it.parentId == synonymParent.id }
                        ?.let { return it.id }
                }
            }

            usable.firstOrNull {
                val n = it.name.trim().lowercase(Locale.ROOT)
                n.contains(hintLower) || hintLower.contains(n)
            }?.let { return it.id }
        }

        val probeText = "$merchant $note".trim().lowercase(Locale.ROOT)
        if (probeText.isNotEmpty()) {
            usable.firstOrNull {
                val n = it.name.trim().lowercase(Locale.ROOT)
                n.isNotEmpty() && probeText.contains(n)
            }?.let { return it.id }
        }

        val fallbackKeywords = listOf("其他", "other", "其它", "杂项", "misc")
        for (keyword in fallbackKeywords) {
            usable.firstOrNull { it.name.lowercase(Locale.ROOT).contains(keyword) }
                ?.let { return it.id }
        }
        return usable.last().id
    }

    private fun resolveTransferCategoryId(db: SQLiteDatabase): Long? {
        return try {
            db.rawQuery(
                "SELECT id FROM categories WHERE kind = 'transfer' ORDER BY id ASC LIMIT 1",
                null,
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun loadVisibleAccounts(db: SQLiteDatabase): List<AccountRow> {
        val accounts = ArrayList<AccountRow>()
        db.rawQuery(
            """
            SELECT id, name, type, currency, bank_name, card_last_four
            FROM accounts
            WHERE hidden = 0
            ORDER BY type ASC, sort_order ASC, id ASC
            """.trimIndent(),
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                accounts.add(
                    AccountRow(
                        id = cursor.getLong(0),
                        name = cursor.getString(1).orEmpty(),
                        type = cursor.getString(2).orEmpty(),
                        currency = cursor.getString(3).orEmpty().ifBlank { "CNY" },
                        bankName = if (cursor.isNull(4)) null else cursor.getString(4),
                        cardLastFour = if (cursor.isNull(5)) null else cursor.getString(5),
                    ),
                )
            }
        }
        return accounts
    }

    private fun normalizeAccountHint(rawHint: String): String {
        val clean = rawHint.trim()
        return if (clean.isEmpty() ||
            clean == "默认账户" ||
            clean == "Default Account" ||
            clean == "转入账户" ||
            clean == "To account"
        ) {
            ""
        } else {
            clean
        }
    }

    private fun resolveAccount(
        db: SQLiteDatabase,
        flutterPrefs: SharedPreferences,
        type: String,
        accountHint: String,
        ledgerCurrency: String,
        allowDefaultFallback: Boolean = true,
    ): AccountRow? {
        val accounts = loadVisibleAccounts(db)
        if (accounts.isEmpty()) return null

        val usableHint = normalizeAccountHint(accountHint)
        if (usableHint.isNotEmpty()) {
            matchAccountByHint(accounts, usableHint)?.let { return it }
        }

        if (!allowDefaultFallback) return null

        val defaultKey = if (type == ParsedTransaction.TYPE_INCOME) {
            KEY_DEFAULT_INCOME_ACCOUNT_ID
        } else {
            KEY_DEFAULT_EXPENSE_ACCOUNT_ID
        }
        val defaultId = readLongPref(flutterPrefs, defaultKey)
        if (defaultId != null) {
            val defaultAccount = accounts.firstOrNull { it.id == defaultId }
            if (defaultAccount != null &&
                defaultAccount.currency.uppercase(Locale.ROOT) == ledgerCurrency
            ) {
                return defaultAccount
            }
        }
        return null
    }

    private fun resolveTransferToAccount(
        db: SQLiteDatabase,
        toAccountHint: String,
        fromAccount: AccountRow?,
        expectedCurrency: String,
    ): AccountRow? {
        val usableHint = normalizeAccountHint(toAccountHint)
        if (usableHint.isEmpty()) return null
        val candidates = loadVisibleAccounts(db).filter { acc ->
            acc.id != fromAccount?.id &&
                acc.currency.trim().ifEmpty { "CNY" }.equals(expectedCurrency, ignoreCase = true)
        }
        return matchAccountByHint(candidates, usableHint)
    }

    private fun attachTagsIfPresent(
        db: SQLiteDatabase,
        transactionId: Long,
        rawTags: List<String>,
        tracksCloud: Boolean,
        nowMillis: Long,
        nowSeconds: Long,
    ) {
        val cleanTags = rawTags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanTags.isEmpty()) return

        for (tagName in cleanTags) {
            try {
                var tagId: Long? = null
                db.rawQuery(
                    "SELECT id FROM tags WHERE name = ? LIMIT 1",
                    arrayOf(tagName),
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        tagId = cursor.getLong(0)
                    }
                }
                if (tagId == null) {
                    val tagSyncId = UUID.randomUUID().toString()
                    val newId = db.insertOrThrow(
                        "tags",
                        null,
                        ContentValues().apply {
                            put("name", tagName)
                            put("sort_order", 0)
                            put("created_at", nowSeconds)
                            put("sync_id", tagSyncId)
                        },
                    )
                    if (newId > 0L) {
                        tagId = newId
                        if (tracksCloud) {
                            recordCloudLocalChange(
                                db = db,
                                entityType = "tag",
                                entityId = newId,
                                entitySyncId = tagSyncId,
                                ledgerId = 0L,
                                nowMillis = nowMillis,
                                nowSeconds = nowSeconds,
                            )
                        }
                    }
                }
                val resolvedTagId = tagId ?: continue
                val exists = db.rawQuery(
                    "SELECT 1 FROM transaction_tags WHERE transaction_id = ? AND tag_id = ? LIMIT 1",
                    arrayOf(transactionId.toString(), resolvedTagId.toString()),
                ).use { it.moveToFirst() }
                if (!exists) {
                    db.insertOrThrow(
                        "transaction_tags",
                        null,
                        ContentValues().apply {
                            put("transaction_id", transactionId)
                            put("tag_id", resolvedTagId)
                        },
                    )
                }
            } catch (t: Throwable) {
                logWarn("failed to attach tag \"$tagName\" to tx=$transactionId: ${t.message}")
            }
        }
    }

    private fun resolveNativeAmount(
        db: SQLiteDatabase,
        amount: Double,
        txCurrency: String,
        ledgerBase: String,
    ): Double {
        if (txCurrency == ledgerBase) return amount

        try {
            db.rawQuery(
                """
                SELECT rate FROM exchange_rate_overrides
                WHERE UPPER(base_currency) = ? AND UPPER(quote_currency) = ?
                LIMIT 1
                """.trimIndent(),
                arrayOf(ledgerBase, txCurrency),
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    val rate = cursor.getString(0)?.toDoubleOrNull()
                    if (rate != null && rate > 0.0) {
                        return amount * rate
                    }
                }
            }

            db.rawQuery(
                """
                SELECT rate FROM exchange_rates
                WHERE UPPER(base_currency) = ? AND UPPER(quote_currency) = ?
                ORDER BY rate_date DESC
                LIMIT 1
                """.trimIndent(),
                arrayOf(ledgerBase, txCurrency),
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    val rate = cursor.getString(0)?.toDoubleOrNull()
                    if (rate != null && rate > 0.0) {
                        return amount * rate
                    }
                }
            }
        } catch (_: Throwable) {
            // Fall back to raw amount if rate tables are absent or invalid.
        }
        return amount
    }

    private fun recordCloudLocalChange(
        db: SQLiteDatabase,
        entityType: String = "transaction",
        entityId: Long,
        entitySyncId: String,
        ledgerId: Long,
        nowMillis: Long,
        nowSeconds: Long,
    ) {
        try {
            var lastMicros = 0L
            db.rawQuery(
                """
                SELECT write_micros FROM local_changes
                WHERE entity_type = ? AND entity_sync_id = ? AND write_micros IS NOT NULL
                ORDER BY id DESC LIMIT 1
                """.trimIndent(),
                arrayOf(entityType, entitySyncId),
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    lastMicros = cursor.getLong(0)
                }
            }
            val nowMicros = nowMillis * 1000L
            val writeMicros = if (nowMicros > lastMicros) nowMicros else lastMicros + 1L

            val changeValues = ContentValues().apply {
                put("entity_type", entityType)
                put("entity_id", entityId)
                put("entity_sync_id", entitySyncId)
                put("ledger_id", ledgerId)
                put("action", "create")
                put("operation_id", UUID.randomUUID().toString())
                put("write_micros", writeMicros)
                put("created_at", nowSeconds)
            }
            db.insert("local_changes", null, changeValues)
        } catch (t: Throwable) {
            logWarn("failed to record local_changes for syncId=$entitySyncId: ${t.message}")
        }
    }

    private fun logInfo(message: String) {
        if (!CaptureEventBus.testModeEnabled) return
        try {
            Log.i(SlidingWindowCaptureBus.TAG, "[PERSIST][SQLITE] $message")
        } catch (_: RuntimeException) {
            // Allow JVM unit tests.
        }
    }

    private fun logWarn(message: String) {
        if (!CaptureEventBus.testModeEnabled) return
        try {
            Log.w(SlidingWindowCaptureBus.TAG, "[PERSIST][SQLITE] $message")
        } catch (_: RuntimeException) {
            // Allow JVM unit tests.
        }
    }

    companion object {
        const val DB_FILE_NAME = "beecount.sqlite"
        const val FLUTTER_PREFS_NAME = "FlutterSharedPreferences"
        const val AUTO_CAPTURE_PREFS_NAME = "beecount_auto_capture_prefs"
        const val KEY_CURRENT_LEDGER_ID = "flutter.current_ledger_id"
        const val KEY_HAS_PENDING_NATIVE_WRITES = "flutter.has_pending_native_writes"
        const val KEY_ACCOUNT_FEATURE_ENABLED = "flutter.account_feature_enabled"
        const val KEY_DEFAULT_EXPENSE_ACCOUNT_ID = "flutter.default_expense_account_id"
        const val KEY_DEFAULT_INCOME_ACCOUNT_ID = "flutter.default_income_account_id"
        const val KEY_TRACKS_CLOUD_CHANGES = "tracks_cloud_changes"
        const val DEDUP_WINDOW_SECONDS = 10L
        private const val AMOUNT_EPSILON = 0.0001
        private val FOUR_DIGITS_REGEX = Regex("(?:尾号|[（(]|^|\\D)(\\d{4})(?:[)）]|\\D|$)")

        private val ACCOUNT_ALIAS_MAP = mapOf(
            "微信" to listOf("微信", "wechat"),
            "wechat" to listOf("微信", "wechat"),
            "微信支付" to listOf("微信", "wechat"),
            "微信钱包" to listOf("微信", "wechat"),
            "零钱" to listOf("微信", "wechat"),
            "零钱通" to listOf("微信", "wechat"),
            "支付宝" to listOf("支付宝", "alipay"),
            "支付寶" to listOf("支付宝", "支付寶", "alipay"),
            "alipay" to listOf("支付宝", "支付寶", "alipay"),
            "余额宝" to listOf("支付宝", "alipay"),
            "花呗" to listOf("支付宝", "alipay", "花呗"),
            "花唄" to listOf("支付宝", "alipay", "花呗", "花唄"),
            "huabei" to listOf("支付宝", "alipay", "花呗", "huabei"),
            "云闪付" to listOf("云闪付", "雲閃付", "银联", "unionpay"),
            "雲閃付" to listOf("云闪付", "雲閃付", "银联", "unionpay"),
            "unionpay" to listOf("云闪付", "雲閃付", "银联", "unionpay"),
            "现金" to listOf("现金", "現金", "cash"),
            "現金" to listOf("现金", "現金", "cash"),
            "cash" to listOf("现金", "現金", "cash"),
            "银行卡" to listOf("银行卡", "銀行卡", "bank card", "debit_card"),
            "銀行卡" to listOf("银行卡", "銀行卡", "bank card", "debit_card"),
            "bank card" to listOf("银行卡", "銀行卡", "bank card", "debit_card"),
        )

        internal fun readLongPref(prefs: SharedPreferences, key: String): Long? {
            return when (val raw = prefs.all[key]) {
                is Number -> raw.toLong()
                is String -> raw.trim().toLongOrNull()
                else -> null
            }
        }

        internal fun readBooleanPref(
            prefs: SharedPreferences,
            key: String,
            defaultValue: Boolean,
        ): Boolean {
            return when (val raw = prefs.all[key]) {
                is Boolean -> raw
                is Number -> raw.toInt() != 0
                is String -> raw.trim().equals("true", ignoreCase = true)
                else -> defaultValue
            }
        }

        internal fun matchAccountByHint(
            accounts: List<AccountRow>,
            hint: String,
        ): AccountRow? {
            if (accounts.isEmpty()) return null
            val target = hint.trim().lowercase(Locale.ROOT)
            if (target.isEmpty()) return null

            accounts.firstOrNull { it.name.trim().lowercase(Locale.ROOT) == target }
                ?.let { return it }

            val suffix = FOUR_DIGITS_REGEX.find(hint)?.groupValues?.getOrNull(1)
            if (suffix != null) {
                val tailMatches = accounts.filter { it.cardLastFour?.trim() == suffix }
                if (tailMatches.isNotEmpty()) {
                    tailMatches.firstOrNull { acc ->
                        val bank = acc.bankName?.trim()?.lowercase(Locale.ROOT).orEmpty()
                        val name = acc.name.trim().lowercase(Locale.ROOT)
                        (bank.isNotEmpty() && target.contains(bank)) ||
                            (name.isNotEmpty() && target.contains(name))
                    }?.let { return it }
                    return tailMatches.first()
                }
            }

            accounts.firstOrNull { acc ->
                val name = acc.name.trim().lowercase(Locale.ROOT)
                val bank = acc.bankName?.trim()?.lowercase(Locale.ROOT).orEmpty()
                (name.isNotEmpty() && (name.contains(target) || target.contains(name))) ||
                    (bank.isNotEmpty() && (target.contains(bank) || bank.contains(target)))
            }?.let { return it }

            val aliases = ACCOUNT_ALIAS_MAP.entries
                .firstOrNull { target.contains(it.key) }
                ?.value
                .orEmpty()
            for (alias in aliases) {
                accounts.firstOrNull { acc ->
                    acc.name.lowercase(Locale.ROOT).contains(alias) ||
                        acc.type.lowercase(Locale.ROOT).contains(alias)
                }?.let { return it }
            }

            if (target.contains("信用卡") || target.contains("credit card")) {
                accounts.firstOrNull { it.type.equals("credit_card", ignoreCase = true) }
                    ?.let { return it }
            }
            if (target.contains("储蓄卡") || target.contains("儲蓄卡") || target.contains("借记卡") || target.contains("debit card")) {
                accounts.firstOrNull { it.type.equals("debit_card", ignoreCase = true) }
                    ?.let { return it }
            }
            return null
        }
    }
}
