package com.quietledger.app.core.engine.wechat

import com.quietledger.app.core.engine.ledger.RefundRules
import com.quietledger.app.core.model.*

/**
 * SPEC §3.3 的两条收尾规则，纯函数：
 * 1. 24 小时未领退回 → 复用 §4.2 的 7 天冲销，原支出净额归零、退回行不计净收入；
 * 2. 收到转账/红包金额与 7 天内某笔 `remainingCents` 完全相等 → 只返回**预选**标记，绝不自动绑定。
 */
object WeChatTransferRules {

    const val EXPIRE_WINDOW_MS: Long = 24L * 60L * 60L * 1000L

    fun linkExpired(refund: Transaction, origins: List<Transaction>): RefundRules.Outcome =
        RefundRules.linkRefund(refund, origins, EXPIRE_WINDOW_MS)

    sealed interface AaPreselect {
        data class Preselected(val receivableIds: List<Long>, val amountCents: Long) : AaPreselect
        data class NoMatch(val reason: String) : AaPreselect
    }
    /** 只做预选：金额完全相等 + 7 天内 + 原支出未忽略、未结清；多候选同样只预选，不猜单条。 */
    fun preselectAa(
        incoming: Transaction, receivables: List<AaReceivable>, originsById: Map<Long, Transaction>,
        now: Long = incoming.occurredAt
    ): AaPreselect {
        if (incoming.type != TxType.INCOME) return AaPreselect.NoMatch("只有收入行才可能是 AA 回款")
        if (incoming.aaReceivableId != null) return AaPreselect.NoMatch("该行已绑定 AA 记录")
        if (incoming.refundOfTxId != null) return AaPreselect.NoMatch("退款行不参与 AA 预选")
        if (incoming.reviewStatus == ReviewStatus.IGNORED) return AaPreselect.NoMatch("已忽略行不参与 AA 预选")
        if (incoming.amountCents <= 0L) return AaPreselect.NoMatch("金额必须为正整数分")
        val hits = receivables.filter { it.id != 0L && it.status != AaStatus.SETTLED && it.remainingCents == incoming.amountCents }
            .filter {
                val origin = originsById[it.originTxId] ?: return@filter false
                origin.reviewStatus != ReviewStatus.IGNORED && TimeWindows.within(now, origin.occurredAt, TimeWindows.refundWindowMs())
            }.sortedBy { it.id }
        return if (hits.isEmpty()) AaPreselect.NoMatch("7 天内无待收回金额完全相等的 AA 垫付")
        else AaPreselect.Preselected(hits.map { it.id }, incoming.amountCents)
    }
}
