package com.quietledger.app.core.model

// 纯 Kotlin 领域模型（无 Room 注解，便于纯 JVM 单测）；init 只做契约校验。

/** 跨层共享的内置特殊账户 key，避免 UI/Presenter 反向依赖采集 Writer。 */
object AccountKeys {
    const val EXTERNAL_TRANSFER: String = "EXTERNAL_TRANSFER"
}

/** SPEC §6 `accounts`；支持正负余额（可为负），负债用 kind 表达，null 表示未校准。 */
data class Account(
    val id: Long = 0L,
    val name: String,
    val type: AccountType,
    val kind: AccountKind,
    val accountKey: String,
    val bankName: String? = null,
    val cardLast4: String? = null,
    val balanceCents: Long? = null,
    val isIncludedInNetWorth: Boolean = true,
    val isEnabled: Boolean = true,
    val updatedAt: Long = 0L
) {
    init {
        require(accountKey.isNotBlank()) { "accountKey 不可为空" }
        require(name.isNotBlank()) { "账户名不可为空" }
        require(cardLast4 == null || cardLast4.length == 4) { "cardLast4 必须是 4 位尾号" }
    }

    val countsInNetWorth: Boolean
        get() = isEnabled && isIncludedInNetWorth && balanceCents != null
}

/** SPEC §6 `transactions`；amountCents 为实付全额（> 0），effectiveAmountCents 为计入统计的净额。 */
data class Transaction(
    val id: Long = 0L,
    val type: TxType,
    val amountCents: Long,
    val effectiveAmountCents: Long,
    val accountId: Long,
    val targetAccountId: Long? = null,
    val orderId: String? = null,
    val merchantRaw: String = "",
    val merchantNormalized: String = "",
    val itemTitle: String = "",
    val categoryId: String = "",
    val classifyTier: ClassifyTier = ClassifyTier.UNCLASSIFIED,
    val isFirstSeen: Boolean = false,
    val reviewStatus: ReviewStatus = ReviewStatus.PENDING,
    val enrichmentState: EnrichmentState = EnrichmentState.RAW,
    val refundOfTxId: Long? = null,
    val aaReceivableId: Long? = null,
    val dedupHash: String = "",
    val occurredAt: Long = 0L,
    val createdAt: Long = 0L,
    val excludeFromBudget: Boolean = false,
    val excludeFromStats: Boolean = false,
    val balanceApplied: Boolean = true,
    val monthlySpread: Boolean = false,
) {
    init {
        require(amountCents > 0L) { "amountCents 必须是正整数分" }
        require(effectiveAmountCents in 0L..amountCents) { "净额必须落在 0..实付全额" }
        require((type == TxType.TRANSFER) == (targetAccountId != null)) { "仅 TRANSFER 有 targetAccountId" }
        require(targetAccountId == null || targetAccountId != accountId) { "转出与转入账户不可相同" }
        require(refundOfTxId == null || refundOfTxId != id || id == 0L) { "退款行不可指向自身" }
    }

    /** 计入月度净收入：普通收入（排除同月退款冲销、AA 回款、已忽略与非本月收入）；跨月退款由 [StatsRules] 结合原支出月份判定。 */
    val countsInNetIncome: Boolean
        get() = type == TxType.INCOME && refundOfTxId == null && aaReceivableId == null &&
            reviewStatus != ReviewStatus.IGNORED && !excludeFromStats

    /** 是否为关联了原支出的退款流水。 */
    val isRefund: Boolean
        get() = type == TxType.INCOME && refundOfTxId != null

    /** 是否为跨月退款（`refundMonth > originMonth`）：原支出月冻结，本笔计入当月净收入。 */
    fun isCrossMonthRefund(originOccurredAt: Long?, zone: java.time.ZoneId = LedgerZone.current): Boolean {
        if (!isRefund || aaReceivableId != null || reviewStatus == ReviewStatus.IGNORED ||
            excludeFromStats || originOccurredAt == null
        ) {
            return false
        }
        return LedgerZone.yearMonthOf(occurredAt, zone) > LedgerZone.yearMonthOf(originOccurredAt, zone)
    }

    val countsInNetExpense: Boolean
        get() = type == TxType.EXPENSE && reviewStatus != ReviewStatus.IGNORED && !excludeFromStats

    fun resolvedDedupHash(): String =
        dedupHash.ifBlank { DedupHash.txHash(occurredAt, amountCents, merchantRaw) }
}

