package com.quietledger.app.core.engine.ledger

import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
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
import com.quietledger.app.feature.capture.SingleSourceLedger
import com.quietledger.app.feature.inbox.InboxViewModel
import com.quietledger.app.feature.ledger.home.ManualLedger
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.random.Random

/**
 * Step 0：基于内存 Room 的账本不变量随机测试与可逆性红灯基线。
 *
 * 严格约束：
 * - 仅使用资产钱包（招行卡、微信零钱、支付宝余额），不涉及花呗/负债账户；
 * - 全部操作经真实写入/删除链路落库，直接校验 SQLite 持久化状态；
 * - 预期模型不做 `MAX(0, ...)` 夹零掩盖，用于暴露 #1 / #3 / #8 等真实缺陷。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LedgerInvariantFuzzTest {

    private data class ShadowTx(
        val id: Long,
        val type: TxType,
        val amountCents: Long,
        val accountId: Long,
        val targetAccountId: Long? = null,
        val refundOfTxId: Long? = null,
        val aaReceivableId: Long? = null,
        val aaOriginTxId: Long? = null,
    )

    private data class ShadowAa(
        val id: Long,
        val originTxId: Long,
        val totalPaidCents: Long,
        val selfShareCents: Long,
        val repaidCents: Long = 0L,
    ) {
        val otherShareCents: Long get() = totalPaidCents - selfShareCents
        val expectedRemaining: Long get() = (otherShareCents - repaidCents).coerceAtLeast(0L)
        val expectedStatus: AaStatus get() = if (expectedRemaining == 0L) AaStatus.SETTLED else AaStatus.OPEN
    }

    private data class DbSnapshot(
        val balances: Map<Long, Long?>,
        val txs: Map<Long, TransactionEntity>,
        val aaPools: Map<Long, AaReceivableEntity>,
    )

    private fun buildMemoryDb(
        cmbBalance: Long = 100_000L,
        wechatBalance: Long = 500L,
        alipayBalance: Long = 20_000L,
    ): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        runBlocking {
            val cmb = db.accountDao().findByAccountKey("CMB_4601") ?: run {
                val id = db.accountDao().upsertAccount(
                    com.quietledger.app.core.database.entity.AccountEntity(
                        name = "招商银行卡",
                        type = com.quietledger.app.core.model.AccountType.BANK_CARD,
                        kind = AccountKind.ASSET,
                        accountKey = "CMB_4601",
                        bankName = "招商银行",
                        cardLast4 = "4601",
                    ),
                )
                db.accountDao().findById(id)!!
            }
            val wx = requireNotNull(db.accountDao().findByAccountKey("WECHAT_BALANCE"))
            val zfb = requireNotNull(db.accountDao().findByAccountKey("ALIPAY_BALANCE"))
            db.accountDao().setEnabled(zfb.id, true)
            db.accountDao().updateBalance(cmb.id, cmbBalance, BASE_TIME)
            db.accountDao().updateBalance(wx.id, wechatBalance, BASE_TIME)
            db.accountDao().updateBalance(zfb.id, alipayBalance, BASE_TIME)
        }
        return db
    }

    private suspend fun splitAaViaInbox(db: AppDatabase, originTxId: Long, selfShareCents: Long, nowMillis: Long) {
        val vm = InboxViewModel(db)
        val beforeAaId = db.transactionDao().findById(originTxId)?.aaReceivableId
        vm.splitAa(originTxId, selfShareCents, nowMillis)
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val row = db.transactionDao().findById(originTxId)
            if (row?.aaReceivableId != null && (row.aaReceivableId != beforeAaId || row.effectiveAmountCents == selfShareCents)) {
                return
            }
            Thread.sleep(5)
        }
    }

    private suspend fun repayAaViaRules(db: AppDatabase, aaId: Long, repayTxId: Long) {
        val poolRow = requireNotNull(db.ledgerExtrasDao().findAaReceivable(aaId))
        val originRow = requireNotNull(db.transactionDao().findById(poolRow.originTxId))
        val repayRow = requireNotNull(db.transactionDao().findById(repayTxId))
        val poolDomain = com.quietledger.app.core.model.AaReceivable(
            id = poolRow.id, originTxId = poolRow.originTxId, totalPaidCents = poolRow.totalPaidCents,
            selfShareCents = poolRow.selfShareCents, remainingCents = poolRow.remainingCents,
            note = poolRow.note, status = poolRow.status, createdAt = poolRow.createdAt,
        )
        val outcome = AaRules.repay(toDomain(originRow), poolDomain, toDomain(repayRow))
        assertTrue("AA 回款核销应成功: $outcome", outcome is AaRules.RepayOutcome.Settled)
        val settled = outcome as AaRules.RepayOutcome.Settled
        db.withTransaction {
            db.transactionDao().confirmAaRepayment(repayTxId, ReviewStatus.USER_CONFIRMED, aaId)
            db.ledgerExtrasDao().updateAaSettlement(aaId, settled.receivable.remainingCents, settled.receivable.status)
        }
    }

    private suspend fun recordTransfer(
        db: AppDatabase,
        fromId: Long,
        toId: Long,
        amountCents: Long,
        at: Long,
        seq: Int,
    ): Long = db.withTransaction {
        val id = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.TRANSFER,
                amountCents = amountCents,
                effectiveAmountCents = 0L,
                accountId = fromId,
                targetAccountId = toId,
                merchantRaw = "内部转账#$seq",
                merchantNormalized = "内部转账#$seq",
                itemTitle = "内部转账#$seq",
                categoryId = "social_transfer",
                classifyTier = ClassifyTier.TIER2_RULE,
                isFirstSeen = false,
                reviewStatus = ReviewStatus.USER_CONFIRMED,
                enrichmentState = EnrichmentState.ENRICHED,
                dedupHash = DedupHash.txHash(at, amountCents, "transfer#$seq"),
                occurredAt = at,
                createdAt = at,
            ),
        )
        db.accountDao().applyBalanceDelta(fromId, -amountCents, at)
        db.accountDao().applyBalanceDelta(toId, amountCents, at)
        id
    }

    private suspend fun insertPendingAaReceipt(
        db: AppDatabase,
        accountId: Long,
        amountCents: Long,
        at: Long,
        seq: Int,
    ): Long = db.withTransaction {
        val id = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME,
                amountCents = amountCents,
                effectiveAmountCents = amountCents,
                accountId = accountId,
                merchantRaw = "AA回款#$seq",
                merchantNormalized = "AA回款#$seq",
                itemTitle = "AA回款#$seq",
                categoryId = "social_transfer",
                classifyTier = ClassifyTier.TIER2_RULE,
                isFirstSeen = false,
                reviewStatus = ReviewStatus.PENDING,
                enrichmentState = EnrichmentState.RAW,
                dedupHash = DedupHash.txHash(at, amountCents, "aa-repay#$seq"),
                occurredAt = at,
                createdAt = at,
            ),
        )
        db.accountDao().applyBalanceDelta(accountId, amountCents, at)
        id
    }

    private suspend fun captureSnapshot(db: AppDatabase, walletIds: List<Long>): DbSnapshot {
        val balances = walletIds.associateWith { db.accountDao().findById(it)?.balanceCents }
        val txs = db.transactionDao().findBetween(0L, Long.MAX_VALUE / 2).associateBy { it.id }
        val aaPools = mutableMapOf<Long, AaReceivableEntity>()
        txs.values.mapNotNull { it.aaReceivableId }.distinct().forEach { aaId ->
            db.ledgerExtrasDao().findAaReceivable(aaId)?.let { aaPools[aaId] = it }
        }
        return DbSnapshot(balances, txs, aaPools)
    }

    private fun toDomain(e: TransactionEntity): Transaction = Transaction(
        id = e.id, type = e.type, amountCents = e.amountCents, effectiveAmountCents = e.effectiveAmountCents,
        accountId = e.accountId, targetAccountId = e.targetAccountId, orderId = e.orderId,
        merchantRaw = e.merchantRaw, merchantNormalized = e.merchantNormalized, itemTitle = e.itemTitle,
        categoryId = e.categoryId, classifyTier = e.classifyTier, isFirstSeen = e.isFirstSeen,
        reviewStatus = e.reviewStatus, enrichmentState = e.enrichmentState, refundOfTxId = e.refundOfTxId,
        aaReceivableId = e.aaReceivableId, dedupHash = e.dedupHash, occurredAt = e.occurredAt,
        createdAt = e.createdAt,
    )

    // =====================================================================
    // 组 1：确定性陷阱矩阵（4 个独立 @Test）
    // =====================================================================

    @Test
    fun reversibility_expenseExceedingWalletBalance_deleteShouldRestoreExactBalance() = runBlocking {
        val db = buildMemoryDb(wechatBalance = 500L)
        try {
            val wx = requireNotNull(db.accountDao().findByAccountKey("WECHAT_BALANCE"))
            val res = ManualLedger.record(
                db,
                ManualEntry.Draft(800L, TxType.EXPENSE, wx.id, "dining", "超支测试", BASE_TIME + 1_000L),
                nowMillis = BASE_TIME + 1_000L,
            )
            assertTrue("支出入账应成功", res is ManualLedger.Result.Inserted)
            val txId = (res as ManualLedger.Result.Inserted).txId

            TxRemovalLedger.remove(db, txId, BASE_TIME + 2_000L)
            val afterBalance = db.accountDao().findById(wx.id)?.balanceCents
            assertEquals("删除超支流水后钱包余额必须精确恢复为 500 分（禁止夹零掩盖）", 500L, afterBalance)
        } finally {
            db.close()
        }
    }

    @Test
    fun reversibility_deleteRefund_shouldRestoreOriginEffectiveAmount() = runBlocking {
        val db = buildMemoryDb(cmbBalance = 100_000L, alipayBalance = 20_000L)
        try {
            val zfb = requireNotNull(db.accountDao().findByAccountKey("ALIPAY_BALANCE"))
            val res = ManualLedger.record(
                db,
                ManualEntry.Draft(10_000L, TxType.EXPENSE, zfb.id, "shopping", "盒马鲜生", BASE_TIME + 1_000L),
                nowMillis = BASE_TIME + 1_000L,
            )
            val originId = (res as ManualLedger.Result.Inserted).txId

            val refundTx = SingleSourceLedger.recordIntent(
                db,
                PaymentIntent(
                    channel = PayChannel.ALIPAY,
                    kind = PaymentKind.REFUND,
                    amountCents = 3_000L,
                    merchantRaw = "盒马鲜生",
                    capturedAt = BASE_TIME + 2_000L,
                    packageName = "com.eg.android.AlipayGphone",
                    captureSource = CaptureSource.ALIPAY_A11Y,
                ),
            )
            val refundId = requireNotNull(refundTx).id
            assertEquals(7_000L, db.transactionDao().findById(originId)?.effectiveAmountCents)

            TxRemovalLedger.remove(db, refundId, BASE_TIME + 3_000L)
            val restoredEffective = db.transactionDao().findById(originId)?.effectiveAmountCents
            assertEquals("删除部分退款后，原支出净额必须恢复为 10000 分", 10_000L, restoredEffective)
        } finally {
            db.close()
        }
    }

    @Test
    fun reversibility_deleteAaRepayment_onSettledAndUnsettledPool() = runBlocking {
        val db = buildMemoryDb(cmbBalance = 100_000L, wechatBalance = 10_000L)
        try {
            val cmb = requireNotNull(db.accountDao().findByAccountKey("CMB_4601"))
            val wx = requireNotNull(db.accountDao().findByAccountKey("WECHAT_BALANCE"))
            val originRes = ManualLedger.record(
                db,
                ManualEntry.Draft(10_000L, TxType.EXPENSE, cmb.id, "dining", "四人聚餐", BASE_TIME + 1_000L),
                nowMillis = BASE_TIME + 1_000L,
            )
            val originId = (originRes as ManualLedger.Result.Inserted).txId
            splitAaViaInbox(db, originId, 2_500L, BASE_TIME + 2_000L)
            val aaId = requireNotNull(db.transactionDao().findById(originId)?.aaReceivableId)
            assertEquals(7_500L, db.ledgerExtrasDao().findAaReceivable(aaId)?.remainingCents)

            // 场景 A：未结清池收一笔 2500 回款再删除
            val repay1 = insertPendingAaReceipt(db, wx.id, 2_500L, BASE_TIME + 3_000L, 1)
            repayAaViaRules(db, aaId, repay1)
            assertEquals(5_000L, db.ledgerExtrasDao().findAaReceivable(aaId)?.remainingCents)

            val removeA = TxRemovalLedger.remove(db, repay1, BASE_TIME + 4_000L)
            assertTrue("未结清 AA 回款应允许删除", removeA !is TxRemovalLedger.Result.Rejected)
            assertEquals("删除回款后微信余额应恢复为 10000 分", 10_000L, db.accountDao().findById(wx.id)?.balanceCents)
            assertEquals(
                "场景 A：删除未结清 AA 回款后，池子剩余待收应恢复为 7500 分",
                7_500L,
                db.ledgerExtrasDao().findAaReceivable(aaId)?.remainingCents,
            )

            // 场景 B：收回全部 7500（拆成 2500 + 5000）使池子结清，再删除其中 2500 回款
            val repayB1 = insertPendingAaReceipt(db, wx.id, 2_500L, BASE_TIME + 5_000L, 2)
            repayAaViaRules(db, aaId, repayB1)
            val repayB2 = insertPendingAaReceipt(db, wx.id, 5_000L, BASE_TIME + 6_000L, 3)
            repayAaViaRules(db, aaId, repayB2)
            val settledPool = requireNotNull(db.ledgerExtrasDao().findAaReceivable(aaId))
            assertEquals(AaStatus.SETTLED, settledPool.status)
            assertEquals(0L, settledPool.remainingCents)

            TxRemovalLedger.remove(db, repayB1, BASE_TIME + 7_000L)
            val reopenedPool = requireNotNull(db.ledgerExtrasDao().findAaReceivable(aaId))
            assertEquals("场景 B：删除已结清池的回款后，状态必须重新打开为 OPEN", AaStatus.OPEN, reopenedPool.status)
            assertEquals("场景 B：删除 2500 回款后，剩余待收必须恢复为 2500 分", 2_500L, reopenedPool.remainingCents)
        } finally {
            db.close()
        }
    }

    @Test
    fun invariant_aaResplitAfterPartialRepayment_shouldPreserveRepaidAmount() = runBlocking {
        val db = buildMemoryDb(cmbBalance = 100_000L, wechatBalance = 10_000L)
        try {
            val cmb = requireNotNull(db.accountDao().findByAccountKey("CMB_4601"))
            val wx = requireNotNull(db.accountDao().findByAccountKey("WECHAT_BALANCE"))
            val originRes = ManualLedger.record(
                db,
                ManualEntry.Draft(10_000L, TxType.EXPENSE, cmb.id, "dining", "二次拆分测试", BASE_TIME + 1_000L),
                nowMillis = BASE_TIME + 1_000L,
            )
            val originId = (originRes as ManualLedger.Result.Inserted).txId

            // 首次拆分：自付 2500，待收 7500
            splitAaViaInbox(db, originId, 2_500L, BASE_TIME + 2_000L)
            val firstAaId = requireNotNull(db.transactionDao().findById(originId)?.aaReceivableId)
            val repayId = insertPendingAaReceipt(db, wx.id, 2_500L, BASE_TIME + 3_000L, 1)
            repayAaViaRules(db, firstAaId, repayId)

            // 二次拆分：自付改为 4000（他人总额 6000），已收回 2500 必须保留，剩余待收应为 3500
            splitAaViaInbox(db, originId, 4_000L, BASE_TIME + 4_000L)
            val currentAaId = requireNotNull(db.transactionDao().findById(originId)?.aaReceivableId)
            val pool = requireNotNull(db.ledgerExtrasDao().findAaReceivable(currentAaId))
            assertEquals("二次拆分后已收回的 2500 分不能丢失，剩余待收应为 6000 - 2500 = 3500 分", 3_500L, pool.remainingCents)
        } finally {
            db.close()
        }
    }

    @Test
    fun crossMonthRefund_freezesOriginMonth_countsAsCurrentMonthIncome_andReversible() = runBlocking {
        val db = buildMemoryDb(alipayBalance = 20_000L)
        try {
            val zfb = requireNotNull(db.accountDao().findByAccountKey("ALIPAY_BALANCE"))
            val octTime = java.time.ZonedDateTime.of(2026, 10, 15, 12, 0, 0, 0, LedgerZone.DEFAULT)
                .toInstant().toEpochMilli()
            val novTime = java.time.ZonedDateTime.of(2026, 11, 10, 12, 0, 0, 0, LedgerZone.DEFAULT)
                .toInstant().toEpochMilli()

            // 10 月记支出 10000 分（带 orderId 以支持超 7 天跨月退货关联）
            val originId = db.withTransaction {
                val id = db.transactionDao().insert(
                    TransactionEntity(
                        type = TxType.EXPENSE,
                        amountCents = 10_000L,
                        effectiveAmountCents = 10_000L,
                        accountId = zfb.id,
                        orderId = "ORDER-CROSS-1001",
                        merchantRaw = "京东自营",
                        merchantNormalized = "京东自营",
                        itemTitle = "京东自营",
                        categoryId = "shopping",
                        classifyTier = ClassifyTier.TIER2_RULE,
                        isFirstSeen = false,
                        reviewStatus = ReviewStatus.USER_CONFIRMED,
                        enrichmentState = EnrichmentState.ENRICHED,
                        dedupHash = DedupHash.txHash(octTime, 10_000L, "jd-oct"),
                        occurredAt = octTime,
                        createdAt = octTime,
                    ),
                )
                db.accountDao().applyBalanceDelta(zfb.id, -10_000L, octTime)
                id
            }
            assertEquals(10_000L, db.accountDao().findById(zfb.id)?.balanceCents)

            // 11 月记跨月关联退款 4000 分
            val refundId = db.withTransaction {
                val id = db.transactionDao().insert(
                    TransactionEntity(
                        type = TxType.INCOME,
                        amountCents = 4_000L,
                        effectiveAmountCents = 0L,
                        accountId = zfb.id,
                        orderId = "ORDER-CROSS-1001",
                        merchantRaw = "京东自营",
                        merchantNormalized = "京东自营",
                        itemTitle = "京东自营退款",
                        categoryId = "shopping",
                        classifyTier = ClassifyTier.TIER2_RULE,
                        isFirstSeen = false,
                        reviewStatus = ReviewStatus.USER_CONFIRMED,
                        enrichmentState = EnrichmentState.ENRICHED,
                        refundOfTxId = originId,
                        dedupHash = DedupHash.txHash(novTime, 4_000L, "jd-nov-refund"),
                        occurredAt = novTime,
                        createdAt = novTime,
                    ),
                )
                db.accountDao().applyBalanceDelta(zfb.id, 4_000L, novTime)
                com.quietledger.app.feature.ledger.ledger.LedgerReconciler.recalculateOriginEffectiveInTx(db, originId)
                id
            }

            // 断言：10 月原支出净额仍冻结为 10000，11 月净收入 +4000，钱包余额 +4000，全局守恒成立
            assertEquals(10_000L, db.transactionDao().findById(originId)?.effectiveAmountCents)
            assertEquals(14_000L, db.accountDao().findById(zfb.id)?.balanceCents)
            val allAfterRefund = db.transactionDao().findBetween(0L, Long.MAX_VALUE / 2).map(::toDomain)
            val novStart = java.time.ZonedDateTime.of(2026, 11, 1, 0, 0, 0, 0, LedgerZone.DEFAULT).toInstant().toEpochMilli()
            val novTxs = allAfterRefund.filter { it.occurredAt >= novStart }
            val originMap = allAfterRefund.associate { it.id to it.occurredAt }
            assertEquals(4_000L, StatsRules.netIncomeCents(novTxs, LedgerZone.DEFAULT, originMap))
            assertEquals(
                100_000L + 500L + 20_000L + StatsRules.netIncomeCents(allAfterRefund, LedgerZone.DEFAULT) -
                    StatsRules.netExpenseCents(allAfterRefund),
                db.accountDao().getAll().filter { it.kind == AccountKind.ASSET && it.isEnabled && it.balanceCents != null }
                    .sumOf { it.balanceCents ?: 0L },
            )

            // 删除跨月退款后，所有状态精确还原
            TxRemovalLedger.remove(db, refundId, novTime + 1_000L)
            assertEquals(10_000L, db.transactionDao().findById(originId)?.effectiveAmountCents)
            assertEquals(10_000L, db.accountDao().findById(zfb.id)?.balanceCents)
            val allAfterDelete = db.transactionDao().findBetween(0L, Long.MAX_VALUE / 2).map(::toDomain)
            assertEquals(0L, StatsRules.netIncomeCents(allAfterDelete, LedgerZone.DEFAULT))
        } finally {
            db.close()
        }
    }

    // =====================================================================
    // 组 2：固定种子随机状态机测试（1 个 @Test）
    // =====================================================================

    @Test
    fun randomizedLedgerOperations_preservesAllInvariants() = runBlocking {
        val seeds = listOf(20261128L, 20261129L, 20261130L, 42L, 777L)
        for (seed in seeds) {
            runSeededFuzz(seed, steps = 100)
        }
    }

    private suspend fun runSeededFuzz(seed: Long, steps: Int) {
        val initialCmb = 100_000L
        val initialWx = 500L
        val initialZfb = 20_000L
        val db = buildMemoryDb(initialCmb, initialWx, initialZfb)
        val history = mutableListOf<String>()
        val rng = Random(seed)
        try {
            val cmb = requireNotNull(db.accountDao().findByAccountKey("CMB_4601"))
            val wx = requireNotNull(db.accountDao().findByAccountKey("WECHAT_BALANCE"))
            val zfb = requireNotNull(db.accountDao().findByAccountKey("ALIPAY_BALANCE"))
            val wallets = listOf(cmb, wx, zfb)
            val walletIds = wallets.map { it.id }
            val initialBalances = mapOf(cmb.id to initialCmb, wx.id to initialWx, zfb.id to initialZfb)

            val shadowTxs = linkedMapOf<Long, ShadowTx>()
            val shadowAa = linkedMapOf<Long, ShadowAa>()
            var txSeq = 0

            for (step in 1..steps) {
                val at = BASE_TIME + step * 1_000L
                val action = pickAction(db, rng, shadowTxs, shadowAa)
                var preUndoSnap: DbSnapshot? = null
                var undoTargetTxId: Long? = null
                var stepSummary = ""

                when (action) {
                    FuzzAction.EXPENSE -> {
                        val w = wallets[rng.nextInt(wallets.size)]
                        val amount = rng.nextLong(100L, 15_001L)
                        txSeq++
                        val merchant = "商户$txSeq"
                        val shouldVerifyUndo = rng.nextInt(5) == 0
                        if (shouldVerifyUndo) preUndoSnap = captureSnapshot(db, walletIds)
                        val res = ManualLedger.record(
                            db, ManualEntry.Draft(amount, TxType.EXPENSE, w.id, "dining", merchant, at), at,
                        )
                        val id = (res as ManualLedger.Result.Inserted).txId
                        shadowTxs[id] = ShadowTx(id, TxType.EXPENSE, amount, w.id)
                        stepSummary = "Step $step: EXPENSE id=$id wallet=${w.accountKey} amount=$amount"
                        if (shouldVerifyUndo) undoTargetTxId = id
                    }

                    FuzzAction.INCOME -> {
                        val w = wallets[rng.nextInt(wallets.size)]
                        val amount = rng.nextLong(100L, 10_001L)
                        txSeq++
                        val res = ManualLedger.record(
                            db, ManualEntry.Draft(amount, TxType.INCOME, w.id, "uncategorized", "收入$txSeq", at), at,
                        )
                        val id = (res as ManualLedger.Result.Inserted).txId
                        shadowTxs[id] = ShadowTx(id, TxType.INCOME, amount, w.id)
                        stepSummary = "Step $step: INCOME id=$id wallet=${w.accountKey} amount=$amount"
                    }

                    FuzzAction.TRANSFER -> {
                        val from = wallets[rng.nextInt(wallets.size)]
                        val to = wallets.filter { it.id != from.id }.random(rng)
                        val amount = rng.nextLong(100L, 5_001L)
                        txSeq++
                        val id = recordTransfer(db, from.id, to.id, amount, at, txSeq)
                        shadowTxs[id] = ShadowTx(id, TxType.TRANSFER, amount, from.id, targetAccountId = to.id)
                        stepSummary = "Step $step: TRANSFER id=$id ${from.accountKey}->${to.accountKey} amount=$amount"
                    }

                    FuzzAction.REFUND -> {
                        val refundableOrigins = refundableCandidates(db, shadowTxs)
                        val origin = refundableOrigins.random(rng)
                        val originRow = db.transactionDao().findById(origin.id)!!
                        val alreadyLinked = db.transactionDao().findRefundsOf(origin.id).sumOf { it.amountCents }
                        val maxTotalRefundable = (originRow.amountCents - alreadyLinked).coerceAtLeast(0L)
                        val isCrossMonth = rng.nextInt(4) == 0 && maxTotalRefundable > 0L
                        val refundAt = if (isCrossMonth) {
                            // 跨月退款：时间戳落入原支出次月（+32天内或月末跨月），并带相同 orderId
                            LedgerZone.yearMonthOf(originRow.occurredAt).plusMonths(1)
                                .atDay(2).atStartOfDay(LedgerZone.DEFAULT).toInstant().toEpochMilli() + step * 100L
                        } else {
                            at
                        }
                        val limit = if (isCrossMonth) maxTotalRefundable else originRow.effectiveAmountCents
                        val refundAmount = if (limit <= 100L) limit else rng.nextLong(100L, limit + 1L)
                        val accKey = wallets.first { it.id == origin.accountId }.accountKey
                        val channel = if (accKey == "WECHAT_BALANCE") PayChannel.WECHAT else PayChannel.ALIPAY
                        val source = when (accKey) {
                            "WECHAT_BALANCE" -> CaptureSource.WECHAT_A11Y
                            else -> CaptureSource.ALIPAY_A11Y
                        }
                        txSeq++
                        if (isCrossMonth && originRow.orderId == null) {
                            // 给历史单补 orderId 以模拟电商跨月退货关联
                            db.openHelper.writableDatabase.execSQL(
                                "UPDATE transactions SET order_id = ? WHERE id = ?",
                                arrayOf("ORD-${origin.id}", origin.id),
                            )
                        }
                        val refundEntity = if (isCrossMonth) {
                            db.withTransaction {
                                val rAccount = requireNotNull(db.accountDao().findByAccountKey(accKey))
                                val id = db.transactionDao().insert(
                                    TransactionEntity(
                                        type = TxType.INCOME,
                                        amountCents = refundAmount,
                                        effectiveAmountCents = 0L,
                                        accountId = rAccount.id,
                                        orderId = "ORD-${origin.id}",
                                        merchantRaw = originRow.merchantRaw,
                                        merchantNormalized = originRow.merchantNormalized,
                                        itemTitle = "跨月退款#$txSeq",
                                        categoryId = originRow.categoryId,
                                        classifyTier = ClassifyTier.TIER2_RULE,
                                        isFirstSeen = false,
                                        reviewStatus = ReviewStatus.USER_CONFIRMED,
                                        enrichmentState = EnrichmentState.ENRICHED,
                                        refundOfTxId = origin.id,
                                        dedupHash = DedupHash.txHash(refundAt, refundAmount, "cross-refund#$txSeq"),
                                        occurredAt = refundAt,
                                        createdAt = refundAt,
                                    ),
                                )
                                db.accountDao().applyBalanceDelta(rAccount.id, refundAmount, refundAt)
                                com.quietledger.app.feature.ledger.ledger.LedgerReconciler
                                    .recalculateOriginEffectiveInTx(db, origin.id)
                                db.transactionDao().findById(id)
                            }
                        } else {
                            SingleSourceLedger.recordIntent(
                                db,
                                PaymentIntent(
                                    channel = channel,
                                    kind = PaymentKind.REFUND,
                                    amountCents = refundAmount,
                                    merchantRaw = originRow.merchantRaw,
                                    capturedAt = refundAt,
                                    packageName = "com.eg.android.AlipayGphone",
                                    captureSource = source,
                                ),
                            )
                        }
                        if (refundEntity != null) {
                            shadowTxs[refundEntity.id] = ShadowTx(
                                id = refundEntity.id,
                                type = TxType.INCOME,
                                amountCents = refundAmount,
                                accountId = refundEntity.accountId,
                                refundOfTxId = origin.id,
                            )
                            stepSummary = "Step $step: REFUND(cross=$isCrossMonth) id=${refundEntity.id} origin=${origin.id} amount=$refundAmount"
                        } else {
                            stepSummary = "Step $step: REFUND skipped (unmatched/ambiguous)"
                        }
                    }

                    FuzzAction.AA_SPLIT -> {
                        val splittable = shadowTxs.values.filter { tx ->
                            tx.type == TxType.EXPENSE && tx.aaReceivableId == null &&
                                shadowTxs.values.none { it.refundOfTxId == tx.id } &&
                                tx.amountCents >= 200L
                        }
                        val origin = splittable.random(rng)
                        val selfShare = rng.nextLong(50L, origin.amountCents)
                        splitAaViaInbox(db, origin.id, selfShare, at)
                        val updatedOrigin = db.transactionDao().findById(origin.id)!!
                        val aaId = requireNotNull(updatedOrigin.aaReceivableId)
                        shadowTxs[origin.id] = origin.copy(aaReceivableId = aaId)
                        shadowAa[aaId] = ShadowAa(aaId, origin.id, origin.amountCents, selfShare, 0L)
                        stepSummary = "Step $step: AA_SPLIT origin=${origin.id} aaId=$aaId total=${origin.amountCents} self=$selfShare"
                    }

                    FuzzAction.AA_REPAY -> {
                        val openPools = shadowAa.values.filter { it.expectedRemaining > 0L }
                        val pool = openPools.random(rng)
                        val receiver = listOf(wx, zfb).random(rng)
                        val repayAmount = if (pool.expectedRemaining <= 100L) {
                            pool.expectedRemaining
                        } else {
                            rng.nextLong(100L, pool.expectedRemaining + 1L)
                        }
                        txSeq++
                        val repayId = insertPendingAaReceipt(db, receiver.id, repayAmount, at, txSeq)
                        repayAaViaRules(db, pool.id, repayId)
                        shadowAa[pool.id] = pool.copy(repaidCents = pool.repaidCents + repayAmount)
                        shadowTxs[repayId] = ShadowTx(
                            id = repayId,
                            type = TxType.INCOME,
                            amountCents = repayAmount,
                            accountId = receiver.id,
                            aaReceivableId = pool.id,
                            aaOriginTxId = pool.originTxId,
                        )
                        stepSummary = "Step $step: AA_REPAY id=$repayId aaId=${pool.id} wallet=${receiver.accountKey} amount=$repayAmount"
                    }

                    FuzzAction.AA_RESPLIT -> {
                        val resplittable = shadowAa.values.filter { pool ->
                            val maxSelf = pool.totalPaidCents - pool.repaidCents
                            maxSelf > 100L
                        }
                        val pool = resplittable.random(rng)
                        val maxSelf = pool.totalPaidCents - pool.repaidCents
                        val newSelf = rng.nextLong(50L, maxSelf + 1L)
                        splitAaViaInbox(db, pool.originTxId, newSelf, at)
                        val updatedOrigin = db.transactionDao().findById(pool.originTxId)!!
                        val newAaId = requireNotNull(updatedOrigin.aaReceivableId)
                        shadowAa.remove(pool.id)
                        shadowAa[newAaId] = ShadowAa(newAaId, pool.originTxId, pool.totalPaidCents, newSelf, pool.repaidCents)
                        shadowTxs[pool.originTxId] = shadowTxs.getValue(pool.originTxId).copy(aaReceivableId = newAaId)
                        stepSummary = "Step $step: AA_RESPLIT origin=${pool.originTxId} oldAa=${pool.id}->newAa=$newAaId newSelf=$newSelf repaid=${pool.repaidCents}"
                    }

                    FuzzAction.DELETE -> {
                        val deletables = deletableCandidates(db, shadowTxs, shadowAa)
                        val target = deletables.random(rng)
                        val outcome = TxRemovalLedger.remove(db, target.id, at)
                        if (outcome !is TxRemovalLedger.Result.Rejected) {
                            shadowTxs.remove(target.id)
                            if (target.aaReceivableId != null && target.type == TxType.INCOME) {
                                val pool = shadowAa[target.aaReceivableId]
                                if (pool != null) {
                                    shadowAa[pool.id] = pool.copy(repaidCents = (pool.repaidCents - target.amountCents).coerceAtLeast(0L))
                                }
                            } else if (target.aaReceivableId != null && target.type == TxType.EXPENSE) {
                                shadowAa.remove(target.aaReceivableId)
                            }
                        }
                        stepSummary = "Step $step: DELETE id=${target.id} type=${target.type} outcome=${outcome.javaClass.simpleName}"
                    }
                }

                history += stepSummary

                // 若触发 Do -> Delete 可逆性抽检
                if (undoTargetTxId != null && preUndoSnap != null) {
                    TxRemovalLedger.remove(db, undoTargetTxId, at + 1L)
                    shadowTxs.remove(undoTargetTxId)
                    history += "Step $step (UNDO): DELETE id=$undoTargetTxId"
                    val afterSnap = captureSnapshot(db, walletIds)
                    assertSnapshotRestored(seed, step, history, preUndoSnap, afterSnap)
                }

                verifyAllInvariants(db, seed, step, history, initialBalances, shadowTxs, shadowAa)
            }
        } finally {
            db.close()
        }
    }

    private enum class FuzzAction { EXPENSE, INCOME, TRANSFER, REFUND, AA_SPLIT, AA_REPAY, AA_RESPLIT, DELETE }

    private suspend fun pickAction(
        db: AppDatabase,
        rng: Random,
        shadowTxs: Map<Long, ShadowTx>,
        shadowAa: Map<Long, ShadowAa>,
    ): FuzzAction {
        val candidates = mutableListOf(FuzzAction.EXPENSE, FuzzAction.EXPENSE, FuzzAction.INCOME, FuzzAction.TRANSFER)
        if (shadowTxs.values.any { it.type == TxType.EXPENSE && it.aaReceivableId == null && it.amountCents >= 200L && shadowTxs.values.none { r -> r.refundOfTxId == it.id } }) {
            candidates += FuzzAction.AA_SPLIT
        }
        if (shadowAa.values.any { it.expectedRemaining > 0L }) {
            candidates += FuzzAction.AA_REPAY
            candidates += FuzzAction.AA_REPAY
        }
        if (shadowAa.values.any { it.totalPaidCents - it.repaidCents > 100L }) {
            candidates += FuzzAction.AA_RESPLIT
        }
        if (deletableCandidates(db, shadowTxs, shadowAa).isNotEmpty()) {
            candidates += FuzzAction.DELETE
        }
        if (refundableCandidates(db, shadowTxs).isNotEmpty()) {
            candidates += FuzzAction.REFUND
        }
        return candidates.random(rng)
    }

    private suspend fun refundableCandidates(db: AppDatabase, shadowTxs: Map<Long, ShadowTx>): List<ShadowTx> =
        shadowTxs.values.filter { tx ->
            if (tx.type != TxType.EXPENSE || tx.aaReceivableId != null) return@filter false
            val row = db.transactionDao().findById(tx.id) ?: return@filter false
            row.effectiveAmountCents > 0L
        }.ifEmpty {
            // 若暂无可退支出，返回空列表由调用方避免选择；此处兜底防止 crash
            emptyList()
        }

    private suspend fun deletableCandidates(
        db: AppDatabase,
        shadowTxs: Map<Long, ShadowTx>,
        shadowAa: Map<Long, ShadowAa>,
    ): List<ShadowTx> = shadowTxs.values.filter { tx ->
        val hasRefund = shadowTxs.values.any { it.refundOfTxId == tx.id }
        val openAaOrigin = tx.type == TxType.EXPENSE && tx.aaReceivableId != null &&
            (shadowAa[tx.aaReceivableId]?.expectedRemaining ?: 0L) > 0L
        !hasRefund && !openAaOrigin && db.transactionDao().findById(tx.id) != null
    }

    private fun assertSnapshotRestored(
        seed: Long,
        step: Int,
        history: List<String>,
        before: DbSnapshot,
        after: DbSnapshot,
    ) {
        if (before.balances != after.balances || before.txs.keys != after.txs.keys) {
            fail(
                buildDiagnostic(
                    seed = seed,
                    step = step,
                    invariant = "不变量 4：操作可逆性 (Do -> Delete)",
                    expected = "balances=${before.balances}, txCount=${before.txs.size}",
                    actual = "balances=${after.balances}, txCount=${after.txs.size}",
                    history = history,
                ),
            )
        }
    }

    private suspend fun verifyAllInvariants(
        db: AppDatabase,
        seed: Long,
        step: Int,
        history: List<String>,
        initialBalances: Map<Long, Long>,
        shadowTxs: Map<Long, ShadowTx>,
        shadowAa: Map<Long, ShadowAa>,
    ) {
        // 不变量 1：钱包余额守恒（不做 MAX(0, ...) 夹零掩盖）
        for ((accountId, initBal) in initialBalances) {
            var expected = initBal
            for (tx in shadowTxs.values) {
                when (tx.type) {
                    TxType.EXPENSE -> if (tx.accountId == accountId) expected -= tx.amountCents
                    TxType.INCOME -> if (tx.accountId == accountId) expected += tx.amountCents
                    TxType.TRANSFER -> {
                        if (tx.accountId == accountId) expected -= tx.amountCents
                        if (tx.targetAccountId == accountId) expected += tx.amountCents
                    }
                }
            }
            val actual = db.accountDao().findById(accountId)?.balanceCents
            if (actual != expected) {
                fail(
                    buildDiagnostic(
                        seed, step,
                        "不变量 1：钱包余额守恒（禁止夹零掩盖）accountId=$accountId",
                        "expectedBalance=$expected",
                        "actualBalance=$actual",
                        history,
                    ),
                )
            }
        }

        val allDbTxs = db.transactionDao().findBetween(0L, Long.MAX_VALUE / 2)

        // 不变量 2：原支出净额守恒（仅扣减同月未删除退款与 AA 他人份额，跨月退款冻结历史原支出）
        for (tx in allDbTxs.filter { it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED }) {
            val originMonth = LedgerZone.yearMonthOf(tx.occurredAt)
            val sameMonthRefundSum = allDbTxs
                .filter { it.refundOfTxId == tx.id && LedgerZone.yearMonthOf(it.occurredAt) == originMonth }
                .sumOf { it.amountCents }
            val aaOtherShare = tx.aaReceivableId?.let { aaId ->
                val pool = shadowAa[aaId]
                pool?.otherShareCents ?: 0L
            } ?: 0L
            val expectedEffective = maxOf(0L, tx.amountCents - sameMonthRefundSum - aaOtherShare)
            if (tx.effectiveAmountCents != expectedEffective) {
                fail(
                    buildDiagnostic(
                        seed, step,
                        "不变量 2：原支出净额守恒 txId=${tx.id}",
                        "expectedEffective=$expectedEffective (amount=${tx.amountCents}, sameMonthRefunds=$sameMonthRefundSum, aaOther=$aaOtherShare)",
                        "actualEffective=${tx.effectiveAmountCents}",
                        history,
                    ),
                )
            }
        }

        // 不变量 3：净资产 + AA 待收池守恒（跨月退款计入净收入，同月退款不计）
        val assetAccounts = db.accountDao().getAll().filter {
            it.kind == AccountKind.ASSET && it.isEnabled && it.isIncludedInNetWorth && it.balanceCents != null
        }
        val dbAssets = assetAccounts.sumOf { it.balanceCents ?: 0L }
        val dbOpenAa = db.ledgerExtrasDao().findAaByStatus(AaStatus.OPEN).sumOf { it.remainingCents }
        val domainTxs = allDbTxs.map(::toDomain)
        val netIncome = StatsRules.netIncomeCents(domainTxs, LedgerZone.current)
        val netExpense = StatsRules.netExpenseCents(domainTxs)
        val expectedNetPlusAa = initialBalances.values.sum() + netIncome - netExpense
        val actualNetPlusAa = dbAssets + dbOpenAa
        if (actualNetPlusAa != expectedNetPlusAa) {
            fail(
                buildDiagnostic(
                    seed, step,
                    "不变量 3：净资产 + AA 待收池守恒",
                    "expected=$expectedNetPlusAa (initial=${initialBalances.values.sum()}, netIncome=$netIncome, netExpense=$netExpense)",
                    "actual=$actualNetPlusAa (dbAssets=$dbAssets, dbOpenAa=$dbOpenAa)",
                    history,
                ),
            )
        }
    }

    private fun buildDiagnostic(
        seed: Long,
        step: Int,
        invariant: String,
        expected: String,
        actual: String,
        history: List<String>,
    ): String = buildString {
        appendLine("=== 账本不变量断言失败 ===")
        appendLine("Seed: $seed | Step: $step")
        appendLine("Invariant: $invariant")
        appendLine("Expected : $expected")
        appendLine("Actual   : $actual")
        appendLine("--- 操作历史 (${history.size} 步) ---")
        history.forEachIndexed { idx, entry -> appendLine("${idx + 1}. $entry") }
    }

    companion object {
        private const val BASE_TIME = 1_800_000_000_000L
    }
}
