package com.quietledger.app.core.database

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.backup.BackupCodec
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.CsvBillImporter
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v8 `transactions.balance_applied`：删除流水只回滚「入库时真的改过」的余额。
 *
 * 断言全部落在数据库行与账户余额上。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BalanceAppliedV8Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String
    private val zone = LedgerZone.DEFAULT

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .addCallback(com.quietledger.app.core.database.LegacyAccountFixture)
            .build()
        rulesJson = context.assets.open("rules/categories_v1.json").bufferedReader().use { it.readText() }
        runBlocking {
            db.accountDao().upsertAccount(
                com.quietledger.app.core.database.entity.AccountEntity(
                    name = "招商银行卡",
                    type = com.quietledger.app.core.model.AccountType.BANK_CARD,
                    kind = com.quietledger.app.core.model.AccountKind.ASSET,
                    accountKey = "CMB_4601",
                    bankName = "招商银行",
                    cardLast4 = "4601",
                ),
            )
            db.accountDao().findByAccountKey("NEU_CAMPUS")?.let { db.accountDao().setEnabled(it.id, true) }
        }
        db.openHelper.writableDatabase.execSQL("UPDATE accounts SET balance_cents = 100000 WHERE account_key = 'CMB_4601'")
        db.openHelper.writableDatabase.execSQL("UPDATE accounts SET balance_cents = 5000 WHERE account_key = 'NEU_CAMPUS'")
    }

    @After
    fun tearDown() = db.close()

    private fun ts(month: Int, day: Int, hour: Int, min: Int): Long =
        LocalDateTime.of(2026, month, day, hour, min, 0).atZone(zone).toInstant().toEpochMilli()

    private suspend fun balanceOf(key: String): Long? = db.accountDao().findByAccountKey(key)?.balanceCents

    private suspend fun ingest(applyBalanceDelta: Boolean, cents: Long, hash: String): Long {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        var id = 0L
        UnifiedLedgerWriter.ingestBatch(db, rulesJson) {
            val out = ingest(
                CaptureSignal(
                    source = CaptureSource.UNIONPAY_A11Y,
                    packageName = "com.unionpay",
                    type = TxType.EXPENSE,
                    amountCents = cents,
                    accountId = cmb.id,
                    merchantRaw = "测试便利店",
                    dedupHash = hash,
                    occurredAt = ts(12, 1, 12, 0),
                    applyBalanceDelta = applyBalanceDelta,
                ),
            )
            id = (out as UnifiedLedgerWriter.ItemOutcome.Inserted).entity.id
        }
        return id
    }

    @Test
    fun deletingRowThatNeverTouchedBalance_leavesBalanceUntouched() = runBlocking {
        // 云闪付账单页 / CSV 未勾同步余额：入库不动余额
        val id = ingest(applyBalanceDelta = false, cents = 2_000L, hash = "no-balance")
        assertFalse(db.transactionDao().findById(id)!!.balanceApplied)
        assertEquals(100_000L, balanceOf("CMB_4601"))

        val result = TxRemovalLedger.remove(db, id)
        assertEquals(TxRemovalLedger.Result.Removed(TxRemovalLedger.NoBalanceReason.NOT_APPLIED), result)
        assertEquals(null, db.transactionDao().findById(id))
        assertEquals("删除不能凭空加回从没扣过的钱", 100_000L, balanceOf("CMB_4601"))
    }

    @Test
    fun deletingRowThatDidTouchBalance_stillRollsBack() = runBlocking {
        val id = ingest(applyBalanceDelta = true, cents = 2_000L, hash = "with-balance")
        assertTrue(db.transactionDao().findById(id)!!.balanceApplied)
        assertEquals(98_000L, balanceOf("CMB_4601"))

        val result = TxRemovalLedger.remove(db, id)
        assertTrue(result is TxRemovalLedger.Result.RemovedWithBalance)
        assertEquals(100_000L, balanceOf("CMB_4601"))
    }

    @Test fun csvDedupSeparatesAccountDirectionMerchantAndTargetInPreviewAndImport() = runBlocking {
        val csv = """
            ${CsvBillImporter.EXPECTED_HEADER}
            2026-12-01 12:30,支出,10,微信,甲店,餐饮,
            2026-12-01 12:30,支出,10,招商银行卡,甲店,餐饮,
            2026-12-01 12:30,收入,10,微信,甲店,餐饮,
            2026-12-01 12:31,支出,10,微信,乙店,餐饮,
            2026-12-01 12:32,支出,10,微信,甲店,餐饮,
            2026-12-01 12:30,转账,10,微信->招商银行卡,转存,转账,
            2026-12-01 12:30,转账,10,微信->支付宝余额,转存,转账,
            2026-12-01 12:31,转账,10,微信,转存,转账,
        """.trimIndent()
        assertEquals(7, CsvBillImporter.preview(db, csv, zone).newCount)
        val result = CsvBillImporter.import(db, csv, zone = zone, rulesJson = rulesJson)
        assertEquals(7, result.insertedCount)
        assertEquals(1, result.skippedDuplicateCount)
        val rows = db.transactionDao().findBetween(0L, Long.MAX_VALUE)
        assertEquals(3, rows.mapNotNull { it.targetAccountId }.distinct().size)
        assertEquals(8, CsvBillImporter.preview(db, csv, zone).duplicateCount)
        assertEquals(8, CsvBillImporter.import(db, csv, zone = zone, rulesJson = rulesJson).skippedDuplicateCount)
    }

    @Test fun csvLegacyHashOnlyMatchesTheOriginalAccountDirectionAndMerchant() = runBlocking {
        val first = "${CsvBillImporter.EXPECTED_HEADER}\n2026-12-01 12:30,支出,10,微信,甲店,餐饮,"
        CsvBillImporter.import(db, first, zone = zone, rulesJson = rulesJson)
        val legacy = DedupHash.txHash(ts(12, 1, 12, 30), 1_000L, "甲店")
        db.openHelper.writableDatabase.execSQL("UPDATE transactions SET dedup_hash = ?", arrayOf(legacy))
        val csv = first + "\n2026-12-01 12:30,支出,10,招商银行卡,甲店,餐饮," +
            "\n2026-12-01 12:30,收入,10,微信,甲店,餐饮,\n2026-12-01 12:31,支出,10,微信,乙店,餐饮,"
        assertEquals(3, CsvBillImporter.preview(db, csv, zone).newCount)
        assertEquals(3, CsvBillImporter.import(db, csv, zone = zone, rulesJson = rulesJson).insertedCount)
        assertEquals(4, db.transactionDao().count())
    }

    @Test fun csvHuabeiUsesPositiveDebtAndDeletionReversesBothTransferEnds() = runBlocking {
        val debt = db.accountDao().findByAccountKey("ALIPAY_HUABEI")!!
        db.accountDao().setEnabled(debt.id, true)
        db.accountDao().updateBalance(debt.id, 10_000L, ts(12, 1, 8, 0))
        suspend fun checkRow(type: String, account: String, expectedDebt: Long, expectedBank: Long, sync: Boolean = true) {
            val csv = "${CsvBillImporter.EXPECTED_HEADER}\n2026-12-01 12:30,$type,20,$account,甲店,,"
            assertEquals(1, CsvBillImporter.import(db, csv, sync, zone, rulesJson).insertedCount)
            val row = db.transactionDao().findBetween(0L, Long.MAX_VALUE).single()
            assertEquals(expectedDebt, balanceOf(debt.accountKey))
            assertEquals(expectedBank, balanceOf("CMB_4601"))
            TxRemovalLedger.remove(db, row.id)
            assertEquals(10_000L, balanceOf(debt.accountKey))
            assertEquals(100_000L, balanceOf("CMB_4601"))
        }
        checkRow("支出", "花呗", 12_000L, 100_000L)
        checkRow("收入", "花呗", 8_000L, 100_000L)
        checkRow("转账", "花呗->招商银行卡", 12_000L, 102_000L)
        checkRow("转账", "招商银行卡->花呗", 8_000L, 98_000L)
        checkRow("支出", "花呗", 10_000L, 100_000L, sync = false)
    }

    @Test fun csvLegacyDebtRollsBackItsOriginalSignAfterRestore() = runBlocking {
        val debt = db.accountDao().findByAccountKey("ALIPAY_HUABEI")!!
        db.accountDao().setEnabled(debt.id, true)
        val at = ts(12, 1, 12, 30)
        val csv = "${CsvBillImporter.EXPECTED_HEADER}\n2026-12-01 12:30,支出,20,花呗,甲店,,"
        val legacy = DedupHash.txHash(at, 2_000L, "甲店")
        db.transactionDao().insert(TransactionEntity(
            type = TxType.EXPENSE, amountCents = 2_000L, effectiveAmountCents = 2_000L,
            accountId = debt.id, categoryId = "daily", merchantRaw = "甲店", dedupHash = legacy,
            occurredAt = at, createdAt = at, balanceApplied = true,
        ))
        // 旧版从待还 100 元里扣过 20 元。新版本不能重新导入或在删除时再扣一次。
        db.accountDao().updateBalance(debt.id, 8_000L, at)
        val repo = BackupRepository(db, context.contentResolver)
        assertTrue(repo.restoreText(repo.exportText()) is RestoreResult.Restored)
        assertEquals(0, CsvBillImporter.import(db, csv, true, zone, rulesJson).insertedCount)
        TxRemovalLedger.remove(db, db.transactionDao().findByDedupHash(legacy)!!.id)
        assertEquals(10_000L, balanceOf(debt.accountKey))
    }

    @Test
    fun csvImportWithoutBalanceSync_thenDelete_keepsBalance() = runBlocking {
        val csv = "时间,类型,金额,账户,商户,分类,备注\n2026-12-01 12:30:00,支出,35.50,招商银行卡,超市购物,,\n"
        val out = CsvBillImporter.import(db, csv, updateBalance = false, zone = zone, rulesJson = rulesJson)
        assertEquals(1, out.insertedCount)
        val row = db.transactionDao().findBetween(0L, Long.MAX_VALUE).single { it.merchantRaw == "超市购物" }
        assertFalse(row.balanceApplied)

        TxRemovalLedger.remove(db, row.id)
        assertEquals(100_000L, balanceOf("CMB_4601"))
    }

    @Test
    fun csvImportWithBalanceSync_thenDelete_restoresBalance() = runBlocking {
        val csv = "时间,类型,金额,账户,商户,分类,备注\n2026-12-01 12:30:00,支出,35.50,招商银行卡,超市购物,,\n"
        CsvBillImporter.import(db, csv, updateBalance = true, zone = zone, rulesJson = rulesJson)
        val row = db.transactionDao().findBetween(0L, Long.MAX_VALUE).single { it.merchantRaw == "超市购物" }
        assertTrue(row.balanceApplied)
        assertEquals(96_450L, balanceOf("CMB_4601"))

        TxRemovalLedger.remove(db, row.id)
        assertEquals(100_000L, balanceOf("CMB_4601"))
    }

    @Test
    fun webVpnCampusRow_delete_doesNotInflateCampusBalance() = runBlocking {
        val at = ts(12, 2, 12, 0)
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        UnifiedLedgerWriter.ingestInTx(db, CaptureSignal(
            source = CaptureSource.NEU_CAMPUS_A11Y, packageName = "legacy.fixture",
            type = TxType.EXPENSE, amountCents = 1_500L, accountId = campus.id, merchantRaw = "一食堂",
            occurredAt = at, orderId = "ecard_bal_3500", dedupHash = "historic-abs-balance", applyBalanceDelta = false,
        ), rulesJson)
        db.accountDao().updateBalance(campus.id, 3_500L, at)
        assertEquals("余额按一卡通 balanceAfter 绝对校准", 3_500L, balanceOf("NEU_CAMPUS"))
        val row = db.transactionDao().findBetween(0L, Long.MAX_VALUE).single { it.orderId == "ecard_bal_3500" }
        assertFalse(row.balanceApplied)

        TxRemovalLedger.remove(db, row.id)
        assertEquals("校园卡余额以学校为准，删流水不能加回", 3_500L, balanceOf("NEU_CAMPUS"))
    }

    @Test
    fun backup_roundTripsFlag_andRestoreRecalcSkipsUnappliedRows() = runBlocking {
        ingest(applyBalanceDelta = false, cents = 2_000L, hash = "no-balance")
        ingest(applyBalanceDelta = true, cents = 700L, hash = "with-balance")
        // 备份里余额为 null 的账户会在恢复时按流水重算
        val cmbId = db.accountDao().findByAccountKey("CMB_4601")!!.id
        db.accountDao().updateBalance(cmbId, null, 0L)

        val repo = BackupRepository(db, context.contentResolver)
        val json = BackupCodec.encode(repo.snapshot(1_800_000_000_000L))
        val txRows = JSONObject(json).getJSONObject("tables").getJSONObject("transactions").getJSONArray("rows")
        val flags = (0 until txRows.length()).map { txRows.getJSONObject(it).getLong("balance_applied") }.sorted()
        assertEquals(listOf(0L, 1L), flags)

        val restored = repo.restoreText(json)
        assertTrue("恢复失败：$restored", restored is RestoreResult.Restored)
        assertEquals("只重算改过余额的 7 元，不含未改余额的 20 元", -700L, balanceOf("CMB_4601"))
        assertEquals(
            listOf(false, true),
            db.transactionDao().findBetween(0L, Long.MAX_VALUE).map { it.balanceApplied }.sorted(),
        )
    }

    @Test fun oldCampusBackupUsesTheExactMigrationPrefixUnlessFlagIsExplicit() = runBlocking {
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        val repo = BackupRepository(db, context.contentResolver)
        val orders = listOf("ecard_bal_3500", "ecardXbal_3500", "ecard_bal_1234", "other")
        for ((index, order) in orders.withIndex()) {
            db.transactionDao().insert(TransactionEntity(
                accountId = campus.id, orderId = order, dedupHash = "legacy-$index", categoryId = "daily",
                type = TxType.EXPENSE, amountCents = 500L, effectiveAmountCents = 500L,
                balanceApplied = index != 3, occurredAt = index + 100L, createdAt = 100L,
            ))
        }
        val root = JSONObject(repo.exportText())
        val rows = root.getJSONObject("tables").getJSONObject("transactions").getJSONArray("rows")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.getString("order_id") in orders.take(2)) row.remove("balance_applied")
        }
        assertTrue(repo.restoreText(root.toString()) is RestoreResult.Restored)
        val restored = orders.indices.map { db.transactionDao().findByDedupHash("legacy-$it")!! }
        assertEquals(listOf(false, true, true, false), restored.map { it.balanceApplied })
        TxRemovalLedger.remove(db, restored.first().id)
        assertEquals(5_000L, balanceOf("NEU_CAMPUS"))
    }

    @Test
    fun oldBackupWithoutColumn_restoresAsApplied() = runBlocking {
        ingest(applyBalanceDelta = false, cents = 2_000L, hash = "legacy")
        val repo = BackupRepository(db, context.contentResolver)
        val root = JSONObject(BackupCodec.encode(repo.snapshot(1_800_000_000_000L)))
        val rows = root.getJSONObject("tables").getJSONObject("transactions").getJSONArray("rows")
        for (i in 0 until rows.length()) rows.getJSONObject(i).remove("balance_applied")

        val restored = repo.restoreText(root.toString())
        assertTrue("恢复失败：$restored", restored is RestoreResult.Restored)
        assertTrue("旧备份缺列时按升级前语义视为改过余额", db.transactionDao().findBetween(0L, Long.MAX_VALUE).single().balanceApplied)
    }

    /**
     * 用 `schemas/7.json` 的真实建表语句造一个 v7 库 → 走 [AppDatabase.MIGRATION_7_8] → 再用 Room v8 打开。
     * Room 打开时会校验表结构与实体完全一致，迁移写错列定义会直接抛异常。
     */
    @Test
    fun migration7to8_backfillsWebVpnRowsOnly_andMatchesRoomSchema() {
        val name = "migration_7_8_test.db"
        context.deleteDatabase(name)
        val schema = listOf(
            "schemas/com.quietledger.app.core.database.AppDatabase/7.json",
            "app/schemas/com.quietledger.app.core.database.AppDatabase/7.json",
        ).map { File(it) }.first { it.exists() }.readText()
        val database = JSONObject(schema).getJSONObject("database")

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val entities = database.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val e = entities.getJSONObject(i)
                            val table = e.getString("tableName")
                            db.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
                            val indices = e.optJSONArray("indices") ?: continue
                            for (j in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                            }
                        }
                        val setup = database.getJSONArray("setupQueries")
                        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
                        db.execSQL("INSERT INTO categories (id, name, icon, sort_order, is_built_in) VALUES ('dining', '餐饮', 'd', 1, 1)")
                        db.execSQL(
                            "INSERT INTO accounts (id, name, type, kind, account_key, balance_cents, is_included_in_net_worth, is_enabled, updated_at) " +
                                "VALUES (1, '校园卡', 'CAMPUS_CARD', 'ASSET', 'NEU_CAMPUS', 3500, 1, 1, 0)",
                        )
                        val cols = "type, amount_cents, effective_amount_cents, account_id, order_id, merchant_raw, merchant_normalized, " +
                            "item_title, category_id, classify_tier, is_first_seen, review_status, enrichment_state, dedup_hash, occurred_at, created_at"
                        db.execSQL(
                            "INSERT INTO transactions ($cols) VALUES ('EXPENSE', 1500, 1500, 1, 'ecard_bal_3500', '一食堂', '一食堂', " +
                                "'一食堂', 'dining', 'TIER2_RULE', 0, 'AUTO_CONFIRMED', 'ENRICHED', 'webvpn', 1, 1)",
                        )
                        db.execSQL(
                            "INSERT INTO transactions ($cols) VALUES ('EXPENSE', 900, 900, 1, NULL, '二食堂', '二食堂', " +
                                "'二食堂', 'dining', 'TIER2_RULE', 0, 'AUTO_CONFIRMED', 'ENRICHED', 'rpa', 2, 2)",
                        )
                        db.execSQL(
                            "INSERT INTO transactions ($cols) VALUES ('EXPENSE', 800, 800, 1, 'ecardXbal_1', '三食堂', '三食堂', " +
                                "'三食堂', 'dining', 'TIER2_RULE', 0, 'AUTO_CONFIRMED', 'ENRICHED', 'lookalike', 3, 3)",
                        )
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase.close()
        helper.close()

        val migrated = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .allowMainThreadQueries()
            .addMigrations(AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11)
            .build()
        try {
            assertEquals(11, migrated.openHelper.readableDatabase.version)
            assertEquals(0, migrated.openHelper.readableDatabase.query(
                "SELECT COUNT(*) FROM transactions WHERE payment_channel != '' OR wechat_bill_key IS NOT NULL OR cmb_bill_key IS NOT NULL"
            ).use { it.moveToFirst(); it.getInt(0) })
            assertEquals(0, migrated.openHelper.readableDatabase.query(
                "SELECT COUNT(*) FROM transactions WHERE alipay_bill_key IS NOT NULL"
            ).use { it.moveToFirst(); it.getInt(0) })
            assertEquals(0, migrated.openHelper.readableDatabase.query(
                "SELECT COUNT(*) FROM transactions WHERE monthly_spread != 0 OR budget_locked != 0 OR sync_kind != ''"
            ).use { it.moveToFirst(); it.getInt(0) })
            val flags = runBlocking { migrated.transactionDao().findBetween(0L, Long.MAX_VALUE) }
                .associate { it.dedupHash to it.balanceApplied }
            assertEquals(mapOf("webvpn" to false, "rpa" to true, "lookalike" to true), flags)
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }
}
