package com.quietledger.app.core.engine.reconcile

import com.quietledger.app.core.model.TxType
import kotlin.math.abs

/**
 * 手机端账单核对引擎（纯 Kotlin、零 Android 依赖）：
 * 把无障碍滚屏抓到的账单条目（微信账单页 / 支付宝账单页 / 校园卡流水）与本地既有流水逐笔对碰，
 * 拆出三类结论：已对齐、本地缺商户可回填、本地漏记需补录。
 */
object BillReconciler {

    /** 精确对齐窗口：±5 分钟（涵盖通知延迟与页面时钟误差）。 */
    const val EXACT_WINDOW_MS: Long = 300_000L

    /** 宽松漂移窗口：±24 小时（涵盖银行/通道跨日入账）。 */
    const val DRIFT_WINDOW_MS: Long = 86_400_000L

    data class ScrapedBillRow(
        val type: TxType,
        val amountCents: Long,
        val occurredAt: Long,
        val merchantRaw: String,
        val accountKey: String,
        val categoryId: String,
        val dedupHash: String,
    )

    data class LocalTxRow(
        val id: Long,
        val type: TxType,
        val amountCents: Long,
        val occurredAt: Long,
        val merchantRaw: String,
    )

    sealed interface Action {
        data class Matched(val localTxId: Long, val deltaMs: Long) : Action
        data class EnrichMerchant(val localTxId: Long, val newMerchant: String, val deltaMs: Long) : Action
        data class BackfillMissing(val row: ScrapedBillRow) : Action
    }

    data class Plan(
        val actions: List<Action>,
        val matchedCount: Int,
        val enrichCount: Int,
        val missingCount: Int,
    )

    /** 双轮贪心最小时间差对碰：先 ±5 分钟，再 ±24 小时；未命中则判为漏记待补录。 */
    fun plan(
        scraped: List<ScrapedBillRow>,
        local: List<LocalTxRow>,
        exactWindowMs: Long = EXACT_WINDOW_MS,
        driftWindowMs: Long = DRIFT_WINDOW_MS,
    ): Plan {
        val uniqueScraped = scraped.distinctBy { it.dedupHash }
        val usedLocal = mutableSetOf<Long>()
        val matchedIdx = mutableSetOf<Int>()
        val actionsByIdx = mutableMapOf<Int, Action>()

        fun runPass(limitMs: Long) {
            val pairs = mutableListOf<Triple<Long, Int, LocalTxRow>>()
            for ((idx, b) in uniqueScraped.withIndex()) {
                if (idx in matchedIdx) continue
                for (t in local) {
                    if (t.id in usedLocal) continue
                    if (t.type == b.type && t.amountCents == b.amountCents) {
                        val delta = abs(t.occurredAt - b.occurredAt)
                        if (delta <= limitMs) pairs.add(Triple(delta, idx, t))
                    }
                }
            }
            pairs.sortWith(compareBy({ it.first }, { it.second }, { it.third.id }))
            for ((delta, idx, t) in pairs) {
                if (idx in matchedIdx || t.id in usedLocal) continue
                matchedIdx.add(idx)
                usedLocal.add(t.id)
                val b = uniqueScraped[idx]
                actionsByIdx[idx] = if (t.merchantRaw.isBlank() && b.merchantRaw.isNotBlank()) {
                    Action.EnrichMerchant(t.id, b.merchantRaw, delta)
                } else {
                    Action.Matched(t.id, delta)
                }
            }
        }

        runPass(exactWindowMs)
        runPass(driftWindowMs)

        for ((idx, b) in uniqueScraped.withIndex()) {
            if (idx !in matchedIdx) actionsByIdx[idx] = Action.BackfillMissing(b)
        }

        val ordered = uniqueScraped.indices.map { actionsByIdx.getValue(it) }
        return Plan(
            actions = ordered,
            matchedCount = ordered.count { it is Action.Matched },
            enrichCount = ordered.count { it is Action.EnrichMerchant },
            missingCount = ordered.count { it is Action.BackfillMissing },
        )
    }
}
