package com.quietledger.app.core.engine.ledger

import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType

/**
 * 「删除一笔流水」的规则层：纯函数，零 Android 依赖。
 *
 * ## 删除的语义是「完整撤销这笔账」，不是「把那一行抠掉」
 *
 * 记一笔 ¥100 支出时做了两件事：插一行流水、把钱包余额减 100。只删行不回滚余额，
 * 账本与钱包就永久对不上，而且事后极难查出原因（用户只会觉得「钱怎么少了」）。
 * 所以删除必须同时撤销两边。
 *
 * ## 三种情况必须区别对待
 *
 * 1. **钱包未校准**（`balance_cents IS NULL`）：记账时压根没扣（扣减 SQL 带
 *    `balance_cents IS NOT NULL` 守卫），删除时也**绝不能**退。否则会凭空多出一笔钱。
 * 2. **内部转账**（`TRANSFER`）：两边账户的余额都要各自撤销，且**方向相反**
 *    （来源账户加回、目标账户减掉）。少撤一边同样是账不平。
 * 3. **已被引用**（退款冲销指向它、或它是 AA 垫付的原支出）：直接删会破坏关联，
 *    必须先解除引用，否则外键 RESTRICT 会让删除静默失败。
 */
object TxRemoval {

    /**
     * 拒绝删除的原因。UI 要把它们翻成人话——「删不了」必须说清为什么，
     * 否则用户只会反复点。
     */
    enum class Rejection {
        /** 这一笔被退款行引用（`refund_of_tx_id` 指向它）。 */
        REFERENCED_BY_REFUND,

        /** 这一笔是 AA 垫付的原支出，还有未结清的回款池。 */
        REFERENCED_BY_AA,

        /** 流水本身不存在（可能已被别处删除）。 */
        NOT_FOUND,
    }

    /** 一行流水在删除决策里需要的最小信息。 */
    data class Snapshot(
        val id: Long,
        val type: TxType,
        val amountCents: Long,
        val accountId: Long,
        val targetAccountId: Long?,
        val reviewStatus: ReviewStatus,
        val enrichmentState: EnrichmentState,
        val refundOfTxId: Long?,
        val aaReceivableId: Long?,
        val targetIsLiability: Boolean = false,
        /** 入库时是否真的改过余额；为 `false`（CSV 未同步余额 / 云闪付账单页 / WebVPN 校园卡）时删除不回滚余额。 */
        val balanceApplied: Boolean = true,
    )

    /** 删除计划：要动哪几个账户、每个账户加减多少分。 */
    data class Plan(
        val txId: Long,
        /** 账户 id → 余额增量（分）。支出删除是正数（退回），收入删除是负数（扣回）。 */
        val deltas: Map<Long, Long>,
        /** 需要先把引用清空的流水 id（退款行），删完原支出后它们要改成指向已删。 */
        val detachRefundIds: List<Long>,
        /** 需要一并解除的 AA 池 id。 */
        val detachAaId: Long?,
    )

    sealed interface Outcome {
        data class Accepted(val plan: Plan) : Outcome
        data class Rejected(val reason: Rejection) : Outcome
    }

    /**
     * 判断能不能删，能删就产出余额回滚计划。
     *
     * @param refundIds 所有 `refund_of_tx_id == 目标行` 的流水 id——由调用方查库后传入。
     * @param aaOpen AA 池是否还有未结清余额。`null` 表示这一笔不是 AA 原支出。
     */
    fun plan(
        tx: Snapshot,
        refundIds: List<Long> = emptyList(),
        aaOpen: Boolean? = null,
    ): Outcome {
        // 被退款行引用：退款与它的原支出是一对，单独删原支出会让退款失去锚点，
        // 外键 RESTRICT 也会直接拒绝，变成「点了没反应」。
        if (refundIds.isNotEmpty()) return Outcome.Rejected(Rejection.REFERENCED_BY_REFUND)

        // AA 垫付已结清的可删（池子归零，不再有依赖）；未结清的不许删，否则待收回凭空消失。
        if (aaOpen == true) return Outcome.Rejected(Rejection.REFERENCED_BY_AA)

        val deltas = if (tx.reviewStatus == ReviewStatus.IGNORED || !tx.balanceApplied) emptyMap() else balanceDeltas(tx)
        return Outcome.Accepted(
            Plan(
                txId = tx.id,
                deltas = deltas,
                detachRefundIds = refundIds,
                detachAaId = tx.aaReceivableId.takeIf { aaOpen == false },
            ),
        )
    }

    /**
     * 余额回滚增量：**与扣减逻辑严格镜像**。
     *
     * 记账时支出是 `-amount`、收入是 `+amount`；删除时反过来。
     * 内部转账对来源是 `-amount`、对目标是 `+amount`，删除时同样反过来。
     */
    fun balanceDeltas(tx: Snapshot): Map<Long, Long> = when (tx.type) {
        TxType.EXPENSE -> mapOf(tx.accountId to tx.amountCents)
        TxType.INCOME -> mapOf(tx.accountId to -tx.amountCents)
        TxType.TRANSFER -> {
            val from = tx.accountId to tx.amountCents
            val target = tx.targetAccountId
            // 转账缺目标账户是脏数据：只撤销来源一侧，不去猜对方是谁。
            // 若目标为负债账户（如花呗还款），原扣减为 -amount（降待还），撤销必须 +amount（恢复待还）。
            if (target == null) mapOf(from)
            else mapOf(from, target to if (tx.targetIsLiability) tx.amountCents else -tx.amountCents)
        }
    }

    /** 删除是否会影响统计口径（转账不计收支，删它不改任何月度数字）。 */
    fun affectsStatistics(tx: Snapshot): Boolean = tx.type != TxType.TRANSFER

    /** 拒绝原因 → 用户能看懂的一句话。 */
    fun rejectionText(reason: Rejection): String = when (reason) {
        Rejection.REFERENCED_BY_REFUND -> "这一笔有对应的退款记录，请先删除那条退款"
        Rejection.REFERENCED_BY_AA -> "这一笔的 AA 垫付还没结清，请先在收件箱里处理回款"
        Rejection.NOT_FOUND -> "这一笔已经不存在了，可能刚被删除"
    }
}
