package com.quietledger.app.core.engine.ledger

import com.quietledger.app.core.model.AaReceivable
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType

/**
 * SPEC §4.2 AA 垫付：拆分时 `amountCents` 保留实付全额、`effectiveAmountCents` 降为自付份额；
 * 回款绑定 `aaReceivableId` 并递减 `remainingCents` 至 SETTLED，不计净收入。
 * AA 与退款互斥：已有 AA 记录时禁止自动覆盖净额，改置 PENDING 交收件箱。
 */
object AaRules {

    const val AA_REFUND_CONFLICT_HINT: String = "该笔含 AA 垫付，请手动确认净额"

    sealed interface SplitOutcome {
        data class Split(val tx: Transaction, val receivable: AaReceivable) : SplitOutcome
        data class Rejected(val reason: String) : SplitOutcome
    }

    sealed interface RepayOutcome {
        data class Settled(val origin: Transaction, val receivable: AaReceivable, val receipt: Transaction) : RepayOutcome
        data class Rejected(val reason: String) : RepayOutcome
    }

    /**
     * 按总人数 [headcount]（≥ 2）拆 AA：
     * `selfShareCents = totalPaidCents / headcount`（向下取整分），他人应付总额 `totalPaidCents - selfShareCents`。
     */
    fun splitByHeadcount(
        tx: Transaction,
        headcount: Int,
        note: String = "",
        alreadyRepaidCents: Long = 0L,
    ): SplitOutcome {
        if (headcount < 2) return SplitOutcome.Rejected("AA 总人数至少为 2 人")
        val selfShareCents = tx.amountCents / headcount
        return when (val out = split(tx, selfShareCents, note, alreadyRepaidCents)) {
            is SplitOutcome.Split -> SplitOutcome.Split(
                tx = out.tx,
                receivable = out.receivable.copy(headcount = headcount),
            )
            is SplitOutcome.Rejected -> out
        }
    }

    /**
     * AA 单人回款区间判定：
     * - 整除时返回精确值 `exact..exact`；
     * - 不能整除时（如 100/3 = 33.33 元），取整元闭区间 `[minCents, maxCents]`（33.00..34.00）。
     */
    fun repaymentRangeCents(totalPaidCents: Long, headcount: Int): LongRange {
        if (headcount < 2 || totalPaidCents <= 0L) return LongRange.EMPTY
        if (totalPaidCents % headcount == 0L) {
            val exact = totalPaidCents / headcount
            return exact..exact
        }
        val perPerson = totalPaidCents / headcount
        val minCents = (perPerson / 100L) * 100L
        val maxCents = minCents + 100L
        return minCents..maxCents
    }

    /** 判断一笔收入是否命中未结清 AA 池的回款区间（含刚好等于剩余待收）。 */
    fun matchesRepaymentRange(incomeAmountCents: Long, pool: AaReceivable): Boolean {
        if (pool.status != AaStatus.OPEN || incomeAmountCents <= 0L) return false
        if (incomeAmountCents == pool.remainingCents) return true
        return incomeAmountCents in repaymentRangeCents(pool.totalPaidCents, pool.headcount)
    }

    /**
     * 实付 120、自付 40 → 原交易净额 40、待收回 80；`amountCents` 恒不变。
     * 二次拆分时传入 [alreadyRepaidCents]，若新他人应付总额小于已收回金额则拒绝。
     */
    fun split(
        tx: Transaction,
        selfShareCents: Long,
        note: String = "",
        alreadyRepaidCents: Long = 0L,
    ): SplitOutcome {
        if (tx.id <= 0L) return SplitOutcome.Rejected("AA 拆分必须针对已入库交易")
        if (tx.type != TxType.EXPENSE) return SplitOutcome.Rejected("只有支出可以拆 AA")
        if (tx.reviewStatus == ReviewStatus.IGNORED) return SplitOutcome.Rejected("已忽略的流水不可拆 AA")
        if (selfShareCents < 0L || selfShareCents > tx.amountCents) {
            return SplitOutcome.Rejected("自付份额必须落在 0..实付全额")
        }
        if (alreadyRepaidCents < 0L) {
            return SplitOutcome.Rejected("已收回金额不能为负")
        }
        val newReceivableTotal = tx.amountCents - selfShareCents
        if (newReceivableTotal < alreadyRepaidCents) {
            return SplitOutcome.Rejected("新他人应付总额($newReceivableTotal)小于已收回金额($alreadyRepaidCents)")
        }
        val remaining = newReceivableTotal - alreadyRepaidCents
        val receivable = AaReceivable(
            id = tx.aaReceivableId ?: 0L,
            originTxId = tx.id,
            totalPaidCents = tx.amountCents,
            selfShareCents = selfShareCents,
            remainingCents = remaining,
            note = note,
            status = if (remaining == 0L) AaStatus.SETTLED else AaStatus.OPEN,
        )
        return SplitOutcome.Split(tx.copy(effectiveAmountCents = selfShareCents), receivable)
    }

    /** 回款核销：回款行 `INCOME` + `aaReceivableId`，原交易净额不动，待收回递减。 */
    fun repay(origin: Transaction, receivable: AaReceivable, receipt: Transaction): RepayOutcome {
        if (receipt.type != TxType.INCOME) return RepayOutcome.Rejected("AA 回款必须是 INCOME")
        if (receipt.amountCents <= 0L) return RepayOutcome.Rejected("回款金额必须为正整数分")
        if (receipt.refundOfTxId != null) return RepayOutcome.Rejected("退款行不可当作 AA 回款")
        if (receivable.status == AaStatus.SETTLED || receivable.remainingCents <= 0L) {
            return RepayOutcome.Rejected("该 AA 记录已结清")
        }
        if (receipt.amountCents > receivable.remainingCents) {
            return RepayOutcome.Rejected("回款超过待收回金额，需人工拆分")
        }
        val next = receivable.copy(
            remainingCents = receivable.remainingCents - receipt.amountCents,
            status = if (receivable.remainingCents - receipt.amountCents == 0L) AaStatus.SETTLED else AaStatus.OPEN
        )
        return RepayOutcome.Settled(
            origin = origin,
            receivable = next,
            receipt = receipt.copy(aaReceivableId = receivable.id)
        )
    }

    /** AA 与退款互斥：两侧同时转 PENDING 并附固定提示，绝不改 `effectiveAmountCents`。 */
    fun conflict(origin: Transaction, refund: Transaction): Pair<Transaction, Transaction> =
        origin.copy(reviewStatus = ReviewStatus.PENDING) to
            refund.copy(refundOfTxId = origin.id, reviewStatus = ReviewStatus.PENDING)
}
