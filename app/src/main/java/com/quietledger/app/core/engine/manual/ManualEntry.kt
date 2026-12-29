package com.quietledger.app.core.engine.manual

import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType

/**
 * 手动记账（补记）的纯规则层：把「用户填的表单」翻译成待落库字段。
 *
 * 设计约束（每条都对应一个真实隐患）：
 *
 * 1. **不进收件箱**：用户亲手记的账不需要再核对一次，`review_status` 直接落 `USER_CONFIRMED`。
 *    这也符合项目里既有的语义——`USER_CONFIRMED` 表示「人工判断过，任何补全不许推翻」。
 * 2. **指纹必须带盐**：`dedup_hash` 上建的是唯一索引。若手记与自动采集用同一种拼法，
 *    「¥14.00 二食堂」在同一毫秒既可能被采集写下、又可能被手记写下，两行会互相顶掉，
 *    表现为「明明记了却没进账」。因此手记一侧用 [MANUAL_SALT] 区分来源。
 * 3. **金额恒为正整数分**：`amountCents > 0` 由 [require] 硬保证，方向由 `type` 表达。
 *    全链路禁止 0 元占位与浮点（与 `PaymentIntent` 同一约定）。
 * 4. **不猜分类**：用户选了什么就是什么，此层不做任何启发式推断。
 */
object ManualEntry {

    /**
     * 手动记账指纹的来源标记。
     *
     * **不要改动这个字面量**：改了等于让所有历史手记的指纹失效，同一笔账可以被重复记入。
     * 它只参与手记一侧的 `dedupHash`，不影响自动采集的指纹拼法。
     */
    const val MANUAL_SALT: String = "#manual"

    /** 手工录入涉及的类型只有这两类：内部转账要选两个账户，表单里不做。 */
    val ALLOWED_TYPES: Set<TxType> = setOf(TxType.EXPENSE, TxType.INCOME)

    /** 商户名留空时的兜底展示文案（会写进 `merchant_raw`，因此必须是可读中文而非空串）。 */
    const val FALLBACK_TITLE: String = "手动记账"

    /** 表单原始输入：全部是 UI 层能直接拿到的值，不含任何 Android 类型。 */
    data class Draft(
        val amountCents: Long,
        val type: TxType,
        /** 账户主键。必须存在且 `is_enabled = 1`，否则整笔拒绝。 */
        val accountId: Long,
        val categoryId: String,
        /** 用户填的商户/说明，可留空。 */
        val merchant: String = "",
        val occurredAt: Long,
    )

    /** 校验通过后的落库字段；`dedupHash` 已算好，`reviewStatus` 恒为 `USER_CONFIRMED`。 */
    data class Entry(
        val type: TxType,
        val amountCents: Long,
        val accountId: Long,
        val merchantRaw: String,
        val merchantNormalized: String,
        val categoryId: String,
        val dedupHash: String,
        val occurredAt: Long,
    )

    /** 校验失败的原因。UI 要把它们翻成人话，不能静默吞掉。 */
    enum class Rejection { AMOUNT_NOT_POSITIVE, TYPE_NOT_ALLOWED, ACCOUNT_MISSING, CATEGORY_BLANK, TIME_INVALID }

    sealed interface Outcome {
        data class Accepted(val entry: Entry) : Outcome
        data class Rejected(val reason: Rejection) : Outcome
    }

    /**
     * 校验并翻译表单。
     *
     * @param accountExists 账户是否存在且启用——由调用方查库后传入，本层不碰数据库。
     */
    fun build(draft: Draft, accountExists: Boolean, nowMillis: Long = System.currentTimeMillis()): Outcome {
        if (draft.amountCents <= 0L) return Outcome.Rejected(Rejection.AMOUNT_NOT_POSITIVE)
        if (draft.type !in ALLOWED_TYPES) return Outcome.Rejected(Rejection.TYPE_NOT_ALLOWED)
        if (!accountExists) return Outcome.Rejected(Rejection.ACCOUNT_MISSING)
        if (draft.categoryId.isBlank()) return Outcome.Rejected(Rejection.CATEGORY_BLANK)
        // 未来时间不接受：未来日期会跑进「今日流水」之外，但用户看不到，等于记了一笔幽灵账。
        // 容忍 60 秒时钟偏差，避免个别机型时钟略快时被无理由拒绝。
        if (draft.occurredAt <= 0L || draft.occurredAt > nowMillis + CLOCK_TOLERANCE_MS) {
            return Outcome.Rejected(Rejection.TIME_INVALID)
        }
        val title = draft.merchant.trim().ifBlank { FALLBACK_TITLE }
        return Outcome.Accepted(
            Entry(
                type = draft.type,
                amountCents = draft.amountCents,
                accountId = draft.accountId,
                merchantRaw = title,
                // 归一化用与分类器同一个函数，保证手记的商户名能被 `merchant_memory` 命中。
                merchantNormalized = MerchantNormalizer.normalize(title),
                categoryId = draft.categoryId,
                dedupHash = dedupHashOf(draft.occurredAt, draft.amountCents, title, draft.accountId, draft.type),
                occurredAt = draft.occurredAt,
            ),
        )
    }

    /** 去重按表单可选的自然分钟计算，落库仍保留原始时间。 */
    internal fun minuteWindow(occurredAtMillis: Long): LongRange {
        val start = occurredAtMillis - occurredAtMillis % 60_000L
        return start until start + 60_000L
    }

    /** 金额恒为正，收支方向和账户都必须单独参与指纹。 */
    fun dedupHashOf(
        occurredAtMillis: Long, amountCents: Long, title: String, accountId: Long, type: TxType,
    ): String = DedupHash.sha256Hex(
        MANUAL_SALT, minuteWindow(occurredAtMillis).first.toString(), amountCents.toString(),
        accountId.toString(), type.name, title,
    )

    /** 旧版按原始毫秒生成，未包含账户和方向。仅用于识别历史手记。 */
    fun dedupHashOf(occurredAtMillis: Long, amountCents: Long, title: String): String =
        DedupHash.txHash(occurredAtMillis, amountCents, title + MANUAL_SALT)

    /** 手记行的分类层级：用户明确指定，落 `TIER1_MEMORY`（与收件箱改分类同一口径）。 */
    val TIER: ClassifyTier = ClassifyTier.TIER1_MEMORY

    /** 手记行没有经过任何补全，`RAW` 表示「这就是原始输入，别处没改过它」。 */
    val ENRICHMENT: EnrichmentState = EnrichmentState.RAW

    /** 手记行的审核状态：用户亲手记的，直接算已确认，不进收件箱。 */
    val REVIEW: ReviewStatus = ReviewStatus.USER_CONFIRMED

    /** 允许的时钟偏差：60 秒。 */
    const val CLOCK_TOLERANCE_MS: Long = 60_000L
}
