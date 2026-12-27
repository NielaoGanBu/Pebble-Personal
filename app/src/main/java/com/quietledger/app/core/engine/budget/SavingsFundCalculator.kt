package com.quietledger.app.core.engine.budget

import com.quietledger.app.core.model.BudgetConfig
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

/**
 * 「存款基金」纯计算引擎。
 *
 * 口径：
 * 1. **仅结算已结束历史月**（严格早于 `currentMonth`，当月未结束不计入）；
 * 2. 对每个已结束且存在有效预算配置的历史月：`该月剩余 = (月预算 - 固定存款) - 当月净支出`（允许正负）；
 * 3. `总额 = 历月累计结余 + 手动净调账`（正数转入、负数转出，支持负余额）；
 * 4. 属于预算虚拟信封，**不计入**首页右上角「总净资产」。
 */
object SavingsFundCalculator {

    private val MONTH_KEY = Regex("^\\d{4}-(0[1-9]|1[0-2])$")

    data class Snapshot(
        val settledSurplusCents: Long,
        val manualAdjustmentCents: Long,
        val totalCents: Long,
        val settledMonths: Int,
    )

    fun compute(
        configs: Iterable<BudgetConfig>,
        transactions: Iterable<Transaction>,
        currentMonth: YearMonth,
        manualAdjustmentCents: Long = 0L,
        zone: ZoneId = LedgerZone.current,
    ): Snapshot {
        val validConfigs = configs.filter { MONTH_KEY.matches(it.monthKey) }
        val earliest = validConfigs.mapNotNull { runCatching { YearMonth.parse(it.monthKey) }.getOrNull() }.minOrNull()
        if (earliest == null || !earliest.isBefore(currentMonth)) {
            return Snapshot(
                settledSurplusCents = 0L,
                manualAdjustmentCents = manualAdjustmentCents,
                totalCents = manualAdjustmentCents,
                settledMonths = 0,
            )
        }

        val spentByMonth = HashMap<YearMonth, Long>()
        for (tx in transactions) {
            if (tx.type != TxType.EXPENSE || tx.reviewStatus == ReviewStatus.IGNORED) continue
            val month = Instant.ofEpochMilli(tx.occurredAt).atZone(zone).let { YearMonth.from(it) }
            if (month.isBefore(earliest) || !month.isBefore(currentMonth)) continue
            spentByMonth[month] = (spentByMonth[month] ?: 0L) + tx.effectiveAmountCents
        }

        var settled = 0L
        var count = 0
        var cursor: YearMonth = earliest
        while (cursor.isBefore(currentMonth)) {
            val cfg = BudgetCalculator.resolveConfig(cursor.toString(), validConfigs)
            if (cfg != null) {
                val monthSpent = spentByMonth[cursor] ?: 0L
                settled += (cfg.monthlyLimitCents - cfg.fixedReserveCents) - monthSpent
                count++
            }
            cursor = cursor.plusMonths(1)
        }

        return Snapshot(
            settledSurplusCents = settled,
            manualAdjustmentCents = manualAdjustmentCents,
            totalCents = settled + manualAdjustmentCents,
            settledMonths = count,
        )
    }

    /** 根据用户直接修改的目标总额反算需要保存的手动净调账额，使得后续历月结余和转入转出可自然叠加。 */
    fun adjustmentForTarget(settledSurplusCents: Long, targetTotalCents: Long): Long =
        targetTotalCents - settledSurplusCents
}
