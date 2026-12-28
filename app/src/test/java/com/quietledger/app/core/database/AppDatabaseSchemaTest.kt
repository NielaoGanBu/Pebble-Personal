package com.quietledger.app.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Room schema v1 与种子数据契约验证（补齐工程债 P17 基线核验）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppDatabaseSchemaTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun testSchemaVersionAndTablesAndSeedData() {
        val sqlite = db.openHelper.readableDatabase
        assertEquals(11, sqlite.version)

        val tables = mutableSetOf<String>()
        sqlite.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
            while (cursor.moveToNext()) tables += cursor.getString(0)
        }
        val required = setOf(
            "categories",
            "accounts",
            "transactions",
            "pending_signals",
            "raw_capture_events",
            "merchant_memory",
            "aa_receivables",
            "budget_configs",
            "merchant_budgets",
            "sync_reviews",
        )
        assertTrue("缺少必需表: ${required - tables}", tables.containsAll(required))

        val seededAccounts = kotlinx.coroutines.runBlocking { db.accountDao().getAll() }
        val seededCategories = kotlinx.coroutines.runBlocking { db.accountDao().getCategories() }
        assertEquals(SeedData.accounts().size, seededAccounts.size)
        assertEquals(SeedData.categories().size, seededCategories.size)
    }

    @Test
    fun testMigration1To2AddsMergedRolesMaskWithDefaultZero() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val dbName = "migration_1_2_test.db"
        ctx.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS transactions (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                type TEXT NOT NULL,
                                amount_cents INTEGER NOT NULL,
                                effective_amount_cents INTEGER NOT NULL,
                                account_id INTEGER NOT NULL,
                                target_account_id INTEGER,
                                order_id TEXT,
                                merchant_raw TEXT NOT NULL,
                                merchant_normalized TEXT NOT NULL,
                                item_title TEXT NOT NULL,
                                category_id TEXT NOT NULL,
                                classify_tier TEXT NOT NULL,
                                is_first_seen INTEGER NOT NULL,
                                review_status TEXT NOT NULL,
                                enrichment_state TEXT NOT NULL,
                                refund_of_tx_id INTEGER,
                                aa_receivable_id INTEGER,
                                dedup_hash TEXT NOT NULL,
                                occurred_at INTEGER NOT NULL,
                                created_at INTEGER NOT NULL
                            )
                            """.trimIndent(),
                        )
                        db.execSQL(
                            """
                            INSERT INTO transactions (
                                type, amount_cents, effective_amount_cents, account_id, target_account_id,
                                order_id, merchant_raw, merchant_normalized, item_title, category_id,
                                classify_tier, is_first_seen, review_status, enrichment_state,
                                refund_of_tx_id, aa_receivable_id, dedup_hash, occurred_at, created_at
                            ) VALUES (
                                'EXPENSE', 1500, 1500, 1, NULL, NULL, '瑞幸咖啡', '瑞幸咖啡', '瑞幸咖啡',
                                'food_dining', 'TIER2_RULE', 0, 'AUTO_CONFIRMED', 'RAW',
                                NULL, NULL, 'hash_v1_row', 1700000000000, 1700000000000
                            )
                            """.trimIndent(),
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build(),
        )
        val v1Db = helper.writableDatabase
        AppDatabase.MIGRATION_1_2.migrate(v1Db)
        v1Db.query("SELECT merchant_raw, merged_roles_mask FROM transactions WHERE dedup_hash = 'hash_v1_row'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("瑞幸咖啡", c.getString(0))
            assertEquals(0, c.getInt(1))
        }
        v1Db.close()
        ctx.deleteDatabase(dbName)
    }

    @Test
    fun testMigration2To3AddsAaHeadcountWithDefaultTwo() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val dbName = "migration_2_3_test.db"
        ctx.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS aa_receivables (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                origin_tx_id INTEGER NOT NULL,
                                total_paid_cents INTEGER NOT NULL,
                                self_share_cents INTEGER NOT NULL,
                                remaining_cents INTEGER NOT NULL,
                                note TEXT NOT NULL,
                                status TEXT NOT NULL,
                                created_at INTEGER NOT NULL
                            )
                            """.trimIndent(),
                        )
                        db.execSQL(
                            """
                            INSERT INTO aa_receivables (
                                origin_tx_id, total_paid_cents, self_share_cents, remaining_cents,
                                note, status, created_at
                            ) VALUES (1, 10000, 5000, 5000, '', 'OPEN', 1700000000000)
                            """.trimIndent(),
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build(),
        )
        val v2Db = helper.writableDatabase
        AppDatabase.MIGRATION_2_3.migrate(v2Db)
        v2Db.query("SELECT total_paid_cents, headcount FROM aa_receivables WHERE origin_tx_id = 1").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(10000L, c.getLong(0))
            assertEquals(2, c.getInt(1))
        }
        v2Db.close()
        ctx.deleteDatabase(dbName)
    }

    @Test
    fun testMigration4To5AddsExcludeFromStatsWithDefaultZero() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val dbName = "migration_4_5_test.db"
        ctx.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS transactions (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                type TEXT NOT NULL,
                                amount_cents INTEGER NOT NULL,
                                effective_amount_cents INTEGER NOT NULL,
                                account_id INTEGER NOT NULL,
                                target_account_id INTEGER,
                                order_id TEXT,
                                merchant_raw TEXT NOT NULL,
                                merchant_normalized TEXT NOT NULL,
                                item_title TEXT NOT NULL,
                                category_id TEXT NOT NULL,
                                classify_tier TEXT NOT NULL,
                                is_first_seen INTEGER NOT NULL,
                                review_status TEXT NOT NULL,
                                enrichment_state TEXT NOT NULL,
                                refund_of_tx_id INTEGER,
                                aa_receivable_id INTEGER,
                                dedup_hash TEXT NOT NULL,
                                occurred_at INTEGER NOT NULL,
                                created_at INTEGER NOT NULL,
                                merged_roles_mask INTEGER NOT NULL DEFAULT 0,
                                exclude_from_budget INTEGER NOT NULL DEFAULT 0
                            )
                            """.trimIndent(),
                        )
                        db.execSQL(
                            "INSERT INTO transactions (type, amount_cents, effective_amount_cents, account_id, merchant_raw, merchant_normalized, item_title, category_id, classify_tier, is_first_seen, review_status, enrichment_state, dedup_hash, occurred_at, created_at) " +
                                "VALUES ('EXPENSE', 2500, 2500, 1, '午饭', '午饭', '午饭', 'dining', 'TIER2_RULE', 0, 'AUTO_CONFIRMED', 'RAW', 'h_v4', 1700000000000, 1700000000000)",
                        )
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        val v4Db = helper.writableDatabase
        AppDatabase.MIGRATION_4_5.migrate(v4Db)
        v4Db.query("SELECT amount_cents, exclude_from_stats FROM transactions WHERE dedup_hash = 'h_v4'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(2500L, c.getLong(0))
            assertEquals(0, c.getInt(1))
        }
        v4Db.close()
        ctx.deleteDatabase(dbName)
    }

    @Test
    fun testMigration5To6AddsDisplayAliasAndRawSampleWithDefaultEmpty() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val dbName = "migration_5_6_test.db"
        ctx.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS merchant_memory (
                                merchant_normalized TEXT PRIMARY KEY NOT NULL,
                                category_id TEXT NOT NULL,
                                hit_count INTEGER NOT NULL,
                                last_used_at INTEGER NOT NULL
                            )
                            """.trimIndent(),
                        )
                        db.execSQL(
                            "INSERT INTO merchant_memory (merchant_normalized, category_id, hit_count, last_used_at) " +
                                "VALUES ('星河食堂甲窗口', 'dining', 3, 1700000000000)",
                        )
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        val v5Db = helper.writableDatabase
        AppDatabase.MIGRATION_5_6.migrate(v5Db)
        v5Db.query("SELECT category_id, hit_count, display_alias, raw_sample FROM merchant_memory WHERE merchant_normalized = '星河食堂甲窗口'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("dining", c.getString(0))
            assertEquals(3, c.getInt(1))
            assertEquals("", c.getString(2))
            assertEquals("", c.getString(3))
        }
        v5Db.close()
        ctx.deleteDatabase(dbName)
    }

    @Test
    fun testMigration6To7SplitsSameMerchantAcrossAccountAndTypeAndKeepsFallback() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val dbName = "migration_6_7_test.db"
        ctx.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(6) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS categories (id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, icon TEXT NOT NULL, sort_order INTEGER NOT NULL, is_built_in INTEGER NOT NULL)",
                        )
                        db.execSQL("INSERT INTO categories VALUES ('dining', '餐饮', 'fork', 1, 1)")
                        db.execSQL("INSERT INTO categories VALUES ('shopping', '网购', 'bag', 2, 1)")
                        db.execSQL("INSERT INTO categories VALUES ('social_transfer', '转账', 'swap', 3, 1)")
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS transactions (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                type TEXT NOT NULL,
                                amount_cents INTEGER NOT NULL,
                                effective_amount_cents INTEGER NOT NULL,
                                account_id INTEGER NOT NULL,
                                target_account_id INTEGER,
                                order_id TEXT,
                                merchant_raw TEXT NOT NULL,
                                merchant_normalized TEXT NOT NULL,
                                item_title TEXT NOT NULL,
                                category_id TEXT NOT NULL,
                                classify_tier TEXT NOT NULL,
                                is_first_seen INTEGER NOT NULL,
                                review_status TEXT NOT NULL,
                                enrichment_state TEXT NOT NULL,
                                refund_of_tx_id INTEGER,
                                aa_receivable_id INTEGER,
                                dedup_hash TEXT NOT NULL,
                                occurred_at INTEGER NOT NULL,
                                created_at INTEGER NOT NULL,
                                merged_roles_mask INTEGER NOT NULL DEFAULT 0,
                                exclude_from_budget INTEGER NOT NULL DEFAULT 0,
                                exclude_from_stats INTEGER NOT NULL DEFAULT 0
                            )
                            """.trimIndent(),
                        )
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS merchant_memory (
                                merchant_normalized TEXT PRIMARY KEY NOT NULL,
                                category_id TEXT NOT NULL,
                                hit_count INTEGER NOT NULL,
                                last_used_at INTEGER NOT NULL,
                                display_alias TEXT NOT NULL DEFAULT '',
                                raw_sample TEXT NOT NULL DEFAULT '',
                                FOREIGN KEY(category_id) REFERENCES categories(id) ON UPDATE NO ACTION ON DELETE RESTRICT
                            )
                            """.trimIndent(),
                        )
                        db.execSQL(
                            "INSERT INTO merchant_memory VALUES ('东北大学', 'dining', 3, 1700000000000, '东大', '东北大学')",
                        )
                        db.execSQL(
                            "INSERT INTO merchant_memory VALUES ('未匹配老店', 'shopping', 2, 1700000000000, '老店别名', '未匹配老店')",
                        )
                        // 同商户在 account_id=1 EXPENSE 两笔、account_id=2 TRANSFER 一笔、account_id=3 IGNORED 一笔
                        db.execSQL(
                            "INSERT INTO transactions (type, amount_cents, effective_amount_cents, account_id, merchant_raw, merchant_normalized, item_title, category_id, classify_tier, is_first_seen, review_status, enrichment_state, dedup_hash, occurred_at, created_at) " +
                                "VALUES ('EXPENSE', 1200, 1200, 1, '东北大学', '东北大学', '东大', 'dining', 'TIER1_MEMORY', 0, 'USER_CONFIRMED', 'ENRICHED', 'h1', 1700000001000, 1700000001000)",
                        )
                        db.execSQL(
                            "INSERT INTO transactions (type, amount_cents, effective_amount_cents, account_id, merchant_raw, merchant_normalized, item_title, category_id, classify_tier, is_first_seen, review_status, enrichment_state, dedup_hash, occurred_at, created_at) " +
                                "VALUES ('EXPENSE', 1500, 1500, 1, '东北大学', '东北大学', '东大', 'dining', 'TIER1_MEMORY', 0, 'AUTO_CONFIRMED', 'ENRICHED', 'h2', 1700000003000, 1700000003000)",
                        )
                        db.execSQL(
                            "INSERT INTO transactions (type, amount_cents, effective_amount_cents, account_id, target_account_id, merchant_raw, merchant_normalized, item_title, category_id, classify_tier, is_first_seen, review_status, enrichment_state, dedup_hash, occurred_at, created_at) " +
                                "VALUES ('TRANSFER', 10000, 0, 2, 4, '东北大学', '东北大学', '东大', 'social_transfer', 'TIER2_RULE', 0, 'AUTO_CONFIRMED', 'ENRICHED', 'h3', 1700000005000, 1700000005000)",
                        )
                        db.execSQL(
                            "INSERT INTO transactions (type, amount_cents, effective_amount_cents, account_id, merchant_raw, merchant_normalized, item_title, category_id, classify_tier, is_first_seen, review_status, enrichment_state, dedup_hash, occurred_at, created_at) " +
                                "VALUES ('INCOME', 500, 500, 3, '东北大学', '东北大学', '东大', 'dining', 'TIER1_MEMORY', 0, 'IGNORED', 'ENRICHED', 'h4', 1700000006000, 1700000006000)",
                        )
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        val v6Db = helper.writableDatabase
        AppDatabase.MIGRATION_6_7.migrate(v6Db)

        v6Db.query(
            "SELECT category_id, hit_count, last_used_at, display_alias, raw_sample FROM merchant_memory " +
                "WHERE merchant_normalized = '东北大学' AND account_id = 1 AND tx_type = 'EXPENSE'",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("dining", c.getString(0))
            assertEquals(2, c.getInt(1))
            assertEquals(1700000003000L, c.getLong(2))
            assertEquals("东大", c.getString(3))
            assertEquals("东北大学", c.getString(4))
        }
        v6Db.query(
            "SELECT category_id, hit_count, last_used_at, display_alias, raw_sample FROM merchant_memory " +
                "WHERE merchant_normalized = '东北大学' AND account_id = 2 AND tx_type = 'TRANSFER'",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("social_transfer", c.getString(0))
            assertEquals(1, c.getInt(1))
            assertEquals(1700000005000L, c.getLong(2))
            assertEquals("东大", c.getString(3))
            assertEquals("东北大学", c.getString(4))
        }
        v6Db.query(
            "SELECT COUNT(*) FROM merchant_memory WHERE merchant_normalized = '东北大学' AND ((account_id = 3 AND tx_type = 'INCOME') OR (account_id = 0 AND tx_type = ''))",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
        v6Db.query(
            "SELECT category_id, hit_count, display_alias, raw_sample FROM merchant_memory " +
                "WHERE merchant_normalized = '未匹配老店' AND account_id = 0 AND tx_type = ''",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("shopping", c.getString(0))
            assertEquals(2, c.getInt(1))
            assertEquals("老店别名", c.getString(2))
            assertEquals("未匹配老店", c.getString(3))
        }
        v6Db.close()
        ctx.deleteDatabase(dbName)
    }
}
