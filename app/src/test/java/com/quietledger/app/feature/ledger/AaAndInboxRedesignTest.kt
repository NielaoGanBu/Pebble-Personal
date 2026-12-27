package com.quietledger.app.feature.ledger

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.budget.CampusReconcile
import com.quietledger.app.core.engine.ledger.AaRules
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.feature.capture.SingleSourceLedger
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.model.AaReceivable
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import com.quietledger.app.feature.inbox.InboxViewModel
import com.quietledger.app.feature.ledger.ledger.LedgerFilter
import com.quietledger.app.feature.ledger.ledger.LedgerPresenter
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AaAndInboxRedesignTest {

    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String
    private val now = LocalDateTime.of(2026, 11, 28, 12, 0)
        .atZone(LedgerZone.current).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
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
        rulesJson = ctx.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        LedgerCaptureBridge.installRules(rulesJson)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun pay(key: String, at: Long = now, amount: Long = 16_470L): Long =
        db.transactionDao().insert(TransactionEntity(
            type = TxType.EXPENSE, amountCents = amount, effectiveAmountCents = amount,
            accountId = db.accountDao().findByAccountKey("CMB_4601")!!.id, merchantRaw = "美团",
            categoryId = "dining", reviewStatus = ReviewStatus.AUTO_CONFIRMED,
            dedupHash = key, occurredAt = at, createdAt = at,
        ))

    @Test
    fun receivedBeforeSplitReopensTransferAndConfirmsExactlyOnce() = runBlocking {
        val dao = db.transactionDao()
        val origin = pay("meal")
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        db.accountDao().updateBalance(wx.id, 100_000L, now)
        val receipt = SingleSourceLedger.recordIntent(db, PaymentIntent(
            PayChannel.WECHAT, PaymentKind.TRANSFER_IN, 8_235L, "转账-来自测试好友",
            capturedAt = now + 45_000L, packageName = PackageWhitelist.WECHAT,
        ), rulesJson)!!
        assertEquals(ReviewStatus.AUTO_CONFIRMED, dao.findById(receipt.id)!!.reviewStatus)
        val balances = db.accountDao().getAll().associate { it.id to it.balanceCents }
        val ledger = LedgerViewModel(db, LedgerZone.current)
        assertTrue(ledger.splitAaByHeadcountInTx(origin, 2, now + 102_000L))
        val pool = db.ledgerExtrasDao().findAaByOriginTxId(origin)!!
        assertEquals(8_235L, pool.remainingCents)
        assertNull(dao.findById(receipt.id)!!.aaReceivableId)
        assertEquals(receipt.id, dao.findByReviewStatus(ReviewStatus.PENDING).single().id)
        val inbox = InboxViewModel(db, LedgerZone.current)
        inbox.confirmInTx(receipt.id)
        inbox.confirmInTx(receipt.id)
        assertTrue(ledger.splitAaByHeadcountInTx(origin, 2, now + 103_000L))
        assertEquals(pool.id, dao.findById(receipt.id)!!.aaReceivableId)
        assertEquals(ReviewStatus.USER_CONFIRMED, dao.findById(receipt.id)!!.reviewStatus)
        assertEquals(8_235L, dao.sumAaRepaid(pool.id))
        assertEquals(8_235L, dao.findById(origin)!!.effectiveAmountCents)
        val settled = db.ledgerExtrasDao().findAaReceivable(pool.id)!!
        assertEquals(0L, settled.remainingCents)
        assertEquals(AaStatus.SETTLED, settled.status)
        assertEquals(balances, db.accountDao().getAll().associate { it.id to it.balanceCents })
        assertEquals(2, dao.findBetween(now, now + 103_000L).size)
    }

    @Test
    fun lateSplitOnlyReopensEligibleTransfersInPaymentWindow() = runBlocking {
        val origin = pay("window")
        val dao = db.transactionDao()
        val end = now + com.quietledger.app.core.model.TimeWindows.refundWindowMs()
        val base = TransactionEntity(
            type = TxType.INCOME, amountCents = 8_235L, effectiveAmountCents = 8_235L,
            accountId = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.id,
            categoryId = "social_transfer", reviewStatus = ReviewStatus.AUTO_CONFIRMED,
            dedupHash = "boundary", occurredAt = end, createdAt = end,
        )
        val valid = dao.insert(base)
        val others = listOf(
            base.copy(occurredAt = now - 1), base.copy(occurredAt = end + 1),
            base.copy(reviewStatus = ReviewStatus.USER_CONFIRMED),
            base.copy(reviewStatus = ReviewStatus.IGNORED), base.copy(refundOfTxId = origin),
            base.copy(categoryId = "uncategorized"), base.copy(excludeFromStats = true),
            base.copy(amountCents = 8_236L, effectiveAmountCents = 8_236L),
        ).mapIndexed { i, row -> dao.insert(row.copy(dedupHash = "skip$i")) to row.reviewStatus }
        val vm = LedgerViewModel(db, LedgerZone.current)
        assertTrue(vm.splitAaByHeadcountInTx(origin, 2, end - 1))
        assertEquals(ReviewStatus.AUTO_CONFIRMED, dao.findById(valid)!!.reviewStatus)
        assertTrue(vm.splitAaByHeadcountInTx(origin, 2, end + 2))
        assertEquals(valid, dao.findByReviewStatus(ReviewStatus.PENDING).single().id)
        for ((id, expected) in others) assertEquals(expected, dao.findById(id)!!.reviewStatus)
    }

    @Test
    fun lateSplitRespectsRoundingAndDoesNotGuessBetweenEqualPools() = runBlocking {
        val first = pay("group1", amount = 10_000L)
        val second = pay("group2", amount = 10_000L)
        val receipt = SingleSourceLedger.recordIntent(db, PaymentIntent(
            PayChannel.WECHAT, PaymentKind.TRANSFER_IN, 3_300L, "转账-来自测试好友",
            capturedAt = now + 1_000L, packageName = PackageWhitelist.WECHAT,
        ), rulesJson)!!
        val vm = LedgerViewModel(db, LedgerZone.current)
        for (id in listOf(first, second)) assertTrue(vm.splitAaByHeadcountInTx(id, 3, now + 2_000L))
        assertEquals(ReviewStatus.PENDING, db.transactionDao().findById(receipt.id)!!.reviewStatus)
        InboxViewModel(db, LedgerZone.current).confirmInTx(receipt.id)
        assertNull(db.transactionDao().findById(receipt.id)!!.aaReceivableId)
        for (id in listOf(first, second)) {
            assertEquals(6_667L, db.ledgerExtrasDao().findAaByOriginTxId(id)!!.remainingCents)
        }
    }

    @Test
    fun splitAaByHeadcountDivisibleAndNonDivisible() {
        val tx400 = Transaction(
            id = 1L, type = TxType.EXPENSE, amountCents = 40_000L, effectiveAmountCents = 40_000L,
            accountId = 1L, occurredAt = now, createdAt = now,
        )
        val out400 = AaRules.splitByHeadcount(tx400, 4) as AaRules.SplitOutcome.Split
        assertEquals(10_000L, out400.receivable.selfShareCents)
        assertEquals(30_000L, out400.receivable.remainingCents)
        assertEquals(4, out400.receivable.headcount)

        val tx100 = Transaction(
            id = 2L, type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 10_000L,
            accountId = 1L, occurredAt = now, createdAt = now,
        )
        val out100 = AaRules.splitByHeadcount(tx100, 3) as AaRules.SplitOutcome.Split
        assertEquals(3_333L, out100.receivable.selfShareCents)
        assertEquals(6_667L, out100.receivable.remainingCents)
        assertEquals(3, out100.receivable.headcount)
    }

    @Test
    fun aaRepaymentRangeMatchingAndForcesPendingOnIngest() = runBlocking {
        val pool400 = AaReceivable(
            id = 1L, originTxId = 10L, totalPaidCents = 40_000L, selfShareCents = 10_000L,
            remainingCents = 30_000L, headcount = 4, status = AaStatus.OPEN,
        )
        assertTrue(AaRules.matchesRepaymentRange(10_000L, pool400))
        assertFalse(AaRules.matchesRepaymentRange(9_999L, pool400))

        val pool100 = AaReceivable(
            id = 2L, originTxId = 11L, totalPaidCents = 10_000L, selfShareCents = 3_333L,
            remainingCents = 6_667L, headcount = 3, status = AaStatus.OPEN,
        )
        assertTrue(AaRules.matchesRepaymentRange(3_300L, pool100))
        assertTrue(AaRules.matchesRepaymentRange(3_333L, pool100))
        assertTrue(AaRules.matchesRepaymentRange(3_334L, pool100))
        assertTrue(AaRules.matchesRepaymentRange(3_400L, pool100))
        assertFalse(AaRules.matchesRepaymentRange(3_299L, pool100))
        assertFalse(AaRules.matchesRepaymentRange(3_401L, pool100))

        // 真实入库：即使已记忆商户或分类规则会自动确认，命中未结清 AA 回款区间时强制进入收件箱 PENDING
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val originId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 10_000L,
                accountId = cmb.id, merchantRaw = "聚餐", merchantNormalized = "聚餐",
                itemTitle = "聚餐", categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "aa_origin_100", occurredAt = now, createdAt = now,
            ),
        )
        val ledgerVm = LedgerViewModel(db, LedgerZone.current)
        assertTrue(ledgerVm.splitAaByHeadcountInTx(originId, 3, now))

        val outcome = UnifiedLedgerWriter.withIngestLock(db) {
            UnifiedLedgerWriter.ingestInTx(
                db,
                CaptureSignal(
                    source = CaptureSource.WECHAT_A11Y,
                    packageName = PackageWhitelist.WECHAT,
                    type = TxType.INCOME,
                    amountCents = 3_300L,
                    accountId = wx.id,
                    merchantRaw = "转账-来自张三",
                    dedupHash = "wx_repay_33",
                    occurredAt = now + 5_000L,
                    fixedReviewStatus = ReviewStatus.AUTO_CONFIRMED,
                    applyBalanceDelta = true,
                ),
                rulesJson,
            )
        } as UnifiedLedgerWriter.ItemOutcome.Inserted
        assertEquals(ReviewStatus.PENDING, outcome.entity.reviewStatus)
    }

    @Test
    fun manualAaRepaymentOverflowSettlesAndMarkSettledConservesMoney() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        db.accountDao().updateBalance(cmb.id, 100_000L, now)
        db.accountDao().updateBalance(wx.id, 0L, now)

        // 1) 100 元 3 人 AA，收到 34 + 34 = 68（溢出 66.67），自动结清且自付额收口为 32.00，不改钱包余额
        val originId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 10_000L,
                accountId = cmb.id, merchantRaw = "聚餐A", merchantNormalized = "聚餐A",
                itemTitle = "聚餐A", categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "aa_100_overflow", occurredAt = now, createdAt = now,
            ),
        )
        db.accountDao().applyBalanceDelta(cmb.id, -10_000L, now)
        val ledgerVm = LedgerViewModel(db, LedgerZone.current)
        assertTrue(ledgerVm.splitAaByHeadcountInTx(originId, 3, now))

        val r1 = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 3_400L, effectiveAmountCents = 3_400L,
                accountId = wx.id, merchantRaw = "好友A", merchantNormalized = "好友A",
                itemTitle = "好友A", categoryId = "social_transfer", reviewStatus = ReviewStatus.PENDING,
                dedupHash = "r_34_1", occurredAt = now + 1000L, createdAt = now + 1000L,
            ),
        )
        val r2 = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 3_400L, effectiveAmountCents = 3_400L,
                accountId = wx.id, merchantRaw = "好友B", merchantNormalized = "好友B",
                itemTitle = "好友B", categoryId = "social_transfer", reviewStatus = ReviewStatus.PENDING,
                dedupHash = "r_34_2", occurredAt = now + 2000L, createdAt = now + 2000L,
            ),
        )
        db.accountDao().applyBalanceDelta(wx.id, 6_800L, now)

        val aaId = db.transactionDao().findById(originId)!!.aaReceivableId!!
        val inboxVm = InboxViewModel(db, LedgerZone.current)
        inboxVm.linkAaRepaymentInTx(r1, aaId)
        inboxVm.linkAaRepaymentInTx(r2, aaId)
        // 不得写入 merchant_memory
        assertNull(db.ledgerExtrasDao().findMerchantMemory("好友A"))

        val settledPool = db.ledgerExtrasDao().findAaReceivable(aaId)!!
        assertEquals(AaStatus.SETTLED, settledPool.status)
        assertEquals(0L, settledPool.remainingCents)
        assertEquals(3_200L, settledPool.selfShareCents)
        assertEquals(3_200L, db.transactionDao().findById(originId)!!.effectiveAmountCents)
        assertEquals(90_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(6_800L, db.accountDao().findById(wx.id)!!.balanceCents)

        // 删除其中一笔回款后，池子自动重开为 OPEN
        TxRemovalLedger.remove(db, r2, now)
        val reopened = db.ledgerExtrasDao().findAaReceivable(aaId)!!
        assertEquals(AaStatus.OPEN, reopened.status)

        // 2) 手动「标记已结清」：严禁改动钱包余额，按实收 34.00 重定自付额 66.00
        assertTrue(ledgerVm.markAaSettledInTx(originId))
        val manualSettled = db.ledgerExtrasDao().findAaReceivable(aaId)!!
        assertEquals(AaStatus.SETTLED, manualSettled.status)
        assertEquals(0L, manualSettled.remainingCents)
        assertEquals(6_600L, manualSettled.selfShareCents)
        assertEquals(6_600L, db.transactionDao().findById(originId)!!.effectiveAmountCents)
        assertEquals(90_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(3_400L, db.accountDao().findById(wx.id)!!.balanceCents)
    }

    @Test
    fun ledgerFilterAaAndSubtitleStatus() {
        val cmb = Account(1L, "招行", AccountType.BANK_CARD, AccountKind.ASSET, "CMB_4601", balanceCents = 100_000L)
        val txAa = Transaction(
            id = 1L, type = TxType.EXPENSE, amountCents = 40_000L, effectiveAmountCents = 10_000L,
            accountId = 1L, categoryId = "dining", merchantRaw = "火锅", aaReceivableId = 10L,
            reviewStatus = ReviewStatus.USER_CONFIRMED, occurredAt = now, createdAt = now,
        )
        val txNormal = Transaction(
            id = 2L, type = TxType.EXPENSE, amountCents = 2_000L, effectiveAmountCents = 2_000L,
            accountId = 1L, categoryId = "dining", merchantRaw = "咖啡",
            reviewStatus = ReviewStatus.USER_CONFIRMED, occurredAt = now, createdAt = now,
        )
        val ui = LedgerPresenter.present(
            accounts = listOf(cmb),
            categories = mapOf("dining" to "餐饮"),
            transactions = listOf(txAa, txNormal),
            month = LedgerZone.yearMonthOf(now),
            filter = LedgerFilter(LedgerFilter.FILTER_AA),
            nowMillis = now,
            zone = LedgerZone.current,
            aaStatusById = mapOf(10L to AaStatus.OPEN),
        )
        assertEquals(1, ui.rowCount)
        assertEquals(40_000L, ui.groups.single().rows.single().amountCents)
        assertTrue(ui.groups.single().rows.single().subtitle.contains("AA制 · 未结清"))
        val aaChip = ui.filters.first { it.id == LedgerFilter.FILTER_AA }
        assertEquals("AA", aaChip.label)
        assertEquals(1, aaChip.count)
    }

    @Test
    fun campusReconcileAllowsNegativeComputedBalance() {
        val campus = Account(
            id = 5L, name = "校园卡", type = AccountType.CAMPUS_CARD, kind = AccountKind.ASSET,
            accountKey = "NEU_CAMPUS", balanceCents = 5_000L,
        )
        val out = CampusReconcile.reconcile(campus, computedBalanceCents = -3_000L, actualBalanceCents = 5_000L)
        assertTrue(out is CampusReconcile.Outcome.PendingEntry)
        val entry = out as CampusReconcile.Outcome.PendingEntry
        assertEquals(8_000L, entry.amountCents)
        assertEquals(TxType.INCOME, entry.type)
    }

    @Test
    fun batchRemoveHandlesNormalRefundAaConflictAndLegacyIgnored() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        db.accountDao().updateBalance(cmb.id, 100_000L, now)
        db.accountDao().updateBalance(wx.id, 50_000L, now)

        // 1) 普通支出 20 元 + 收入 10 元
        val exp1 = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 2_000L, effectiveAmountCents = 2_000L,
                accountId = cmb.id, merchantRaw = "普通1", merchantNormalized = "普通1",
                itemTitle = "普通1", categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "b_exp1", occurredAt = now, createdAt = now,
            ),
        )
        val inc1 = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 1_000L, effectiveAmountCents = 1_000L,
                accountId = wx.id, merchantRaw = "普通入", merchantNormalized = "普通入",
                itemTitle = "普通入", categoryId = "uncategorized", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "b_inc1", occurredAt = now, createdAt = now,
            ),
        )
        db.accountDao().applyBalanceDelta(cmb.id, -2_000L, now)
        db.accountDao().applyBalanceDelta(wx.id, 1_000L, now)

        // 2) 原支出 50 元 + 同月退款 50 元（勾选顺序故意放父在前、子在后，验证先子后父排序一次删干净）
        val parentExp = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 5_000L, effectiveAmountCents = 0L,
                accountId = cmb.id, merchantRaw = "网购", merchantNormalized = "网购",
                itemTitle = "网购", categoryId = "shopping", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "b_parent", occurredAt = now, createdAt = now,
            ),
        )
        val childRefund = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 5_000L, effectiveAmountCents = 0L,
                accountId = cmb.id, merchantRaw = "网购退款", merchantNormalized = "网购退款",
                itemTitle = "网购退款", categoryId = "shopping", reviewStatus = ReviewStatus.USER_CONFIRMED,
                refundOfTxId = parentExp, dedupHash = "b_refund", occurredAt = now + 1000L, createdAt = now + 1000L,
            ),
        )

        // 3) 未结清 AA 原支出（不可删，应跳过） + 历史 IGNORED 支出（可删且不重复退钱）
        val openAaExp = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 4_000L, effectiveAmountCents = 2_000L,
                accountId = cmb.id, merchantRaw = "未结清AA", merchantNormalized = "未结清AA",
                itemTitle = "未结清AA", categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "b_aa_open", occurredAt = now, createdAt = now,
            ),
        )
        val ledgerVm = LedgerViewModel(db, LedgerZone.current)
        assertTrue(ledgerVm.splitAaByHeadcountInTx(openAaExp, 2, now))

        val legacyIgnored = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 3_000L, effectiveAmountCents = 3_000L,
                accountId = wx.id, merchantRaw = "旧忽略", merchantNormalized = "旧忽略",
                itemTitle = "旧忽略", categoryId = "uncategorized", reviewStatus = ReviewStatus.IGNORED,
                dedupHash = "b_ignored", occurredAt = now, createdAt = now,
            ),
        )

        val res = ledgerVm.removeTxsInTx(setOf(exp1, inc1, parentExp, childRefund, openAaExp, legacyIgnored), now)
        assertEquals(5, res.removedCount)
        assertEquals(1, res.skippedCount)
        assertEquals(100_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(50_000L, db.accountDao().findById(wx.id)!!.balanceCents)
        assertNotNull(db.transactionDao().findById(openAaExp))
        assertNull(db.transactionDao().findById(parentExp))
        assertNull(db.transactionDao().findById(childRefund))
    }

    @Test
    fun aaEdgeCasesRange10001RefundBlockedAndRebindRecalculatesOldPool() = runBlocking {
        // 1) 10001 / 2 -> 5000..5100 命中 5001
        val range = AaRules.repaymentRangeCents(10_001L, 2)
        assertEquals(5_000L..5_100L, range)
        assertTrue(5_001L in range)

        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val expA = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 10_000L,
                accountId = cmb.id, merchantRaw = "A局", merchantNormalized = "A局",
                itemTitle = "A局", categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "e_expA", occurredAt = now, createdAt = now,
            ),
        )
        val expB = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 10_000L,
                accountId = cmb.id, merchantRaw = "B局", merchantNormalized = "B局",
                itemTitle = "B局", categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "e_expB", occurredAt = now, createdAt = now,
            ),
        )
        val ledgerVm = LedgerViewModel(db, LedgerZone.current)
        assertTrue(ledgerVm.splitAaByHeadcountInTx(expA, 2, now))
        assertTrue(ledgerVm.splitAaByHeadcountInTx(expB, 2, now))
        val aaA = db.transactionDao().findById(expA)!!.aaReceivableId!!
        val aaB = db.transactionDao().findById(expB)!!.aaReceivableId!!

        // 2) 退款行禁止绑为 AA 回款
        val refundTx = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 5_000L, effectiveAmountCents = 0L,
                accountId = cmb.id, merchantRaw = "退款", merchantNormalized = "退款",
                itemTitle = "退款", categoryId = "dining", reviewStatus = ReviewStatus.PENDING,
                refundOfTxId = expA, dedupHash = "e_refund", occurredAt = now + 500L, createdAt = now + 500L,
            ),
        )
        assertFalse(ledgerVm.linkAaRepaymentInTx(refundTx, aaA))

        // 3) 收入行先绑 aaA，再改绑 aaB，aaA 必须重算恢复为 OPEN 5000
        val repTx = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 5_000L, effectiveAmountCents = 5_000L,
                accountId = wx.id, merchantRaw = "好友", merchantNormalized = "好友",
                itemTitle = "好友", categoryId = "social_transfer", reviewStatus = ReviewStatus.PENDING,
                dedupHash = "e_rep", occurredAt = now + 1000L, createdAt = now + 1000L,
            ),
        )
        assertTrue(ledgerVm.linkAaRepaymentInTx(repTx, aaA))
        assertEquals(AaStatus.SETTLED, db.ledgerExtrasDao().findAaReceivable(aaA)!!.status)

        assertTrue(ledgerVm.linkAaRepaymentInTx(repTx, aaB))
        assertEquals(AaStatus.OPEN, db.ledgerExtrasDao().findAaReceivable(aaA)!!.status)
        assertEquals(5_000L, db.ledgerExtrasDao().findAaReceivable(aaA)!!.remainingCents)
        assertEquals(AaStatus.SETTLED, db.ledgerExtrasDao().findAaReceivable(aaB)!!.status)
    }

    @Test
    fun accessibilityHandlersIgnoreNonBillPagesAndMessageCards() = runBlocking {
        val wxHandler = com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityHandler()
        val wxChat = listOf("微信支付", "付款金额", "¥35.00", "支付成功", "收款方：瑞幸咖啡", "支付方式：零钱")
        assertEquals(0, wxHandler.handleScreen(db, wxChat, now, now - 1_000L, isScrolled = false))

        val alipayHandler = com.quietledger.app.feature.capture.accessibility.AlipayAccessibilityHandler()
        val alipayMsg = listOf("支付助手", "付款成功", "¥28.00", "商户：美团外卖", "余额宝")
        assertEquals(0, alipayHandler.handleScreen(db, alipayMsg, now, rulesJson, isScrolled = false))
        assertEquals(0, db.transactionDao().count())
    }

    @Test
    fun inboxStateCountsAllHistoricalPendingItemsMatchingTabBadgeSource() = runBlocking {
        val zone = LedgerZone.current
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val septMillis = java.time.LocalDate.of(2026, 9, 15).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val decMillis = java.time.LocalDate.of(2026, 12, 2).atTime(18, 0).atZone(zone).toInstant().toEpochMilli()

        // 插入跨越历史月（9 月）与本月（12 月）的待核对流水，确认不局限 40 天窗口
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 2_500L, effectiveAmountCents = 2_500L,
                accountId = wx.id, merchantRaw = "九月历史待核对商户", merchantNormalized = "九月历史待核对商户",
                itemTitle = "九月历史待核对商户", categoryId = "uncategorized", reviewStatus = ReviewStatus.PENDING,
                dedupHash = "hist_sep_pending", occurredAt = septMillis, createdAt = septMillis,
            ),
        )
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 1_800L, effectiveAmountCents = 1_800L,
                accountId = wx.id, merchantRaw = "十二月待核对商户", merchantNormalized = "十二月待核对商户",
                itemTitle = "十二月待核对商户", categoryId = "uncategorized", reviewStatus = ReviewStatus.PENDING,
                dedupHash = "hist_dec_pending", occurredAt = decMillis, createdAt = decMillis,
            ),
        )

        val inboxVm = InboxViewModel(db, zone)
        inboxVm.refresh()
        kotlinx.coroutines.delay(50)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        val uiState = kotlinx.coroutines.withTimeout(3_000L) {
            inboxVm.state.let { flow ->
                while (flow.value.loading) {
                    kotlinx.coroutines.delay(20)
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                }
                flow.value
            }
        }
        assertEquals(2, uiState.items.size)
        assertEquals(2, uiState.cards.size)
        assertEquals(2, uiState.pendingCount)
        assertEquals(uiState.items.size, uiState.pendingCount)
    }

    @Test
    fun linkAaRepaymentRejectsSettledOrDeletedPoolAndRefreshesCandidates() = runBlocking {
        val dao = db.transactionDao()
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!

        val expSettled = dao.insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 10_000L,
                accountId = cmb.id, merchantRaw = "已结清AA", merchantNormalized = "已结清AA",
                itemTitle = "已结清AA", categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "aa_guard_exp1", occurredAt = now, createdAt = now,
            ),
        )
        val expDeleted = dao.insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 10_000L,
                accountId = cmb.id, merchantRaw = "已删除AA", merchantNormalized = "已删除AA",
                itemTitle = "已删除AA", categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "aa_guard_exp2", occurredAt = now + 100L, createdAt = now + 100L,
            ),
        )
        val ledgerVm = LedgerViewModel(db, LedgerZone.current)
        val inboxVm = InboxViewModel(db, LedgerZone.current)
        assertTrue(ledgerVm.splitAaByHeadcountInTx(expSettled, 2, now))
        assertTrue(ledgerVm.splitAaByHeadcountInTx(expDeleted, 2, now))
        val settledAaId = dao.findById(expSettled)!!.aaReceivableId!!
        val deletedAaId = dao.findById(expDeleted)!!.aaReceivableId!!

        // 结清第一个池、删除第二个池
        assertTrue(ledgerVm.markAaSettledInTx(expSettled))
        assertEquals(AaStatus.SETTLED, db.ledgerExtrasDao().findAaReceivable(settledAaId)!!.status)
        dao.clearAaReceivable(expDeleted)
        db.ledgerExtrasDao().deleteAaReceivable(deletedAaId)
        assertNull(db.ledgerExtrasDao().findAaReceivable(deletedAaId))

        // 待核对回款（两类渠道均应拦截）
        val repA = dao.insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 5_000L, effectiveAmountCents = 5_000L,
                accountId = wx.id, merchantRaw = "迟到的回款A", merchantNormalized = "迟到的回款A",
                itemTitle = "迟到的回款A", categoryId = "social_transfer", reviewStatus = ReviewStatus.PENDING,
                dedupHash = "aa_guard_repA", occurredAt = now + 500L, createdAt = now + 500L,
            ),
        )
        // LedgerViewModel 事务拦截
        assertFalse(ledgerVm.linkAaRepaymentInTx(repA, settledAaId))
        assertFalse(ledgerVm.linkAaRepaymentInTx(repA, deletedAaId))
        assertNull(dao.findById(repA)!!.aaReceivableId)
        assertEquals(ReviewStatus.PENDING, dao.findById(repA)!!.reviewStatus)

        // InboxViewModel 事务拦截
        assertFalse(inboxVm.linkAaRepaymentInTx(repA, settledAaId))
        assertFalse(inboxVm.linkAaRepaymentInTx(repA, deletedAaId))
        assertNull(dao.findById(repA)!!.aaReceivableId)
        assertEquals(ReviewStatus.PENDING, dao.findById(repA)!!.reviewStatus)

        // Inbox UI 调用方收到失败提示且候选列表刷新（为空）
        var inboxResult: Pair<Boolean, String>? = null
        inboxVm.linkAaRepayment(repA, settledAaId) { ok, msg -> inboxResult = ok to msg }
        kotlinx.coroutines.withTimeout(3_000L) {
            while (inboxResult == null) {
                kotlinx.coroutines.delay(20)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            }
        }
        assertEquals(false to "该 AA 订单已结清或已删除，请重新选择", inboxResult)
        assertTrue(inboxVm.state.value.openAaPools.isEmpty())

        // Ledger UI 调用方收到失败提示并刷新 detail.openAaPools
        ledgerVm.openTx(repA)
        kotlinx.coroutines.withTimeout(3_000L) {
            while ((ledgerVm.detail.value as? com.quietledger.app.feature.ledger.ledger.LedgerDetail.Tx)?.model?.row?.txId != repA) {
                kotlinx.coroutines.delay(20)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            }
        }
        var ledgerMsg: String? = null
        ledgerVm.linkAaRepayment(repA, settledAaId) { ledgerMsg = it }
        kotlinx.coroutines.withTimeout(3_000L) {
            while (ledgerMsg == null) {
                kotlinx.coroutines.delay(20)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            }
        }
        assertEquals("该 AA 订单已结清或已删除，请重新选择", ledgerMsg)
        val refreshed = (ledgerVm.detail.value as com.quietledger.app.feature.ledger.ledger.LedgerDetail.Tx).model
        assertTrue(refreshed.openAaPools.isEmpty())
    }
}
