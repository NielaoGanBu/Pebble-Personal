package com.quietledger.app.core.engine.fusion

import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.PendingSignal
import com.quietledger.app.core.model.TimeWindows
import kotlin.math.abs

/**
 * SPEC §4.1 三条融合规则，全部纯函数：不改入参、不碰数据库、不看系统时钟（`now` 由调用方注入）。
 * 规则 A 同金额跨源 ±60s；规则 B 无金额信号双向 ±15s 唯一命中；规则 C 云闪付延迟回填 ±300s。
 */
object FusionEngine {

    /** 规则 A。判定顺序固定：orderId 幂等 → 同族同金额 → 来源互补 → ±60s 窗口。 */
    fun tryMergeCrossSource(
        incoming: FusionTx,
        candidates: List<FusionTx>,
        windowMs: Long = TimeWindows.MERGE_WINDOW_MS
    ): MergeResult {
        val ordered = candidates.sortedWith(compareBy({ it.occurredAt }, { it.id }))
        val orderId = incoming.orderId?.takeIf { it.isNotBlank() }
        ordered.firstOrNull { orderId != null && it.orderId == orderId && it.id != incoming.id }
            ?.let { return MergeResult.Idempotent(it.id, "orderId 相同，视为同一笔") }

        val sameAmount = ordered.filter { it.id != incoming.id && it.amountCents == incoming.amountCents }
        if (sameAmount.isEmpty()) {
            return MergeResult.Independent(MergeSkipReason.AMOUNT_MISMATCH, nearestId(ordered, incoming))
        }

        // 同源同金额 <=15s 是重复推送；>15s 一律两笔（食堂连刷保守原则，刻意不看商户名）。
        val sameOrigin = sameAmount.filter { it.source.family() == incoming.source.family() }
        if (sameOrigin.isNotEmpty()) {
            val burst = sameOrigin.firstOrNull {
                TimeWindows.within(incoming.occurredAt, it.occurredAt, TimeWindows.BURST_GUARD_MS)
            }
            return if (burst != null) {
                MergeResult.Merged(burst.id, burst.mergeFrom(incoming), incoming.source)
            } else {
                MergeResult.Independent(MergeSkipReason.SAME_SOURCE_BURST, nearestId(sameOrigin, incoming))
            }
        }

        val incomingRoleBit = incoming.source.role().bit
        val complementary = sameAmount.filter {
            isComplementary(incoming.source, it.source) && (it.effectiveRolesMask and incomingRoleBit) == 0
        }
        if (complementary.isEmpty()) {
            return MergeResult.Independent(MergeSkipReason.SOURCE_NOT_COMPLEMENTARY, nearestId(sameAmount, incoming))
        }

        // 绝对毫秒差：23:59:40 与次日 00:00:10 差 30s 必须命中，跨零点不敏感。
        val target = complementary
            .filter { TimeWindows.within(incoming.occurredAt, it.occurredAt, windowMs) }
            .minWithOrNull(compareBy({ abs(incoming.occurredAt - it.occurredAt) }, { it.id }))
            ?: return MergeResult.Independent(MergeSkipReason.OUT_OF_WINDOW, nearestId(complementary, incoming))
        return MergeResult.Merged(target.id, target.mergeFrom(incoming), incoming.source)
    }

    /** 规则 B 第一路：扣款到达时查信号；唯一命中才回填，多候选交收件箱。 */
    fun attachPendingSignal(
        tx: FusionTx,
        signals: List<PendingSignal>,
        now: Long = tx.occurredAt,
        windowMs: Long = TimeWindows.SIGNAL_WINDOW_MS
    ): SignalLink {
        if (tx.hasMerchant) return SignalLink.NoMatch("该笔已有商户，无需信号回填")
        val hits = signals
            .filter { it.isMatchable(now) && TimeWindows.within(tx.occurredAt, it.capturedAt, windowMs) }
            .sortedBy { it.id }
        return when (hits.size) {
            0 -> SignalLink.NoMatch("±${windowMs}ms 内无未消费信号")
            1 -> SignalLink.Linked(tx.id, hits.single().id, hits.single().merchantHint, EnrichmentState.CONTEXT_LINKED)
            else -> SignalLink.Ambiguous(hits.map { it.id })
        }
    }

