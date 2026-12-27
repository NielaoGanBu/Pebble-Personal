package com.quietledger.app.core.engine.ledger

import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import java.time.ZoneId

/**
 * SPEC §4.2 退款冲销与跨月口径：
 * 1. 时间方向硬约束：`origin.occurredAt <= refund.occurredAt + DIRECTION_TOLERANCE_MS`（拒绝匹配未来消费）；
 * 2. 同非空 `orderId` 解除 7 天时间窗口限制；
 * 3. 禁止超额静默夹零：同月看 `effectiveAmountCents`，跨月看 `amountCents - 已关联全部退款总额`；
 * 4. 多候选金额消歧：精确相等唯一命中 > 上限内唯一命中 > Ambiguous；
 * 5. 跨月退款（`refundMonth > originMonth`）冻结历史原支出净额，不扣减 `effectiveAmountCents`。
 */
object RefundRules {

    /** 兼容分钟级截断与微小时钟漂移的时间方向容差（5 分钟）。 */
    const val DIRECTION_TOLERANCE_MS: Long = 300_000L

    /** 退款匹配裁决：命中并冲销 / AA 互斥转人工 / 无候选 / 多候选不猜。 */
    sealed interface Outcome {
        data class Applied(val origin: Transaction, val refund: Transaction, val refundedCents: Long) : Outcome

        data class NeedsManualReview(
            val origin: Transaction,
            val refund: Transaction,
            val hint: String,
        ) : Outcome

        data class Unmatched(val reason: String) : Outcome
        data class Ambiguous(val candidateIds: List<Long>) : Outcome
    }

    /** `max(0L, amountCents - refundedCents)`，负数一律夹到 0，禁止净额越界。 */
    fun effectiveAmount(amountCents: Long, refundedCents: Long): Long =
        (amountCents - refundedCents.coerceAtLeast(0L)).coerceAtLeast(0L)

    /** 计算候选原支出对当前退款的剩余可退上限（同月看净额，跨月看总实付减历史全部关联退款）。 */
    fun refundableLimit(
        origin: Transaction,
        refund: Transaction,
        zone: ZoneId = LedgerZone.current,
        alreadyRefundedByOrigin: Map<Long, Long> = emptyMap(),
    ): Long {
        val isCrossMonth = LedgerZone.yearMonthOf(refund.occurredAt, zone) >
            LedgerZone.yearMonthOf(origin.occurredAt, zone)
        return if (isCrossMonth) {
            val already = alreadyRefundedByOrigin[origin.id]
                ?: (origin.amountCents - origin.effectiveAmountCents).coerceAtLeast(0L)
            (origin.amountCents - already).coerceAtLeast(0L)
        } else {
            origin.effectiveAmountCents
        }
    }

    /** 候选原支出：未忽略、时间方向合法、在窗口内（同非空 orderId 解除 7 天限制）、交易对象一致且金额不超限。 */
    fun candidateOrigins(
        refund: Transaction,
        origins: List<Transaction>,
        windowMs: Long = TimeWindows.refundWindowMs(),
        zone: ZoneId = LedgerZone.current,
        alreadyRefundedByOrigin: Map<Long, Long> = emptyMap(),
    ): List<Transaction> {
        val anchor = refund.refundOfTxId
        return origins
            .filter { it.id != 0L && it.id != refund.id && it.type == TxType.EXPENSE }
            .filter { it.reviewStatus != ReviewStatus.IGNORED }
            .filter { anchor == null || it.id == anchor }
            .filter { anchor != null || sameCounterparty(it, refund) }
            // 时间方向约束：退款绝不能匹配到发生于自己之后的消费。
            .filter { anchor != null || it.occurredAt <= refund.occurredAt + DIRECTION_TOLERANCE_MS }
            // 同非空 orderId 解除 7 天窗口限制；否则必须落在 [origin, origin + windowMs] 内。
            .filter {
                anchor != null ||
                    hasSameOrderId(it, refund) ||
                    (refund.occurredAt - it.occurredAt) <= windowMs
            }
            // 禁止超额静默夹零；AA 行保留进入后续 NeedsManualReview 互斥裁决。
            .filter {
                it.aaReceivableId != null ||
                    refundableLimit(it, refund, zone, alreadyRefundedByOrigin).let { limit ->
                        limit > 0L && refund.amountCents <= limit
                    }
            }
            .sortedBy { it.id }
    }

    /** 退款行必须是 `INCOME`，`refundOfTxId` 指回原支出；同月冲销净额，跨月冻结原支出净额。 */
    fun linkRefund(
        refund: Transaction,
        origins: List<Transaction>,
        windowMs: Long = TimeWindows.refundWindowMs(),
        zone: ZoneId = LedgerZone.current,
        alreadyRefundedByOrigin: Map<Long, Long> = emptyMap(),
    ): Outcome {
        if (refund.type != TxType.INCOME) return Outcome.Unmatched("退款行必须是 INCOME")
        if (refund.amountCents <= 0L) return Outcome.Unmatched("退款金额必须为正整数分")
        val initial = candidateOrigins(refund, origins, windowMs, zone, alreadyRefundedByOrigin)
        if (initial.isEmpty()) return Outcome.Unmatched("${windowMs}ms 内无同商户可退原支出")

        // 多候选金额消歧：1. 精确等于可退上限唯一命中；2. 上限内（已在 candidateOrigins 过滤）唯一命中；3. 仍多条才报 Ambiguous。
        val resolved = if (initial.size == 1) {
            initial
        } else {
            val exact = initial.filter {
                it.aaReceivableId == null &&
                    refund.amountCents == refundableLimit(it, refund, zone, alreadyRefundedByOrigin)
            }
            if (exact.size == 1) exact else initial
        }
        if (resolved.size > 1) return Outcome.Ambiguous(resolved.map { it.id })

        val origin = resolved.single()
        val linked = refund.copy(refundOfTxId = origin.id, aaReceivableId = null)
        // SPEC §4.2 互斥：已有 AA 记录时禁止自动覆盖净额，原交易与退款行一起转 PENDING 交收件箱。
        if (origin.aaReceivableId != null) {
            return Outcome.NeedsManualReview(
                origin = origin.copy(reviewStatus = ReviewStatus.PENDING),
                refund = linked.copy(reviewStatus = ReviewStatus.PENDING),
                hint = AaRules.AA_REFUND_CONFLICT_HINT,
            )
        }
        val isCrossMonth = LedgerZone.yearMonthOf(refund.occurredAt, zone) >
            LedgerZone.yearMonthOf(origin.occurredAt, zone)
        if (isCrossMonth) {
            // 跨月退款：冻结历史月原支出净额，不扣减 effectiveAmountCents。
            return Outcome.Applied(
                origin = origin,
                refund = linked,
                refundedCents = refund.amountCents,
            )
        }
        val refunded = (origin.amountCents - origin.effectiveAmountCents) + refund.amountCents
        val next = effectiveAmount(origin.amountCents, refunded)
        return Outcome.Applied(
            origin = origin.copy(effectiveAmountCents = next),
            refund = linked,
            refundedCents = refund.amountCents,
        )
    }

    private fun hasSameOrderId(origin: Transaction, refund: Transaction): Boolean =
        !origin.orderId.isNullOrBlank() && origin.orderId == refund.orderId

    private fun sameCounterparty(origin: Transaction, refund: Transaction): Boolean {
        if (hasSameOrderId(origin, refund)) return true
        val a = origin.merchantNormalized.ifBlank { origin.merchantRaw }
        val b = refund.merchantNormalized.ifBlank { refund.merchantRaw }
        return a.isNotBlank() && a == b
    }
}
