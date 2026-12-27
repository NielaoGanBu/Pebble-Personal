package com.quietledger.app.core.engine.ledger

import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType

/**
 * SPEC §1.1 / §4.2 花呗负债：还款是「支付宝余额 → 花呗负债」的内部转账，不计净支出与净收入；
 * `balanceCents` 恒非负，还款只让待还减少到 0，绝不出现负值。
 */
object HuabeiRules {

    /** 与 [TransferRules.transferKeywords] 同源派生，避免两处字面量漂移。 */
    val repaymentKeywords: List<String> = TransferRules.transferKeywords.filter { it.startsWith("花呗") }

    fun isRepayment(merchant: String): Boolean =
        merchant.isNotBlank() && repaymentKeywords.any { merchant.contains(it) }

    /** 命中还款关键词一律判内部转账，否则保留调用侧兜底类型。 */
    fun classifyType(merchant: String, fallback: TxType): TxType =
        if (isRepayment(merchant)) TxType.TRANSFER else fallback

    /** 还款后的待还：只减不增并夹零，保证 `balanceCents >= 0`。 */
    fun applyRepayment(balanceCents: Long, repaymentCents: Long): Long {
        require(repaymentCents > 0L) { "还款金额必须为正" }
        return (balanceCents - repaymentCents).coerceAtLeast(0L)
    }

    /**
     * 把一条还款流水归一成「支付宝余额 → 花呗负债」的 [TxType.TRANSFER]：
     * 方向由 `accountId`/`targetAccountId` 表达，不进净支出由 [TxType.TRANSFER] 保证，`effectiveAmountCents` 原样保留。
     *
     * 落余额**必须**走 [balanceMoves]，不能用 [TransferRules.balanceMoves]：后者对 target 侧恒 `+amountCents`，
     * 会把花呗待还反向抬高。
     */
    fun repay(origin: Transaction, alipayAccountId: Long, huabeiAccountId: Long): Transaction {
        require(alipayAccountId != huabeiAccountId) { "还款两端账户不可相同" }
        return origin.copy(
            type = TxType.TRANSFER,
            accountId = alipayAccountId,
            targetAccountId = huabeiAccountId,
        )
    }

    /**
     * 负债感知的余额变动：资产间转账沿用 [TransferRules.balanceMoves]（转出 −、转入 +），
     * 但花呗一侧的 move 取负——还款让待还减少，方向与资产「转入」相反。
     */
    fun balanceMoves(tx: Transaction, huabeiAccountId: Long): List<TransferRules.BalanceMove> =
        TransferRules.balanceMoves(tx).map { move ->
            if (move.accountId == huabeiAccountId) move.copy(deltaCents = -move.deltaCents) else move
        }
}
