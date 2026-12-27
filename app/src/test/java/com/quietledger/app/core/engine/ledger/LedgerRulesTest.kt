package com.quietledger.app.core.engine.ledger

import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC §4.2 净额状态机：多次部分退款、退款不进净收入、AA 互斥转 PENDING、忽略防重抓。 */
class LedgerRulesTest {

    private val base = 1_767_225_600_000L // 2026-01-01T00:00:00Z
    private fun expense(
        id: Long, cents: Long, at: Long = base, merchant: String = "瑞幸咖啡",
        effective: Long = cents, aaId: Long? = null, status: ReviewStatus = ReviewStatus.AUTO_CONFIRMED
    ) = Transaction(
        id = id, type = TxType.EXPENSE, amountCents = cents, effectiveAmountCents = effective,
        accountId = 1L, merchantRaw = merchant, merchantNormalized = merchant,
        refundOfTxId = null, aaReceivableId = aaId, occurredAt = at, reviewStatus = status
    )

    private fun refund(id: Long, cents: Long, at: Long, merchant: String = "瑞幸咖啡") = Transaction(
        id = id, type = TxType.INCOME, amountCents = cents, effectiveAmountCents = cents,
        accountId = 1L, merchantRaw = merchant, merchantNormalized = merchant, occurredAt = at,
        reviewStatus = ReviewStatus.AUTO_CONFIRMED
    )

    @Test
    fun testPartialRefundsAccumulate() {
        val origin = expense(1L, Money.fromYuan("120.00")!!)
        val first = refund(2L, Money.fromYuan("30.00")!!, base + 3_600_000L)
        val second = refund(3L, Money.fromYuan("50.00")!!, base + 7_200_000L)

        val r1 = RefundRules.linkRefund(first, listOf(origin))
        if (r1 !is RefundRules.Outcome.Applied) throw AssertionError("首笔部分退款应命中，实际=$r1")
        assertEquals("退款指回原支出 id", 1L, r1.refund.refundOfTxId)
        assertEquals(Money.fromYuan("90.00"), r1.origin.effectiveAmountCents)

        val r2 = RefundRules.linkRefund(second, listOf(r1.origin))
        if (r2 !is RefundRules.Outcome.Applied) throw AssertionError("第二笔部分退款应继续冲销，实际=$r2")
        assertEquals("120 - 30 - 50 = 40 元", Money.fromYuan("40.00"), r2.origin.effectiveAmountCents)
        assertEquals("实付全额恒不变", Money.fromYuan("120.00"), r2.origin.amountCents)
        assertEquals(1L, r2.refund.refundOfTxId)

        val all = listOf(r2.origin, r1.refund, r2.refund)
        assertEquals("退款行不得计入净收入", 0L, StatsRules.netIncomeCents(all))
        assertEquals(Money.fromYuan("40.00"), StatsRules.netExpenseCents(all))
        assertTrue(all.filter { it.refundOfTxId != null }.all { !it.countsInNetIncome })
        assertEquals("超额退款夹到 0", 0L, RefundRules.effectiveAmount(1_000L, 4_000L))
    }

    @Test
    fun testAaRefundConflictBecomesPending() {
        val origin = expense(1L, Money.fromYuan("120.00")!!, effective = Money.fromYuan("40.00")!!, aaId = 7L)
        val refund = refund(2L, Money.fromYuan("80.00")!!, base + 600_000L)

        val outcome = RefundRules.linkRefund(refund, listOf(origin))
        if (outcome !is RefundRules.Outcome.NeedsManualReview) throw AssertionError("AA 与退款必须转人工，实际=$outcome")
        assertEquals(AaRules.AA_REFUND_CONFLICT_HINT, outcome.hint)
        assertEquals("禁止自动覆盖净额", Money.fromYuan("40.00"), outcome.origin.effectiveAmountCents)
        assertEquals(ReviewStatus.PENDING, outcome.origin.reviewStatus)
        assertEquals(ReviewStatus.PENDING, outcome.refund.reviewStatus)
        assertEquals("退款仍指回原支出", 1L, outcome.refund.refundOfTxId)

        // 互斥结论必须让统计口径保持原净额，而不是被退款悄悄冲成 0。
        val stats = StatsRules.netExpenseCents(listOf(outcome.origin))
        assertEquals(Money.fromYuan("40.00"), stats)
    }

    @Test
    fun testRefundWindowIsSevenDays() {
        val origin = expense(1L, 5_000L)
        val inside = RefundRules.linkRefund(refund(2L, 1_000L, base + TimeWindows.refundWindowMs()), listOf(origin))
        assertTrue("第 30 天边界必须命中", inside is RefundRules.Outcome.Applied)
        val outside = RefundRules.linkRefund(refund(3L, 1_000L, base + TimeWindows.refundWindowMs() + 1L), listOf(origin))
        assertTrue("超出 30 天不冲销", outside is RefundRules.Outcome.Unmatched)
        val otherMerchant = RefundRules.linkRefund(refund(4L, 1_000L, base + 1_000L, "全家便利店"), listOf(origin))
        assertTrue("异商户不匹配", otherMerchant is RefundRules.Outcome.Unmatched)
    }

