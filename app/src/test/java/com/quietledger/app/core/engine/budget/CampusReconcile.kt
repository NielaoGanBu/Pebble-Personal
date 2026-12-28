package com.quietledger.app.core.engine.budget

import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType

/**
 * SPEC §4.3 校园卡平账安全阀：只在长期未同步、余额与流水推算对不上时手动兜底。
 * 差额 `<= 200 元` 生成一条默认分类「待分类（校园卡平账）」的**待确认**条目（用户确认才入账）；
 * `> 200 元` 一律拒绝自动归类，返回 `RequiresManualSplit` 提示先同步校园卡或手动拆分。
 */
object CampusReconcile {
    /** 安全阀阈值 200 元 = 20_000 分，闭区间含等号（SPEC「差额 `<= 200 元`」）。 */
    const val THRESHOLD_CENTS: Long = 200_00L
    /** 平账条目默认分类：复用内置兜底 `uncategorized`，展示名单独区分，不新增分类表行。 */
    const val CATEGORY_ID: String = "uncategorized"
    const val CATEGORY_LABEL: String = "待分类（校园卡平账）"
    const val SPLIT_HINT: String = "校园卡差额超过 ¥200，请先执行校园卡同步或手动拆分"

    sealed interface Outcome {
        /** 差额为零，无需平账。 */
        data object Balanced : Outcome
        /** 差额在安全阀内，交给收件箱等用户确认。 */
        data class PendingEntry(
            val accountKey: String, val diffCents: Long, val type: TxType, val amountCents: Long,
            val categoryId: String, val merchantRaw: String, val reviewStatus: ReviewStatus
        ) : Outcome
        /** 差额超阈值，禁止自动归入单一分类。 */
        data class RequiresManualSplit(val accountKey: String, val diffCents: Long, val hint: String) : Outcome
    }
    /** 差额 = 实际余额 - 按已入库流水推算的应有余额（负=漏抓支出、正=漏抓入账）；只接受校园卡账户。 */
    fun reconcile(account: Account, computedBalanceCents: Long, actualBalanceCents: Long): Outcome {
        require(account.type == AccountType.CAMPUS_CARD) { "平账安全阀只适用于校园卡账户" }
        require(actualBalanceCents >= 0L) { "实际余额必须非负分" }
        val diff = actualBalanceCents - computedBalanceCents
        if (diff == 0L) return Outcome.Balanced
        val magnitude = if (diff < 0L) -diff else diff
        if (magnitude > THRESHOLD_CENTS) return Outcome.RequiresManualSplit(account.accountKey, diff, SPLIT_HINT)
        val type = if (diff < 0L) TxType.EXPENSE else TxType.INCOME
        return Outcome.PendingEntry(account.accountKey, diff, type, magnitude, CATEGORY_ID, CATEGORY_LABEL, ReviewStatus.PENDING)
    }
}
