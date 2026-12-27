package com.quietledger.app.core.engine.budget

import com.quietledger.app.core.model.BudgetConfig
import java.time.YearMonth

/** SPEC §7 日期口径：`remainingDays` 含今天，月末恒为 1；`daysInMonth` 由 `YearMonth` 推导（闰年 2 月得 29）。 */
class BudgetPeriod(val monthKey: String, val dayOfMonth: Int, val daysInMonth: Int) {
    init {
        val actual = YearMonth.parse(monthKey).lengthOfMonth()
        require(actual == daysInMonth) { "$monthKey 的 daysInMonth 应为 $actual" }
        require(dayOfMonth in 1..daysInMonth) { "dayOfMonth 必须落在 1..$daysInMonth" }
    }

    /** SPEC §7：`max(1, daysInMonth - dayOfMonth + 1)`。 */
    val remainingDays: Int get() = (daysInMonth - dayOfMonth + 1).coerceAtLeast(1)

    companion object {
        /** 非法月份或越界日期直接抛 `IllegalArgumentException`，不做静默夹取。 */
        fun of(monthKey: String, dayOfMonth: Int) =
            BudgetPeriod(monthKey, dayOfMonth, YearMonth.parse(monthKey).lengthOfMonth())
    }
}

/**
 * SPEC §7 动态日可用预算纯函数：`rawTodayQuota = (monthlyLimit - fixedReserve - spentBeforeToday) / remainingDays - spentToday`。
 * 除法按 SPEC 字面取整数整除（向零截断），冻结原型脚本的 `Math.round` 仅差 ≤ 1 分尾差；展示值夹零，负数转 `overspentCents`。
 */
object BudgetCalculator {
    sealed interface Outcome {
        data class Ready(
            val config: BudgetConfig, val carriedFromMonthKey: String?, val remainingDays: Int,
            val spentBeforeTodayCents: Long, val spentTodayCents: Long, val rawTodayQuotaCents: Long,
            val displayQuotaCents: Long, val overspentCents: Long, val allocatableCents: Long
        ) : Outcome
        /** 从未配置过任何预算：UI 显示「未设置预算」，不返回 0 元。 */
        data object NotConfigured : Outcome
    }

    /** SPEC §7 除零保护：月末、单日月份与越界输入都恒 ≥ 1。 */
    fun remainingDays(daysInMonth: Int, dayOfMonth: Int): Int = (daysInMonth - dayOfMonth + 1).coerceAtLeast(1)

    /** 当月配置优先；否则取字典序最大且**严格更早**的历史月（定长 `YYYY-MM` 可安全比较）。 */
    fun resolveConfig(monthKey: String, configs: Iterable<BudgetConfig>): BudgetConfig? = configs
        .filter { it.monthKey.length == 7 }
        .let { all -> all.firstOrNull { it.monthKey == monthKey } ?: all.filter { it.monthKey < monthKey }.maxByOrNull { it.monthKey } }

    fun calculate(
        period: BudgetPeriod, configs: Iterable<BudgetConfig>,
        spentBeforeTodayCents: Long = 0L, spentTodayCents: Long = 0L,
        spreadTodayCents: Long = 0L,
    ): Outcome {
        require(spentBeforeTodayCents >= 0L) { "今日之前的支出不可为负" }
        require(spentTodayCents >= 0L) { "今日支出不可为负" }
        val config = resolveConfig(period.monthKey, configs) ?: return Outcome.NotConfigured
        require(spreadTodayCents in 0L..spentTodayCents)
        // 均摊款只从月池扣一次。次日它自然进入昨日累计，不另造每日流水。
        val pool = config.monthlyLimitCents - config.fixedReserveCents - spentBeforeTodayCents - spreadTodayCents
        val raw = pool / period.remainingDays.toLong() - (spentTodayCents - spreadTodayCents)
        return Outcome.Ready(
            config, config.monthKey.takeIf { it != period.monthKey }, period.remainingDays,
            spentBeforeTodayCents, spentTodayCents, raw, raw.coerceAtLeast(0L),
            if (raw < 0L) -raw else 0L, (config.monthlyLimitCents - config.fixedReserveCents).coerceAtLeast(0L)
        )
    }
}
