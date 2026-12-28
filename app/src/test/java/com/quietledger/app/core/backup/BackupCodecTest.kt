package com.quietledger.app.core.backup

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.campus.CampusBillParser
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.lab.DemoReplay
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 阶段 18 备份/恢复契约：JSON 往返 100% 字段一致、非法备份被安全拒绝、CSV 转义符合 RFC 4180、
 * 空库可导出可恢复、恢复失败整体回滚（不留下半套账本）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupCodecTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: BackupRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        repo = BackupRepository(db, context.contentResolver)
    }

    private suspend fun ensureBankAndCampusEnabled(): Int {
        if (db.accountDao().findByAccountKey("NEU_CAMPUS") == null) {
            com.quietledger.app.core.database.LegacyAccountFixture.onCreate(db.openHelper.writableDatabase)
        }
        if (db.accountDao().findByAccountKey("CMB_4601") == null) {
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
        }
        listOf("ALIPAY_BALANCE", "NEU_CAMPUS").forEach { key ->
            db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
        }
        return db.accountDao().count()
    }

    @After
    fun tearDown() { db.close() }

    /** required_test #1：编码 → 解码 → 8 张表逐行逐列全等（含 null、引号、换行、中文）。 */
    @Test fun syncCandidateAndBudgetSurviveBackupAndOldBackupsRestoreWithoutThem() = runBlocking {
        ensureBankAndCampusEnabled()
        val dao = db.transactionDao()
        val account = db.accountDao().findByAccountKey("CMB_4601")!!
        val tx = expense(account.id, "original", 1000L)
        dao.saveMerchantBudget(com.quietledger.app.core.database.entity.MerchantBudgetEntity(account.id, tx.merchantNormalized, "SPREAD"))
        val id = dao.insert(tx.copy(alipayBillKey = "ali-bill:out:book"))
        assertTrue(dao.findById(id)!!.monthlySpread)
        dao.markSync(id, "MERCHANT", "待分类")
        dao.addReview(com.quietledger.app.core.database.entity.SyncReviewEntity(
            "scan", account.id, 1000L, tx.occurredAt + 86400000, "瑞幸咖啡", false, false, id, fundingHint = "花呗"))
        val json = repo.exportText()
        assertTrue(repo.restoreText(json) is RestoreResult.Restored)
        assertEquals("SPREAD", dao.merchantBudget(account.id, tx.merchantNormalized))
        assertEquals("scan", dao.reviews().single().dedupHash)
        assertEquals("花呗", dao.reviews().single().fundingHint)
        assertEquals(id, dao.findByAlipayBill("ali-bill:out:book")!!.id)
        assertEquals("MERCHANT", dao.findById(id)!!.syncKind)
        val old = org.json.JSONObject(json)
        val tables = old.getJSONObject("tables")
        tables.remove("merchant_budgets")
        tables.remove("sync_reviews")
        val row = tables.getJSONObject("transactions").getJSONArray("rows").getJSONObject(0)
        listOf("monthly_spread", "budget_locked", "sync_kind", "sync_previous", "alipay_bill_key",
                "payment_channel", "wechat_bill_key", "cmb_bill_key").forEach { row.remove(it) }
        assertTrue(repo.restoreText(old.toString()) is RestoreResult.Restored)
        assertFalse(dao.findById(id)!!.monthlySpread)
        assertEquals(null, dao.findById(id)!!.alipayBillKey)
        assertTrue(dao.reviews().isEmpty())
    }

    @Test
    fun testRoundTripKeepsEveryField() {
        val tables = BackupCodec.TABLE_ORDER.associateWith { name -> listOf(sampleRow(name)) }
        val payload = BackupPayload.of(1_700_000_000_000L, tables)
        val decoded = BackupCodec.decode(BackupCodec.encode(payload))
        assertTrue("往返必须解码成功：$decoded", decoded is DecodeResult.Valid)
        val restored = (decoded as DecodeResult.Valid).payload
        assertEquals(BackupCodec.VERSION, restored.version)
        assertEquals(payload.exportedAt, restored.exportedAt)
        assertEquals(BackupCodec.TABLE_ORDER, restored.tables.keys.toList())
        BackupCodec.TABLE_ORDER.forEach { name ->
            assertEquals("表 $name 行数不符", 1, restored.rows(name).size)
            assertEquals("表 $name 字段不全等", payload.rows(name).single(), restored.rows(name).single())
        }
    }

    /** required_test #2：非法 version 必须被拒绝且给出原因，绝不进入解码成功分支。 */
    @Test
    fun testRejectsUnsupportedVersion() {
        val text = BackupCodec.encode(BackupPayload.of(1_700_000_000_000L, emptyMap()))
            .replaceFirst("\"version\":1", "\"version\":2")
        val result = BackupCodec.decode(text)
        assertTrue(result is DecodeResult.Invalid)
        assertTrue((result as DecodeResult.Invalid).reason.contains("版本"))
        assertTrue(BackupCodec.decode(BackupCodec.encode(BackupPayload.of(1L, emptyMap()))
            .replaceFirst("\"version\":1", "\"version\":0")) is DecodeResult.Invalid)
    }

    /** required_test #3：缺必填字段（列 / 表 / exportedAt）一律拒绝，不做默认值补齐。 */
    @Test
    fun testRejectsMissingRequiredField() {
        val base = BackupCodec.encode(BackupPayload.of(1_700_000_000_000L,
            mapOf("categories" to listOf(sampleRow("categories")))))
        val missingColumn = BackupCodec.decode(base.replaceFirst("\"sort_order\":1,", ""))
        assertTrue("缺列必须拒绝", missingColumn is DecodeResult.Invalid)
        assertTrue((missingColumn as DecodeResult.Invalid).reason.contains("sort_order"))
        val missingTable = BackupCodec.decode(base.replace("\"budget_configs\"", "\"budget_configs_missing\""))
        assertTrue("缺表必须拒绝", missingTable is DecodeResult.Invalid)
        assertTrue((missingTable as DecodeResult.Invalid).reason.contains("budget_configs"))
        val missingTime = BackupCodec.decode(base.replaceFirst(",\"exportedAt\":1700000000000", ""))
        assertTrue("缺导出时间必须拒绝", missingTime is DecodeResult.Invalid)
        assertTrue(BackupCodec.decode("{") is DecodeResult.Invalid)
        assertTrue(BackupCodec.decode("  ") is DecodeResult.Invalid)
    }

    @Test
    fun importedRepaymentReducesDebtAndRemovalReversesBothSides() = runBlocking {
        ensureBankAndCampusEnabled()
        val bank = requireNotNull(db.accountDao().findByAccountKey("CMB_4601"))
        val debt = requireNotNull(db.accountDao().findByAccountKey("ALIPAY_HUABEI"))
        db.accountDao().setEnabled(debt.id, true)
        db.accountDao().updateBalance(bank.id, 100_000L, 1L)
        db.accountDao().updateBalance(debt.id, 30_000L, 1L)
        val csv = CsvBillImporter.EXPECTED_HEADER +
            "\n2026-12-12 12:00,转账,50.00,招商银行->花呗,花呗还款,转账,"
        val result = CsvBillImporter.import(db, csv, updateBalance = true, rulesJson = ruleJson())
        assertEquals(1, result.insertedCount)
        val tx = db.transactionDao().findBetween(0L, Long.MAX_VALUE).single()
        assertEquals(debt.id, tx.targetAccountId)
        assertEquals(95_000L, db.accountDao().findById(bank.id)?.balanceCents)
        assertEquals(25_000L, db.accountDao().findById(debt.id)?.balanceCents)
        com.quietledger.app.feature.ledger.ledger.TxRemovalLedger.remove(db, tx.id)
        assertEquals(100_000L, db.accountDao().findById(bank.id)?.balanceCents)
        assertEquals(30_000L, db.accountDao().findById(debt.id)?.balanceCents)
    }

    @Test
    fun corruptBackupFailsBeforeReplacingLedger() = runBlocking {
        val expectedAccounts = ensureBankAndCampusEnabled()
        val account = requireNotNull(db.accountDao().findByAccountKey("CMB_4601"))
        val id = db.transactionDao().insert(expense(account.id, "original", 800L))
        val original = repo.exportText(1L)
        val invalid = listOf(
            BackupCodec.encode(BackupPayload.of(1L, emptyMap())),
            *listOf("type" to "INVALID", "amount_cents" to -1L, "refund_of_tx_id" to "1",
                "occurred_at" to "昨天", "review_status" to "INVALID").map { (field, value) ->
                val root = org.json.JSONObject(original)
                root.getJSONObject("tables").getJSONObject("transactions")
                    .getJSONArray("rows").getJSONObject(0).put(field, value)
                root.toString()
            }.toTypedArray(),
        )
        for (text in invalid) {
            assertTrue(repo.restoreText(text) is RestoreResult.Failed)
            assertEquals(800L, db.transactionDao().findById(id)?.amountCents)
            assertEquals(expectedAccounts, db.accountDao().count())
        }
        assertTrue(repo.restoreText("\uFEFF" + original) is RestoreResult.Restored)
    }

    @Test
    fun concurrentExportKeepsBalanceAndTransactionsTogether() = runBlocking {
        ensureBankAndCampusEnabled()
        val account = requireNotNull(db.accountDao().findByAccountKey("CMB_4601"))
        db.accountDao().updateBalance(account.id, 10000L, 1L)
        val writer = async {
            repeat(15) { i ->
                db.withTransaction {
                    db.transactionDao().insert(expense(account.id, "snapshot-$i", 100L))
                    db.accountDao().applyBalanceDelta(account.id, -100L, 2L)
                }
                yield()
            }
        }
        repeat(15) {
            val data = repo.snapshot(3L)
            val balance = data.rows("accounts").single { it["id"] == account.id }["balance_cents"]
            assertEquals(10000L - data.rows("transactions").size * 100L, balance)
        }
        writer.await()
        assertEquals(15, repo.exportCsvText().lines().count { "瑞幸咖啡" in it })
    }

    @Test
    fun csvRejectsMalformedAmountsAndUnresolvedExplicitAccounts() = runBlocking {
        ensureBankAndCampusEnabled()
        val csv = """
            ${CsvBillImporter.EXPECTED_HEADER}
            2026-12-12 12:00,支出,"12,34",招商银行,错误金额,餐饮,
            2026-12-12 12:01,支出,12.34,招商银行(9999),未知尾号,餐饮,
            2026-12-12 12:02,转账,12.34,招商银行->未知账户,转出,转账,微信
            2026-12-12 12:03,转账,12.34,招商银行->招商银行,转出,转账,
            2026-12-12 12:04,支出,"1,234.56",招商银行(4601),有效金额,餐饮,
            2026-12-12 12:05,支出,2.00,平安银行(4601),冲突尾号,餐饮,
        """.trimIndent()
        val account = requireNotNull(db.accountDao().findByAccountKey("CMB_4601"))
        db.accountDao().updateBalance(account.id, 200000L, 1L)
        assertEquals(5, CsvBillImporter.preview(db, csv).invalidCount)
        val outcome = CsvBillImporter.import(db, csv, updateBalance = true, rulesJson = ruleJson())
        assertEquals(5, outcome.invalidCount)
        assertEquals(1, outcome.insertedCount)
        assertEquals(76544L, db.accountDao().findById(account.id)?.balanceCents)
    }

    /** required_test #6：空流水库也能导出与恢复（8 张表都在，种子账户/分类随备份往返，不因空表报错）。 */
    @Test
    fun testEmptyLibraryRoundTrips() = runBlocking {
        val text = repo.exportText(1_700_000_000_000L)
        val decoded = BackupCodec.decode(text)
        assertTrue(decoded is DecodeResult.Valid)
        val payload = (decoded as DecodeResult.Valid).payload
        assertEquals(10, payload.tables.size)
        assertEquals("空库没有流水", 0, payload.rows("transactions").size)
        // 分类数随 `SeedData` 扩展而变（当前 9 个）。这条断言守的是「种子随备份导出」的**存在性**，
        // 不是分类清单的快照——所以拿 `SeedData.categories().size` 当期望值，
        // 以后加分类不必回来手改这个字面量（上一轮升级就是漏改这里，导致交付时测试是红的）。
        assertEquals(
            "种子分类随备份导出",
            com.quietledger.app.core.database.SeedData.categories().size,
            payload.rows("categories").size,
        )
        assertEquals(
            "种子账户随备份导出",
            com.quietledger.app.core.database.SeedData.accounts().size,
            payload.rows("accounts").size,
        )
        val restored = repo.restoreText(text)
        assertTrue("空流水库恢复必须成功：$restored", restored is RestoreResult.Restored)
        assertEquals(0, db.transactionDao().count())
        assertEquals(com.quietledger.app.core.database.SeedData.accounts().size, db.accountDao().count())
    }

    /** required_test #4：CSV 表头固定、金额按元两位小数、含逗号/引号/换行的字段按 RFC 4180 转义。 */
    @Test
    fun testCsvEscapesCommaQuoteAndNewline() {
        val row = sampleRow("transactions").toMutableMap().apply {
            put("merchant_raw", "瑞幸,咖啡 \"旗舰\"\n店")
            put("merchant_normalized", "瑞幸,咖啡 \"旗舰\"\n店")
            put("amount_cents", 1_100L)
            put("effective_amount_cents", 0L)
        }
        val csv = CsvExporter.export(listOf(row), mapOf(1L to "招商银行卡"), mapOf("dining" to "餐饮"))
        val lines = csv.split("\r\n")
        assertEquals(CsvExporter.HEADER, lines[0])
        assertTrue("金额必须是元两位小数", lines[1].contains(",11.00,0.00,"))
        assertTrue("账号列正常输出", lines[1].contains("招商银行卡"))
        assertTrue("含逗号引号换行的字段必须整段加引号并双写引号",
            csv.contains("\"瑞幸,咖啡 \"\"旗舰\"\"\n店\""))
        assertEquals("\"a,b\"", CsvExporter.escape("a,b"))
        assertEquals("\"a\"\"b\"", CsvExporter.escape("a\"b"))
        assertEquals("plain", CsvExporter.escape("plain"))
        // 金额列必须无千分位：`Money.format` 的 `1,234.56` 会被 CSV 逗号切成两列（RFC 4180）。
        assertEquals("1234.56", CsvExporter.yuan(123_456L))
        assertEquals("-1234.56", CsvExporter.yuan(-123_456L))
        assertEquals("0.05", CsvExporter.yuan(5L))
        val bigRow = sampleRow("transactions").toMutableMap().apply {
            put("amount_cents", 123_456L); put("effective_amount_cents", 123_456L)
            put("merchant_raw", "京东商城"); put("merchant_normalized", "京东商城")
        }
        val bigCsv = CsvExporter.export(listOf(bigRow), emptyMap(), emptyMap())
        assertEquals("大额行必须仍是 8 列", 8, bigCsv.split("\r\n")[1].split(',').size)
        assertTrue("大额金额按元两位小数原样输出", bigCsv.contains(",1234.56,1234.56,"))
    }

    /** 恢复必须能处理含退款行的真实账本：`refund_of_tx_id` 是 RESTRICT 自引用外键，清空前必须解引用。 */
    @Test
    fun testRestoreKeepsRefundRows() = runBlocking {
        ensureBankAndCampusEnabled()
        val accountId = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val expenseId = db.transactionDao().insert(expense(accountId, "hash-origin", 12_000L))
        db.transactionDao().insert(expense(accountId, "hash-refund", 3_000L).copy(
            type = TxType.INCOME, refundOfTxId = expenseId,
            occurredAt = 1_700_000_100_000L, createdAt = 1_700_000_100_000L))
        assertEquals(2, db.transactionDao().count())
        val text = repo.exportText(1_700_000_200_000L)
        assertTrue("含退款行的账本必须导出成功", BackupCodec.decode(text) is DecodeResult.Valid)
        val restored = repo.restoreText(text)
        assertTrue("含退款行的账本必须能恢复：$restored", restored is RestoreResult.Restored)
        assertEquals("两行俱在", 2, db.transactionDao().count())
        assertNotNull(db.transactionDao().findByDedupHash("hash-origin"))
        val refund = db.transactionDao().findByDedupHash("hash-refund")
        assertNotNull("退款行必须保留", refund)
        assertEquals("退款指向关系必须回填", expenseId, refund!!.refundOfTxId)
    }

    /** required_test #5：真库快照 → 乱改 → 恢复，行与余额回到备份时刻；非法备份不破坏现有数据。 */
    @Test
    fun testRestoreRebuildsLedgerAndKeepsDataOnFailure() = runBlocking {
        val expectedAccounts = ensureBankAndCampusEnabled()
        val accountId = db.accountDao().findByAccountKey("CMB_4601")!!.id
        db.transactionDao().insert(expense(accountId, "hash-backup-1", 1_200L))
        db.accountDao().updateBalance(accountId, 50_000L, 1L)
        val text = repo.exportText(1_700_000_000_000L)
        assertEquals(1, db.transactionDao().count())
        assertEquals(expectedAccounts, db.accountDao().count())

        db.transactionDao().insert(expense(accountId, "hash-later", 9_900L))
        db.openHelper.writableDatabase.execSQL("UPDATE accounts SET balance_cents = 1 WHERE id = $accountId")
        assertEquals(2, db.transactionDao().count())

        assertTrue(repo.restoreText(text) is RestoreResult.Restored)
        assertEquals("恢复后必须回到备份时刻的 1 笔", 1, db.transactionDao().count())
        assertNotNull(db.transactionDao().findByDedupHash("hash-backup-1"))
        assertEquals(50_000L, db.accountDao().findById(accountId)!!.balanceCents)
        assertEquals("账户种子不被覆盖", 5, db.accountDao().count())

        // 插两行同 dedup_hash：第二行撞 UNIQUE(dedup_hash) → 整事务回滚，已清空的数据必须回来。
        val decoded = BackupCodec.decode(text) as DecodeResult.Valid
        val txRows = decoded.payload.rows("transactions")
        val tampered = decoded.payload.tables.toMutableMap().apply {
            put("transactions", BackupTable("transactions",
                txRows + txRows.single().toMutableMap().apply { put("id", 99L) }))
        }
        val failed = repo.restoreText(BackupCodec.encode(BackupPayload(BackupCodec.VERSION,
            decoded.payload.exportedAt, tampered)))
        assertTrue("重复指纹必须整体回滚：$failed", failed is RestoreResult.Failed)
        assertEquals("回滚后数据不变", 1, db.transactionDao().count())
        assertEquals(50_000L, db.accountDao().findById(accountId)!!.balanceCents)
        assertFalse(repo.restoreText("{\"version\":1}") is RestoreResult.Restored)
    }

    /** 外键约束必须真的开着：否则恢复顺序写错也不会被拦，脏数据会静默落库。 */
    @Test
    fun testForeignKeysAreEnforced() = runBlocking {
        val enabled = db.openHelper.readableDatabase.query("PRAGMA foreign_keys").use {
            it.moveToFirst(); it.getInt(0)
        }
        assertEquals("Room 必须开启外键约束", 1, enabled)
    }

    /** 恢复用父→子插入、子→父清空：顺序表必须覆盖 8 张表且父子关系不倒置。 */
    @Test
    fun testRestoreOrderCoversAllTables() {
        assertEquals(BackupCodec.TABLE_ORDER.toSet(), BackupRepository.INSERT_ORDER.toSet())
        assertEquals(BackupCodec.TABLE_ORDER.toSet(), BackupRepository.CLEAR_ORDER.toSet())
        assertTrue(BackupRepository.INSERT_ORDER.indexOf("categories") <
            BackupRepository.INSERT_ORDER.indexOf("transactions"))
        assertTrue(BackupRepository.INSERT_ORDER.indexOf("transactions") <
            BackupRepository.INSERT_ORDER.indexOf("aa_receivables"))
        assertTrue(BackupRepository.CLEAR_ORDER.indexOf("aa_receivables") <
            BackupRepository.CLEAR_ORDER.indexOf("transactions"))
    }

    /**
     * 演示回放的充值 TRANSFER 必须按 SPEC §4.2 落「`accountId` 转出 → `targetAccountId` 转入」：
     * 真实资金流是「银行卡出 → 校园卡进」，方向写反时本用例立刻红（S18R-1 / S18R-2）。
     */
    @Test
    fun testDemoReplayLandsRechargeTransferFromBankToCampus() = runBlocking {
        ensureBankAndCampusEnabled()
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        // 两侧都给足余额，避免 `MAX(0, …)` 钳位掩盖方向错误；差额必须来自真实记账。
        db.accountDao().updateBalance(cmb.id, 1_000_000L, 1L)
        db.accountDao().updateBalance(campus.id, 1_000_000L, 1L)
        // 夹具里的 4 笔 +100.00 元充值，对端由 DemoReplay 以**内存虚拟候选**提供（账本此刻为空）。
        // 虚拟候选不得落库：招行侧 EXPENSE 只能是 3 笔样本，否则同一笔充值会被招行扣两次钱（S18R-7）。
        val recharges = CampusBillParser.parseNodes(DemoReplay.campusTexts()).filter { it.type == TxType.TRANSFER }
        assertEquals("夹具里的充值行必须是 4 笔", 4, recharges.size)
        // nowMillis 远离夹具日期（2026-11），避免招行样本自身变成候选造成多候选歧义。
        val result = DemoReplay.replay(db, ruleJson(), nowMillis = 1_700_000_000_000L)
        assertEquals("4 笔充值都必须配上对端", 0, result.rechargePending)
        val transfers = recharges.mapNotNull { db.transactionDao().findByDedupHash(it.dedupHash) }
        assertEquals("4 笔充值必须真落库", 4, transfers.size)
        transfers.forEach { row ->
            assertEquals("转出侧必须是招行", cmb.id, row.accountId)
            assertEquals("转入侧必须是校园卡", campus.id, row.targetAccountId)
            assertEquals(10_000L, row.amountCents)
        }
        val expenseSum = { accountId: Long ->
            db.openHelper.readableDatabase.query(
                "SELECT COALESCE(SUM(amount_cents),0) FROM transactions WHERE account_id = ? AND type = ?",
                arrayOf<Any>(accountId, TxType.EXPENSE.name)).use { it.moveToFirst(); it.getLong(0) }
        }
        val expenseCount = { accountId: Long ->
            db.openHelper.readableDatabase.query(
                "SELECT COUNT(*) FROM transactions WHERE account_id = ? AND type = ?",
                arrayOf<Any>(accountId, TxType.EXPENSE.name)).use { it.moveToFirst(); it.getInt(0) }
        }
        // S18R-7：招行侧只能有 3 笔模拟样本出账；充值不得以 EXPENSE 落库（否则同一笔钱被扣两次、净支出虚增）。
        assertEquals("招行 EXPENSE 只能是 3 笔样本", 3, expenseCount(cmb.id))
        assertEquals("校园卡必须收到 4×100 元", 1_000_000L + 40_000L - expenseSum(campus.id),
            db.accountDao().findById(campus.id)!!.balanceCents)
        assertEquals("招行必须付出 4×100 元", 1_000_000L - 40_000L - expenseSum(cmb.id),
            db.accountDao().findById(cmb.id)!!.balanceCents)
    }

    /** Gradle 单测工作目录是模块目录 `app/`，向上最多 6 层找冻结的规则资产。 */
    private fun ruleJson(): String {
        var dir = File("").absoluteFile
        repeat(7) {
            val file = File(dir, "app/src/main/assets/rules/categories_v1.json")
            if (file.isFile) return file.readText()
            dir = dir.parentFile ?: return@repeat
        }
        throw AssertionError("未找到 app/src/main/assets/rules/categories_v1.json")
    }

    /** 每张表造行：所有必填列都有值，且混入 null / 引号 / 换行 / 中文，覆盖转义与类型分支。 */
    private fun sampleRow(name: String): Map<String, Any?> =
        BackupCodec.allColumns(name).associateWith { column ->
            when {
                column == "merged_roles_mask" || column == "exclude_from_budget" || column == "exclude_from_stats" -> 0L
                column == "budget_locked" || column == "monthly_spread" || column == "resolved" || column == "is_credit" -> 0L
                column == "headcount" -> 2L
                column == "balance_applied" -> 1L
                column == "display_alias" || column == "raw_sample" -> "$name-$column"
                column.endsWith("_cents") || column.endsWith("_at") || column == "id" ||
                    column == "origin_tx_id" || column == "account_id" || column == "sort_order" ||
                    column == "hit_count" || column == "consumed" || column == "is_built_in" ||
                    column == "is_enabled" || column == "is_included_in_net_worth" ||
                    column == "is_first_seen" || column == "linked_transaction_id" -> 1L
                column == "target_account_id" || column == "refund_of_tx_id" ||
                    column == "aa_receivable_id" || column == "order_id" ||
                    column == "bank_name" || column == "card_last4" ||
                    column == "balance_cents" || column == "parsed_amount_cents" -> null
                column == "merchant_raw" || column == "item_title" -> "瑞幸,\"咖啡\"\n店"
                column == "type" -> TxType.EXPENSE.name
                column == "kind" -> "ASSET"
                column == "status" -> "OPEN"
                else -> "$name-$column"
            }
        }

    private fun expense(accountId: Long, hash: String, cents: Long) = TransactionEntity(
        type = TxType.EXPENSE, amountCents = cents, effectiveAmountCents = cents, accountId = accountId,
        merchantRaw = "瑞幸咖啡", merchantNormalized = "瑞幸咖啡", categoryId = "dining",
        classifyTier = ClassifyTier.TIER2_RULE, reviewStatus = ReviewStatus.AUTO_CONFIRMED,
        enrichmentState = EnrichmentState.RAW, dedupHash = hash,
        occurredAt = 1_700_000_000_000L, createdAt = 1_700_000_000_000L,
    )

    @Test
    fun v1BackupWithoutMergedRolesMaskDefaultsToZeroAndV2RoundTrips() = runBlocking {
        val v1Json = BackupCodec.encode(
            BackupPayload.of(1_700_000_000_000L, mapOf("transactions" to listOf(sampleRow("transactions")))),
        ).replace(",\"merged_roles_mask\":0", "")
        val decoded = BackupCodec.decode(v1Json)
        assertTrue(decoded is DecodeResult.Valid)
        val v1Row = (decoded as DecodeResult.Valid).payload.rows("transactions").single()
        assertEquals(0L, v1Row["merged_roles_mask"])

        ensureBankAndCampusEnabled()
        val acc = db.accountDao().findByAccountKey("CMB_4601")!!
        db.transactionDao().insert(expense(acc.id, "v2_mask_hash", 1_500L).copy(mergedRolesMask = 12))
        val exported = repo.exportText(1_700_000_000_000L)
        val restored = repo.restoreText(exported)
        assertTrue(restored is RestoreResult.Restored)
        val reloaded = db.transactionDao().findByDedupHash("v2_mask_hash")!!
        assertEquals(12, reloaded.mergedRolesMask)
    }

    @Test
    fun balanceRecalculatorSupportsSignedNegativeAndAaAndCrossMonthRefund() = runBlocking {
        ensureBankAndCampusEnabled()
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        // 模拟未校准账户（balanceCents == null）
        db.openHelper.writableDatabase.execSQL("UPDATE accounts SET balance_cents = NULL WHERE id = ${cmb.id}")
        // 支出 500 元，跨月退款 200 元（effective=300），AA 回款 100 元，忽略行 999 元
        val txs = listOf(
            sampleRow("transactions").toMutableMap().apply {
                put("id", 1L); put("type", TxType.EXPENSE.name); put("account_id", cmb.id)
                put("amount_cents", 50_000L); put("effective_amount_cents", 30_000L)
                put("review_status", ReviewStatus.AUTO_CONFIRMED.name); put("refund_of_tx_id", null)
                put("dedup_hash", "r1")
            },
            sampleRow("transactions").toMutableMap().apply {
                put("id", 2L); put("type", TxType.INCOME.name); put("account_id", cmb.id)
                put("amount_cents", 20_000L); put("effective_amount_cents", 0L)
                put("review_status", ReviewStatus.AUTO_CONFIRMED.name); put("refund_of_tx_id", 1L)
                put("dedup_hash", "r2")
            },
            sampleRow("transactions").toMutableMap().apply {
                put("id", 3L); put("type", TxType.INCOME.name); put("account_id", cmb.id)
                put("amount_cents", 10_000L); put("effective_amount_cents", 0L)
                put("review_status", ReviewStatus.AUTO_CONFIRMED.name); put("refund_of_tx_id", null)
                put("dedup_hash", "r3")
            },
            sampleRow("transactions").toMutableMap().apply {
                put("id", 4L); put("type", TxType.EXPENSE.name); put("account_id", cmb.id)
                put("amount_cents", 99_900L); put("effective_amount_cents", 99_900L)
                put("review_status", ReviewStatus.IGNORED.name); put("refund_of_tx_id", null)
                put("dedup_hash", "r4")
            },
        )
        val payload = BackupPayload.of(
            1_700_000_000_000L,
            mapOf(
                "categories" to listOf(sampleRow("categories").toMutableMap().apply { put("id", "dining") }),
                "accounts" to listOf(
                    sampleRow("accounts").toMutableMap().apply {
                        put("id", cmb.id); put("balance_cents", null); put("kind", "ASSET"); put("account_key", "CMB_4601")
                    },
                ),
                "transactions" to txs,
            ),
        )
        BalanceRecalculator.apply(db, payload)
        // -500 + 200 + 100 = -200 元（-20000 分），不夹零、不计 IGNORED
        assertEquals(-20_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
    }

    @Test
    fun v2AaReceivableWithoutHeadcountDefaultsToTwoAndV3RoundTrips() = runBlocking {
        val v2Json = BackupCodec.encode(
            BackupPayload.of(1_700_000_000_000L, mapOf("aa_receivables" to listOf(sampleRow("aa_receivables")))),
        ).replace(",\"headcount\":2", "")
        val decoded = BackupCodec.decode(v2Json)
        assertTrue(decoded is DecodeResult.Valid)
        val aaRow = (decoded as DecodeResult.Valid).payload.rows("aa_receivables").single()
        assertEquals(2L, aaRow["headcount"])
    }
}
