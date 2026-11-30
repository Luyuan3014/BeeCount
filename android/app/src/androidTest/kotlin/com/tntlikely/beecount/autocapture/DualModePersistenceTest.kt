package com.tntlikely.beecount.autocapture

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tntlikely.beecount.autocapture.capture.CaptureEventBus
import com.tntlikely.beecount.autocapture.capture.SlidingWindowCaptureBus
import com.tntlikely.beecount.autocapture.overlay.AutoRecordOverlayManager
import com.tntlikely.beecount.autocapture.overlay.OverlayPresentationHelper
import com.tntlikely.beecount.autocapture.parser.ParsedTransaction
import com.tntlikely.beecount.autocapture.storage.NativeSqliteFallbackWriter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class DualModePersistenceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val appContext: Context = instrumentation.targetContext

    private lateinit var tempDbFile: File
    private lateinit var testFlutterPrefsName: String
    private lateinit var testAutoPrefsName: String
    private var savedAutoPrefs: Map<String, *>? = null

    @Before
    fun setUp() {
        CaptureEventBus.configureTestMode(appContext)
        AutoCaptureManager.init(appContext)
        AutoCaptureManager.detachFlutterEngine()
        tempDbFile = File(appContext.cacheDir, "beecount_phase4_test.sqlite")
        if (tempDbFile.exists()) tempDbFile.delete()
        testFlutterPrefsName = "test_flutter_prefs_phase4"
        testAutoPrefsName = "test_auto_prefs_phase4"
        appContext.getSharedPreferences(testFlutterPrefsName, Context.MODE_PRIVATE).edit().clear().commit()
        appContext.getSharedPreferences(testAutoPrefsName, Context.MODE_PRIVATE).edit().clear().commit()
        savedAutoPrefs = appContext.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE).all.toMap()
        createSchemaV37TestDatabase(tempDbFile)
    }

    @After
    fun tearDown() {
        AutoCaptureManager.detachFlutterEngine()
        if (tempDbFile.exists()) tempDbFile.delete()
        appContext.getSharedPreferences(testFlutterPrefsName, Context.MODE_PRIVATE).edit().clear().commit()
        appContext.getSharedPreferences(testAutoPrefsName, Context.MODE_PRIVATE).edit().clear().commit()
        val realAutoPrefs = appContext.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        val editor = realAutoPrefs.edit().clear()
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
    fun nativeSqliteFallbackInsertsSchemaCompliantRowMarksDirtyFlagAndDeduplicates() {
        val flutterPrefs = appContext.getSharedPreferences(testFlutterPrefsName, Context.MODE_PRIVATE)
        val autoPrefs = appContext.getSharedPreferences(testAutoPrefsName, Context.MODE_PRIVATE)

        // Flutter's shared_preferences_android stores ints via putLong!
        flutterPrefs.edit()
            .putLong(NativeSqliteFallbackWriter.KEY_CURRENT_LEDGER_ID, 2L)
            .putBoolean(NativeSqliteFallbackWriter.KEY_ACCOUNT_FEATURE_ENABLED, true)
            .putLong(NativeSqliteFallbackWriter.KEY_DEFAULT_EXPENSE_ACCOUNT_ID, 10L)
            .commit()
        autoPrefs.edit()
            .putBoolean(NativeSqliteFallbackWriter.KEY_TRACKS_CLOUD_CHANGES, true)
            .commit()

        var fakeNowMs = 1_796_000_000_000L
        val writer = NativeSqliteFallbackWriter(
            context = appContext,
            dbFileProvider = { tempDbFile },
            flutterPrefsProvider = { flutterPrefs },
            autoCapturePrefsProvider = { autoPrefs },
            clockMillis = { fakeNowMs },
        )

        val tx1 = ParsedTransaction(
            type = ParsedTransaction.TYPE_EXPENSE,
            amount = 18.50,
            merchant = "瑞幸咖啡",
            accountHint = "招商银行信用卡(6688)",
            categoryHint = "餐饮",
            note = "瑞幸咖啡",
            confidence = 0.9f,
        )
        assertTrue(writer.insertTransaction(tx1))
        assertTrue(flutterPrefs.getBoolean(NativeSqliteFallbackWriter.KEY_HAS_PENDING_NATIVE_WRITES, false))

        // Duplicate within 10s must not insert a second row.
        fakeNowMs += 5_000L
        assertTrue(writer.insertTransaction(tx1))

        // After 11s, same amount + note is accepted as a new transaction, falling back to default account.
        fakeNowMs += 11_000L
        assertTrue(
            writer.insertTransaction(
                tx1.copy(accountHint = ""),
            ),
        )

        val db = SQLiteDatabase.openDatabase(tempDbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            db.rawQuery(
                """
                SELECT ledger_id, type, amount, category_id, account_id, happened_at, note,
                       sync_id, exclude_from_stats, exclude_from_budget, currency_code, native_amount
                FROM transactions ORDER BY id ASC
                """.trimIndent(),
                null,
            ).use { c ->
                assertEquals(2, c.count)

                assertTrue(c.moveToFirst())
                assertEquals(2L, c.getLong(0))
                assertEquals("expense", c.getString(1))
                assertEquals(18.50, c.getDouble(2), 0.0001)
                // Parent "餐饮"(id=1) has leaf child "咖啡"(id=2), so leaf id=2 must be selected.
                assertEquals(2L, c.getLong(3))
                // Matched招商银行 cardLastFour 6688 (id=11), ignoring hidden account id=12.
                assertEquals(11L, c.getLong(4))
                assertEquals(1_796_000_000L, c.getLong(5))
                assertEquals("瑞幸咖啡", c.getString(6))
                assertNotNull(c.getString(7))
                assertTrue(c.getString(7).isNotEmpty())
                assertEquals(0, c.getInt(8))
                assertEquals(0, c.getInt(9))
                assertEquals("CNY", c.getString(10))
                assertEquals(18.50, c.getDouble(11), 0.0001)

                assertTrue(c.moveToNext())
                // Empty accountHint fell back to default_expense_account_id=10 ("微信零钱").
                assertEquals(10L, c.getLong(4))
                assertEquals(1_796_000_016L, c.getLong(5))
            }

            db.rawQuery("SELECT entity_type, action, ledger_id FROM local_changes", null).use { lc ->
                assertEquals(2, lc.count)
                assertTrue(lc.moveToFirst())
                assertEquals("transaction", lc.getString(0))
                assertEquals("create", lc.getString(1))
                assertEquals(2L, lc.getLong(2))
            }
        } finally {
            db.close()
        }
        Log.i(SlidingWindowCaptureBus.TAG, "[GATE4-TEST] verified NativeSqliteFallbackWriter schema v37 & dedup")
    }

    @Test
    fun missingDatabaseFailsGracefullyWithoutCreatingEmptyFile() {
        val missing = File(appContext.cacheDir, "nonexistent_phase4.sqlite")
        if (missing.exists()) missing.delete()
        val flutterPrefs = appContext.getSharedPreferences(testFlutterPrefsName, Context.MODE_PRIVATE)
        val autoPrefs = appContext.getSharedPreferences(testAutoPrefsName, Context.MODE_PRIVATE)

        val writer = NativeSqliteFallbackWriter(
            context = appContext,
            dbFileProvider = { missing },
            flutterPrefsProvider = { flutterPrefs },
            autoCapturePrefsProvider = { autoPrefs },
            clockMillis = { 1_796_000_000_000L },
        )

        assertFalse(
            writer.insertTransaction(
                ParsedTransaction(amount = 12.0, merchant = "便利店"),
            ),
        )
        assertFalse(missing.exists())
        assertFalse(flutterPrefs.getBoolean(NativeSqliteFallbackWriter.KEY_HAS_PENDING_NATIVE_WRITES, false))
    }

    @Test
    fun cacheMetadataSnapshotSyncsIntoOverlayPreferences() {
        val saved = AutoCaptureManager.cacheMetadataSnapshot(
            appContext,
            mapOf(
                "ledgerId" to 1,
                "expenseCategories" to listOf("咖啡", "午餐", "交通"),
                "incomeCategories" to listOf("工资", "报销"),
                "accounts" to listOf("招商信用卡", "微信零钱"),
                "tags" to listOf("瑞幸", "出差"),
                "autoTagsEnabled" to false,
                "tracksCloudChanges" to true,
            ),
        )
        assertTrue(saved)

        val prefs = appContext.getSharedPreferences(AutoRecordOverlayManager.PREFS_NAME, Context.MODE_PRIVATE)
        val expenseCats = OverlayPresentationHelper.parseCachedList(
            prefs.getString(AutoRecordOverlayManager.KEY_EXPENSE_CATEGORIES, null),
        )
        val incomeCats = OverlayPresentationHelper.parseCachedList(
            prefs.getString(AutoRecordOverlayManager.KEY_INCOME_CATEGORIES, null),
        )
        val accounts = OverlayPresentationHelper.parseCachedList(
            prefs.getString(AutoRecordOverlayManager.KEY_ACCOUNTS, null),
        )
        val tags = OverlayPresentationHelper.parseCachedList(
            prefs.getString(AutoRecordOverlayManager.KEY_TAGS, null),
        )
        assertEquals(listOf("咖啡", "午餐", "交通"), expenseCats)
        assertEquals(listOf("工资", "报销"), incomeCats)
        assertEquals(listOf("招商信用卡", "微信零钱"), accounts)
        assertEquals(listOf("瑞幸", "出差"), tags)
        assertFalse(AutoCaptureSettings.isAutoTagsEnabled(appContext))
        assertTrue(prefs.getBoolean(NativeSqliteFallbackWriter.KEY_TRACKS_CLOUD_CHANGES, false))
    }

    @Test
    fun asyncPersistencePipelineCompletesOffMainThreadWhenEngineDetached() {
        val latch = CountDownLatch(1)
        val persistedRef = AtomicReference<Boolean?>(null)
        val flutterPrefs = appContext.getSharedPreferences(testFlutterPrefsName, Context.MODE_PRIVATE)
        val autoPrefs = appContext.getSharedPreferences(testAutoPrefsName, Context.MODE_PRIVATE)

        val writer = NativeSqliteFallbackWriter(
            context = appContext,
            dbFileProvider = { tempDbFile },
            flutterPrefsProvider = { flutterPrefs },
            autoCapturePrefsProvider = { autoPrefs },
            clockMillis = { 1_796_000_100_000L },
        )

        AutoCaptureManager.persistTransactionAsync(
            transaction = ParsedTransaction(
                type = ParsedTransaction.TYPE_INCOME,
                amount = 88.0,
                merchant = "退款",
                categoryHint = "退款",
                accountHint = "微信",
                note = "美团退款",
            ),
            fallbackInvoker = { tx -> writer.insertTransaction(tx) },
        ) { ok ->
            persistedRef.set(ok)
            latch.countDown()
        }

        assertTrue(latch.await(3, TimeUnit.SECONDS))
        assertEquals(true, persistedRef.get())
        assertTrue(flutterPrefs.getBoolean(NativeSqliteFallbackWriter.KEY_HAS_PENDING_NATIVE_WRITES, false))
        Log.i(SlidingWindowCaptureBus.TAG, "[GATE4-TEST] verified async background persistence")
    }

    @Test
    fun nativeSqliteFallbackPersistsTransferToAccountCurrencyGuardAndTags() {
        val flutterPrefs = appContext.getSharedPreferences(testFlutterPrefsName, Context.MODE_PRIVATE)
        val autoPrefs = appContext.getSharedPreferences(testAutoPrefsName, Context.MODE_PRIVATE)
        flutterPrefs.edit()
            .putLong(NativeSqliteFallbackWriter.KEY_CURRENT_LEDGER_ID, 2L)
            .putBoolean(NativeSqliteFallbackWriter.KEY_ACCOUNT_FEATURE_ENABLED, true)
            .commit()
        autoPrefs.edit()
            .putBoolean(NativeSqliteFallbackWriter.KEY_TRACKS_CLOUD_CHANGES, true)
            .commit()

        val writer = NativeSqliteFallbackWriter(
            context = appContext,
            dbFileProvider = { tempDbFile },
            flutterPrefsProvider = { flutterPrefs },
            autoCapturePrefsProvider = { autoPrefs },
            clockMillis = { 1_796_000_100_000L },
        )

        assertTrue(
            writer.insertTransaction(
                ParsedTransaction(
                    type = ParsedTransaction.TYPE_TRANSFER,
                    amount = 500.0,
                    merchant = "微信 → 招行(6688)",
                    accountHint = "微信零钱",
                    toAccountHint = "招商银行信用卡(6688)",
                    categoryHint = ParsedTransaction.TRANSFER_CATEGORY,
                    note = "零钱还款",
                    tags = listOf("周转", "还款"),
                ),
            ),
        )
        // Cross-currency target (USD) must not bind onto CNY transfer.
        assertTrue(
            writer.insertTransaction(
                ParsedTransaction(
                    type = ParsedTransaction.TYPE_TRANSFER,
                    amount = 100.0,
                    merchant = "跨币种测试",
                    accountHint = "微信零钱",
                    toAccountHint = "美元卡",
                    categoryHint = ParsedTransaction.TRANSFER_CATEGORY,
                    note = "跨币种拦截",
                ),
            ),
        )

        val db = SQLiteDatabase.openDatabase(tempDbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            db.rawQuery(
                "SELECT id, type, category_id, account_id, to_account_id FROM transactions ORDER BY id ASC",
                null,
            ).use { c ->
                assertEquals(2, c.count)
                assertTrue(c.moveToFirst())
                val firstTxId = c.getLong(0)
                assertEquals("transfer", c.getString(1))
                assertEquals(5L, c.getLong(2))
                assertEquals(10L, c.getLong(3))
                assertEquals(11L, c.getLong(4))

                db.rawQuery(
                    "SELECT t.name FROM transaction_tags tt INNER JOIN tags t ON t.id = tt.tag_id WHERE tt.transaction_id = ? ORDER BY t.id ASC",
                    arrayOf(firstTxId.toString()),
                ).use { tc ->
                    assertEquals(2, tc.count)
                    assertTrue(tc.moveToFirst())
                    assertEquals("周转", tc.getString(0))
                    assertTrue(tc.moveToNext())
                    assertEquals("还款", tc.getString(0))
                }

                assertTrue(c.moveToNext())
                assertEquals(10L, c.getLong(3))
                assertTrue(c.isNull(4))
            }

            db.rawQuery(
                "SELECT entity_type, ledger_id FROM local_changes WHERE entity_type = 'tag' ORDER BY id ASC",
                null,
            ).use { lc ->
                assertEquals(2, lc.count)
                while (lc.moveToNext()) {
                    assertEquals(0L, lc.getLong(1))
                }
            }
        } finally {
            db.close()
        }
    }

    private fun createSchemaV37TestDatabase(dbFile: File) {
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            db.execSQL(
                """
                CREATE TABLE ledgers (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL,
                    currency TEXT NOT NULL DEFAULT 'CNY',
                    type TEXT NOT NULL DEFAULT 'personal',
                    created_at INTEGER NOT NULL DEFAULT 0,
                    sync_id TEXT,
                    my_role TEXT NOT NULL DEFAULT 'owner',
                    member_count INTEGER NOT NULL DEFAULT 1,
                    is_shared INTEGER NOT NULL DEFAULT 0,
                    owner_user_id TEXT,
                    month_start_day INTEGER NOT NULL DEFAULT 1
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE accounts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    ledger_id INTEGER NOT NULL,
                    name TEXT NOT NULL,
                    type TEXT NOT NULL DEFAULT 'cash',
                    currency TEXT NOT NULL DEFAULT 'CNY',
                    initial_balance REAL NOT NULL DEFAULT 0.0,
                    created_at INTEGER,
                    updated_at INTEGER,
                    sort_order INTEGER NOT NULL DEFAULT 0,
                    credit_limit REAL,
                    billing_day INTEGER,
                    payment_due_day INTEGER,
                    bank_name TEXT,
                    card_last_four TEXT,
                    note TEXT,
                    sync_id TEXT,
                    hidden INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE categories (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    icon TEXT,
                    sort_order INTEGER NOT NULL DEFAULT 0,
                    parent_id INTEGER,
                    level INTEGER NOT NULL DEFAULT 1,
                    icon_type TEXT NOT NULL DEFAULT 'material',
                    custom_icon_path TEXT,
                    community_icon_id TEXT,
                    sync_id TEXT
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE transactions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    ledger_id INTEGER NOT NULL,
                    type TEXT NOT NULL,
                    amount REAL NOT NULL,
                    category_id INTEGER,
                    account_id INTEGER,
                    to_account_id INTEGER,
                    happened_at INTEGER NOT NULL DEFAULT 0,
                    note TEXT,
                    recurring_id INTEGER,
                    sync_id TEXT,
                    created_by_user_id TEXT,
                    last_edited_by_user_id TEXT,
                    category_sync_id_override TEXT,
                    account_sync_id_override TEXT,
                    to_account_sync_id_override TEXT,
                    tag_sync_ids_override TEXT,
                    exclude_from_stats INTEGER NOT NULL DEFAULT 0,
                    exclude_from_budget INTEGER NOT NULL DEFAULT 0,
                    currency_code TEXT,
                    native_amount REAL
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE local_changes (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    entity_type TEXT NOT NULL,
                    entity_id INTEGER NOT NULL,
                    entity_sync_id TEXT NOT NULL,
                    ledger_id INTEGER NOT NULL,
                    action TEXT NOT NULL,
                    payload_json TEXT,
                    operation_id TEXT,
                    write_micros INTEGER,
                    wire_json TEXT,
                    deferred_json TEXT,
                    confirmed_change_id INTEGER,
                    receipt_scope TEXT,
                    created_at INTEGER NOT NULL DEFAULT 0,
                    pushed_at INTEGER
                )
                """.trimIndent(),
            )
            db.execSQL("INSERT INTO ledgers (id, name, currency) VALUES (1, '默认账本', 'CNY')")
            db.execSQL("INSERT INTO ledgers (id, name, currency) VALUES (2, '日常账本', 'CNY')")

            db.execSQL("INSERT INTO categories (id, name, kind, sort_order, parent_id, level) VALUES (1, '餐饮', 'expense', 0, NULL, 1)")
            db.execSQL("INSERT INTO categories (id, name, kind, sort_order, parent_id, level) VALUES (2, '咖啡', 'expense', 1, 1, 2)")
            db.execSQL("INSERT INTO categories (id, name, kind, sort_order, parent_id, level) VALUES (3, '其他', 'expense', 2, NULL, 1)")
            db.execSQL("INSERT INTO categories (id, name, kind, sort_order, parent_id, level) VALUES (4, '退款', 'income', 0, NULL, 1)")

            db.execSQL("INSERT INTO accounts (id, ledger_id, name, type, currency, sort_order, hidden) VALUES (10, 2, '微信零钱', 'wechat', 'CNY', 0, 0)")
            db.execSQL("INSERT INTO accounts (id, ledger_id, name, type, currency, sort_order, bank_name, card_last_four, hidden) VALUES (11, 2, '招行信用卡', 'credit_card', 'CNY', 1, '招商银行', '6688', 0)")
            db.execSQL(
                """
                CREATE TABLE tags (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL,
                    color TEXT,
                    sort_order INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL DEFAULT 0,
                    sync_id TEXT
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE transaction_tags (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    transaction_id INTEGER NOT NULL,
                    tag_id INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL("INSERT INTO categories (id, name, kind, sort_order, parent_id, level) VALUES (5, '转账', 'transfer', -1, NULL, 1)")
            db.execSQL("INSERT INTO accounts (id, ledger_id, name, type, currency, sort_order, bank_name, card_last_four, hidden) VALUES (12, 2, '已停用招行卡', 'credit_card', 'CNY', 2, '招商银行', '6688', 1)")
            db.execSQL("INSERT INTO accounts (id, ledger_id, name, type, currency, sort_order, hidden) VALUES (13, 2, '美元卡', 'credit_card', 'USD', 3, 0)")
        } finally {
            db.close()
        }
    }
}
