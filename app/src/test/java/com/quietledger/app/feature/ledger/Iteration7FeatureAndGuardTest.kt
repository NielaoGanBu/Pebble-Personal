package com.quietledger.app.feature.ledger

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.CsvBillImporter
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.campus.CampusEcardApiClient
import com.quietledger.app.core.engine.cmb.CmbBillRow
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.engine.ledger.TransferRules
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKeys
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.BudgetConfig
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.work.EveningReviewReminderPolicy
import com.quietledger.app.core.work.EveningReviewReminderStore
import com.quietledger.app.core.engine.budget.BudgetCalculator
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import com.quietledger.app.feature.capture.accessibility.CmbBillWriter
import com.quietledger.app.feature.capture.ecard.CampusEcardSyncCoordinator
import com.quietledger.app.feature.ledger.home.HomePresenter
import com.quietledger.app.feature.ledger.ledger.LedgerFilter
import com.quietledger.app.feature.ledger.ledger.LedgerPresenter
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import com.quietledger.app.feature.settings.SettingsViewModel
import com.quietledger.app.feature.settings.filterMerchantMemories
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Iteration7FeatureAndGuardTest {

    private lateinit var ctx: Context
    private lateinit var db: AppDatabase
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, h: Int, min: Int): Long =
        LocalDate.of(y, m, d).atTime(h, min).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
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
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun backupRoundTripAndLegacyFallbackForExcludeFromStats() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val repo = BackupRepository(db, ctx.contentResolver)
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 8_000L, effectiveAmountCents = 8_000L,
                accountId = wx.id, merchantRaw = "上月补交房租", merchantNormalized = "上月补交房租",
                itemTitle = "房租", categoryId = "daily", dedupHash = "h_stats_backup",
                occurredAt = ts(2026, 11, 20, 12, 0), createdAt = ts(2026, 11, 20, 12, 0),
                excludeFromStats = true,
            ),
        )
        val exported = repo.exportText(ts(2026, 11, 30, 10, 0))
        assertTrue(exported.contains("\"exclude_from_stats\":1"))

        // 验证带 exclude_from_stats 的完整往返还原
        assertTrue(repo.restoreText(exported) is RestoreResult.Restored)
        assertTrue(db.transactionDao().findByDedupHash("h_stats_backup")!!.excludeFromStats)

        // 剥离 exclude_from_stats 模拟旧版 v4 备份恢复，缺省 false
        val legacyJson = exported.replace(Regex(",?\"exclude_from_stats\":(0|1)"), "")
        assertFalse(legacyJson.contains("exclude_from_stats"))
        assertTrue(repo.restoreText(legacyJson) is RestoreResult.Restored)
        assertFalse(db.transactionDao().findByDedupHash("h_stats_backup")!!.excludeFromStats)
    }

    @Test
    fun statsRulesComputeTotalAndNetSeparatelyWithExcludeFromStats() {
        val originId = 10L
        val octOriginAt = ts(2026, 10, 28, 12, 0)
        val txs = listOf(
            // 普通消费 ¥100
            Transaction(id = 1L, type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 10_000L,
                accountId = 1L, categoryId = "dining", dedupHash = "e1", occurredAt = ts(2026, 11, 2, 12, 0)),
            // 非本月支出 ¥500（不计入净支出，计入本月总支出）
            Transaction(id = 2L, type = TxType.EXPENSE, amountCents = 50_000L, effectiveAmountCents = 50_000L,
                accountId = 1L, categoryId = "daily", dedupHash = "e2", occurredAt = ts(2026, 11, 3, 12, 0),
                excludeFromStats = true),
            // AA 垫付实付 ¥200、自付 ¥100（总支出计 ¥200，净支出计 ¥100）
            Transaction(id = 3L, type = TxType.EXPENSE, amountCents = 20_000L, effectiveAmountCents = 10_000L,
                accountId = 1L, categoryId = "dining", aaReceivableId = 7L, dedupHash = "e3", occurredAt = ts(2026, 11, 4, 12, 0)),
            // 已忽略支出 ¥30（总支出与净支出均不计）
            Transaction(id = 4L, type = TxType.EXPENSE, amountCents = 3_000L, effectiveAmountCents = 0L,
                accountId = 1L, categoryId = "dining", reviewStatus = ReviewStatus.IGNORED,
                dedupHash = "e4", occurredAt = ts(2026, 11, 5, 12, 0)),
            // 普通收入 ¥3000
            Transaction(id = 5L, type = TxType.INCOME, amountCents = 300_000L, effectiveAmountCents = 300_000L,
                accountId = 1L, categoryId = "social_transfer", dedupHash = "i1", occurredAt = ts(2026, 11, 6, 12, 0)),
            // 非本月收入 ¥2000（计入本月总收入，不计入本月净收入）
            Transaction(id = 6L, type = TxType.INCOME, amountCents = 200_000L, effectiveAmountCents = 200_000L,
                accountId = 1L, categoryId = "social_transfer", dedupHash = "i2", occurredAt = ts(2026, 11, 7, 12, 0),
                excludeFromStats = true),
            // AA 回款 ¥100（计入本月总收入，不计入净收入）
            Transaction(id = 7L, type = TxType.INCOME, amountCents = 10_000L, effectiveAmountCents = 10_000L,
                accountId = 1L, categoryId = "social_transfer", aaReceivableId = 7L,
                dedupHash = "i3", occurredAt = ts(2026, 11, 8, 12, 0)),
            // 跨月退款 ¥40（原支出在 10 月：总收入不再包含退款，净收入保留跨月退款口径）
            Transaction(id = 8L, type = TxType.INCOME, amountCents = 4_000L, effectiveAmountCents = 4_000L,
                accountId = 1L, categoryId = "shopping", refundOfTxId = originId,
                dedupHash = "i4", occurredAt = ts(2026, 11, 9, 12, 0)),
        )
        val origins = mapOf(originId to octOriginAt)
        assertEquals(80_000L, StatsRules.totalExpenseCents(txs))
        assertEquals(20_000L, StatsRules.netExpenseCents(txs))
        assertEquals(510_000L, StatsRules.totalIncomeCents(txs))
        assertEquals(304_000L, StatsRules.netIncomeCents(txs, zone, origins))
    }

    @Test
    fun toggleExcludeFromStatsUpdatesLedgerStatsWithoutAffectingBudget() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val expId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 15_000L, effectiveAmountCents = 15_000L,
                accountId = wx.id, merchantRaw = "大额囤货", merchantNormalized = "大额囤货",
                itemTitle = "囤货", categoryId = "shopping", reviewStatus = ReviewStatus.AUTO_CONFIRMED,
                dedupHash = "h_toggle_exp", occurredAt = ts(2026, 11, 20, 14, 0), createdAt = ts(2026, 11, 20, 14, 0),
            ),
        )
        val incId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 50_000L, effectiveAmountCents = 50_000L,
                accountId = wx.id, merchantRaw = "报销", merchantNormalized = "报销",
                itemTitle = "报销", categoryId = "social_transfer", reviewStatus = ReviewStatus.AUTO_CONFIRMED,
                dedupHash = "h_toggle_inc", occurredAt = ts(2026, 11, 20, 15, 0), createdAt = ts(2026, 11, 20, 15, 0),
            ),
        )
        val vm = LedgerViewModel(db, zone)
        assertEquals(true to TxType.EXPENSE, vm.toggleExcludeFromStatsInTx(expId))
        assertEquals(true to TxType.INCOME, vm.toggleExcludeFromStatsInTx(incId))
        assertTrue(db.transactionDao().findById(expId)!!.excludeFromStats)
        assertTrue(db.transactionDao().findById(incId)!!.excludeFromStats)

        val accounts = listOf(Account(wx.id, wx.name, AccountType.WECHAT_BALANCE, AccountKind.ASSET, wx.accountKey, balanceCents = 100_000L))
        val domainTxs = db.transactionDao().findBetween(ts(2026, 11, 1, 0, 0), ts(2026, 12, 1, 0, 0))
            .map { e ->
                Transaction(
                    id = e.id, type = e.type, amountCents = e.amountCents, effectiveAmountCents = e.effectiveAmountCents,
                    accountId = e.accountId, categoryId = e.categoryId, reviewStatus = e.reviewStatus,
                    dedupHash = e.dedupHash, occurredAt = e.occurredAt, createdAt = e.createdAt,
                    excludeFromBudget = e.excludeFromBudget, excludeFromStats = e.excludeFromStats,
                )
            }
        val ledgerState = LedgerPresenter.present(accounts, mapOf("shopping" to "购物", "social_transfer" to "人情/转账"),
            domainTxs, YearMonth.of(2026, 11), LedgerFilter(), ts(2026, 11, 20, 18, 0), zone)
        assertEquals(15_000L, ledgerState.summary.totalExpenseCents)
        assertEquals(0L, ledgerState.summary.netExpenseCents)
        assertEquals(50_000L, ledgerState.summary.totalIncomeCents)
        assertEquals(0L, ledgerState.summary.netIncomeCents)
        assertEquals(0L, ledgerState.groups.first().spendCents)

        // 独立性检查：excludeFromStats = true 不影响 Home 预算支出
        val budget = BudgetConfig("2026-11", 300_000L, 0L, ts(2026, 11, 1, 0, 0))
        val homeState = HomePresenter.present(accounts, mapOf("shopping" to "购物"), domainTxs, budget,
            ts(2026, 11, 20, 18, 0), zone)
        val ready = homeState.quota as BudgetCalculator.Outcome.Ready
        assertEquals(15_000L, ready.spentTodayCents)
    }

    @Test
    fun customEveningReminderTimeDelayAndStorePersistence() {
        val custom = LocalTime.of(22, 15)
        // 22:00 -> 当晚 22:15（15 分钟）
        val before = ts(2026, 11, 29, 22, 0)
        assertEquals(15 * 60_000L, EveningReviewReminderPolicy.nextTriggerDelayMillis(before, custom, zone))
        // 22:16 -> 次日 22:15（23 小时 59 分钟）
        val after = ts(2026, 11, 29, 22, 16)
        assertEquals((23 * 60L + 59) * 60_000L, EveningReviewReminderPolicy.nextTriggerDelayMillis(after, custom, zone))

        EveningReviewReminderStore.setReminderTime(ctx, 20, 45)
        assertEquals(LocalTime.of(20, 45), EveningReviewReminderStore.getReminderTime(ctx))
    }

    @Test
    fun merchantMemoryDaoObserveUpdateAndDelete() = runBlocking {
        val dao = db.ledgerExtrasDao()
        val now = ts(2026, 11, 25, 10, 0)
        dao.upsertMerchantMemory(MerchantMemoryEntity("星巴克", "dining", 3, now))
        dao.upsertMerchantMemory(MerchantMemoryEntity("滴滴出行", "transport", 2, now + 1000))

        val initial = dao.observeAllMerchantMemories().first()
        assertEquals(2, initial.size)
        assertEquals("滴滴出行", initial.first().merchantNormalized)

        // 修改分类
        dao.upsertMerchantMemory(MerchantMemoryEntity("星巴克", "daily", 3, now + 2000))
        assertEquals("daily", dao.findMerchantMemory("星巴克")?.categoryId)

        // 删除映射
        dao.deleteMerchantMemory("星巴克")
        assertNull(dao.findMerchantMemory("星巴克"))
        assertEquals(1, dao.observeAllMerchantMemories().first().size)
    }

    @Test
    fun merchantAliasRenameLinksHistoryPreservesRawAndAutoAppliesOnNextIngest() = runBlocking {
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        val raw = "星河食堂甲窗口"
        val norm = MerchantNormalizer.normalize(raw)

        // 先写入两笔同原始摘要流水（走 UnifiedLedgerWriter）
        val s1 = CaptureSignal(
            source = CaptureSource.NEU_CAMPUS_A11Y,
            packageName = PackageWhitelist.NEU_CAMPUS,
            type = TxType.EXPENSE,
            amountCents = 1_200L,
            accountId = campus.id,
            merchantRaw = raw,
            dedupHash = "campus_alias_1",
            occurredAt = ts(2026, 11, 18, 12, 0),
        )
        val s2 = CaptureSignal(
            source = CaptureSource.NEU_CAMPUS_A11Y,
            packageName = PackageWhitelist.NEU_CAMPUS,
            type = TxType.EXPENSE,
            amountCents = 1_500L,
            accountId = campus.id,
            merchantRaw = raw,
            dedupHash = "campus_alias_2",
            occurredAt = ts(2026, 11, 19, 12, 0),
        )
        val t1 = (UnifiedLedgerWriter.ingestInTx(db, s1) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity
        val t2 = (UnifiedLedgerWriter.ingestInTx(db, s2) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity

        // 把其中一笔 t2 改名为「一食堂」（默认仅当前 + 记住后续新账单，不动历史 t1）
        val ledgerVm = LedgerViewModel(db, zone)
        ledgerVm.updateTxWithFutureInTx(t2.id, "dining", "一食堂", applyToFuture = true, ts(2026, 11, 19, 12, 5))

        // 只有 t2 变为「一食堂」，历史 t1 保持原样，且 merchantRaw 严禁被篡改
        val stored1 = db.transactionDao().findById(t1.id)!!
        val stored2 = db.transactionDao().findById(t2.id)!!
        assertEquals(raw, stored1.itemTitle)
        assertEquals("一食堂", stored2.itemTitle)
        assertEquals(raw, stored1.merchantRaw)
        assertEquals(raw, stored2.merchantRaw)
        assertEquals(norm, stored1.merchantNormalized)
        assertEquals(norm, stored2.merchantNormalized)

        // 商户记忆以原 norm 为主键保存 display_alias 与 raw_sample
        val mem = db.ledgerExtrasDao().findMerchantMemory(norm)!!
        assertEquals("一食堂", mem.displayAlias)
        assertEquals(raw, mem.rawSample)
        assertEquals("dining", mem.categoryId)

        // 下次再消费同一原始摘要：自动套用别名与记忆分类，保留原 merchantRaw，且不判为新商户
        val s3 = CaptureSignal(
            source = CaptureSource.NEU_CAMPUS_A11Y,
            packageName = PackageWhitelist.NEU_CAMPUS,
            type = TxType.EXPENSE,
            amountCents = 1_300L,
            accountId = campus.id,
            merchantRaw = raw,
            dedupHash = "campus_alias_3",
            occurredAt = ts(2026, 11, 20, 12, 0),
        )
        val t3 = (UnifiedLedgerWriter.ingestInTx(db, s3) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity
        assertEquals("一食堂", t3.itemTitle)
        assertEquals(raw, t3.merchantRaw)
        assertEquals("dining", t3.categoryId)
        assertEquals(ClassifyTier.TIER1_MEMORY, t3.classifyTier)
        assertFalse(t3.isFirstSeen)

        // 搜索能力：同时命中原名、别名与分类
        val memories = listOf(mem)
        val catMap = mapOf("dining" to "餐饮")
        assertEquals(1, filterMerchantMemories(memories, "星河食堂", catMap).size)
        assertEquals(1, filterMerchantMemories(memories, "一食堂", catMap).size)
        assertEquals(1, filterMerchantMemories(memories, "餐饮", catMap).size)

        // 设置页清空别名：仍同步还原已改名的历史记录为原摘要展示
        val settingsVm = SettingsViewModel(BackupRepository(db, ctx.contentResolver), db)
        settingsVm.updateMerchantMemoryAliasInTx(mem, "", ts(2026, 11, 21, 9, 0))
        assertEquals("", db.ledgerExtrasDao().findMerchantMemory(norm)!!.displayAlias)
        assertEquals(raw, db.transactionDao().findById(t2.id)!!.itemTitle)
        assertEquals(raw, db.transactionDao().findById(t3.id)!!.itemTitle)
    }

    @Test
    fun backupRoundTripAndLegacyFallbackForMerchantAliasFields() = runBlocking {
        val repo = BackupRepository(db, ctx.contentResolver)
        db.ledgerExtrasDao().upsertMerchantMemory(
            MerchantMemoryEntity(
                merchantNormalized = MerchantNormalizer.normalize("星河食堂甲窗口"),
                categoryId = "dining",
                hitCount = 4,
                lastUsedAt = ts(2026, 11, 25, 10, 0),
                displayAlias = "一食堂",
                rawSample = "星河食堂甲窗口",
            ),
        )
        val exported = repo.exportText(ts(2026, 11, 30, 10, 0))
        assertTrue(exported.contains("\"display_alias\":\"一食堂\""))
        assertTrue(exported.contains("\"raw_sample\":\"星河食堂甲窗口\""))

        // 完整往返保留别名与原摘要
        assertTrue(repo.restoreText(exported) is RestoreResult.Restored)
        val roundTrip = db.ledgerExtrasDao().findMerchantMemory(MerchantNormalizer.normalize("星河食堂甲窗口"))!!
        assertEquals("一食堂", roundTrip.displayAlias)
        assertEquals("星河食堂甲窗口", roundTrip.rawSample)

        // 剥离新字段模拟 v5 旧备份：默认恢复为空串
        val legacy = exported
            .replace(Regex(",?\"display_alias\":\"[^\"]*\""), "")
            .replace(Regex(",?\"raw_sample\":\"[^\"]*\""), "")
        assertTrue(repo.restoreText(legacy) is RestoreResult.Restored)
        val fallback = db.ledgerExtrasDao().findMerchantMemory(MerchantNormalizer.normalize("星河食堂甲窗口"))!!
        assertEquals("", fallback.displayAlias)
        assertEquals("", fallback.rawSample)
    }

    @Test
    fun campusEcardSyncUsesTerminalTitleAutoRecordsMemoryAndHealsLegacy() = runBlocking {
        val now = ts(2026, 11, 28, 13, 0)
        val rec = CampusEcardApiClient.EcardConsumeRecord(
            occurredAt = ts(2026, 11, 28, 12, 10),
            occurredAtText = "2026-11-28 12:10:00",
            subject = "餐费支出",
            amountCents = 1_450L,
            feeCents = 0L,
            balanceAfterCents = 8_550L,
            terminal = "星河食堂甲窗口",
            isCredit = false,
        )
        val outcome = CampusEcardSyncCoordinator.syncWithFetcher(
            db = db,
            cookie = "dummy=1",
            nowMillis = now,
            zone = zone,
        ) { _, _ -> CampusEcardApiClient.FetchResult.Success(listOf(rec)) }
        assertTrue(outcome is CampusEcardSyncCoordinator.SyncOutcome.Success)

        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        val stored = db.transactionDao().findBetween(0L, Long.MAX_VALUE).first { it.accountId == campus.id }
        assertEquals("星河食堂甲窗口", stored.merchantRaw)
        assertEquals("星河食堂甲窗口", stored.itemTitle)

        // 自动收录真实商户进 merchant_memory
        val norm = MerchantNormalizer.normalize("星河食堂甲窗口")
        val mem = db.ledgerExtrasDao().findMerchantMemory(norm)!!
        assertEquals("dining", mem.categoryId)
        assertEquals("", mem.displayAlias)
        assertEquals("星河食堂甲窗口", mem.rawSample)
        assertEquals(1, mem.hitCount)

        // 占位词不收录
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        listOf("餐费支出", "微信红包", "微信转账", "微信支付").forEachIndexed { idx, ph ->
            UnifiedLedgerWriter.ingestInTx(
                db,
                CaptureSignal(
                    source = CaptureSource.WECHAT_NOTIF,
                    packageName = PackageWhitelist.WECHAT,
                    type = TxType.EXPENSE,
                    amountCents = 500L + idx,
                    accountId = wx.id,
                    merchantRaw = ph,
                    dedupHash = "ph_$idx",
                    occurredAt = now + idx * 1000L,
                ),
            )
            assertNull("占位词「$ph」不应收录到商户记忆", db.ledgerExtrasDao().findMerchantMemory(MerchantNormalizer.normalize(ph)))
        }

        // 冷启动自愈 SQL：修复历史 item_title = '餐费支出'，存在别名时回填别名
        db.ledgerExtrasDao().upsertMerchantMemory(
            MerchantMemoryEntity(MerchantNormalizer.normalize("二食堂窗口2"), "dining", 1, now, displayAlias = "二食堂炒饭", rawSample = "二食堂窗口2"),
        )
        val legacyNoAliasId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 900L, effectiveAmountCents = 900L,
                accountId = campus.id, merchantRaw = "三食堂窗口6", merchantNormalized = MerchantNormalizer.normalize("三食堂窗口6"),
                itemTitle = "餐费支出", categoryId = "dining", dedupHash = "legacy_meal_1",
                occurredAt = ts(2026, 11, 20, 12, 0), createdAt = now,
            ),
        )
        val legacyWithAliasId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 1_100L, effectiveAmountCents = 1_100L,
                accountId = campus.id, merchantRaw = "二食堂窗口2", merchantNormalized = MerchantNormalizer.normalize("二食堂窗口2"),
                itemTitle = "餐费支出", categoryId = "dining", dedupHash = "legacy_meal_2",
                occurredAt = ts(2026, 11, 21, 12, 0), createdAt = now,
            ),
        )
        assertEquals(2, db.transactionDao().healCampusMealTitles())
        assertEquals("三食堂窗口6", db.transactionDao().findById(legacyNoAliasId)!!.itemTitle)
        assertEquals("二食堂炒饭", db.transactionDao().findById(legacyWithAliasId)!!.itemTitle)
        // 幂等验证：再次调用影响行数为 0
        assertEquals(0, db.transactionDao().healCampusMealTitles())
    }

    @Test
    fun ledgerExtrasDaoBatchDeleteMemoriesDoesNotDeleteTransactions() = runBlocking {
        val now = ts(2026, 11, 25, 10, 0)
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        db.ledgerExtrasDao().upsertMerchantMemory(MerchantMemoryEntity("m1", "dining", 1, now))
        db.ledgerExtrasDao().upsertMerchantMemory(MerchantMemoryEntity("m2", "shopping", 2, now))
        db.ledgerExtrasDao().upsertMerchantMemory(MerchantMemoryEntity("m3", "transport", 3, now))
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 1_000L, effectiveAmountCents = 1_000L,
                accountId = wx.id, merchantRaw = "m1", merchantNormalized = "m1",
                itemTitle = "m1", categoryId = "dining", dedupHash = "tx_m1",
                occurredAt = now, createdAt = now,
            ),
        )
        val deleted = db.ledgerExtrasDao().deleteMerchantMemories(listOf("m1", "m2"))
        assertEquals(2, deleted)
        assertNull(db.ledgerExtrasDao().findMerchantMemory("m1"))
        assertNull(db.ledgerExtrasDao().findMerchantMemory("m2"))
        assertEquals("transport", db.ledgerExtrasDao().findMerchantMemory("m3")?.categoryId)
        // 历史流水不受影响
        assertEquals(1, db.transactionDao().findBetween(0L, Long.MAX_VALUE).size)
    }

    @Test
    fun csvBillImporterIncrementalPreviewDedupBalanceModesAndMemoryAlias() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        db.accountDao().updateBalance(wx.id, 100_000L, ts(2026, 11, 1, 0, 0))
        db.accountDao().updateBalance(cmb.id, 500_000L, ts(2026, 11, 1, 0, 0))
        db.accountDao().updateBalance(campus.id, 20_000L, ts(2026, 11, 1, 0, 0))

        // 已有流水：瑞幸咖啡（±2 分钟内防重）
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 1_850L, effectiveAmountCents = 1_850L,
                accountId = wx.id, merchantRaw = "瑞幸咖啡", merchantNormalized = MerchantNormalizer.normalize("瑞幸咖啡"),
                itemTitle = "瑞幸咖啡", categoryId = "dining", dedupHash = "existing_luckin",
                occurredAt = ts(2026, 11, 28, 12, 30), createdAt = ts(2026, 11, 28, 12, 30),
            ),
        )
        // 已有别名记忆：星河食堂甲窗口 -> 一食堂
        db.ledgerExtrasDao().upsertMerchantMemory(
            MerchantMemoryEntity(
                merchantNormalized = MerchantNormalizer.normalize("星河食堂甲窗口"),
                categoryId = "dining",
                hitCount = 3,
                lastUsedAt = ts(2026, 11, 27, 12, 0),
                displayAlias = "一食堂",
                rawSample = "星河食堂甲窗口",
            ),
        )

        val csv = """
            时间,类型,金额,账户,商户,分类,备注
            2026-11-28 12:31,支出,18.50,微信,瑞幸咖啡,餐饮,重复应跳过
            2026-11-28 18:10,支出,15.00,校园卡,星河食堂甲窗口,网购,应命中记忆分类与别名
            2026-11-28 19:00,收入,300.00,招商银行,工资奖金,转账,
            格式错误行,支出,abc,微信,坏数据,餐饮,
        """.trimIndent()

        val preview = CsvBillImporter.preview(db, csv, zone)
        assertEquals(3, preview.validCount)
        assertEquals(2, preview.newCount)
        assertEquals(1, preview.duplicateCount)
        assertEquals(1, preview.invalidCount)

        // 模式 1：默认不动账户余额
        val out1 = CsvBillImporter.import(db, csv, updateBalance = false, zone = zone)
        assertEquals(2, out1.insertedCount)
        assertEquals(1, out1.skippedDuplicateCount)
        assertEquals(1, out1.invalidCount)
        assertEquals(100_000L, db.accountDao().findById(wx.id)!!.balanceCents)
        assertEquals(500_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(20_000L, db.accountDao().findById(campus.id)!!.balanceCents)

        val allTxs = db.transactionDao().findBetween(0L, Long.MAX_VALUE)
        assertEquals(3, allTxs.size) // 原有 1 条未被清空 + 新增 2 条
        val campusTx = allTxs.first { it.accountId == campus.id }
        assertEquals("星河食堂甲窗口", campusTx.merchantRaw)
        assertEquals("一食堂", campusTx.itemTitle)
        assertEquals("dining", campusTx.categoryId)

        // 模式 2：勾选同步变动账户余额
        val csv2 = """
            时间,类型,金额,账户,商户,分类,备注
            2026-11-29 08:30,支出,12.50,微信,便利蜂,日用,早餐
        """.trimIndent()
        val out2 = CsvBillImporter.import(db, csv2, updateBalance = true, zone = zone)
        assertEquals(1, out2.insertedCount)
        assertEquals(98_750L, db.accountDao().findById(wx.id)!!.balanceCents)
    }

    @Test
    fun transferRulesAndCsvImporter_skipMoneyFundAndBindTransfersWithoutExpensePollution() = runBlocking {
        assertTrue(TransferRules.isMoneyFundMovement("待清算电子汇差"))
        assertTrue(TransferRules.isMoneyFundMovement("招银理财有限责任公司"))
        assertTrue(TransferRules.isMoneyFundMovement("享定存"))

        assertTrue(CsvBillImporter.AI_PROMPT.contains("yyyy-MM-dd 00:00"))
        assertTrue(CsvBillImporter.AI_PROMPT.contains("转出账户->转入账户"))
        assertTrue(CsvBillImporter.AI_PROMPT.contains("朝朝宝"))

        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        val csv = """
            时间,类型,金额,账户,商户,分类,备注
            2026-12-01 00:00,支出,1000.00,招商银行,待清算电子汇差,待分类,朝朝宝快赎
            2026-12-01 00:00,收入,500.00,招商银行,招银理财有限责任公司,待分类,理财赎回
            2026-12-01 00:00,支出,200.00,招商银行,享定存,待分类,定期存入
            2026-12-01 00:00,转账,300.00,招商银行,张三,,外部转账
            2026-12-01 00:00,转账,100.00,招商银行,东北大学校园一卡通充值,,
        """.trimIndent()

        val preview = CsvBillImporter.preview(db, csv, zone)
        assertEquals(2, preview.validCount)
        assertEquals(2, preview.newCount)
        assertEquals(3, preview.skippedMoneyFundCount)
        assertEquals(3, preview.duplicateCount)
        assertEquals(0, preview.invalidCount)

        val out = CsvBillImporter.import(db, csv, updateBalance = false, zone = zone)
        assertEquals(2, out.insertedCount)
        assertEquals(3, out.skippedMoneyFundCount)
        assertEquals(3, out.skippedDuplicateCount)
        assertEquals(0, out.invalidCount)

        val txs = db.transactionDao().findBetween(0L, Long.MAX_VALUE)
        assertEquals(2, txs.size)
        assertTrue(txs.none { it.type == TxType.EXPENSE })

        val extAcc = db.accountDao().findByAccountKey(AccountKeys.EXTERNAL_TRANSFER)!!
        assertFalse(extAcc.isEnabled)
        assertFalse(extAcc.isIncludedInNetWorth)

        val externalTx = txs.first { it.merchantRaw == "张三" }
        assertEquals(TxType.TRANSFER, externalTx.type)
        assertEquals(0L, externalTx.effectiveAmountCents)
        assertEquals("social_transfer", externalTx.categoryId)
        assertEquals(extAcc.id, externalTx.targetAccountId)

        val campusTx = txs.first { it.merchantRaw == "东北大学校园一卡通充值" }
        assertEquals(TxType.TRANSFER, campusTx.type)
        assertEquals(0L, campusTx.effectiveAmountCents)
        assertEquals("social_transfer", campusTx.categoryId)
        assertEquals(campus.id, campusTx.targetAccountId)
    }

    @Test
    fun cmbBillWriter_sameDayMidnightCsvMergesOneToOneWithQueryAndUpgradesOccurredAt() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(cmb.id, 500_000L, ts(2026, 12, 1, 0, 0))

        // CSV 导入同日两笔同金额 20.00 的 00:00 记录（模拟银行 PDF 流水无具体 HH:mm）
        val csv = """
            时间,类型,金额,账户,商户,分类,备注
            2026-12-01 00:00,支出,20.00,招商银行,瑞幸咖啡,餐饮,
            2026-12-01 00:00,支出,20.00,招商银行,麦当劳,餐饮,
        """.trimIndent()
        val importOut = CsvBillImporter.import(db, csv, updateBalance = false, zone = zone)
        assertEquals(2, importOut.insertedCount)

        // 招行 银行流水 扫到精确 HH:mm 的两笔消费（顺序反转：先扫麦当劳，再扫瑞幸咖啡）
        val queryRows = listOf(
            CmbBillRow(
                merchantRaw = "麦当劳",
                amountCents = 2_000L,
                isCredit = false,
                cardLast4 = "4601",
                occurredAt = ts(2026, 12, 1, 18, 40),
                excludeFromBudget = false,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(ts(2026, 12, 1, 18, 40), 2_000L, "麦当劳", 0),
            ),
            CmbBillRow(
                merchantRaw = "瑞幸咖啡",
                amountCents = 2_000L,
                isCredit = false,
                cardLast4 = "4601",
                occurredAt = ts(2026, 12, 1, 12, 15),
                excludeFromBudget = false,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(ts(2026, 12, 1, 12, 15), 2_000L, "瑞幸咖啡", 0),
            ),
        )
        val mergeOut = CmbBillWriter.writeBankRows(db, queryRows, nowMillis = ts(2026, 12, 1, 19, 0))
        assertEquals(0, mergeOut.inserted)
        assertEquals(2, mergeOut.merged)
        assertEquals(500_000L, db.accountDao().findById(cmb.id)!!.balanceCents)

        val afterMerge = db.transactionDao().findBetween(0L, Long.MAX_VALUE)
        assertEquals(2, afterMerge.size)
        assertEquals(ts(2026, 12, 1, 12, 15), afterMerge.first { it.merchantRaw == "瑞幸咖啡" }.occurredAt)
        assertEquals(ts(2026, 12, 1, 18, 40), afterMerge.first { it.merchantRaw == "麦当劳" }.occurredAt)

        // 再次扫描同一批 银行流水 行：依然不重记、不重复扣余额
        val repeatOut = CmbBillWriter.writeBankRows(db, queryRows, nowMillis = ts(2026, 12, 1, 19, 5))
        assertEquals(0, repeatOut.inserted)
        assertEquals(2, repeatOut.merged)
        assertEquals(500_000L, db.accountDao().findById(cmb.id)!!.balanceCents)

        // 第 3 笔同日同金额消费：已无未消费的 00:00 CSV 记录，正常新增第 3 笔
        val thirdQuery = listOf(
            CmbBillRow(
                merchantRaw = "星巴克",
                amountCents = 2_000L,
                isCredit = false,
                cardLast4 = "4601",
                occurredAt = ts(2026, 12, 1, 20, 5),
                excludeFromBudget = false,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(ts(2026, 12, 1, 20, 5), 2_000L, "星巴克", 0),
            ),
        )
        val thirdOut = CmbBillWriter.writeBankRows(db, thirdQuery, nowMillis = ts(2026, 12, 1, 20, 10))
        assertEquals(1, thirdOut.inserted)
        assertEquals(3, db.transactionDao().findBetween(0L, Long.MAX_VALUE).size)
        assertEquals(498_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
    }

    @Test
    fun cmbBillWriter_upgradesSameDayMidnightCsvIncomeAndExpenseToTransferWithoutDoubleCount() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(cmb.id, 100_000L, ts(2026, 12, 1, 0, 0))

        // CSV 导入同日 00:00:00 招行收支（外部银行云闪付入账记成 INCOME，跨行转出记成 EXPENSE）
        val csv = """
            时间,类型,金额,账户,商户,分类,备注
            2026-12-01 00:00,收入,500.00,招商银行,跨行转入,人情/转账,
            2026-12-01 00:00,支出,300.00,招商银行,跨行转出,人情/转账,
        """.trimIndent()
        assertEquals(2, CsvBillImporter.import(db, csv, updateBalance = false, zone = zone).insertedCount)

        val queryRows = listOf(
            CmbBillRow(
                merchantRaw = "银联云闪付转账",
                amountCents = 50_000L,
                isCredit = true,
                cardLast4 = "4601",
                occurredAt = ts(2026, 12, 1, 0, 34),
                excludeFromBudget = false,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(ts(2026, 12, 1, 0, 34), 50_000L, "银联云闪付转账#CMB_IN", 0),
            ),
            CmbBillRow(
                merchantRaw = "跨行转账汇款",
                amountCents = 30_000L,
                isCredit = false,
                cardLast4 = "4601",
                occurredAt = ts(2026, 12, 1, 1, 12),
                excludeFromBudget = false,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(ts(2026, 12, 1, 1, 12), 30_000L, "跨行转账汇款", 0),
            ),
        )
        val out = CmbBillWriter.writeBankRows(db, queryRows, nowMillis = ts(2026, 12, 1, 2, 0))
        assertEquals(0, out.inserted)
        assertEquals(2, out.merged)
        assertEquals(100_000L, db.accountDao().findById(cmb.id)!!.balanceCents)

        val extAcc = db.accountDao().findByAccountKey(AccountKeys.EXTERNAL_TRANSFER)!!
        val all = db.transactionDao().findBetween(0L, Long.MAX_VALUE).sortedBy { it.occurredAt }
        assertEquals(2, all.size)

        val inMerged = all[0]
        assertEquals(TxType.TRANSFER, inMerged.type)
        assertEquals(0L, inMerged.effectiveAmountCents)
        assertEquals(ts(2026, 12, 1, 0, 34), inMerged.occurredAt)
        assertEquals(extAcc.id, inMerged.accountId)
        assertEquals(cmb.id, inMerged.targetAccountId)
        assertEquals("银联云闪付转账", inMerged.merchantRaw)

        val outMerged = all[1]
        assertEquals(TxType.TRANSFER, outMerged.type)
        assertEquals(0L, outMerged.effectiveAmountCents)
        assertEquals(ts(2026, 12, 1, 1, 12), outMerged.occurredAt)
        assertEquals(cmb.id, outMerged.accountId)
        assertEquals(extAcc.id, outMerged.targetAccountId)
        assertEquals("跨行转账汇款", outMerged.merchantRaw)
    }

    @Test
    fun cmbBillWriter_skipsMoneyFundCountAndDedupsMissingLast4AcrossCmbCards() = runBlocking {
        val cmb4601 = db.accountDao().findByAccountKey("CMB_4601")!!
        val card4602 = db.accountDao().upsertAccount(
            com.quietledger.app.core.database.entity.AccountEntity(
                name = "招商银行(4602)",
                type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET,
                accountKey = "CMB_4602",
                bankName = "招商银行",
                cardLast4 = "4602",
                balanceCents = 100_000L,
                isEnabled = true,
                updatedAt = ts(2026, 12, 3, 0, 0),
            ),
        ).let { id -> db.accountDao().findById(id)!! }

        // 1. 写入朝朝宝理财 IGNORED 占位行不累加 inserted，且重复扫描（哪怕缺尾号）直接跳过不写第二行
        val mfTime = ts(2026, 12, 3, 10, 5)
        val mf1 = CmbBillRow(
            merchantRaw = "朝朝宝购买",
            amountCents = 50_000L,
            isCredit = false,
            cardLast4 = "4601",
            occurredAt = mfTime,
            excludeFromBudget = true,
            needsManualReview = false,
            dedupHash = DedupHash.txHashWithSeq(mfTime, 50_000L, "朝朝宝购买", 0),
        )
        val outMf1 = CmbBillWriter.writeBankRows(db, listOf(mf1), nowMillis = mfTime + 1_000L)
        assertEquals(0, outMf1.inserted)

        val mf2 = mf1.copy(
            cardLast4 = null,
            occurredAt = mfTime + 30_000L,
            dedupHash = DedupHash.txHashWithSeq(mfTime + 30_000L, 50_000L, "朝朝宝购买", 0),
        )
        val outMf2 = CmbBillWriter.writeBankRows(db, listOf(mf2), nowMillis = mfTime + 40_000L)
        assertEquals(0, outMf2.inserted)
        assertEquals(1, db.transactionDao().findBetween(mfTime - 10_000L, mfTime + 60_000L).size)

        // 2. 4602 卡已有消费 + 跨卡转账；再次 银行流水 漏识 cardLast4 (null) 时必须命中 ±2 分钟去重，不得落到 4601 卡双记
        val expTime = ts(2026, 12, 3, 12, 10)
        val firstExp = CmbBillRow(
            merchantRaw = "瑞幸咖啡",
            amountCents = 1_800L,
            isCredit = false,
            cardLast4 = "4602",
            occurredAt = expTime,
            excludeFromBudget = false,
            needsManualReview = false,
            dedupHash = DedupHash.txHashWithSeq(expTime, 1_800L, "瑞幸咖啡", 0),
        )
        val firstTr = CmbBillRow(
            merchantRaw = "银联云闪付转账",
            amountCents = 20_000L,
            isCredit = true,
            cardLast4 = "4602",
            occurredAt = expTime + 60_000L,
            excludeFromBudget = false,
            needsManualReview = false,
            dedupHash = DedupHash.txHashWithSeq(expTime + 60_000L, 20_000L, "银联云闪付转账#CMB_IN", 0),
        )
        val out1 = CmbBillWriter.writeBankRows(db, listOf(firstExp, firstTr), nowMillis = expTime + 70_000L)
        assertEquals(2, out1.inserted)
        assertEquals(118_200L, db.accountDao().findById(card4602.id)!!.balanceCents)

        val rescanMissingLast4 = listOf(
            firstExp.copy(
                cardLast4 = null,
                occurredAt = expTime + 30_000L,
                dedupHash = DedupHash.txHashWithSeq(expTime + 30_000L, 1_800L, "瑞幸咖啡", 0),
            ),
            firstTr.copy(
                cardLast4 = null,
                occurredAt = expTime + 90_000L,
                dedupHash = DedupHash.txHashWithSeq(expTime + 90_000L, 20_000L, "银联云闪付转账#CMB_IN", 0),
            ),
        )
        val out2 = CmbBillWriter.writeBankRows(db, rescanMissingLast4, nowMillis = expTime + 100_000L)
        assertEquals(0, out2.inserted)
        assertEquals(2, out2.merged)
        assertEquals(118_200L, db.accountDao().findById(card4602.id)!!.balanceCents)
        assertEquals(cmb4601.balanceCents, db.accountDao().findById(cmb4601.id)!!.balanceCents)
        assertEquals(2, db.transactionDao().findBetween(expTime - 10_000L, expTime + 180_000L).size)
    }
}
