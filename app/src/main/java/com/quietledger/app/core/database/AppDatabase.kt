package com.quietledger.app.core.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.quietledger.app.core.database.dao.AccountDao
import com.quietledger.app.core.database.dao.LedgerExtrasDao
import com.quietledger.app.core.database.dao.PendingSignalDao
import com.quietledger.app.core.database.dao.RawCaptureEventDao
import com.quietledger.app.core.database.dao.TransactionDao
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.database.entity.CategoryEntity
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.PendingSignalEntity
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.database.entity.MerchantBudgetEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity

/**
 * QuietLedger 本地库（SPEC §6，当前 version = 11）。**严禁** `fallbackToDestructiveMigration()`：
 * 记账数据是不可再生的隐私资产，任何结构变更都必须写显式 `Migration(from, to)` 并配套迁移测试。
 */
@Database(
    entities = [
        CategoryEntity::class,
        AccountEntity::class,
        TransactionEntity::class,
        PendingSignalEntity::class,
        RawCaptureEventEntity::class,
        MerchantMemoryEntity::class,
        AaReceivableEntity::class,
        BudgetConfigEntity::class,
        MerchantBudgetEntity::class,
        SyncReviewEntity::class,
    ],
    version = 11,
    exportSchema = true
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {

    abstract fun accountDao(): AccountDao
    abstract fun transactionDao(): TransactionDao
    abstract fun pendingSignalDao(): PendingSignalDao
    abstract fun rawCaptureEventDao(): RawCaptureEventDao
    abstract fun ledgerExtrasDao(): LedgerExtrasDao

    companion object {
        const val NAME = "quietledger.db"

        /** 微信、支付宝余额、花呗和内置分类，默认仅开启微信；只在 `onCreate` 触发，升级不会重灌。 */
        val SEED_CALLBACK: Callback = object : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                super.onCreate(db)
                seed(db)
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                super.onOpen(db)
                // 兼容老版本覆盖安装：增量补齐新增内置分类，避免外键约束拦截新分类 id。
                for (c in SeedData.categories()) {
                    db.execSQL(
                        "INSERT OR IGNORE INTO categories (id, name, icon, sort_order, is_built_in) VALUES (?, ?, ?, ?, ?)",
                        arrayOf<Any?>(c.id, c.name, c.icon, c.sortOrder, 1)
                    )
                }
                db.execSQL("UPDATE categories SET name = '转账' WHERE id = 'social_transfer' AND name = '人情/转账'")
            }
        }

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE transactions ADD COLUMN merged_roles_mask INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE aa_receivables ADD COLUMN headcount INTEGER NOT NULL DEFAULT 2",
                )
            }
        }

        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE transactions ADD COLUMN exclude_from_budget INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE transactions ADD COLUMN exclude_from_stats INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE merchant_memory ADD COLUMN display_alias TEXT NOT NULL DEFAULT ''",
                )
                db.execSQL(
                    "ALTER TABLE merchant_memory ADD COLUMN raw_sample TEXT NOT NULL DEFAULT ''",
                )
            }
        }

        val MIGRATION_6_7: Migration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS merchant_memory_new (
                        merchant_normalized TEXT NOT NULL,
                        category_id TEXT NOT NULL,
                        hit_count INTEGER NOT NULL,
                        last_used_at INTEGER NOT NULL,
                        display_alias TEXT NOT NULL DEFAULT '',
                        raw_sample TEXT NOT NULL DEFAULT '',
                        account_id INTEGER NOT NULL DEFAULT 0,
                        tx_type TEXT NOT NULL DEFAULT '',
                        PRIMARY KEY(merchant_normalized, account_id, tx_type),
                        FOREIGN KEY(category_id) REFERENCES categories(id) ON UPDATE NO ACTION ON DELETE RESTRICT
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT OR REPLACE INTO merchant_memory_new (
                        merchant_normalized, category_id, hit_count, last_used_at,
                        display_alias, raw_sample, account_id, tx_type
                    )
                    SELECT
                        m.merchant_normalized,
                        COALESCE(
                            (SELECT t2.category_id
                             FROM transactions t2
                             WHERE t2.merchant_normalized = m.merchant_normalized
                               AND t2.account_id = t.account_id
                               AND t2.type = t.type
                               AND t2.review_status != 'IGNORED'
                             ORDER BY t2.occurred_at DESC, t2.id DESC
                             LIMIT 1),
                            m.category_id
                        ),
                        COUNT(*),
                        MAX(t.occurred_at),
                        m.display_alias,
                        CASE WHEN m.raw_sample != '' THEN m.raw_sample ELSE MAX(t.merchant_raw) END,
                        t.account_id,
                        t.type
                    FROM merchant_memory m
                    INNER JOIN transactions t
                        ON t.merchant_normalized = m.merchant_normalized
                       AND t.review_status != 'IGNORED'
                    GROUP BY m.merchant_normalized, t.account_id, t.type
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO merchant_memory_new (
                        merchant_normalized, category_id, hit_count, last_used_at,
                        display_alias, raw_sample, account_id, tx_type
                    )
                    SELECT
                        m.merchant_normalized, m.category_id, m.hit_count, m.last_used_at,
                        m.display_alias, m.raw_sample, 0, ''
                    FROM merchant_memory m
                    WHERE NOT EXISTS (
                        SELECT 1 FROM transactions t
                        WHERE t.merchant_normalized = m.merchant_normalized
                          AND t.review_status != 'IGNORED'
                    )
                    """.trimIndent(),
                )
                db.execSQL("DROP TABLE merchant_memory")
                db.execSQL("ALTER TABLE merchant_memory_new RENAME TO merchant_memory")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_merchant_memory_category_id ON merchant_memory (category_id)",
                )
            }
        }

        /**
         * v8：`transactions.balance_applied` 记录「入库时是否改过余额」，删除时据此决定是否回滚余额。
         * 老数据默认 1（保持升级前的删除行为）；能从数据确定没动过余额的 WebVPN 校园卡行（`order_id` 以
         * `ecard_bal_` 开头，余额按一卡通 `balanceAfter` 绝对校准）回填为 0。CSV / 云闪付旧行无法从数据区分，维持 1。
         */
        val MIGRATION_7_8: Migration = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE transactions ADD COLUMN balance_applied INTEGER NOT NULL DEFAULT 1",
                )
                db.execSQL(
                    "UPDATE transactions SET balance_applied = 0 WHERE substr(order_id, 1, 10) = 'ecard_bal_'",
                )
            }
        }

        val MIGRATION_8_9: Migration = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transactions ADD COLUMN monthly_spread INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE transactions ADD COLUMN budget_locked INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE transactions ADD COLUMN sync_kind TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE transactions ADD COLUMN sync_previous TEXT NOT NULL DEFAULT ''")
                db.execSQL("""CREATE TABLE merchant_budgets (
                    account_id INTEGER NOT NULL, merchant_normalized TEXT NOT NULL,
                    mode TEXT NOT NULL, PRIMARY KEY(account_id, merchant_normalized))""")
                db.execSQL("""CREATE TABLE sync_reviews (
                    dedup_hash TEXT NOT NULL PRIMARY KEY, account_id INTEGER NOT NULL,
                    amount_cents INTEGER NOT NULL, occurred_at INTEGER NOT NULL, merchant_raw TEXT NOT NULL,
                    is_credit INTEGER NOT NULL, exclude_from_budget INTEGER NOT NULL,
                    origin_tx_id INTEGER NOT NULL, resolved INTEGER NOT NULL)""")
            }
        }

        val MIGRATION_9_10: Migration = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transactions ADD COLUMN alipay_bill_key TEXT")
                db.execSQL("CREATE UNIQUE INDEX index_transactions_alipay_bill_key ON transactions(alipay_bill_key)")
                db.execSQL("ALTER TABLE sync_reviews ADD COLUMN funding_hint TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_10_11: Migration = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transactions ADD COLUMN payment_channel TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE transactions ADD COLUMN wechat_bill_key TEXT")
                db.execSQL("ALTER TABLE transactions ADD COLUMN cmb_bill_key TEXT")
                db.execSQL("CREATE UNIQUE INDEX index_transactions_wechat_bill_key ON transactions(wechat_bill_key)")
                db.execSQL("CREATE UNIQUE INDEX index_transactions_cmb_bill_key ON transactions(cmb_bill_key)")
            }
        }

        fun build(context: Context): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, NAME)
                .addMigrations(
                    MIGRATION_1_2,
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10,
                    MIGRATION_10_11,
                )
                .addCallback(SEED_CALLBACK)
                .build()

        /** 直接走 execSQL：`onCreate` 已处于事务中，无需再嵌套事务或切协程调度。 */
        private fun seed(db: SupportSQLiteDatabase) {
            for (c in SeedData.categories()) {
                db.execSQL(
                    "INSERT INTO categories (id, name, icon, sort_order, is_built_in) VALUES (?, ?, ?, ?, ?)",
                    arrayOf<Any?>(c.id, c.name, c.icon, c.sortOrder, 1)
                )
            }
            for (a in SeedData.accounts()) {
                db.execSQL(
                    "INSERT INTO accounts (name, type, kind, account_key, bank_name, card_last4, " +
                        "balance_cents, is_included_in_net_worth, is_enabled, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>(
                        a.name, a.type.name, a.kind.name, a.accountKey, a.bankName, a.cardLast4,
                        a.balanceCents,
                        if (a.isIncludedInNetWorth) 1 else 0,
                        if (a.isEnabled) 1 else 0,
                        a.updatedAt
                    )
                )
            }
        }
    }
}
