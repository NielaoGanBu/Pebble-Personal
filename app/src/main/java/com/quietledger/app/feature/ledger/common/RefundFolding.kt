package com.quietledger.app.feature.ledger.common

import com.quietledger.app.core.model.Money
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType

/**
 * 退款在列表里的展示口径：
 * - 原支出已全额退款 → 图标与标题置灰、仅金额划删除线、挂「退款」胶囊；
 * - 部分退款 → 原支出行挂「已退 ¥x」胶囊，不划线；
 * - 关联了原支出的退款行**不单独成行**（原支出就在同一列表里时），避免一笔退款出现两行。
 *
 * 只影响展示：统计口径仍由 `StatsRules` 决定（原支出按净额计支出、退款行不计收入），余额早在入账时已加回。
 * 原支出不在当前列表里（例如跨月退款、原支出在上个月）时，退款行照常显示，免得这笔钱在列表里「消失」。
 */
object RefundFolding {

    data class Mark(val fullyRefunded: Boolean, val partialText: String?)

    /** 原支出 id → 已关联退款总额（忽略已忽略的退款行）；传入范围越全越准，跨月退款也能算上。 */
    fun refundedByOrigin(transactions: List<Transaction>): Map<Long, Long> =
        StatsRules.refundedByOrigin(transactions)

    /** 去掉「原支出也在本列表」的退款行。 */
    fun visible(rows: List<Transaction>): List<Transaction> {
        val ids = rows.mapTo(HashSet()) { it.id }
        return rows.filter { !(it.isRefund && it.refundOfTxId in ids) }
    }

    fun markOf(tx: Transaction, refundedByOrigin: Map<Long, Long>): Mark? {
        if (tx.type != TxType.EXPENSE) return null
        val refunded = refundedByOrigin[tx.id] ?: return null
        if (refunded <= 0L) return null
        return if (refunded >= tx.amountCents) {
            Mark(fullyRefunded = true, partialText = null)
        } else {
            Mark(fullyRefunded = false, partialText = "已退 ¥${Money.format(refunded)}")
        }
    }
}
