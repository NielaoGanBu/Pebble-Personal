package com.quietledger.app.core.engine.fusion

import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.EnrichmentState

/** 融合输入契约：字段与 `transactions` 一一对应，`id = 0` 表示尚未入库；刻意不引用 Room。 */
data class FusionTx(
    val id: Long = 0L,
    val amountCents: Long,
    val occurredAt: Long,
    val source: CaptureSource,
    val merchantRaw: String = "",
    val orderId: String? = null,
    val enrichmentState: EnrichmentState = EnrichmentState.RAW,
    val cardLast4: String? = null,
    val mergedRolesMask: Int = 0
) {
    init {
        require(amountCents > 0L) { "amountCents 必须是正整数分" }
        require(occurredAt > 0L) { "occurredAt 必须是正的 UTC 毫秒" }
        require(cardLast4 == null || cardLast4.length == 4) { "cardLast4 必须是 4 位尾号" }
    }

    val hasMerchant: Boolean get() = merchantRaw.isNotBlank()
    val effectiveRolesMask: Int get() = if (mergedRolesMask != 0) mergedRolesMask else source.role().bit

    /** 金额与时间恒不变，避免 dedupHash 漂移导致重复入库。 */
    fun withMerchant(merchant: String, state: EnrichmentState): FusionTx =
        copy(merchantRaw = merchant.ifBlank { merchantRaw }, enrichmentState = state)
}

/**
 * 采集角色位掩码：同一笔交易同一角色只能合并一次（防止同角色重复合并），
 * 不同互补角色（如 ECOMMERCE + PAYMENT_PAGE + BANK_NOTIFY）允许依次补全信息。
 */
enum class CaptureRole(val bit: Int) {
    ECOMMERCE(1 shl 0),
    PAYMENT_PAGE(1 shl 1),
    PAYMENT_NOTIFY(1 shl 2),
    BANK_NOTIFY(1 shl 3),
    BILL_STATEMENT(1 shl 4),
    MANUAL(1 shl 5),
}

fun CaptureSource.role(): CaptureRole = when (this) {
    CaptureSource.PDD_NOTIF, CaptureSource.PDD_A11Y, CaptureSource.TAOBAO_NOTIF, CaptureSource.JD_NOTIF ->
        CaptureRole.ECOMMERCE
    CaptureSource.WECHAT_A11Y, CaptureSource.ALIPAY_A11Y ->
        CaptureRole.PAYMENT_PAGE
    CaptureSource.WECHAT_NOTIF, CaptureSource.ALIPAY_NOTIF ->
        CaptureRole.PAYMENT_NOTIFY
    CaptureSource.CMB_APP_NOTIF, CaptureSource.BANK_APP_NOTIF, CaptureSource.UNIONPAY_NOTIF ->
        CaptureRole.BANK_NOTIFY
    CaptureSource.UNIONPAY_A11Y, CaptureSource.NEU_CAMPUS_A11Y ->
        CaptureRole.BILL_STATEMENT
}

/** 规则 A 只在「前端支付 App」与「银行/云闪付」之间做互补合并。 */
enum class SourceTier { FRONTEND_PAY, BANK_CARD, OTHER }

fun CaptureSource.tier(): SourceTier = when (this) {
    CaptureSource.CMB_APP_NOTIF, CaptureSource.BANK_APP_NOTIF, CaptureSource.UNIONPAY_NOTIF, CaptureSource.UNIONPAY_A11Y ->
        SourceTier.BANK_CARD
    CaptureSource.NEU_CAMPUS_A11Y -> SourceTier.OTHER
    else -> SourceTier.FRONTEND_PAY
}

/** 同源粒度按 App 家族：微信与支付宝同属前端却是两个 App，不得互相吞并。 */
enum class SourceFamily { CMB, UNIONPAY, WECHAT, ALIPAY, PDD, TAOBAO, JD, CAMPUS, BANK }

fun CaptureSource.family(): SourceFamily = when (this) {
    CaptureSource.CMB_APP_NOTIF -> SourceFamily.CMB
    CaptureSource.BANK_APP_NOTIF -> SourceFamily.BANK
    CaptureSource.UNIONPAY_NOTIF, CaptureSource.UNIONPAY_A11Y -> SourceFamily.UNIONPAY
    CaptureSource.WECHAT_NOTIF, CaptureSource.WECHAT_A11Y -> SourceFamily.WECHAT
    CaptureSource.ALIPAY_NOTIF, CaptureSource.ALIPAY_A11Y -> SourceFamily.ALIPAY
    CaptureSource.PDD_NOTIF, CaptureSource.PDD_A11Y -> SourceFamily.PDD
    CaptureSource.TAOBAO_NOTIF -> SourceFamily.TAOBAO
    CaptureSource.JD_NOTIF -> SourceFamily.JD
    CaptureSource.NEU_CAMPUS_A11Y -> SourceFamily.CAMPUS
}

/** 不合并的具体原因，供日志与收件箱提示，而非笼统的「没合并」。 */
enum class MergeSkipReason { AMOUNT_MISMATCH, SOURCE_NOT_COMPLEMENTARY, SAME_SOURCE_BURST, OUT_OF_WINDOW }

/** 规则 A 的裁决：并入已有行 / 整笔幂等丢弃 / 独立新增。 */
sealed interface MergeResult {
    data class Merged(val targetId: Long, val tx: FusionTx, val incomingSource: CaptureSource) : MergeResult
    data class Idempotent(val targetId: Long, val reason: String) : MergeResult
    data class Independent(val reason: MergeSkipReason, val nearestCandidateId: Long? = null) : MergeResult
}

/** 规则 B 的裁决：唯一命中才关联，多候选一律不猜。 */
sealed interface SignalLink {
    data class Linked(
        val txId: Long,
        val signalId: Long,
        val merchantRaw: String,
        val enrichmentState: EnrichmentState
    ) : SignalLink

    data class NoMatch(val reason: String) : SignalLink
    data class Ambiguous(val candidateIds: List<Long>) : SignalLink
}

/** 规则 C 的裁决：命中升级为 ENRICHED 并要求重跑分类/转账判定，未命中走幂等新增。 */
sealed interface DelayedCardResult {
    data class Enriched(
        val targetId: Long,
        val tx: FusionTx,
        val timeDeltaMs: Long,
        val needsReclassify: Boolean = true,
        val needsTransferCheck: Boolean = true
    ) : DelayedCardResult

    data class InsertNew(val reason: String) : DelayedCardResult
}