    /** 规则 B 第二路：信号后到时反向查裸扣款，与第一路共用同一窗口常量，结果对称。 */
    fun attachSignalToExistingTx(
        signal: PendingSignal,
        txs: List<FusionTx>,
        now: Long = signal.capturedAt,
        windowMs: Long = TimeWindows.SIGNAL_WINDOW_MS
    ): SignalLink {
        if (!signal.isMatchable(now)) return SignalLink.NoMatch("信号已消费或已过期")
        val hits = txs
            .filter { it.id != 0L && it.enrichmentState == EnrichmentState.RAW && !it.hasMerchant }
            .filter { TimeWindows.within(signal.capturedAt, it.occurredAt, windowMs) }
            .sortedBy { it.id }
        return when (hits.size) {
            0 -> SignalLink.NoMatch("±${windowMs}ms 内无待回填的裸扣款")
            1 -> SignalLink.Linked(hits.single().id, signal.id, signal.merchantHint, EnrichmentState.CONTEXT_LINKED)
            else -> SignalLink.Ambiguous(hits.map { it.id })
        }
    }

    /** 规则 C：同尾号 + 同金额 + ±300s，取时间差最小的一条升级 ENRICHED；未命中走幂等新增。 */
    fun matchDelayedCard(
        row: FusionTx,
        candidates: List<FusionTx>,
        windowMs: Long = TimeWindows.DELAYED_ENRICH_WINDOW_MS
    ): DelayedCardResult {
        val last4 = row.cardLast4 ?: return DelayedCardResult.InsertNew("云闪付行缺尾号，无法按卡匹配")
        if (row.merchantRaw.isBlank()) return DelayedCardResult.InsertNew("云闪付行缺交易对象，转人工")
        val hit = candidates
            .filter { it.id != row.id && it.cardLast4 == last4 && it.amountCents == row.amountCents }
            .filter { TimeWindows.within(row.occurredAt, it.occurredAt, windowMs) }
            .minWithOrNull(compareBy({ abs(row.occurredAt - it.occurredAt) }, { it.id }))
            ?: return DelayedCardResult.InsertNew("同尾号同金额 ±${windowMs}ms 内无既有账单")

        val upgraded = hit.withMerchant(row.merchantRaw, EnrichmentState.ENRICHED)
            .copy(cardLast4 = hit.cardLast4 ?: last4)
        return DelayedCardResult.Enriched(hit.id, upgraded, abs(row.occurredAt - hit.occurredAt))
    }

    /** 合并保留先到行的身份与时间，只补缺失的商户/订单号/尾号。 */
    private fun FusionTx.mergeFrom(incoming: FusionTx): FusionTx = copy(
        merchantRaw = merchantRaw.ifBlank { incoming.merchantRaw },
        orderId = orderId ?: incoming.orderId,
        enrichmentState = if (hasMerchant || incoming.hasMerchant) EnrichmentState.CONTEXT_LINKED else enrichmentState,
        cardLast4 = cardLast4 ?: incoming.cardLast4,
        mergedRolesMask = effectiveRolesMask or incoming.effectiveRolesMask
    )

    private fun isComplementary(a: CaptureSource, b: CaptureSource): Boolean =
        a != b && setOf(a.tier(), b.tier()) == setOf(SourceTier.FRONTEND_PAY, SourceTier.BANK_CARD)

    private fun nearestId(candidates: List<FusionTx>, incoming: FusionTx): Long? =
        candidates.minByOrNull { abs(incoming.occurredAt - it.occurredAt) }?.id
}
