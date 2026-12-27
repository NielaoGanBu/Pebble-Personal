package com.quietledger.app.core.engine.ledger

import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import java.time.ZoneId

/**
 * 按账户找原支出：用于**商户名不可靠**的退款来源——
 * 例如招行网银退款、京东金融的支付渠道退款通知、
 * 微信账单页「京东商城平台商户-退款」。这些来源与原支出的商户名往往对不上（原支出可能为空、
 * 也可能叫「京东」），[RefundRules.linkRefund] 的「商户名完全相等」会全部漏掉。
 *
 * 裁决顺序（纯函数，宁可不冲销也不猜）：
 * 1. 同账户近期同额退款先核对商户和原单，不能直接吞掉另一商户的独立退款。
 *    同一笔退款会被招行、京东金融、微信账单页各报一次，只能冲销一次。
 * 2. 候选 = 同账户、未忽略的支出，发生在退款之前（容差 [RefundRules.DIRECTION_TOLERANCE_MS]）且在窗口内。
 * 3. 有商户线索且与候选商户「互相包含」（去掉退款字样后）→ 只在这些相关候选里挑；
 *    相关候选里唯一一条可退 → 命中（允许部分退款）；多条时取可退额精确相等的唯一一条。
 * 4. 没有商户证据时**只认可退额精确相等的唯一一条**（部分退款没有商户佐证不猜）。
 * 5. 候选都已退满、且其中有同金额退款 → [Pick.AlreadyRecorded]；否则 [Pick.None] / [Pick.Ambiguous]。
 */
object AccountRefundRules {

    /** 同一笔退款被多个来源重复上报的时间容差（各来源推送时间差通常在 1 分钟内，给足 30 分钟）。 */
    const val DUPLICATE_WINDOW_MS: Long = 30L * 60L * 1000L

    sealed interface Pick {
        data class Linked(val origin: Transaction) : Pick
        data class AlreadyRecorded(val refundId: Long?, val reason: String) : Pick
        data class Ambiguous(val candidateIds: List<Long>) : Pick
        data class None(val reason: String) : Pick
    }

    private val REFUND_WORDS = listOf("原路退回", "退款成功", "退款", "退货", "退还", "已退回", "冲正")
    private val NON_REFUND = Regex("退款(失败|申请|中|取消|未到账)|申请退款|取消退款|拒绝退款")

    fun isExplicitRefund(title: String): Boolean =
        REFUND_WORDS.any(title::contains) && !NON_REFUND.containsMatchIn(title)

    /** 银行把渠道名放在前面，不能仅凭“万事达卡跨境线上支付”把两家不同商户配在一起。 */
    fun matchesBillMerchant(expense: String, refund: String): Boolean {
        if (!refund.contains("跨境")) return sharesMerchantCore(expense, refund) || merchantsRelated(expense, refund)
        if (!expense.contains("跨境")) return false
        fun suffix(text: String) = stripRefundWords(text).substringAfter("支付", "")
            .filter { it.isLetterOrDigit() }.uppercase()
        val a = suffix(expense)
        val b = suffix(refund)
        return a.length >= 2 && b.length >= 2 && (a.startsWith(b) || b.startsWith(a))
    }
    private val SPACES = Regex("\\s+")

