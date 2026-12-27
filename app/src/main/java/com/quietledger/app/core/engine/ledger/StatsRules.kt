package com.quietledger.app.core.engine.ledger

import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import java.time.ZoneId

/**
 * SPEC §4.2 严格统计口径，**严禁** `SUM(EXPENSE) - SUM(INCOME)`：
 * - [totalExpenseCents] 本月支出：付出去的钱扣除已关联退款（含 `excludeFromStats` 与 AA 垫付原额，不含已忽略）
 * - [netExpenseCents] 本月净支出：扣除同月退款、AA 待收与「非本月支出」后的真实消费（`effectiveAmountCents`）
 * - [totalIncomeCents] 本月收入：所有收进来的非退款收入（含 `excludeFromStats`，不含已忽略与退款行）
 * - [netIncomeCents] 本月净收入：普通收入与非排除的跨月退款收入（排除同月退款冲销、AA 回款与「非本月收入」）
 */
object StatsRules {

    /** 从流水集合计算「原支出 id → 已关联未忽略退款总额」。 */
    fun refundedByOrigin(txs: Iterable<Transaction>): Map<Long, Long> =
        txs.filter { it.isRefund && it.reviewStatus != ReviewStatus.IGNORED &&
            !(it.reviewStatus == ReviewStatus.PENDING && it.excludeFromStats && !it.balanceApplied) }
            .groupBy { it.refundOfTxId!! }
            .mapValues { (_, rows) -> rows.sumOf { it.amountCents } }

    /** 单笔支出扣除已关联退款后的金额（保留 AA 垫付原额与 `excludeFromStats`）。 */
    fun expenseExclRefundCents(tx: Transaction, refundedByOrigin: Map<Long, Long>): Long {
        if (tx.type != TxType.EXPENSE || tx.reviewStatus == ReviewStatus.IGNORED) return 0L
        return (tx.amountCents - (refundedByOrigin[tx.id] ?: 0L)).coerceAtLeast(0L)
    }

    /** 本月支出（已扣退款）：`SUM(max(0, amountCents - refunded)) WHERE EXPENSE AND reviewStatus != IGNORED`。 */
    fun totalExpenseCents(txs: Iterable<Transaction>): Long =
        totalExpenseCents(txs, refundedByOrigin(txs))

    fun totalExpenseCents(txs: Iterable<Transaction>, refundedByOrigin: Map<Long, Long>): Long =
        txs.sumOf { expenseExclRefundCents(it, refundedByOrigin) }

    /** 月度净支出：`SUM(effectiveAmountCents) WHERE EXPENSE AND reviewStatus != IGNORED AND !excludeFromStats`。 */
    fun netExpenseCents(txs: Iterable<Transaction>): Long = txs.sumOf {
        if (it.countsInNetExpense) it.effectiveAmountCents else 0L
    }

    /** 本月收入（不含退款）：`SUM(amountCents) WHERE INCOME AND !isRefund AND reviewStatus != IGNORED`。 */
    fun totalIncomeCents(txs: Iterable<Transaction>): Long = txs.sumOf {
        if (it.type == TxType.INCOME && !it.isRefund && it.reviewStatus != ReviewStatus.IGNORED) it.amountCents else 0L
    }

    /**
     * 月度净收入：普通收入照常计入，AA 回款排除。同月退款仅计确认过的跨境正差额，跨月退款计全额。
     * @param originOccurredAtById 原支出时间戳映射（当月切片未包含历史月原支出时由调用方传入）。
     */
    fun netIncomeCents(
        txs: Iterable<Transaction>,
        zone: ZoneId = LedgerZone.current,
        originOccurredAtById: Map<Long, Long> = emptyMap(),
    ): Long {
        val origins = HashMap<Long, Long>()
        for (tx in txs) origins[tx.id] = tx.occurredAt
        origins.putAll(originOccurredAtById)
        return txs.sumOf { tx ->
            when {
                tx.countsInNetIncome -> tx.amountCents
                tx.isCrossMonthRefund(origins[tx.refundOfTxId], zone) -> tx.amountCents
                tx.isRefund && tx.reviewStatus == ReviewStatus.USER_CONFIRMED &&
                    tx.aaReceivableId == null && !tx.excludeFromStats &&
                    tx.effectiveAmountCents in 1L until tx.amountCents -> tx.effectiveAmountCents
                else -> 0L
            }
        }
    }

    /** 处于 `[from, to)` 半开区间的流水，供月度/日度口径复用。 */
    fun within(txs: Iterable<Transaction>, from: Long, to: Long): List<Transaction> =
        txs.filter { it.occurredAt >= from && it.occurredAt < to }

    /** 待人工确认的笔数（收件箱角标）。 */
    fun pendingReviewCount(txs: Iterable<Transaction>): Int =
        txs.count { it.reviewStatus == ReviewStatus.PENDING }
}
