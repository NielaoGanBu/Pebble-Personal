package com.quietledger.app.feature.ledger

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.CsvBillImporter
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import com.quietledger.app.feature.ledger.common.QuietToastController
import com.quietledger.app.feature.ledger.common.ToastTone
import com.quietledger.app.feature.ledger.home.ManualLedger
import com.quietledger.app.feature.ledger.ledger.LedgerPresenter
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import com.quietledger.app.feature.settings.SettingsViewModel
import com.quietledger.app.feature.settings.filterMerchantMemories
import com.quietledger.app.feature.settings.formatAccountLabel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MerchantMemoryScopeAndToastTest {

    private lateinit var ctx: Context
    private lateinit var db: AppDatabase
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, hh: Int, mm: Int): Long =
        LocalDate.of(y, m, d).atTime(hh, mm).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .addCallback(com.quietledger.app.core.database.LegacyAccountFixture)
            .build()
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
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS", "ALIPAY_HUABEI").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
        }
        QuietToastController.dismiss()
    }

    @After
    fun tearDown() {
        QuietToastController.dismiss()
        db.close()
    }

    @Test
    fun transferNeverWritesMemoryAndExpenseIncomeScopesStayIsolatedWithConfirmedHistorySync() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val alipay = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        val raw = "东北大学"
        val norm = MerchantNormalizer.normalize(raw)

        // 微信 · 支出（含 1 笔 USER_CONFIRMED 与 1 笔 PENDING）+ 1 笔 IGNORED（不得被同步修改）
        val wxConfirmedId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 1_500L, effectiveAmountCents = 1_500L,
                accountId = wx.id, merchantRaw = raw, merchantNormalized = norm, itemTitle = raw,
                categoryId = "shopping", classifyTier = ClassifyTier.TIER2_RULE,
                reviewStatus = ReviewStatus.USER_CONFIRMED, dedupHash = "wx_1",
                occurredAt = ts(2026, 12, 1, 11, 0), createdAt = ts(2026, 12, 1, 11, 0),
            ),
        )
        val wxAutoId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 1_800L, effectiveAmountCents = 1_800L,
                accountId = wx.id, merchantRaw = raw, merchantNormalized = norm, itemTitle = raw,
                categoryId = "uncategorized", classifyTier = ClassifyTier.UNCLASSIFIED,
                reviewStatus = ReviewStatus.PENDING, dedupHash = "wx_2",
                occurredAt = ts(2026, 12, 2, 12, 0), createdAt = ts(2026, 12, 2, 12, 0),
            ),
        )
        val wxIgnoredId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 2_000L, effectiveAmountCents = 0L,
                accountId = wx.id, merchantRaw = raw, merchantNormalized = norm, itemTitle = raw,
                categoryId = "uncategorized", classifyTier = ClassifyTier.UNCLASSIFIED,
                reviewStatus = ReviewStatus.IGNORED, dedupHash = "wx_ignored",
                occurredAt = ts(2026, 12, 2, 13, 0), createdAt = ts(2026, 12, 2, 13, 0),
            ),
        )

        // 招商银行 · 收入（同商户名，不同账户与类型）
        val cmbIncomeId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 10_000L, effectiveAmountCents = 10_000L,
                accountId = cmb.id, merchantRaw = raw, merchantNormalized = norm, itemTitle = raw,
                categoryId = "social_transfer", classifyTier = ClassifyTier.TIER2_RULE,
                reviewStatus = ReviewStatus.USER_CONFIRMED, dedupHash = "cmb_in_1",
                occurredAt = ts(2026, 12, 2, 13, 30), createdAt = ts(2026, 12, 2, 13, 30),
            ),
        )

        // 招商银行 · 转账（同商户名）：无论自动入账、手动详情修改或 CSV 导入都绝不写入 merchant_memory
        val cmbTransfer = (UnifiedLedgerWriter.ingestInTx(
            db,
            CaptureSignal(
                source = CaptureSource.CMB_APP_NOTIF,
                packageName = PackageWhitelist.CMB,
                type = TxType.TRANSFER,
                amountCents = 10_000L,
                effectiveAmountCents = 0L,
                accountId = cmb.id,
                targetAccountId = campus.id,
                merchantRaw = raw,
                dedupHash = "cmb_tr_auto",
                occurredAt = ts(2026, 12, 2, 14, 0),
            ),
        ) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(norm, cmb.id, TxType.TRANSFER.name))

        val csvTransfer = """
            时间,类型,金额,账户,商户,分类,备注
            2026-12-02 14:15,转账,50.00,招商银行->校园卡,$raw,转账,
        """.trimIndent()
        assertEquals(1, CsvBillImporter.import(db, csvTransfer, updateBalance = false, zone = zone).insertedCount)
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(norm, cmb.id, TxType.TRANSFER.name))

        // 在账单详情修改 wxAutoId：只改单笔并记住后续新账单，不动历史 wxConfirmedId、IGNORED、招行收入、招行转账
        val ledgerVm = LedgerViewModel(db, zone)
        val outcome = ledgerVm.updateTxWithFutureInTx(wxAutoId, "dining", "东大食堂", applyToFuture = true, ts(2026, 12, 2, 15, 0))!!
        assertTrue(outcome.memoryUpdated)
        assertEquals(0, outcome.historyUpdatedCount)

        assertEquals("dining", db.transactionDao().findById(wxAutoId)!!.categoryId)
        assertEquals("东大食堂", db.transactionDao().findById(wxAutoId)!!.itemTitle)
        assertEquals("shopping", db.transactionDao().findById(wxConfirmedId)!!.categoryId)
        assertEquals(raw, db.transactionDao().findById(wxConfirmedId)!!.itemTitle)
        assertEquals("uncategorized", db.transactionDao().findById(wxIgnoredId)!!.categoryId)
        assertEquals(raw, db.transactionDao().findById(wxIgnoredId)!!.itemTitle)
        assertEquals("social_transfer", db.transactionDao().findById(cmbIncomeId)!!.categoryId)
        assertEquals(raw, db.transactionDao().findById(cmbIncomeId)!!.itemTitle)

        // 修改转账记录标题与分类：允许更新流水本身，但不得写入 TRANSFER 商户记忆
        ledgerVm.updateTxWithFutureInTx(cmbTransfer.id, "education", "东大充卡", applyToFuture = true, ts(2026, 12, 2, 15, 2))
        assertEquals("东大充卡", db.transactionDao().findById(cmbTransfer.id)!!.itemTitle)
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(norm, cmb.id, TxType.TRANSFER.name))

        // 为招商银行 · 收入独立改名为「东大退费」并改分类 education
        ledgerVm.updateTxWithFutureInTx(cmbIncomeId, "education", "东大退费", applyToFuture = true, ts(2026, 12, 2, 15, 5))
        assertEquals("东大退费", db.transactionDao().findById(cmbIncomeId)!!.itemTitle)
        assertEquals("education", db.transactionDao().findById(cmbIncomeId)!!.categoryId)
        assertEquals("shopping", db.transactionDao().findById(wxConfirmedId)!!.categoryId)
        assertEquals("东大食堂", db.transactionDao().findById(wxAutoId)!!.itemTitle)
        assertEquals("dining", db.transactionDao().findById(wxAutoId)!!.categoryId)

        // 商户记忆页（SettingsViewModel）改分类只覆盖同复合维度，且可覆盖 USER_CONFIRMED
        val settingsVm = SettingsViewModel(BackupRepository(db, ctx.contentResolver), db)
        val wxMem = db.ledgerExtrasDao().findExactMerchantMemory(norm, wx.id, TxType.EXPENSE.name)!!
        settingsVm.updateMerchantMemoryCategoryInTx(wxMem, "daily", ts(2026, 12, 2, 16, 0))
        assertEquals("daily", db.transactionDao().findById(wxConfirmedId)!!.categoryId)
        assertEquals("daily", db.transactionDao().findById(wxAutoId)!!.categoryId)
        assertEquals("education", db.transactionDao().findById(cmbIncomeId)!!.categoryId)

        // 新入账精确命中：微信支出命中 daily/东大食堂，支付宝支出不串台且独立建立记忆
        val nextWx = (UnifiedLedgerWriter.ingestInTx(
            db,
            CaptureSignal(
                source = CaptureSource.WECHAT_NOTIF, packageName = PackageWhitelist.WECHAT,
                type = TxType.EXPENSE, amountCents = 900L, accountId = wx.id,
                merchantRaw = raw, dedupHash = "wx_next", occurredAt = ts(2026, 12, 3, 9, 0),
            ),
        ) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity
        assertEquals("daily", nextWx.categoryId)
        assertEquals("东大食堂", nextWx.itemTitle)

        val nextAlipay = (UnifiedLedgerWriter.ingestInTx(
            db,
            CaptureSignal(
                source = CaptureSource.ALIPAY_NOTIF, packageName = PackageWhitelist.ALIPAY,
                type = TxType.EXPENSE, amountCents = 900L, accountId = alipay.id,
                merchantRaw = raw, dedupHash = "ali_next", occurredAt = ts(2026, 12, 3, 9, 10),
            ),
        ) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity
        assertEquals(raw, nextAlipay.itemTitle)
        val memories = db.ledgerExtrasDao().getAllMerchantMemories()
        assertTrue(memories.none { it.txType == TxType.TRANSFER.name })
        assertEquals(3, memories.count { it.merchantNormalized == norm })

        // 验证冷启动清理：若有历史遗留 TRANSFER 记忆行，deleteTransferMerchantMemories 可精确清除且 filterMerchantMemories 也会防御性隐藏
        db.ledgerExtrasDao().upsertMerchantMemory(
            MerchantMemoryEntity(norm, "social_transfer", 1, ts(2026, 12, 3, 9, 15), "", raw, cmb.id, TxType.TRANSFER.name),
        )
        assertTrue(
            filterMerchantMemories(db.ledgerExtrasDao().getAllMerchantMemories(), "", emptyMap()).none {
                it.txType == TxType.TRANSFER.name
            },
        )
        assertEquals(1, db.ledgerExtrasDao().deleteTransferMerchantMemories())
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(norm, cmb.id, TxType.TRANSFER.name))

        // 按复合键精准删除微信记忆，不影响招行收入与支付宝支出记忆
        db.ledgerExtrasDao().deleteMerchantMemoryEntities(listOf(wxMem))
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(norm, wx.id, TxType.EXPENSE.name))
        assertNotNull(db.ledgerExtrasDao().findExactMerchantMemory(norm, cmb.id, TxType.INCOME.name))
        assertNotNull(db.ledgerExtrasDao().findExactMerchantMemory(norm, alipay.id, TxType.EXPENSE.name))

        // 搜索同时支持账户名与交易类型检索
        val accountLabels = mapOf(cmb.id to formatAccountLabel(cmb), alipay.id to formatAccountLabel(alipay))
        val catNames = mapOf("education" to "学习", "uncategorized" to "待分类")
        val remaining = db.ledgerExtrasDao().getAllMerchantMemories()
        assertEquals(1, filterMerchantMemories(remaining, "收入", catNames, accountLabels).size)
        assertEquals(1, filterMerchantMemories(remaining, "4601", catNames, accountLabels).size)
    }

    @Test
    fun manualEntryExpenseRecordsScopedMemoryWhileIncomeAndExpenseStayValid() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val res = ManualLedger.record(
            db,
            ManualEntry.Draft(
                type = TxType.EXPENSE,
                amountCents = 1_200L,
                accountId = wx.id,
                categoryId = "dining",
                merchant = "测试小馆",
                occurredAt = ts(2026, 12, 3, 12, 0),
            ),
            nowMillis = ts(2026, 12, 3, 12, 0),
        )
        assertTrue(res is ManualLedger.Result.Inserted)
        assertNotNull(db.ledgerExtrasDao().findExactMerchantMemory(MerchantNormalizer.normalize("测试小馆"), wx.id, TxType.EXPENSE.name))
    }

    @Test
    fun backupCodecRoundTripsCompositeKeyAndFallsBackForLegacyBackup() = runBlocking {
        val repo = BackupRepository(db, ctx.contentResolver)
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val now = ts(2026, 12, 3, 10, 0)

        db.ledgerExtrasDao().upsertMerchantMemory(
            MerchantMemoryEntity("东北大学", "dining", 2, now, "东大食堂", "东北大学", wx.id, TxType.EXPENSE.name),
        )
        db.ledgerExtrasDao().upsertMerchantMemory(
            MerchantMemoryEntity("东北大学", "education", 1, now + 1, "东大退费", "东北大学", cmb.id, TxType.INCOME.name),
        )

        val exported = repo.exportText(now)
        assertTrue(exported.contains("\"account_id\":${wx.id}"))
        assertTrue(exported.contains("\"tx_type\":\"INCOME\""))
        assertTrue(repo.restoreText(exported) is RestoreResult.Restored)

        assertEquals("东大食堂", db.ledgerExtrasDao().findExactMerchantMemory("东北大学", wx.id, TxType.EXPENSE.name)?.displayAlias)
        assertEquals("东大退费", db.ledgerExtrasDao().findExactMerchantMemory("东北大学", cmb.id, TxType.INCOME.name)?.displayAlias)

        // 模拟旧版无 account_id / tx_type 字段：单条老数据降落到 (0L, "") 兜底行
        db.ledgerExtrasDao().deleteMerchantMemory("东北大学", cmb.id, TxType.INCOME.name)
        val singleExported = repo.exportText(now)
        val legacyJson = singleExported
            .replace(Regex(",?\"account_id\":\\d+"), "")
            .replace(Regex(",?\"tx_type\":\"[^\"]*\""), "")
        assertTrue(repo.restoreText(legacyJson) is RestoreResult.Restored)
        val fallbackRow = db.ledgerExtrasDao().findExactMerchantMemory("东北大学", 0L, "")!!
        assertEquals("东大食堂", fallbackRow.displayAlias)
        assertEquals(0L, fallbackRow.accountId)
        assertEquals("", fallbackRow.txType)
    }

    @Test
    fun quietToastControllerReplacesImmediatelyWithoutQueueing() {
        QuietToastController.show("已标记为本月支出")
        val first = QuietToastController.current.value!!
        assertEquals("已标记为本月支出", first.message)
        assertEquals(ToastTone.SUCCESS, first.tone)

        QuietToastController.show("已设为非本月支出")
        val second = QuietToastController.current.value!!
        assertEquals("已设为非本月支出", second.message)
        assertEquals(ToastTone.WARNING, second.tone)
        assertTrue(second.id > first.id)

        // 旧 id 过期回调不得误关新提示
        QuietToastController.dismiss(first.id)
        assertEquals(second.id, QuietToastController.current.value?.id)

        QuietToastController.show("操作失败：网络异常")
        val third = QuietToastController.current.value!!
        assertEquals("操作失败：网络异常", third.message)
        assertEquals(ToastTone.ERROR, third.tone)

        QuietToastController.dismiss(third.id)
        assertNull(QuietToastController.current.value)
    }

    @Test
    fun socialTransferSkipsMerchantMemoryUnlessExplicitAliasAndIsCleanedByStartupQuery() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val rawIn = "微信好友A"
        val rawOut = "微信好友B"
        val normIn = MerchantNormalizer.normalize(rawIn)
        val normOut = MerchantNormalizer.normalize(rawOut)

        // 1. 自动入账 categoryId = "social_transfer"（微信红包/转账支出与收入）均不写入 merchant_memory
        val outTx = (UnifiedLedgerWriter.ingestInTx(
            db,
            CaptureSignal(
                source = CaptureSource.WECHAT_NOTIF,
                packageName = PackageWhitelist.WECHAT,
                type = TxType.EXPENSE,
                amountCents = 2_000L,
                accountId = wx.id,
                merchantRaw = rawOut,
                fixedCategoryId = "social_transfer",
                dedupHash = "wx_red_out",
                occurredAt = ts(2026, 12, 3, 10, 0),
            ),
        ) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity
        UnifiedLedgerWriter.ingestInTx(
            db,
            CaptureSignal(
                source = CaptureSource.WECHAT_NOTIF,
                packageName = PackageWhitelist.WECHAT,
                type = TxType.INCOME,
                amountCents = 1_500L,
                accountId = wx.id,
                merchantRaw = rawIn,
                fixedCategoryId = "social_transfer",
                dedupHash = "wx_red_in",
                occurredAt = ts(2026, 12, 3, 10, 5),
            ),
        )
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(normOut, wx.id, TxType.EXPENSE.name))
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(normIn, wx.id, TxType.INCOME.name))

        // 2. 手动记账指定 categoryId = "social_transfer" 也不写入 merchant_memory
        val manualRes = ManualLedger.record(
            db,
            ManualEntry.Draft(
                type = TxType.EXPENSE,
                amountCents = 5_000L,
                accountId = cmb.id,
                categoryId = "social_transfer",
                merchant = "好友转账C",
                occurredAt = ts(2026, 12, 3, 10, 10),
            ),
            nowMillis = ts(2026, 12, 3, 10, 10),
        )
        assertTrue(manualRes is ManualLedger.Result.Inserted)
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(MerchantNormalizer.normalize("好友转账C"), cmb.id, TxType.EXPENSE.name))

        // 3. 详情页改为 social_transfer 且未设别名时仍不写；若用户显式输入非空别名才允许记录
        val ledgerVm = LedgerViewModel(db, zone)
        ledgerVm.updateTxWithFutureInTx(outTx.id, "social_transfer", "", applyToFuture = true, ts(2026, 12, 3, 10, 15))
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(normOut, wx.id, TxType.EXPENSE.name))

        // 4. 旧版遗留的 category_id = 'social_transfer' / tx_type = 'TRANSFER' 记忆被页面过滤且冷启动 SQL 一次清空
        db.ledgerExtrasDao().upsertMerchantMemory(
            MerchantMemoryEntity(normIn, "social_transfer", 2, ts(2026, 12, 3, 10, 20), "", rawIn, wx.id, TxType.INCOME.name),
        )
        db.ledgerExtrasDao().upsertMerchantMemory(
            MerchantMemoryEntity(normOut, "social_transfer", 1, ts(2026, 12, 3, 10, 21), "", rawOut, cmb.id, TxType.TRANSFER.name),
        )
        assertTrue(filterMerchantMemories(db.ledgerExtrasDao().getAllMerchantMemories(), "", emptyMap()).isEmpty())
        assertEquals(2, db.ledgerExtrasDao().deleteTransferMerchantMemories())
        assertTrue(db.ledgerExtrasDao().getAllMerchantMemories().isEmpty())
    }

    @Test
    fun uncheckedApplyToFutureUpdatesOnlyCurrentTxWithoutTouchingHistoryOrMemory() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val raw = "二食堂012"
        val norm = MerchantNormalizer.normalize(raw)

        val histTx = (UnifiedLedgerWriter.ingestInTx(
            db,
            CaptureSignal(
                source = CaptureSource.WECHAT_NOTIF,
                packageName = PackageWhitelist.WECHAT,
                type = TxType.EXPENSE,
                amountCents = 1_100L,
                accountId = wx.id,
                merchantRaw = raw,
                dedupHash = "hist_012",
                occurredAt = ts(2026, 12, 1, 12, 0),
            ),
        ) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity
        val curTx = (UnifiedLedgerWriter.ingestInTx(
            db,
            CaptureSignal(
                source = CaptureSource.WECHAT_NOTIF,
                packageName = PackageWhitelist.WECHAT,
                type = TxType.EXPENSE,
                amountCents = 1_100L,
                accountId = wx.id,
                merchantRaw = raw,
                dedupHash = "cur_012",
                occurredAt = ts(2026, 12, 2, 12, 0),
            ),
        ) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity
        val memBefore = db.ledgerExtrasDao().findExactMerchantMemory(norm, wx.id, TxType.EXPENSE.name)!!
        assertEquals("dining", memBefore.categoryId)
        assertEquals("", memBefore.displayAlias)

        // 取消勾选「记住并同步以后同名新账单」：仅改 curTx，既不动历史 histTx，也不覆写原有商户记忆
        val vm = LedgerViewModel(db, zone)
        val outcome = vm.updateTxWithFutureInTx(
            txId = curTx.id,
            categoryId = "daily",
            merchant = "青禾食堂米饭",
            applyToFuture = false,
            nowMillis = ts(2026, 12, 2, 12, 5),
        )!!
        assertFalse(outcome.memoryUpdated)
        assertEquals(0, outcome.historyUpdatedCount)

        val storedCur = db.transactionDao().findById(curTx.id)!!
        assertEquals("daily", storedCur.categoryId)
        assertEquals("青禾食堂米饭", storedCur.itemTitle)

        val storedHist = db.transactionDao().findById(histTx.id)!!
        assertEquals(histTx.categoryId, storedHist.categoryId)
        assertEquals(histTx.itemTitle, storedHist.itemTitle)

        val memAfter = db.ledgerExtrasDao().findExactMerchantMemory(norm, wx.id, TxType.EXPENSE.name)!!
        assertEquals(memBefore.categoryId, memAfter.categoryId)
        assertEquals(memBefore.displayAlias, memAfter.displayAlias)

        // 后续新单同样不会受本次单笔取消勾选修改的影响
        val nextTx = (UnifiedLedgerWriter.ingestInTx(
            db,
            CaptureSignal(
                source = CaptureSource.WECHAT_NOTIF,
                packageName = PackageWhitelist.WECHAT,
                type = TxType.EXPENSE,
                amountCents = 1_100L,
                accountId = wx.id,
                merchantRaw = raw,
                dedupHash = "next_012",
                occurredAt = ts(2026, 12, 3, 12, 0),
            ),
        ) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity
        assertEquals(histTx.categoryId, nextTx.categoryId)
        assertEquals(raw, nextTx.itemTitle)

        // 对于原本未建档的「待分类」商户，取消勾选后也绝不新建商户记忆
        val freshRaw = "校门口流动小摊"
        val freshNorm = MerchantNormalizer.normalize(freshRaw)
        val freshTxId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE,
                amountCents = 800L,
                effectiveAmountCents = 800L,
                accountId = wx.id,
                merchantRaw = freshRaw,
                merchantNormalized = freshNorm,
                itemTitle = freshRaw,
                categoryId = "uncategorized",
                dedupHash = "fresh_stall_1",
                occurredAt = ts(2026, 12, 3, 13, 0),
                createdAt = ts(2026, 12, 3, 13, 0),
            ),
        )
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(freshNorm, wx.id, TxType.EXPENSE.name))
        val freshOutcome = vm.updateTxWithFutureInTx(freshTxId, "dining", "烤冷面摊", applyToFuture = false, ts(2026, 12, 3, 13, 5))!!
        assertFalse(freshOutcome.memoryUpdated)
        assertEquals("dining", db.transactionDao().findById(freshTxId)!!.categoryId)
        assertEquals("烤冷面摊", db.transactionDao().findById(freshTxId)!!.itemTitle)
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(freshNorm, wx.id, TxType.EXPENSE.name))
    }

    @Test
    fun checkedApplyToFutureLeavesHistoryAloneAndAutoSyncsFutureOrders() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val raw = "南湖超市收银台"
        val norm = MerchantNormalizer.normalize(raw)

        val histTx = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 900L, effectiveAmountCents = 900L,
                accountId = wx.id, merchantRaw = raw, merchantNormalized = norm, itemTitle = raw,
                categoryId = "shopping", classifyTier = ClassifyTier.TIER2_RULE,
                reviewStatus = ReviewStatus.USER_CONFIRMED, dedupHash = "nh_hist",
                occurredAt = ts(2026, 12, 1, 18, 0), createdAt = ts(2026, 12, 1, 18, 0),
            ),
        )
        val curTx = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 1_200L, effectiveAmountCents = 1_200L,
                accountId = wx.id, merchantRaw = raw, merchantNormalized = norm, itemTitle = raw,
                categoryId = "uncategorized", classifyTier = ClassifyTier.UNCLASSIFIED,
                reviewStatus = ReviewStatus.PENDING, dedupHash = "nh_cur",
                occurredAt = ts(2026, 12, 2, 18, 0), createdAt = ts(2026, 12, 2, 18, 0),
            ),
        )

        // 默认勾选「记住并同步以后同名新账单」：改当前、不动历史、后续新单自动套用
        val vm = LedgerViewModel(db, zone)
        val outcome = vm.updateTxWithFutureInTx(
            txId = curTx,
            categoryId = "daily",
            merchant = "新月小卖部",
            applyToFuture = true,
            nowMillis = ts(2026, 12, 2, 18, 5),
        )!!
        assertTrue(outcome.memoryUpdated)
        assertEquals(0, outcome.historyUpdatedCount)

        // 历史账单纹丝不动
        val storedHist = db.transactionDao().findById(histTx)!!
        assertEquals("shopping", storedHist.categoryId)
        assertEquals(raw, storedHist.itemTitle)

        // 未来新单自动同步新分类与别名
        val futureTx = (UnifiedLedgerWriter.ingestInTx(
            db,
            CaptureSignal(
                source = CaptureSource.WECHAT_NOTIF,
                packageName = PackageWhitelist.WECHAT,
                type = TxType.EXPENSE,
                amountCents = 1_500L,
                accountId = wx.id,
                merchantRaw = raw,
                dedupHash = "nh_future",
                occurredAt = ts(2026, 12, 3, 18, 0),
            ),
        ) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity
        assertEquals("daily", futureTx.categoryId)
        assertEquals("新月小卖部", futureTx.itemTitle)
    }

    @Test
    fun convertExpenseToTransferHandlesWeChatToCampusAndRoundTrips4602AndRespectsGuards() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val card4602Id = db.accountDao().upsertAccount(
            AccountEntity(
                name = "万事达",
                type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET,
                accountKey = "CMB_4602",
                bankName = "招商银行",
                cardLast4 = "4602",
                balanceCents = 1_058L,
            ),
        )
        db.accountDao().updateBalance(wx.id, 10_000L, ts(2026, 12, 1, 0, 0))
        db.accountDao().updateBalance(campus.id, 2_000L, ts(2026, 12, 1, 0, 0))
        db.accountDao().updateBalance(cmb.id, 50_000L, ts(2026, 12, 1, 0, 0))

        // 1. 微信支付 50 元给「东北大学」（误记为普通餐饮支出）-> 转为内部转账给校园卡
        val wxPayCampusId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE,
                amountCents = 5_000L,
                effectiveAmountCents = 5_000L,
                accountId = wx.id,
                merchantRaw = "东北大学",
                merchantNormalized = MerchantNormalizer.normalize("东北大学"),
                itemTitle = "东北大学",
                categoryId = "dining",
                classifyTier = ClassifyTier.TIER2_RULE,
                reviewStatus = ReviewStatus.AUTO_CONFIRMED,
                balanceApplied = true,
                dedupHash = "wx_campus_50",
                occurredAt = ts(2026, 12, 16, 10, 0),
                createdAt = ts(2026, 12, 16, 10, 0),
            ),
        )
        val enabledAccounts = db.accountDao().getEnabled().map { acc ->
            Account(
                id = acc.id,
                name = acc.name,
                type = acc.type,
                kind = acc.kind,
                accountKey = acc.accountKey,
                bankName = acc.bankName,
                cardLast4 = acc.cardLast4,
                balanceCents = acc.balanceCents,
                isIncludedInNetWorth = acc.isIncludedInNetWorth,
                isEnabled = acc.isEnabled,
                updatedAt = acc.updatedAt,
            )
        }
        val categories = db.accountDao().getCategories().associate { it.id to it.name }
        val savedWxTx = db.transactionDao().findById(wxPayCampusId)!!
        val detail = LedgerPresenter.detail(
            Transaction(
                id = savedWxTx.id,
                type = savedWxTx.type,
                amountCents = savedWxTx.amountCents,
                effectiveAmountCents = savedWxTx.effectiveAmountCents,
                accountId = savedWxTx.accountId,
                targetAccountId = savedWxTx.targetAccountId,
                orderId = savedWxTx.orderId,
                merchantRaw = savedWxTx.merchantRaw,
                merchantNormalized = savedWxTx.merchantNormalized,
                itemTitle = savedWxTx.itemTitle,
                categoryId = savedWxTx.categoryId,
                classifyTier = savedWxTx.classifyTier,
                isFirstSeen = savedWxTx.isFirstSeen,
                reviewStatus = savedWxTx.reviewStatus,
                enrichmentState = savedWxTx.enrichmentState,
                refundOfTxId = savedWxTx.refundOfTxId,
                aaReceivableId = savedWxTx.aaReceivableId,
                dedupHash = savedWxTx.dedupHash,
                occurredAt = savedWxTx.occurredAt,
                createdAt = savedWxTx.createdAt,
                excludeFromBudget = savedWxTx.excludeFromBudget,
                excludeFromStats = savedWxTx.excludeFromStats,
                balanceApplied = savedWxTx.balanceApplied,
                monthlySpread = savedWxTx.monthlySpread,
            ),
            enabledAccounts,
            categories,
            zone,
        )
        assertTrue(detail.canConvertExpenseToTransfer)
        assertTrue(detail.transferTargets.any { it.accountId == campus.id })
        assertTrue(detail.transferTargets.any { it.accountId == card4602Id && it.label.contains("4602") })
        assertFalse(detail.transferTargets.any { it.accountId == wx.id })

        val vm = LedgerViewModel(db, zone)
        val campusRes = vm.convertExpenseToTransferInTx(wxPayCampusId, campus.id, ts(2026, 12, 16, 10, 5))
        assertTrue(campusRes is LedgerViewModel.ConvertToTransferResult.Converted)
        assertTrue((campusRes as LedgerViewModel.ConvertToTransferResult.Converted).balanceUpdated)

        val convertedCampusTx = db.transactionDao().findById(wxPayCampusId)!!
        assertEquals(TxType.TRANSFER, convertedCampusTx.type)
        assertEquals(campus.id, convertedCampusTx.targetAccountId)
        assertEquals(0L, convertedCampusTx.effectiveAmountCents)
        assertEquals("social_transfer", convertedCampusTx.categoryId)
        assertEquals(ReviewStatus.USER_CONFIRMED, convertedCampusTx.reviewStatus)
        assertEquals(7_000L, db.accountDao().findById(campus.id)!!.balanceCents)
        assertEquals(10_000L, db.accountDao().findById(wx.id)!!.balanceCents)
        assertNull(db.ledgerExtrasDao().findExactMerchantMemory(convertedCampusTx.merchantNormalized, wx.id, TxType.TRANSFER.name))

        // 2. 误将「招商银行 -> 万事达(4602) 30元」改为普通支出后，可以再次改回内部转账且 4602 余额严格互逆还原
        val transfer30Id = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.TRANSFER,
                amountCents = 3_000L,
                effectiveAmountCents = 0L,
                accountId = cmb.id,
                targetAccountId = card4602Id,
                merchantRaw = "转账给尾号4602",
                merchantNormalized = MerchantNormalizer.normalize("转账给尾号4602"),
                itemTitle = "转账给尾号4602",
                categoryId = "social_transfer",
                classifyTier = ClassifyTier.TIER2_RULE,
                reviewStatus = ReviewStatus.AUTO_CONFIRMED,
                balanceApplied = true,
                dedupHash = "tr_4602_30",
                occurredAt = ts(2026, 12, 16, 11, 0),
                createdAt = ts(2026, 12, 16, 11, 0),
            ),
        )
        assertTrue(vm.convertTransferToExpenseInTx(transfer30Id, ts(2026, 12, 16, 11, 1)))
        assertEquals(-1_942L, db.accountDao().findById(card4602Id)!!.balanceCents)
        assertEquals(TxType.EXPENSE, db.transactionDao().findById(transfer30Id)!!.type)

        val roundTripRes = vm.convertExpenseToTransferInTx(transfer30Id, card4602Id, ts(2026, 12, 16, 11, 2))
        assertTrue(roundTripRes is LedgerViewModel.ConvertToTransferResult.Converted)
        val restoredTx = db.transactionDao().findById(transfer30Id)!!
        assertEquals(TxType.TRANSFER, restoredTx.type)
        assertEquals(card4602Id, restoredTx.targetAccountId)
        assertEquals(0L, restoredTx.effectiveAmountCents)
        assertEquals(1_058L, db.accountDao().findById(card4602Id)!!.balanceCents)

        // 3. balanceApplied=false 的账单转内部转账不得篡改目标账户余额；已拆 AA / IGNORED 支出禁止转换
        val unappliedExpenseId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE,
                amountCents = 2_000L,
                effectiveAmountCents = 2_000L,
                accountId = wx.id,
                merchantRaw = "校园卡充值(未计余额)",
                merchantNormalized = "校园卡充值未计余额",
                itemTitle = "校园卡充值",
                categoryId = "uncategorized",
                balanceApplied = false,
                dedupHash = "unapplied_20",
                occurredAt = ts(2026, 12, 16, 12, 0),
                createdAt = ts(2026, 12, 16, 12, 0),
            ),
        )
        val unappliedRes = vm.convertExpenseToTransferInTx(unappliedExpenseId, campus.id, ts(2026, 12, 16, 12, 1))
        assertTrue(unappliedRes is LedgerViewModel.ConvertToTransferResult.Converted)
        assertFalse((unappliedRes as LedgerViewModel.ConvertToTransferResult.Converted).balanceUpdated)
        assertEquals(7_000L, db.accountDao().findById(campus.id)!!.balanceCents)

        val aaExpenseId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE,
                amountCents = 4_000L,
                effectiveAmountCents = 4_000L,
                accountId = wx.id,
                merchantRaw = "聚餐 AA",
                merchantNormalized = "聚餐aa",
                itemTitle = "聚餐 AA",
                categoryId = "dining",
                dedupHash = "aa_guard",
                occurredAt = ts(2026, 12, 16, 12, 30),
                createdAt = ts(2026, 12, 16, 12, 30),
            ),
        )
        assertTrue(vm.splitAaByHeadcountInTx(aaExpenseId, 2, ts(2026, 12, 16, 12, 31)))
        val aaRes = vm.convertExpenseToTransferInTx(aaExpenseId, campus.id, ts(2026, 12, 16, 12, 32))
        assertTrue(aaRes is LedgerViewModel.ConvertToTransferResult.Rejected)
    }
}
