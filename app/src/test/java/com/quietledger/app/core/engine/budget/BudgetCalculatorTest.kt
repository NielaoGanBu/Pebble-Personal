package com.quietledger.app.core.engine.budget

import com.quietledger.app.core.model.BudgetConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC §7 日预算：`(limit - reserve - spentBefore) / remainingDays - spentToday`，整数整除。 */
class BudgetCalculatorTest {
    @Test fun spreadComesOutOfMonthlyPoolExactlyOnce() {
        fun daily(day: Int, prior: Long, today: Long, spread: Long) = (BudgetCalculator.calculate(
            BudgetPeriod.of("2026-12", day), listOf(cfg("2026-12", 54000)), prior, today, spread
        ) as BudgetCalculator.Outcome.Ready).rawTodayQuotaCents
        assertEquals(2944L, daily(14, 0, 1000, 1000))
        assertEquals(2444L, daily(14, 0, 1500, 1000))
        assertEquals(53000L / 17, daily(15, 1000, 0, 0))
        assertEquals(0L, daily(31, 53000, 1000, 1000))
    }

    private fun cfg(m: String, limit: Long, reserve: Long = 0L) =
        BudgetConfig(monthKey = m, monthlyLimitCents = limit, fixedReserveCents = reserve)
    private fun calc(m: String, d: Int, cs: List<BudgetConfig>, before: Long = 0L, today: Long = 0L) =
        BudgetCalculator.calculate(BudgetPeriod.of(m, d), cs, before, today) as BudgetCalculator.Outcome.Ready
    private fun quota(m: String, d: Int, cs: List<BudgetConfig>, before: Long = 0L, today: Long = 0L) =
        calc(m, d, cs, before, today).rawTodayQuotaCents

    /** 原型 300000/50000/30 天/第 22 天 + 11 月真实流水：池 209630，209630/9 = 23292，再减当日 5450。 */
    @Test fun testPrototypeFixtureMatchesIndependentRecompute() {
        val r = calc("2026-11", 22, listOf(cfg("2026-11", 300_000L, 50_000L)), 40_370L, 5_450L)
        assertEquals(9, r.remainingDays); assertEquals(250_000L, r.allocatableCents)
        assertEquals(17_842L, r.displayQuotaCents); assertEquals(0L, r.overspentCents); assertNull(r.carriedFromMonthKey)
    }

    /** SPEC §7.A.11 关键实测值 9928：`(300000-50000-111595)/9 - 5450`。 */
    @Test fun testKeyMeasuredValueMatchesSpecAnchor() {
        val r = calc("2026-11", 22, listOf(cfg("2026-11", 300_000L, 50_000L)), 111_595L, 5_450L)
        assertEquals(9_928L, r.rawTodayQuotaCents); assertEquals(15_378L - 5_450L, r.rawTodayQuotaCents)
        assertEquals(9_928L, r.displayQuotaCents)
    }

    /** 月末、单日月份与越界输入都恒 ≥ 1（除零保护）。 */
    @Test fun testRemainingDaysNeverBelowOne() {
        assertEquals(1, BudgetCalculator.remainingDays(30, 30)); assertEquals(1, BudgetCalculator.remainingDays(31, 31))
        assertEquals(1, BudgetCalculator.remainingDays(1, 1)); assertEquals(1, BudgetCalculator.remainingDays(30, 31))
        assertEquals(30, BudgetCalculator.remainingDays(30, 1))
    }

    /** 闰年 2 月：`daysInMonth` 由 `YearMonth` 推导为 29，月末只剩 1 天。 */
    @Test fun testLeapFebruaryTwentyNinth() {
        assertEquals(29, BudgetPeriod.of("2028-02", 29).daysInMonth); assertEquals(1, BudgetPeriod.of("2028-02", 29).remainingDays)
        assertEquals(2, BudgetPeriod.of("2028-02", 28).remainingDays); assertEquals(28, BudgetPeriod.of("2027-02", 28).daysInMonth)
    }

    /** 缺月沿用最近一个严格更早历史月（跨年 12 月 → 次年 1 月），(200000-30000)/31 = 5483。 */
    @Test fun testMissingMonthCarriesLatestHistoryAcrossYear() {
        val r = calc("2026-01", 1, listOf(cfg("2025-11", 100_000L, 10_000L), cfg("2025-12", 200_000L, 30_000L)))
        assertEquals("2025-12", r.carriedFromMonthKey); assertEquals(200_000L, r.config.monthlyLimitCents)
        assertEquals(30_000L, r.config.fixedReserveCents); assertEquals(5_483L, r.rawTodayQuotaCents)
    }

    /** 当月配置优先，比当月更晚的配置不得被选中。 */
    @Test fun testCurrentMonthWinsAndFutureMonthsIgnored() {
        val cs = listOf(cfg("2026-02", 100_000L), cfg("2026-03", 400_000L, 50_000L), cfg("2026-04", 900_000L))
        val r = calc("2026-03", 10, cs)
        assertEquals(400_000L, r.config.monthlyLimitCents); assertNull(r.carriedFromMonthKey)
    }

    /** 从未配置（含只有更晚月份）→ `NotConfigured`，UI 显示「未设置预算」而非 0 元。 */
    @Test fun testNoHistoryEverReturnsNotConfigured() {
        val nc = BudgetCalculator.Outcome.NotConfigured
        assertTrue(BudgetCalculator.calculate(BudgetPeriod.of("2026-11", 22), emptyList()) == nc)
        assertTrue(BudgetCalculator.calculate(BudgetPeriod.of("2026-11", 22), listOf(cfg("2026-12", 300_000L))) == nc)
    }

    /** 超支态：展示值夹零、`overspentCents` 给正值供 UI 转红；5000/9 = 555，555-10000。 */
    @Test fun testOverspentClampsDisplayAndReportsOverspend() {
        val r = calc("2026-11", 22, listOf(cfg("2026-11", 300_000L, 50_000L)), 245_000L, 10_000L)
        assertEquals(-9_445L, r.rawTodayQuotaCents); assertEquals(0L, r.displayQuotaCents); assertEquals(9_445L, r.overspentCents)
    }

    /** SPEC 公式是整数整除（向零截断），不是 `Math.round`：11/2 = 5、-11/2 = -5。 */
    @Test fun testIntegerDivisionTruncatesTowardZero() {
        assertEquals(5L, quota("2026-11", 29, listOf(cfg("2026-11", 11L))))
        assertEquals(-5L, quota("2026-11", 29, listOf(cfg("2026-11", 0L)), 11L))
    }

    /** 固定预留超上限时 `allocatableCents` 夹零；今日支出恒从均摊额度里扣。 */
    @Test fun testReserveAboveLimitAndSpentTodayDeduction() {
        val over = calc("2026-11", 1, listOf(cfg("2026-11", 10_000L, 20_000L)))
        assertEquals(0L, over.allocatableCents); assertEquals(-333L, over.rawTodayQuotaCents); assertEquals(333L, over.overspentCents)
        val pool = listOf(cfg("2026-11", 300_000L, 50_000L))
        assertEquals(10, calc("2026-11", 21, pool, 50_000L).remainingDays)
        assertEquals(20_000L, quota("2026-11", 21, pool, 50_000L)); assertEquals(20_000L - 1_800L, quota("2026-11", 21, pool, 50_000L, 1_800L))
    }
}
