package com.quietledger.app.core.engine.wechat

import com.quietledger.app.core.engine.ledger.RefundRules
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.*

/**
 * 微信转账退还与 AA 回款预选规则：
 * 1. 24 小时未领退回 → 复用 §4.2 的 7 天冲销，原支出净额归零、退回行不计净收入；
 * 2. 收到转账/红包金额与 7 天内某笔 `remainingCents` 完全相等 → 只返回**预选**标记，绝不自动绑定。
 * 3. 没有收款人的转账退款只认已标记退还的原单。
 */
object WeChatTransferRules {

    const val EXPIRE_WINDOW_MS: Long = 24L * 60L * 60L * 1000L

    private val unnamedReturn = Regex("(?:微信)?转账\\s*[-－—]?\\s*退款")

    internal fun isUnnamedReturn(row: WeChatBillRow): Boolean =
        row.kind == PaymentKind.REFUND && unnamedReturn.matches(WeChatTextNormalizer.toSimplified(row.title))

    /** 「转账-退款」不含收款人。仅在双方都唯一时用独立行的退款时间，否则由各笔原单的标记分别冲销。 */
    internal fun markedTransferIndex(rows: List<WeChatBillRow>, refund: WeChatBillRow): Int? {
        fun canPair(sent: WeChatBillRow, credit: WeChatBillRow) =
            sent.amountCents == credit.amountCents && credit.occurredAt - sent.occurredAt in 0..EXPIRE_WINDOW_MS

        val origin = rows.indices.singleOrNull { i ->
            val row = rows[i]
            row.kind == PaymentKind.TRANSFER_OUT && row.refunded && canPair(row, refund)
        } ?: return null
        val matchingCredits = rows.count { isUnnamedReturn(it) && canPair(rows[origin], it) }
        return origin.takeIf { matchingCredits == 1 }
    }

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