    fun pick(
        accountId: Long,
        amountCents: Long,
        refundAt: Long,
        merchantHint: String,
        transactions: List<Transaction>,
        refundsByOrigin: Map<Long, List<Transaction>>,
        windowMs: Long,
        zone: ZoneId = LedgerZone.current,
    ): Pick {
        if (amountCents <= 0L) return Pick.None("退款金额必须为正整数分")
        val recent = transactions.filter {
            it.accountId == accountId && it.type == TxType.INCOME && it.refundOfTxId != null &&
                it.reviewStatus != ReviewStatus.IGNORED && it.amountCents == amountCents &&
                kotlin.math.abs(it.occurredAt - refundAt) <= DUPLICATE_WINDOW_MS
        }

        val base = transactions.filter {
            it.id != 0L && it.accountId == accountId && it.type == TxType.EXPENSE &&
                it.reviewStatus != ReviewStatus.IGNORED && it.refundOfTxId == null &&
                it.occurredAt <= refundAt + RefundRules.DIRECTION_TOLERANCE_MS &&
                refundAt - it.occurredAt <= windowMs
        }
        if (base.isEmpty() && recent.isNotEmpty()) return Pick.AlreadyRecorded(recent.first().id, "同额退款已入账")
        if (base.isEmpty()) return Pick.None("窗口内该账户无原支出")
        val related = if (merchantHint.isBlank()) emptyList() else base.filter {
            merchantsRelated(it.merchantRaw, merchantHint) || merchantsRelated(it.itemTitle, merchantHint) ||
                sharesMerchantCore(it.merchantRaw, merchantHint) || sharesMerchantCore(it.itemTitle, merchantHint)
        }
        val pool = related.ifEmpty { base }
        val limits = pool.associate { it.id to limitOf(it, refundAt, refundsByOrigin, zone) }
        val open = pool.filter { (limits[it.id] ?: 0L) >= amountCents }
        if (recent.isNotEmpty()) {
            val priorOrigins = recent.mapNotNull { it.refundOfTxId }.toSet()
            val priorMatch = related.any { it.id in priorOrigins } ||
                recent.any { matchesBillMerchant(it.merchantRaw, merchantHint) }
            // 上一笔退款有明确的其他商户。即便本笔漏了原单，也得保留给用户核对。
            if (related.isEmpty() && !priorMatch && keyOf(merchantHint).length >= 2 &&
                base.any { it.id in priorOrigins && keyOf(it.merchantRaw).length >= 2 }
            ) return Pick.None("与近期同额退款商户不同，未找到对应原单")
            // 另一商户有独立原单才继续自动匹配。同商户多笔，或同一笔分次退款，交给核对。
            if (open.isNotEmpty() && (related.isEmpty() || priorMatch)) {
                return Pick.Ambiguous(open.map { it.id })
            }
            if (open.isEmpty() && (priorMatch || related.isEmpty())) {
                return Pick.AlreadyRecorded(recent.first().id, "同一原单退款已入账")
            }
        }
        if (open.isEmpty()) {
            // 已退满的证据：有同金额退款行；或旧版账单页「已全额退款」标记直接把净额归零、没有退款行。
            val covered = pool.firstOrNull { o ->
                refundsByOrigin[o.id].orEmpty().any { it.amountCents == amountCents } ||
                    (o.effectiveAmountCents == 0L && o.amountCents == amountCents && refundsByOrigin[o.id].isNullOrEmpty())
            }
            return if (covered != null) {
                Pick.AlreadyRecorded(null, "原支出已按同金额退款冲销")
            } else {
                Pick.None("无可退额足够的原支出")
            }
        }
        val exact = open.filter { limits[it.id] == amountCents }
        return when {
            related.isNotEmpty() && open.size == 1 -> Pick.Linked(open.single())
            exact.size == 1 -> Pick.Linked(exact.single())
            exact.isEmpty() && related.isEmpty() -> Pick.None("无商户佐证且无金额完全相等的原支出")
            else -> Pick.Ambiguous((exact.ifEmpty { open }).map { it.id }.sorted())
        }
    }

    /** 去掉退款字样后两个商户名互相包含（至少 2 个字），例如「京东」⊂「京东商城平台商户」。 */
    fun merchantsRelated(a: String, b: String): Boolean {
        val x = keyOf(a)
        val y = keyOf(b)
        if (x.length < 2 || y.length < 2) return false
        return x.contains(y) || y.contains(x)
    }

    /**
     * 更宽松的「同一商户」判断：两个商户名（去退款字样、标点）有至少 [minRun] 个字的公共连续片段。
     * 招行收支页的退款行写成「京东商城一示例云杉文具商行(」，原支出是「示例云杉文具商行(个人独资)」，
     * 互相不包含但共享「示例云杉文具商行」。只给「金额完全相等」的银行账单退款识别当佐证用。
     */
    fun sharesMerchantCore(a: String, b: String, minRun: Int = 4): Boolean {
        val x = keyOf(a)
        val y = keyOf(b)
        if (x.length < minRun || y.length < minRun) return false
        if (x.contains(y) || y.contains(x)) return true
        for (i in 0..x.length - minRun) {
            if (y.contains(x.substring(i, i + minRun))) return true
        }
        return false
    }

    /** 账单页 / 通知里的退款标题去掉「-退款」等字样，作为商户线索。 */
    fun stripRefundWords(title: String): String {
        var text = title
        REFUND_WORDS.forEach { text = text.replace(it, "") }
        return text.trim().trim('-', '—', '－', '·', ' ').trim()
    }

    private fun keyOf(raw: String): String =
        SPACES.replace(MerchantNormalizer.normalize(stripRefundWords(raw)), "")

    private fun limitOf(
        origin: Transaction,
        refundAt: Long,
        refundsByOrigin: Map<Long, List<Transaction>>,
        zone: ZoneId,
    ): Long {
        val byLinkedRefunds = (origin.amountCents - refundsByOrigin[origin.id].orEmpty().sumOf { it.amountCents })
            .coerceAtLeast(0L)
        val isCrossMonth = LedgerZone.yearMonthOf(refundAt, zone) > LedgerZone.yearMonthOf(origin.occurredAt, zone)
        // AA 行的净额里扣掉了别人的份额，退款上限按实付算；交给后续 AA 互斥裁决转人工。
        return if (isCrossMonth || origin.aaReceivableId != null) {
            byLinkedRefunds
        } else {
            // 同月：净额已扣过同月退款（含账单页「已全额退款」标记），与实际关联退款取更严格者。
            minOf(origin.effectiveAmountCents, byLinkedRefunds)
        }
    }
}