    @Test
    fun testAaSplitAndRepaymentKeepOriginAmount() {
        val origin = expense(1L, Money.fromYuan("120.00")!!)
        val split = AaRules.split(origin, Money.fromYuan("40.00")!!, "四人聚餐")
        if (split !is AaRules.SplitOutcome.Split) throw AssertionError("应可拆 AA，实际=$split")
        assertEquals(Money.fromYuan("120.00"), split.tx.amountCents)
        assertEquals(Money.fromYuan("40.00"), split.tx.effectiveAmountCents)
        assertEquals(Money.fromYuan("80.00"), split.receivable.remainingCents)
        assertEquals(AaStatus.OPEN, split.receivable.status)

        val receivable = split.receivable.copy(id = 9L)
        val receipt = Transaction(
            id = 3L, type = TxType.INCOME, amountCents = Money.fromYuan("80.00")!!,
            effectiveAmountCents = Money.fromYuan("80.00")!!, accountId = 2L,
            merchantRaw = "微信转账", occurredAt = base + 86_400_000L
        )
        val repaid = AaRules.repay(split.tx.copy(aaReceivableId = 9L), receivable, receipt)
        if (repaid !is AaRules.RepayOutcome.Settled) throw AssertionError("AA 回款应核销，实际=$repaid")
        assertEquals(AaStatus.SETTLED, repaid.receivable.status)
        assertEquals(0L, repaid.receivable.remainingCents)
        assertEquals(9L, repaid.receipt.aaReceivableId)
        assertEquals("原交易净额不因回款改变", Money.fromYuan("40.00"), repaid.origin.effectiveAmountCents)
        assertTrue("AA 回款不计净收入", !repaid.receipt.countsInNetIncome)
    }

    @Test
    fun testIgnoreKeepsDedupHashAndBlocksReimport() {
        val origin = expense(1L, 3_000L)
        val ignored = IgnoreRules.ignore(origin)
        if (ignored !is IgnoreRules.IgnoreOutcome.Ignored) throw AssertionError("应可忽略，实际=$ignored")
        assertEquals(ReviewStatus.IGNORED, ignored.tx.reviewStatus)
        assertEquals(origin.resolvedDedupHash(), ignored.tx.resolvedDedupHash())
        assertNotNull(IgnoreRules.findDuplicate(expense(0L, 3_000L), listOf(ignored.tx)))
        assertEquals("忽略行不进净支出", 0L, StatsRules.netExpenseCents(listOf(ignored.tx)))

        val decision = IgnoreRules.dedupeOnImport(listOf(expense(0L, 3_000L)), listOf(ignored.tx))
        assertEquals(0, decision.inserted.size)
        assertEquals(1, decision.duplicates.size)
    }

    @Test
    fun testTransferKeywordsAndWindowPairing() {
        listOf("云闪付转账", "信用卡还款", "花呗还款", "花呗自动还款", "零钱提现",
            "零钱充值", "余额宝转入", "校园卡充值", "缴费服务大厅", "统一支付平台").forEach {
            assertEquals("$it 必须判内部转账", TxType.TRANSFER, TransferRules.classifyType(it, isCredit = true))
        }
        val out = TransferRules.TransferCandidate(1L, 10L, base, 20_000L, isCredit = false)
        val inn = TransferRules.TransferCandidate(2L, 20L, base + TimeWindows.TRANSFER_WINDOW_MS, 20_000L, isCredit = true)
        val tooLate = inn.copy(occurredAt = base + TimeWindows.TRANSFER_WINDOW_MS + 1L)
        assertEquals(1, TransferRules.matchInternalTransfer(out, listOf(inn)).size)
        assertEquals(0, TransferRules.matchInternalTransfer(out, listOf(tooLate)).size)
        val sameAccount = inn.copy(accountId = 10L)
        assertEquals(0, TransferRules.matchInternalTransfer(out, listOf(sameAccount)).size)
        assertEquals(0L, StatsRules.netExpenseCents(listOf(out.toTx())))
    }

    private fun TransferRules.TransferCandidate.toTx(): Transaction = Transaction(
        id = txId, type = TxType.TRANSFER, amountCents = amountCents, effectiveAmountCents = amountCents,
        accountId = accountId, targetAccountId = 20L, occurredAt = occurredAt
    )

    /** 朝朝宝等卡内理财（存钱罐）转入/转出/购买/赎回必须判为「忽略」，不影响银行卡余额。 */
    @Test
    fun testMoneyFundMovementIsIgnored() {
        listOf("朝朝宝转入", "朝朝宝转出", "朝朝宝购买", "朝朝宝赎回", "招银理财", "代销理财快赎",
            "朝朝盈", "日日欣", "现金宝").forEach {
            assertTrue("$it 必须判为理财形式转换", TransferRules.isMoneyFundMovement(it))
        }
        listOf("美团", "支付宝余额充值", "微信零钱充值", "校园卡充值", "转账-示例云杉", "").forEach {
            assertTrue("$it 不得误判为理财", !TransferRules.isMoneyFundMovement(it))
        }
        // OCR 噪音商户名：朝朝宝回/朝朝宝赎回 都应命中（关键词 contains 匹配）
        assertTrue(TransferRules.isMoneyFundMovement("朝朝宝回"))
        assertTrue(TransferRules.isMoneyFundMovement("朝朝宝购买"))
    }
}
