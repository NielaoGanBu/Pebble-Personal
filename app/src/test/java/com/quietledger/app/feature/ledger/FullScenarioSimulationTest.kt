package com.quietledger.app.feature.ledger

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.ledger.AaRules
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.engine.notify.CmbParser
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.payment.AlipayParser
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.CmbCaptureCoordinator
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.SingleSourceLedger
import com.quietledger.app.feature.capture.accessibility.AlipayAccessibilityHandler
import com.quietledger.app.feature.capture.accessibility.AlipayBillWriter
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityHandler
import com.quietledger.app.feature.inbox.InboxViewModel
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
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
import java.time.LocalDateTime
import java.time.YearMonth

/**
 * 300+ 笔跨 3 个月全场景仿真压测：
 * 1. 采集乱序融合、同分钟同额同商户连刷、非账单页/聊天页零误抓；
 * 2. AA 整除/非整除拆账、手动标记已结清与自动结清、退款行禁绑、改绑重算旧池、删回款重开池；
 * 3. 同月/跨月退款、转账改支出原子回滚、长按批量删除（父子同删/未结清 AA 跳过/历史 IGNORED 不重复退钱）；
 * 4. 300+ 笔跨 3 个月（2026-09 ~ 2026-11）混合流水强断言全局账本守恒 + v3 备份导出/清空/恢复全量一致性校验。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FullScenarioSimulationTest {

    private lateinit var ctx: Context
    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String
    private lateinit var ledgerVm: LedgerViewModel
    private lateinit var inboxVm: InboxViewModel
    private lateinit var backupRepo: BackupRepository

    private val zone = LedgerZone.current
    private val months = listOf(YearMonth.of(2026, 9), YearMonth.of(2026, 10), YearMonth.of(2026, 11))

    private data class Phase2Ids(val aa4ExpId: Long, val dummyExpId: Long, val refundRowId: Long)

    private fun ts(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute, second)
            .atZone(zone).toInstant().toEpochMilli()

    private suspend fun setBalance(accountKey: String, balanceCents: Long) {
        val acc = db.accountDao().findByAccountKey(accountKey)!!
        db.accountDao().updateBalance(acc.id, balanceCents, ts(2026, 9, 1, 0, 0))
    }

    private fun toDomain(e: TransactionEntity) = Transaction(
        id = e.id, type = e.type, amountCents = e.amountCents, effectiveAmountCents = e.effectiveAmountCents,
        accountId = e.accountId, targetAccountId = e.targetAccountId, orderId = e.orderId,
        merchantRaw = e.merchantRaw, merchantNormalized = e.merchantNormalized, itemTitle = e.itemTitle,
        categoryId = e.categoryId, classifyTier = e.classifyTier, reviewStatus = e.reviewStatus,
        enrichmentState = e.enrichmentState, refundOfTxId = e.refundOfTxId, aaReceivableId = e.aaReceivableId,
        dedupHash = e.dedupHash, occurredAt = e.occurredAt, createdAt = e.createdAt,
    )

    private suspend fun recordCmbExpense(
        accountId: Long, amountCents: Long, merchant: String, occurredAt: Long, dedupHash: String,
    ): Long {
        db.accountDao().applyBalanceDelta(accountId, -amountCents, occurredAt)
        return db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = amountCents, effectiveAmountCents = amountCents,
                accountId = accountId, merchantRaw = merchant, merchantNormalized = merchant,
                itemTitle = merchant, categoryId = "dining", classifyTier = ClassifyTier.TIER2_RULE,
                reviewStatus = ReviewStatus.AUTO_CONFIRMED, dedupHash = dedupHash,
                enrichmentState = EnrichmentState.ENRICHED, mergedRolesMask = CaptureRole.BANK_NOTIFY.bit,
                occurredAt = occurredAt, createdAt = occurredAt,
            ),
        )
    }

    /** 全局账本守恒强断言：∑资产钱包余额 + ∑未结清AA待收 == 期初净资产 + ∑有效净收入 - ∑有效净支出 */
    private suspend fun assertLedgerConservation(initialNetWorthCents: Long, label: String) {
        val accounts = db.accountDao().getAll()
        val assetBalanceSum = accounts.filter { it.kind == AccountKind.ASSET }.sumOf { it.balanceCents ?: 0L }
        val openAaRemaining = db.ledgerExtrasDao().findAaByStatus(AaStatus.OPEN).sumOf { it.remainingCents }
        val allTxs = db.transactionDao().findBetween(0L, Long.MAX_VALUE).map(::toDomain)
        val originById = allTxs.associate { it.id to it.occurredAt }
        val netIncome = StatsRules.netIncomeCents(allTxs, zone, originById)
        val netExpense = StatsRules.netExpenseCents(allTxs)

        val lhs = assetBalanceSum + openAaRemaining
        val rhs = initialNetWorthCents + netIncome - netExpense
        assertEquals(
            "[$label] 账本不守恒: assets=$assetBalanceSum + openAa=$openAaRemaining ($lhs) != initial=$initialNetWorthCents + netInc=$netIncome - netExp=$netExpense ($rhs)",
            rhs,
            lhs,
        )
    }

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
        rulesJson = ctx.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        LedgerCaptureBridge.installRules(rulesJson)
        ledgerVm = LedgerViewModel(db, zone)
        inboxVm = InboxViewModel(db, zone)
        backupRepo = BackupRepository(db, ctx.contentResolver)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun full300PlusMultiMonthSimulationAndBackupRoundTrip() = runBlocking {
        setBalance("CMB_4601", 1_000_000L)
        setBalance("WECHAT_BALANCE", 200_000L)
        setBalance("ALIPAY_BALANCE", 150_000L)
        setBalance("NEU_CAMPUS", 50_000L)
        val initialNetWorth = 1_400_000L

        db.ledgerExtrasDao().upsertBudgetConfig(BudgetConfigEntity("2026-09", 300_000L, 100_000L, ts(2026, 9, 1, 8, 0)))
        db.ledgerExtrasDao().upsertBudgetConfig(BudgetConfigEntity("2026-10", 320_000L, 120_000L, ts(2026, 10, 1, 8, 0)))
        db.ledgerExtrasDao().upsertBudgetConfig(BudgetConfigEntity("2026-11", 350_000L, 150_000L, ts(2026, 11, 1, 8, 0)))

        val cmbFirstTxId = runPhase1CaptureAndGuard(initialNetWorth)
        val phase2Ids = runPhase2AaLifecycle(initialNetWorth)
        runPhase3RefundTransferBatchDelete(initialNetWorth, cmbFirstTxId, phase2Ids)
        runPhase4Bulk300PlusTxs(initialNetWorth)
        runPhase5BackupRoundTrip(initialNetWorth)
    }

    private suspend fun runPhase1CaptureAndGuard(initialNetWorth: Long): Long {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!

        // 1.1 招行与支付宝泛提醒乱序融合（先支付宝后招行）
        val tFusion1 = ts(2026, 11, 28, 11, 22, 0)
        val aliFirst = AlipayParser.parse(
            NotificationPayload(PackageWhitelist.ALIPAY, "交易提醒", "你有一笔100.00元的支出，点击领取35个支付宝积分。", postTime = tFusion1),
        ).single() as CaptureDecision.DirectRecord
        val aliFirstTxId = LedgerCaptureBridge.persistPaymentInto(db, aliFirst.intent)
        val cmbSecondEvent = CmbParser.parse(
            NotificationPayload(
                PackageWhitelist.CMB, "交易提醒",
                "您账户4601于11月28日11:22在【支付宝-东北大学】发生快捷支付扣款，人民币100.00",
                postTime = tFusion1 + 1_000L,
            ),
        ).single()
        assertEquals(aliFirstTxId, CmbCaptureCoordinator.record(db, cmbSecondEvent, rulesJson).transactionId)
        val merged1 = db.transactionDao().findById(aliFirstTxId)!!
        assertEquals(TxType.TRANSFER, merged1.type)
        assertEquals(cmb.id, merged1.accountId)
        assertEquals(campus.id, merged1.targetAccountId)
        assertEquals(CaptureRole.PAYMENT_NOTIFY.bit or CaptureRole.BANK_NOTIFY.bit, merged1.mergedRolesMask)

        // 先招行后支付宝
        val tFusion2 = ts(2026, 11, 28, 12, 10, 0)
        val cmbFirstEvent = CmbParser.parse(
            NotificationPayload(
                PackageWhitelist.CMB, "交易提醒",
                "您账户4601于11月28日12:10在【支付宝-东北大学】发生快捷支付扣款，人民币50.00",
                postTime = tFusion2,
            ),
        ).single()
        val cmbFirstTxId = CmbCaptureCoordinator.record(db, cmbFirstEvent, rulesJson).transactionId!!
        val aliSecond = AlipayParser.parse(
            NotificationPayload(PackageWhitelist.ALIPAY, "交易提醒", "你有一笔50.00元的支出，点击领取10个支付宝积分。", postTime = tFusion2 + 2_000L),
        ).single() as CaptureDecision.DirectRecord
        LedgerCaptureBridge.persistPaymentInto(db, aliSecond.intent)
        assertEquals(2, db.transactionDao().count())
        assertEquals(
            CaptureRole.BANK_NOTIFY.bit or CaptureRole.PAYMENT_NOTIFY.bit,
            db.transactionDao().findById(cmbFirstTxId)!!.mergedRolesMask,
        )

        // 1.2 同分钟同额同商户账单连刷不漏记
        val pageAt = ts(2026, 11, 28, 15, 0)
        val aliRows = AlipayBillPageParser.parse(
            listOf(
                "2026年11月", "全部",
                "瑞幸咖啡，-15.00元，付款成功，餐饮美食，支付宝余额，11-28 10:00",
                "瑞幸咖啡，-15.00元，自動扣款成功，餐饮美食，支付宝余额，11-28 10:00",
            ),
            pageAt, zone,
        ).rows
        assertEquals(2, AlipayBillWriter.write(db, aliRows, rulesJson, pageAt).inserted)
        assertEquals(0, AlipayBillWriter.write(db, aliRows, rulesJson, pageAt).inserted)

        val wxMinAt = ts(2026, 11, 28, 10, 5)
        val wxRows = listOf(
            WeChatBillRow(title = "蜜雪冰城", kind = PaymentKind.PAYMENT, amountCents = 800L, occurredAt = wxMinAt, dedupHash = DedupHash.txHashWithSeq(wxMinAt, 800L, "蜜雪冰城", 0)),
            WeChatBillRow(title = "蜜雪冰城", kind = PaymentKind.PAYMENT, amountCents = 800L, occurredAt = wxMinAt, dedupHash = DedupHash.txHashWithSeq(wxMinAt, 800L, "蜜雪冰城", 1)),
        )
        assertEquals(2, WeChatAccessibilityCoordinator.handleBillRows(db, wxRows, pageAt).count { it.created })
        assertEquals(0, WeChatAccessibilityCoordinator.handleBillRows(db, wxRows, pageAt).count { it.created })

        // 1.3 防误抓：聊天/消息卡片零新增
        val countBeforeGuard = db.transactionDao().count()
        assertEquals(0, WeChatAccessibilityHandler().handleScreen(db, listOf("Weixin Pay", "使用餘額支付 ¥6.00 支付成功，對方已收款"), pageAt, pageAt - 1_000L, false))
        assertEquals(0, AlipayAccessibilityHandler().handleScreen(db, listOf("支付助手", "付款成功", "¥28.00", "商户：美团外卖", "余额宝"), pageAt, rulesJson, false))
        assertEquals(countBeforeGuard, db.transactionDao().count())
        assertLedgerConservation(initialNetWorth, "阶段1-采集与防误抓")
        return cmbFirstTxId
    }

    private suspend fun runPhase2AaLifecycle(initialNetWorth: Long): Phase2Ids {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!

        assertEquals(10_000L..10_000L, AaRules.repaymentRangeCents(40_000L, 4))
        assertEquals(3_300L..3_400L, AaRules.repaymentRangeCents(10_000L, 3))
        assertEquals(5_000L..5_100L, AaRules.repaymentRangeCents(10_001L, 2))

        // 100 元 3 人实收 33 + 33 = 66 后手动「标记已结清」
        val tAa1 = ts(2026, 11, 20, 19, 0)
        val cmbBefore1 = db.accountDao().findById(cmb.id)!!.balanceCents!!
        val wxBefore1 = db.accountDao().findById(wx.id)!!.balanceCents!!
        val aa1ExpId = recordCmbExpense(cmb.id, 10_000L, "AA聚餐1", tAa1, "sim_aa1_origin")
        assertTrue(ledgerVm.splitAaByHeadcountInTx(aa1ExpId, 3, tAa1))
        val aa1Id = db.transactionDao().findById(aa1ExpId)!!.aaReceivableId!!

        val rep1a = SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.WECHAT, PaymentKind.TRANSFER_IN, 3_300L, "好友甲", capturedAt = tAa1 + 60_000L, packageName = PackageWhitelist.WECHAT, captureSource = CaptureSource.WECHAT_A11Y), rulesJson)!!
        val rep1b = SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.WECHAT, PaymentKind.TRANSFER_IN, 3_300L, "好友乙", capturedAt = tAa1 + 120_000L, packageName = PackageWhitelist.WECHAT, captureSource = CaptureSource.WECHAT_A11Y), rulesJson)!!
        assertEquals(ReviewStatus.PENDING, rep1a.reviewStatus)
        assertEquals(ReviewStatus.PENDING, rep1b.reviewStatus)
        assertTrue(ledgerVm.linkAaRepaymentInTx(rep1a.id, aa1Id))
        assertTrue(ledgerVm.linkAaRepaymentInTx(rep1b.id, aa1Id))
        assertEquals(AaStatus.OPEN, db.ledgerExtrasDao().findAaReceivable(aa1Id)!!.status)
        assertTrue(ledgerVm.markAaSettledInTx(aa1ExpId))
        assertEquals(AaStatus.SETTLED, db.ledgerExtrasDao().findAaReceivable(aa1Id)!!.status)
        assertEquals(cmbBefore1 - 10_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(wxBefore1 + 6_600L, db.accountDao().findById(wx.id)!!.balanceCents)
        assertEquals(3_400L, db.transactionDao().findById(aa1ExpId)!!.effectiveAmountCents)

        // 100 元 3 人实收 34 + 34 = 68 自动结清（走收件箱「确认」核销）
        val tAa2 = ts(2026, 11, 21, 19, 0)
        val cmbBefore2 = db.accountDao().findById(cmb.id)!!.balanceCents!!
        val wxBefore2 = db.accountDao().findById(wx.id)!!.balanceCents!!
        val aa2ExpId = recordCmbExpense(cmb.id, 10_000L, "AA聚餐2", tAa2, "sim_aa2_origin")
        assertTrue(ledgerVm.splitAaByHeadcountInTx(aa2ExpId, 3, tAa2))
        val aa2Id = db.transactionDao().findById(aa2ExpId)!!.aaReceivableId!!
        val rep2a = SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.WECHAT, PaymentKind.TRANSFER_IN, 3_400L, "好友丙", capturedAt = tAa2 + 60_000L, packageName = PackageWhitelist.WECHAT, captureSource = CaptureSource.WECHAT_A11Y), rulesJson)!!
        inboxVm.confirmInTx(rep2a.id)
        val rep2b = SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.WECHAT, PaymentKind.TRANSFER_IN, 3_400L, "好友丁", capturedAt = tAa2 + 120_000L, packageName = PackageWhitelist.WECHAT, captureSource = CaptureSource.WECHAT_A11Y), rulesJson)!!
        inboxVm.confirmInTx(rep2b.id)
        assertEquals(AaStatus.SETTLED, db.ledgerExtrasDao().findAaReceivable(aa2Id)!!.status)
        assertEquals(cmbBefore2 - 10_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(wxBefore2 + 6_800L, db.accountDao().findById(wx.id)!!.balanceCents)
        assertEquals(3_200L, db.transactionDao().findById(aa2ExpId)!!.effectiveAmountCents)

        // 退款禁绑 AA、改绑重算旧池、删除回款重开池
        val tAa3 = ts(2026, 11, 22, 19, 0)
        val aa3ExpId = recordCmbExpense(cmb.id, 40_000L, "团建400", tAa3, "sim_aa3_origin")
        val aa4ExpId = recordCmbExpense(cmb.id, 20_000L, "团建200", tAa3 + 10_000L, "sim_aa4_origin")
        assertTrue(ledgerVm.splitAaByHeadcountInTx(aa3ExpId, 4, tAa3))
        assertTrue(ledgerVm.splitAaByHeadcountInTx(aa4ExpId, 2, tAa3 + 10_000L))
        val aa3Id = db.transactionDao().findById(aa3ExpId)!!.aaReceivableId!!
        val aa4Id = db.transactionDao().findById(aa4ExpId)!!.aaReceivableId!!

        val dummyExpId = SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 10_000L, "网购待退", capturedAt = tAa3 + 20_000L, packageName = PackageWhitelist.ALIPAY, captureSource = CaptureSource.ALIPAY_A11Y), rulesJson)!!.id
        val refundRowId = SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.ALIPAY, PaymentKind.REFUND, 10_000L, "网购待退", capturedAt = tAa3 + 30_000L, packageName = PackageWhitelist.ALIPAY, captureSource = CaptureSource.ALIPAY_A11Y), rulesJson)!!.id
        assertFalse(ledgerVm.linkAaRepaymentInTx(refundRowId, aa3Id))

        val switchRep = SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.WECHAT, PaymentKind.TRANSFER_IN, 10_000L, "改绑回款", capturedAt = tAa3 + 40_000L, packageName = PackageWhitelist.WECHAT, captureSource = CaptureSource.WECHAT_A11Y), rulesJson)!!
        assertTrue(ledgerVm.linkAaRepaymentInTx(switchRep.id, aa4Id))
        assertEquals(AaStatus.SETTLED, db.ledgerExtrasDao().findAaReceivable(aa4Id)!!.status)
        assertTrue(ledgerVm.linkAaRepaymentInTx(switchRep.id, aa3Id))
        assertEquals(AaStatus.OPEN, db.ledgerExtrasDao().findAaReceivable(aa4Id)!!.status)
        assertEquals(10_000L, db.ledgerExtrasDao().findAaReceivable(aa4Id)!!.remainingCents)

        assertTrue(ledgerVm.linkAaRepaymentInTx(switchRep.id, aa4Id))
        assertTrue(TxRemovalLedger.remove(db, switchRep.id) is TxRemovalLedger.Result.RemovedWithBalance)
        assertEquals(AaStatus.OPEN, db.ledgerExtrasDao().findAaReceivable(aa4Id)!!.status)
        assertEquals(10_000L, db.ledgerExtrasDao().findAaReceivable(aa4Id)!!.remainingCents)
        assertLedgerConservation(initialNetWorth, "阶段2-AA全生命周期")
        return Phase2Ids(aa4ExpId, dummyExpId, refundRowId)
    }

    private suspend fun runPhase3RefundTransferBatchDelete(initialNetWorth: Long, cmbFirstTxId: Long, ids: Phase2Ids) {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!

        val octExpId = SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 12_000L, "十月鞋服", capturedAt = ts(2026, 10, 28, 10, 0), packageName = PackageWhitelist.ALIPAY, captureSource = CaptureSource.ALIPAY_A11Y), rulesJson)!!.id
        SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.ALIPAY, PaymentKind.REFUND, 4_000L, "十月鞋服", capturedAt = ts(2026, 10, 29, 10, 0), packageName = PackageWhitelist.ALIPAY, captureSource = CaptureSource.ALIPAY_A11Y), rulesJson)!!
        assertEquals(8_000L, db.transactionDao().findById(octExpId)!!.effectiveAmountCents)

        val crossRefundTx = SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.ALIPAY, PaymentKind.REFUND, 3_000L, "十月鞋服", capturedAt = ts(2026, 11, 2, 10, 0), packageName = PackageWhitelist.ALIPAY, captureSource = CaptureSource.ALIPAY_A11Y), rulesJson)!!
        assertEquals(octExpId, crossRefundTx.refundOfTxId)
        assertEquals(8_000L, db.transactionDao().findById(octExpId)!!.effectiveAmountCents)

        val campusBefore = db.accountDao().findById(campus.id)!!.balanceCents!!
        val cmbBefore = db.accountDao().findById(cmb.id)!!.balanceCents!!
        assertTrue(ledgerVm.convertTransferToExpenseInTx(cmbFirstTxId, ts(2026, 11, 28, 13, 0)))
        val convertedTx = db.transactionDao().findById(cmbFirstTxId)!!
        assertEquals(TxType.EXPENSE, convertedTx.type)
        assertNull(convertedTx.targetAccountId)
        assertEquals(5_000L, convertedTx.effectiveAmountCents)
        assertEquals(cmbBefore, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(campusBefore - 5_000L, db.accountDao().findById(campus.id)!!.balanceCents)

        val wxBeforeBatchDel = db.accountDao().findById(wx.id)!!.balanceCents!!
        val legacyIgnoredId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 2_500L, effectiveAmountCents = 2_500L,
                accountId = wx.id, merchantRaw = "旧忽略测试", merchantNormalized = "旧忽略测试",
                itemTitle = "旧忽略测试", categoryId = "uncategorized", reviewStatus = ReviewStatus.IGNORED,
                dedupHash = "sim_legacy_ignored", occurredAt = ts(2026, 9, 5, 9, 0), createdAt = ts(2026, 9, 5, 9, 0),
            ),
        )
        val batchRes = ledgerVm.removeTxsInTx(setOf(ids.dummyExpId, ids.refundRowId, ids.aa4ExpId, legacyIgnoredId), ts(2026, 11, 28, 16, 0))
        assertEquals(3, batchRes.removedCount)
        assertEquals(1, batchRes.skippedCount)
        assertNull(db.transactionDao().findById(ids.dummyExpId))
        assertNull(db.transactionDao().findById(ids.refundRowId))
        assertNull(db.transactionDao().findById(legacyIgnoredId))
        assertNotNull(db.transactionDao().findById(ids.aa4ExpId))
        assertEquals(wxBeforeBatchDel, db.accountDao().findById(wx.id)!!.balanceCents)
        assertLedgerConservation(initialNetWorth, "阶段3-跨月退款与批量删除")
    }

    private suspend fun runPhase4Bulk300PlusTxs(initialNetWorth: Long) {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        val accountKeys = listOf("CMB_4601", "WECHAT_BALANCE", "ALIPAY_BALANCE", "NEU_CAMPUS")
        val categories = listOf("dining", "shopping", "transport", "daily", "utilities", "entertainment", "medical")

        for ((mIdx, ym) in months.withIndex()) {
            val salaryAt = ts(ym.year, ym.monthValue, 10, 9, 30)
            db.accountDao().applyBalanceDelta(cmb.id, 800_000L, salaryAt)
            db.transactionDao().insert(
                TransactionEntity(
                    type = TxType.INCOME, amountCents = 800_000L, effectiveAmountCents = 800_000L,
                    accountId = cmb.id, merchantRaw = "工资入账-$ym", merchantNormalized = "工资入账",
                    itemTitle = "工资入账-$ym", categoryId = "social_transfer",
                    classifyTier = ClassifyTier.TIER2_RULE, reviewStatus = ReviewStatus.AUTO_CONFIRMED,
                    dedupHash = "sim_salary_$mIdx", enrichmentState = EnrichmentState.ENRICHED,
                    mergedRolesMask = CaptureRole.BANK_NOTIFY.bit, occurredAt = salaryAt, createdAt = salaryAt,
                ),
            )

            val transferAt = ts(ym.year, ym.monthValue, 11, 10, 0)
            db.accountDao().applyBalanceDelta(cmb.id, -20_000L, transferAt)
            db.accountDao().applyBalanceDelta(campus.id, 20_000L, transferAt)
            db.transactionDao().insert(
                TransactionEntity(
                    type = TxType.TRANSFER, amountCents = 20_000L, effectiveAmountCents = 0L,
                    accountId = cmb.id, targetAccountId = campus.id,
                    merchantRaw = "校园卡充值", merchantNormalized = "校园卡充值", itemTitle = "校园卡充值",
                    categoryId = "social_transfer", classifyTier = ClassifyTier.TIER2_RULE,
                    reviewStatus = ReviewStatus.AUTO_CONFIRMED, dedupHash = "sim_xfer_$mIdx",
                    enrichmentState = EnrichmentState.ENRICHED, mergedRolesMask = CaptureRole.BANK_NOTIFY.bit,
                    occurredAt = transferAt, createdAt = transferAt,
                ),
            )

            for (i in 0 until 100) {
                val at = ts(ym.year, ym.monthValue, (i % 27) + 1, 8 + (i % 13), (i * 7) % 60, i % 50)
                val acc = db.accountDao().findByAccountKey(accountKeys[i % accountKeys.size])!!
                val amount = 500L + ((i * 137L) % 4_500L)
                db.accountDao().applyBalanceDelta(acc.id, -amount, at)
                db.transactionDao().insert(
                    TransactionEntity(
                        type = TxType.EXPENSE, amountCents = amount, effectiveAmountCents = amount,
                        accountId = acc.id, merchantRaw = "仿真商户-$ym-$i", merchantNormalized = "仿真商户-$i",
                        itemTitle = "仿真消费 #$i", categoryId = categories[i % categories.size],
                        classifyTier = ClassifyTier.TIER2_RULE,
                        reviewStatus = if (i % 10 == 0) ReviewStatus.PENDING else ReviewStatus.AUTO_CONFIRMED,
                        dedupHash = "sim_bulk_${mIdx}_$i", enrichmentState = EnrichmentState.ENRICHED,
                        mergedRolesMask = CaptureRole.PAYMENT_PAGE.bit, occurredAt = at, createdAt = at,
                    ),
                )
            }
        }
        assertTrue("总流水应超过 300 笔", db.transactionDao().count() >= 300)
        assertLedgerConservation(initialNetWorth, "阶段4-300+笔跨月压测结束")
    }

    private suspend fun runPhase5BackupRoundTrip(initialNetWorth: Long) {
        val beforeAccounts = db.accountDao().getAll().associate { it.accountKey to it.balanceCents }
        val beforeTxs = db.transactionDao().findBetween(0L, Long.MAX_VALUE)
        val beforeAa = db.ledgerExtrasDao().findAaByStatus(AaStatus.OPEN) + db.ledgerExtrasDao().findAaByStatus(AaStatus.SETTLED)
        val beforeBudgets = db.ledgerExtrasDao().getAllBudgetConfigs()

        fun monthlyStats(txs: List<TransactionEntity>): Map<YearMonth, Pair<Long, Long>> {
            val domain = txs.map(::toDomain)
            val originById = domain.associate { it.id to it.occurredAt }
            return months.associateWith { ym ->
                val slice = domain.filter { LedgerZone.yearMonthOf(it.occurredAt) == ym }
                StatsRules.netExpenseCents(slice) to StatsRules.netIncomeCents(slice, zone, originById)
            }
        }
        val beforeMonthly = monthlyStats(beforeTxs)

        // 1.1.16 在同一组跨月模拟输入上的导出结果。既检查恢复，也防止导出、恢复一起算错。
        assertEquals(323, beforeTxs.size)
        assertEquals(323, beforeTxs.distinctBy { it.dedupHash }.size)
        assertEquals(mapOf("WECHAT_BALANCE" to 8_325L, "ALIPAY_BALANCE" to -58_250L,
            "NEU_CAMPUS" to -77_025L, "CMB_4601" to 3_038_300L, "ALIPAY_HUABEI" to null), beforeAccounts)
        assertEquals(2_911_350L, com.quietledger.app.core.engine.budget.NetWorth.compute(
            db.accountDao().getAll().map { com.quietledger.app.feature.ledger.home.HomeViewModel.toAccount(it) }).netCents)
        assertEquals(mapOf("dining" to 53, "shopping" to 45, "transport" to 42, "daily" to 42,
            "utilities" to 42, "entertainment" to 42, "medical" to 42, "social_transfer" to 11,
            "uncategorized" to 4), beforeTxs.groupingBy { it.categoryId }.eachCount())
        assertEquals(listOf(3_000L, 4_000L), beforeTxs.filter { it.refundOfTxId != null }.map { it.amountCents }.sorted())
        assertEquals(listOf(0L, 0L, 10_000L, 30_000L), beforeAa.map { it.remainingCents }.sorted())
        assertEquals(listOf(300_000L, 320_000L, 350_000L), beforeBudgets.sortedBy { it.monthKey }.map { it.monthlyLimitCents })
        assertEquals(listOf(269_150L, 277_150L, 305_350L), months.map { ym ->
            beforeTxs.filter { LedgerZone.yearMonthOf(it.occurredAt) == ym && it.type == TxType.EXPENSE &&
                !it.excludeFromBudget && it.reviewStatus != ReviewStatus.IGNORED }.sumOf { it.effectiveAmountCents }
        })

        val backupJson = backupRepo.exportText(ts(2026, 11, 29, 20, 0))
        assertTrue(backupJson.contains("\"headcount\"") && backupJson.contains("\"merged_roles_mask\""))

        db.openHelper.writableDatabase.execSQL("UPDATE transactions SET refund_of_tx_id = NULL, aa_receivable_id = NULL")
        db.openHelper.writableDatabase.execSQL("DELETE FROM aa_receivables")
        db.openHelper.writableDatabase.execSQL("DELETE FROM transactions")
        db.openHelper.writableDatabase.execSQL("DELETE FROM budget_configs")
        assertEquals(0, db.transactionDao().count())

        val restoreResult = backupRepo.restoreText(backupJson)
        assertTrue("v3 恢复必须成功: $restoreResult", restoreResult is RestoreResult.Restored)

        val afterAccounts = db.accountDao().getAll().associate { it.accountKey to it.balanceCents }
        val afterTxs = db.transactionDao().findBetween(0L, Long.MAX_VALUE)
        val afterAa = db.ledgerExtrasDao().findAaByStatus(AaStatus.OPEN) + db.ledgerExtrasDao().findAaByStatus(AaStatus.SETTLED)
        val afterBudgets = db.ledgerExtrasDao().getAllBudgetConfigs()

        assertEquals(beforeAccounts, afterAccounts)
        assertEquals(beforeTxs.size, afterTxs.size)
        assertEquals(beforeTxs.associate { it.dedupHash to it.mergedRolesMask }, afterTxs.associate { it.dedupHash to it.mergedRolesMask })
        assertEquals(beforeAa.associate { it.originTxId to Triple(it.headcount, it.remainingCents, it.status) }, afterAa.associate { it.originTxId to Triple(it.headcount, it.remainingCents, it.status) })
        assertEquals(beforeBudgets, afterBudgets)
        assertEquals(beforeMonthly, monthlyStats(afterTxs))
        assertLedgerConservation(initialNetWorth, "阶段5-v3备份恢复后")
        verifyReleasedBackup(backupJson)
    }

    /** 1.1.15 的 JSON 没有后加的三个支付核对字段。在全新账本上逐表对照旧字段。 */
    private suspend fun verifyReleasedBackup(backupJson: String) {
        val old = org.json.JSONObject(backupJson)
        val transactions = old.getJSONObject("tables").getJSONObject("transactions").getJSONArray("rows")
        val defaults = mapOf("payment_channel" to "", "wechat_bill_key" to null, "cmb_bill_key" to null)
        repeat(transactions.length()) { index ->
            val row = transactions.getJSONObject(index)
            defaults.keys.forEach { field -> row.remove(field) }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fresh = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        try {
            assertNull(fresh.accountDao().findByAccountKey("NEU_CAMPUS"))
            val target = BackupRepository(fresh, context.contentResolver)
            val result = target.restoreText(old.toString())
            assertTrue("1.1.15 备份恢复失败 $result", result is RestoreResult.Restored)
            val at = old.getLong("exportedAt")
            val expected = backupRepo.snapshot(at)
            val actual = target.snapshot(at)
            assertEquals(expected.tables.keys, actual.tables.keys)
            for (table in expected.tables.keys) {
                val rows = expected.rows(table)
                val restored = actual.rows(table)
                assertEquals(table, rows.size, restored.size)
                for (index in rows.indices) {
                    val row = rows[index]
                    assertEquals("$table 记录 $index", if (table == "transactions") row + defaults else row, restored[index])
                }
            }
        } finally {
            fresh.close()
        }
    }
}
