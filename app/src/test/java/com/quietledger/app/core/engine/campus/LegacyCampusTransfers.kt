package com.quietledger.app.core.engine.campus

import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType

/** 仅重放旧采集端已保存的充值样本，用来验证同一笔钱不会在新账本重复计入。 */
internal object LegacyCampusTransfers {
    /** `+` 号且命中充值关键词 → TRANSFER，其余按方向记 INCOME / EXPENSE。 */
    fun classifyType(merchant: String, isCredit: Boolean): TxType = when {
        isCredit && CampusTransferRules.isRechargeMerchant(merchant) -> TxType.TRANSFER
        isCredit -> TxType.INCOME
        else -> TxType.EXPENSE
    }

    /** 出账侧候选：`(交易 id, 发生时间, 金额分)`；金额由调用方从已入库流水带入，函数内按同金额过滤。 */
    data class DebitCandidate(val txId: Long, val occurredAt: Long, val amountCents: Long)

    data class RechargeMatch(val creditTxId: Long, val debitTxId: Long, val amountCents: Long, val timeDeltaMs: Long)

    const val RECHARGE_WINDOW_MS: Long = 300_000L

    /** 与出账侧**同金额**流水配对（SPEC §3.1）：默认窗口 ±5 分钟，金额严格相等、排除自身，按时间差升序；金额不等一律不返回。 */
    fun matchRechargeCounterparts(
        rechargeTxId: Long, rechargeAt: Long, amountCents: Long,
        debitCandidates: List<DebitCandidate>, windowMs: Long = RECHARGE_WINDOW_MS
    ): List<RechargeMatch> {
        if (amountCents <= 0L) return emptyList()
        return debitCandidates
            .filter { it.txId != rechargeTxId && it.amountCents == amountCents && TimeWindows.within(rechargeAt, it.occurredAt, windowMs) }
            .map { RechargeMatch(rechargeTxId, it.txId, amountCents, kotlin.math.abs(rechargeAt - it.occurredAt)) }
            .sortedWith(compareBy({ it.timeDeltaMs }, { it.debitTxId }))
    }
}
