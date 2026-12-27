package com.quietledger.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.backup.BackupCodec
import com.quietledger.app.core.backup.BackupPayload
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.CsvExporter
import com.quietledger.app.core.backup.DecodeResult
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.SeedData
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.ledger.TxRemoval
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.engine.rpa.RpaConfig
import com.quietledger.app.core.engine.wechat.WeChatBillParser
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.inbox.InboxViewModel
import com.quietledger.app.feature.lab.DemoReplay
import com.quietledger.app.feature.ledger.common.LedgerVisuals
import com.quietledger.app.feature.ledger.home.ManualEntryForm
import com.quietledger.app.feature.ledger.home.ManualLedger
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

/**
 * 综合优化回归测试：锁定本次修复的 P0/P1/P2 问题，防止后续演进回退。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OptimizationRegressionTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String
    private val now = 1_800_000_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        rulesJson = context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        LedgerCaptureBridge.installRules(rulesJson)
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
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun testRpaLoginKeywordDetectionWorksInCorrectDirection() {
        assertTrue(RpaConfig.isLoginScreen(listOf("统一身份认证", "请先登录", "忘记密码")))
        assertTrue(RpaConfig.isLoginScreen(listOf("手机验证码登录")))
        assertFalse("单字确认/码等普通文案不得误触登录中止", RpaConfig.isLoginScreen(listOf("确认", "码", "录", "二食堂")))
        assertFalse("校园卡主页修改查询密码菜单不得误判为登录页", RpaConfig.isLoginScreen(listOf("校园卡", "去刷码", "交易明细", "修改查询密码")))
        assertTrue(RpaConfig.isTargetRoot(RpaConfig.TARGET_PACKAGE))
        assertFalse("宿主自身包名不得被识别为目标窗口根", RpaConfig.isTargetRoot("com.quietledger.app"))
        assertFalse(RpaConfig.isTargetRoot(null))
    }

    @Test
    fun testWeChatBillParserRequiresBillPageAnchor() {
        val chatBubble = listOf("群聊(5)", "张三", "午饭一共50元", "-50.00", "好的收到")
        assertTrue("无账单锚点的聊天文本不得误解析为账单行", WeChatBillParser.parseNodes(chatBubble, now).isEmpty())

        val billPage = listOf("全部交易", "今天 12:00", "瑞幸咖啡", "-18.00")
        assertEquals(1, WeChatBillParser.parseNodes(billPage, now).size)
    }

    @Test
    fun testDeleteHuabeiRepaymentRestoresLiabilityBalance() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val huabei = db.accountDao().findByAccountKey("ALIPAY_HUABEI")!!
        db.accountDao().setEnabled(huabei.id, true)
        db.accountDao().updateBalance(cmb.id, 80_000L, now)
        db.accountDao().updateBalance(huabei.id, 30_000L, now)

        val txId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.TRANSFER, amountCents = 20_000L, effectiveAmountCents = 0L,
                accountId = cmb.id, targetAccountId = huabei.id,
                merchantRaw = "花呗还款", merchantNormalized = "花呗还款", itemTitle = "花呗还款",
                categoryId = "social_transfer", classifyTier = ClassifyTier.TIER2_RULE,
                reviewStatus = ReviewStatus.AUTO_CONFIRMED, enrichmentState = EnrichmentState.RAW,
                dedupHash = "huabei-repay-delete-test", occurredAt = now - 1_000L, createdAt = now,
            ),
        )

        val result = TxRemovalLedger.remove(db, txId, now)
        assertTrue(result is TxRemovalLedger.Result.RemovedWithBalance)
        assertEquals("招行应加回 20000 分", 100_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals("花呗待还负债应恢复增加 20000 分", 50_000L, db.accountDao().findById(huabei.id)!!.balanceCents)
    }

    @Test
    fun testTxRemovalPureRuleLiabilityFlag() {
        val snap = TxRemoval.Snapshot(
            id = 1L, type = TxType.TRANSFER, amountCents = 5_000L,
            accountId = 1L, targetAccountId = 5L,
            reviewStatus = ReviewStatus.AUTO_CONFIRMED, enrichmentState = EnrichmentState.RAW,
            refundOfTxId = null, aaReceivableId = null, targetIsLiability = true,
        )
        assertEquals(mapOf(1L to 5_000L, 5L to 5_000L), TxRemoval.balanceDeltas(snap))
    }

    @Test
    fun testInboxIgnoreAndRestoreMirrorWalletBalance() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        db.accountDao().updateBalance(wx.id, 9_000L, now)
        val txId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 1_000L, effectiveAmountCents = 1_000L,
                accountId = wx.id, merchantRaw = "误抓商户", merchantNormalized = "误抓商户",
                itemTitle = "误抓商户", categoryId = "uncategorized",
                reviewStatus = ReviewStatus.PENDING, dedupHash = "ignore-balance-test",
                occurredAt = now - 1_000L, createdAt = now,
            ),
        )
        val vm = InboxViewModel(db)
        // 收件箱不再提供忽略/恢复，直接删除会回滚余额；若删除历史 IGNORED 记录则不再重复退钱
        com.quietledger.app.feature.ledger.ledger.TxRemovalLedger.remove(db, txId, now)
        assertEquals("删除支出应退回余额", 10_000L, db.accountDao().findById(wx.id)!!.balanceCents)

        val ignoredTxId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 1_000L, effectiveAmountCents = 1_000L,
                accountId = wx.id, merchantRaw = "历史忽略", merchantNormalized = "历史忽略",
                itemTitle = "历史忽略", categoryId = "uncategorized",
                reviewStatus = ReviewStatus.IGNORED, dedupHash = "legacy-ignored-test",
                occurredAt = now - 500L, createdAt = now,
            ),
        )
        com.quietledger.app.feature.ledger.ledger.TxRemovalLedger.remove(db, ignoredTxId, now)
        assertEquals("删除历史 IGNORED 记录不得重复退钱", 10_000L, db.accountDao().findById(wx.id)!!.balanceCents)
    }

    @Test
    fun testRestoreOldBackupReSeedsBuiltInCategories() = runBlocking {
        val repo = BackupRepository(db, context.contentResolver)
        val full = BackupCodec.decode(repo.exportText(now)) as DecodeResult.Valid
        val oldCategories = full.payload.rows("categories").take(4)
        val oldPayload = BackupPayload.of(
            now,
            full.payload.tables.mapValues { (k, v) -> if (k == "categories") oldCategories else v.rows },
        )
        val restored = repo.restoreText(BackupCodec.encode(oldPayload))
        assertTrue(restored is RestoreResult.Restored)
        assertEquals(
            "恢复老备份后应自动补齐内置分类避免外键失败",
            SeedData.categories().size,
            db.accountDao().countCategories(),
        )
    }

    @Test
    fun testCsvExporterEscapesFormulaInjection() {
        assertEquals("'=CMD()", CsvExporter.escape("=CMD()"))
        assertEquals("\"'=1+1,2\"", CsvExporter.escape("=1+1,2"))
        assertEquals("'+SUM(A1)", CsvExporter.escape("+SUM(A1)"))
        assertEquals("'-100", CsvExporter.escape("-100"))
        assertEquals("'@user", CsvExporter.escape("@user"))
    }

    @Test
    fun testManualLedgerTeachesMerchantMemoryAndSupportsEarlierDays() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val res = ManualLedger.record(
            db,
            ManualEntry.Draft(1_500L, TxType.EXPENSE, cmb.id, "transport", "滴滴专车", now - 2_000L),
            now,
        )
        assertTrue(res is ManualLedger.Result.Inserted)
        val mem = db.ledgerExtrasDao().findMerchantMemory("滴滴专车")
        assertNotNull("手记指定商户与分类应写入记忆库", mem)
        assertEquals("transport", mem!!.categoryId)

        val shanghai = ZoneId.of("Asia/Shanghai")
        val nowDraft = ManualEntryForm.timeDraftFromMillis(now, shanghai)
        val todayKeepingTime = ManualEntryForm.todayPreservingTime(
            nowDraft.copy(year = "2026", month = "10", day = "01", hour = "08", minute = "15"),
            now,
            shanghai,
        )
        assertEquals("08", todayKeepingTime.hour)
        assertEquals("15", todayKeepingTime.minute)
        assertEquals(nowDraft.year, todayKeepingTime.year)
        assertEquals(nowDraft.month, todayKeepingTime.month)
        assertEquals(nowDraft.day, todayKeepingTime.day)
    }

    @Test
    fun testManualEntryFormTimeShortcutsAndStrictValidation() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val refNow = java.time.LocalDateTime.of(2026, 12, 1, 20, 35)
            .atZone(shanghai).toInstant().toEpochMilli()

        // 1. 「现在」精确填充年/月/日/时/分
        val nowDraft = ManualEntryForm.timeDraftFromMillis(refNow, shanghai)
        assertEquals("2026", nowDraft.year)
        assertEquals("12", nowDraft.month)
        assertEquals("01", nowDraft.day)
        assertEquals("20", nowDraft.hour)
        assertEquals("35", nowDraft.minute)
        assertEquals(refNow, ManualEntryForm.parseOccurredAt(nowDraft, shanghai))

        // 2. 「今天」仅把年月日切回今天，保留已填的时分
        val edited = nowDraft.copy(year = "2026", month = "11", day = "15", hour = "09", minute = "05")
        val todayKept = ManualEntryForm.todayPreservingTime(edited, refNow, shanghai)
        assertEquals(ManualEntryForm.TimeDraft("2026", "12", "01", "09", "05"), todayKept)

        // 3. 手动填写合法年月日时分 -> 生成精确 LedgerZone 时间戳与草稿
        val validState = ManualEntryForm.State(
            amountDraft = "18.50",
            type = TxType.EXPENSE,
            accountId = 1L,
            categoryId = "dining",
            merchant = "二食堂",
            timeDraft = ManualEntryForm.TimeDraft("2026", "11", "28", "12", "20"),
        )
        assertTrue(ManualEntryForm.canSave(validState, accountExists = true, zone = shanghai))
        val draft = ManualEntryForm.toDraft(validState, zone = shanghai)!!
        assertEquals(
            java.time.LocalDateTime.of(2026, 11, 28, 12, 20).atZone(shanghai).toInstant().toEpochMilli(),
            draft.occurredAt,
        )

        // 4. 非法日期时间拦截（2 月 30 日、25 时、60 分、缺项）
        val feb30 = validState.copy(timeDraft = ManualEntryForm.TimeDraft("2026", "02", "30", "12", "00"))
        assertTrue(ManualEntryForm.timeInvalid(feb30.timeDraft, shanghai))
        assertFalse(ManualEntryForm.canSave(feb30, accountExists = true, zone = shanghai))
        assertNull(ManualEntryForm.toDraft(feb30, zone = shanghai))

        val hour25 = validState.copy(timeDraft = ManualEntryForm.TimeDraft("2026", "12", "01", "25", "00"))
        assertTrue(ManualEntryForm.timeInvalid(hour25.timeDraft, shanghai))
        assertFalse(ManualEntryForm.canSave(hour25, accountExists = true, zone = shanghai))

        val minute60 = validState.copy(timeDraft = ManualEntryForm.TimeDraft("2026", "12", "01", "12", "60"))
        assertTrue(ManualEntryForm.timeInvalid(minute60.timeDraft, shanghai))
        assertFalse(ManualEntryForm.canSave(minute60, accountExists = true, zone = shanghai))
    }

    @Test
    fun testDemoReplayPreservesUncalibratedNullBalance() = runBlocking {
        DemoReplay.replay(db, rulesJson, now)
        assertNull(
            "未校准账户跑演示回放后仍应保持 null，不能变成 0",
            db.accountDao().findByAccountKey("CMB_4601")!!.balanceCents,
        )
    }

    @Test
    fun testLedgerVisualsCoversAllBuiltInCategories() {
        SeedData.categories().filter { it.id != SeedData.CATEGORY_UNCATEGORIZED }.forEach { cat ->
            assertFalse(
                "分类 ${cat.id} 不应退化为默认图标",
                LedgerVisuals.ofCategory(cat.id) == LedgerVisuals.fallback,
            )
        }
    }

    @Test
    fun testRuleCacheReusesParsedObject() {
        val first = LedgerCaptureBridge.parseRules(rulesJson)
        val second = LedgerCaptureBridge.parseRules(rulesJson)
        assertSame(first, second)
    }

    @Test
    fun testLedgerViewModelUpdateTxUpdatesRowAndMemory() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val txId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 2_000L, effectiveAmountCents = 2_000L,
                accountId = cmb.id, merchantRaw = "未知小店", merchantNormalized = "未知小店",
                itemTitle = "未知小店", categoryId = "uncategorized",
                reviewStatus = ReviewStatus.AUTO_CONFIRMED, dedupHash = "update-tx-test",
                occurredAt = now - 1_000L, createdAt = now,
            ),
        )
        val vm = LedgerViewModel(db, ZoneId.of("Asia/Shanghai"))
        assertTrue(vm.updateTxInTx(txId, "medical", "益丰大药房", now))
        val updated = db.transactionDao().findById(txId)!!
        assertEquals("严禁篡改原 merchantRaw", "未知小店", updated.merchantRaw)
        assertEquals("新别名存入 itemTitle", "益丰大药房", updated.itemTitle)
        assertEquals("medical", updated.categoryId)
        assertEquals(ClassifyTier.TIER1_MEMORY, updated.classifyTier)
        assertEquals(ReviewStatus.USER_CONFIRMED, updated.reviewStatus)
        val mem = db.ledgerExtrasDao().findMerchantMemory("未知小店")!!
        assertEquals("medical", mem.categoryId)
        assertEquals("益丰大药房", mem.displayAlias)
        assertEquals("未知小店", mem.rawSample)
    }

    @Test
    fun testCampusSyncTouchesUpdatedAtWhenRecordsProcessed() = runBlocking {
        val campusBefore = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        assertEquals(0L, campusBefore.updatedAt)
        val record = com.quietledger.app.core.engine.campus.CampusBillRecord(
            merchant = "餐费支出-一食堂",
            occurredAt = now - 5_000L,
            amountCents = 1_200L,
            isCredit = false,
            type = TxType.EXPENSE,
            dedupHash = "campus-touch-test",
        )
        val outcome = com.quietledger.app.feature.capture.accessibility.CampusLedgerWriter.write(
            db, listOf(record), rulesJson, nowMillis = now,
        )
        assertEquals(1, outcome.inserted)
        val campusAfter = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        assertEquals(now, campusAfter.updatedAt)
    }
}