/** SPEC §6 `pending_signals`；expiresAt 默认 capturedAt + 60s。 */
data class PendingSignal(
    val id: Long = 0L,
    val source: SignalSource,
    val merchantHint: String,
    val packageName: String = "",
    val capturedAt: Long,
    val expiresAt: Long = capturedAt + TimeWindows.SIGNAL_EXPIRE_MS,
    val consumed: Boolean = false
) {
    init {
        require(merchantHint.isNotBlank()) { "merchantHint 不可为空" }
        require(expiresAt > capturedAt) { "expiresAt 必须晚于 capturedAt" }
    }

    fun isMatchable(now: Long): Boolean = !consumed && expiresAt >= now
}

data class Category(
    val id: String,
    val name: String,
    val icon: String = "",
    val sortOrder: Int = 0,
    val isBuiltIn: Boolean = false
) {
    init {
        require(id.isNotBlank()) { "分类 id 不可为空" }
        require(name.isNotBlank()) { "分类名不可为空" }
    }
}

/** SPEC §6 `merchant_memory`：用户改过一次即写入，下次直接走 TIER1_MEMORY。 */
data class MerchantMemory(
    val merchantNormalized: String,
    val categoryId: String,
    val hitCount: Int = 1,
    val lastUsedAt: Long = 0L
) {
    init {
        require(merchantNormalized.isNotBlank()) { "归一化商户名不可为空" }
        require(categoryId.isNotBlank()) { "记忆必须指向分类" }
        require(hitCount >= 1) { "hitCount 至少为 1" }
    }
}

/** SPEC §6 `aa_receivables`；初始 自付 + 待收回 == 实付总额，回款后 remaining 递减至 0 置 SETTLED。 */
data class AaReceivable(
    val id: Long = 0L,
    val originTxId: Long,
    val totalPaidCents: Long,
    val selfShareCents: Long,
    val remainingCents: Long,
    val headcount: Int = 2,
    val note: String = "",
    val status: AaStatus = AaStatus.OPEN,
    val createdAt: Long = 0L
) {
    init {
        require(originTxId > 0L) { "AA 记录必须指向原交易" }
        require(totalPaidCents > 0L) { "实付总额必须为正" }
        require(selfShareCents >= 0L && remainingCents >= 0L) { "自付与待收回不可为负" }
        require(headcount >= 2) { "AA 总人数至少为 2" }
        require(selfShareCents + remainingCents <= totalPaidCents) { "自付 + 待收回不可超过实付总额" }
        require(status == AaStatus.SETTLED || remainingCents > 0L) { "未结清记录必须有正待收回金额" }
    }

    val repaidCents: Long
        get() = totalPaidCents - selfShareCents - remainingCents

    /** 收到回款后递减待收回（不覆盖原交易净额，SPEC §4.2 AA 互斥规则）。 */
    fun applyRepayment(amountCents: Long): AaReceivable {
        require(amountCents > 0L) { "回款金额必须为正" }
        val next = (remainingCents - amountCents).coerceAtLeast(0L)
        return copy(remainingCents = next, status = if (next == 0L) AaStatus.SETTLED else status)
    }
}

/** SPEC §6 `budget_configs`；monthKey 形如 `YYYY-MM`，月预算与固定存款均允许正负整数分。 */
data class BudgetConfig(
    val monthKey: String,
    val monthlyLimitCents: Long,
    val fixedReserveCents: Long = 0L,
    val updatedAt: Long = 0L
) {
    init {
        require(MONTH_KEY_REGEX.matches(monthKey)) { "monthKey 必须是 YYYY-MM" }
    }

    val allocatableCents: Long
        get() = (monthlyLimitCents - fixedReserveCents).coerceAtLeast(0L)

    private companion object {
        val MONTH_KEY_REGEX = Regex("^\\d{4}-(0[1-9]|1[0-2])$")
    }
}
