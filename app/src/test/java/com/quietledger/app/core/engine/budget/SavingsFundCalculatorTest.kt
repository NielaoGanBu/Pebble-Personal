package com.quietledger.app.core.engine.budget

import com.quietledger.app.core.model.BudgetConfig
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

class SavingsFundCalculatorTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    private fun expense(id: Long, cents: Long, date: LocalDate, ignored: Boolean = false) = Transaction(
        id = id,
        type = TxType.EXPENSE,
        amountCents = cents,
        effectiveAmountCents = cents,
        accountId = 1L,
        categoryId = "dining",
        reviewStatus = if (ignored) ReviewStatus.IGNORED else ReviewStatus.AUTO_CONFIRMED,
        dedupHash = "sf-$id",
        occurredAt = date.atStartOfDay(zone).toInstant().toEpochMilli() + 12 * 3600_000L,
    )

    @Test
    fun testSettlesOnlyEndedMonthsAndCombinesManualAdjustment() {
        val configs = listOf(
            // 2026-09: 可花 = 3000 - 800 = 2200；花掉 1000 → 剩 +1200
            BudgetConfig("2026-09", 300_000L, 80_000L),
            // 2026-10: 沿用 2200；花掉 2500 → 超支 -300
            // 2026-11: 当月未结束，不得计入
            BudgetConfig("2026-11", 400_000L, 100_000L),
        )
        val txs = listOf(
            expense(1L, 100_000L, LocalDate.of(2026, 9, 15)),
            expense(2L, 50_000L, LocalDate.of(2026, 9, 20), ignored = true), // 已忽略不计
            expense(3L, 250_000L, LocalDate.of(2026, 10, 5)),
            expense(4L, 150_000L, LocalDate.of(2026, 11, 10)),                 // 当月未结束不计入
        )
        val snap = SavingsFundCalculator.compute(
            configs = configs,
            transactions = txs,
            currentMonth = YearMonth.of(2026, 11),
            manualAdjustmentCents = 50_000L,
            zone = zone,
        )
        assertEquals(2, snap.settledMonths)
        assertEquals(120_000L - 30_000L, snap.settledSurplusCents)
        assertEquals(90_000L + 50_000L, snap.totalCents)
    }

    @Test
    fun testNegativeBalanceAndTargetCalibrationOffset() {
        val adj = SavingsFundCalculator.adjustmentForTarget(settledSurplusCents = 90_000L, targetTotalCents = -20_000L)
        assertEquals(-110_000L, adj)
        val snap = SavingsFundCalculator.compute(
            configs = listOf(BudgetConfig("2026-10", 100_000L, 10_000L)),
            transactions = emptyList(),
            currentMonth = YearMonth.of(2026, 11),
            manualAdjustmentCents = adj,
            zone = zone,
        )
        assertEquals(90_000L, snap.settledSurplusCents)
        assertEquals(-20_000L, snap.totalCents)
    }

    @Test
    fun testCurrentMonthOnlyBudgetContributesZeroSettledSurplus() {
        val snap = SavingsFundCalculator.compute(
            configs = listOf(BudgetConfig("2026-11", 300_000L, 80_000L)),
            transactions = listOf(expense(1L, 10_000L, LocalDate.of(2026, 10, 15))),
            currentMonth = YearMonth.of(2026, 11),
            manualAdjustmentCents = -5_000L,
            zone = zone,
        )
        assertEquals(0, snap.settledMonths)
        assertEquals(0L, snap.settledSurplusCents)
        assertEquals(-5_000L, snap.totalCents)
    }
}
