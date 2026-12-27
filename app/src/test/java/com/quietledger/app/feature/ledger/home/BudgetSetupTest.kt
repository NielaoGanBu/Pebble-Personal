package com.quietledger.app.feature.ledger.home

import com.quietledger.app.core.model.BudgetConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日预算写入口的回归（阶段 20 遗留项）。
 *
 * 修复前全 App 没有任何写 `budget_configs` 的地方：首页「一键配置」接到 `onOpenSettings`
 * 只跳「我的」页，`BudgetCalculator` 永远只能返回 `NotConfigured`。这些用例锁的是
 * 「用户输入 → 校验 → 可落库实体」这一段真的能把预算设进去，以及所有非法输入的拒绝行为。
 */
class BudgetSetupTest {

    @Test fun testParseMonthlyLimitAcceptsPlainAndDecimalYuan() {
        assertEquals(300_000L, BudgetSetup.parseMonthlyLimit("3000"))
        assertEquals(300_050L, BudgetSetup.parseMonthlyLimit("3000.50"))
        assertEquals(1L, BudgetSetup.parseMonthlyLimit("0.01"))
    }

    @Test fun testParseMonthlyLimitAcceptsZeroAndNegative() {
        assertEquals(0L, BudgetSetup.parseMonthlyLimit("0"))
        assertEquals(0L, BudgetSetup.parseMonthlyLimit("0.00"))
        assertEquals(-10_000L, BudgetSetup.parseMonthlyLimit("-100"))
    }

    @Test fun testParseMonthlyLimitRejectsGarbage() {
        assertNull(BudgetSetup.parseMonthlyLimit(""))
        assertNull(BudgetSetup.parseMonthlyLimit("abc"))
        assertNull(BudgetSetup.parseMonthlyLimit("12.345"))   // 三位小数
        assertNull(BudgetSetup.parseMonthlyLimit("1e5"))
    }

    @Test fun testParseFixedReserveEmptyIsZeroAndAcceptsNegative() {
        assertEquals(0L, BudgetSetup.parseFixedReserve(""))
        assertEquals(0L, BudgetSetup.parseFixedReserve("0"))
        assertEquals(50_000L, BudgetSetup.parseFixedReserve("500"))
        assertEquals(-100L, BudgetSetup.parseFixedReserve("-1"))
    }

    @Test fun testToEntityAcceptsNegativeAndReserveAboveLimit() {
        assertNotNull(BudgetSetup.toEntity("2026-11", 100_000L, 200_000L, 1_766_200_000_000L))
        assertNotNull(BudgetSetup.toEntity("2026-11", -100_000L, -50_000L, 1_766_200_000_000L))
        assertNotNull(BudgetSetup.toEntity("2026-11", 300_000L, 0L, 1_766_200_000_000L))
    }

    @Test fun testToEntityProducesValidDomainConfig() {
        val entity = requireNotNull(BudgetSetup.toEntity("2026-11", 300_000L, 50_000L, 1_766_200_000_000L))
        val domain = BudgetConfig(entity.monthKey, entity.monthlyLimitCents, entity.fixedReserveCents, entity.updatedAt)
        assertEquals("2026-11", domain.monthKey)
        assertEquals(250_000L, domain.allocatableCents)
    }

    @Test fun testToEntityRejectsIllegalMonthKey() {
        assertNull(BudgetSetup.toEntity("2026-13", 300_000L, 0L, 1L))
        assertNull(BudgetSetup.toEntity("2026/11", 300_000L, 0L, 1L))
        assertNull(BudgetSetup.toEntity("", 300_000L, 0L, 1L))
    }

    @Test fun testCanSaveAllowsSignedCombination() {
        assertTrue(BudgetSetup.canSave("3000", "500"))
        assertTrue(BudgetSetup.canSave("3000", ""))
        assertTrue(BudgetSetup.canSave("-500", "-200"))
        assertFalse(BudgetSetup.canSave("", "500"))
        assertTrue(BudgetSetup.canSave("3000", "5000"))
        assertFalse(BudgetSetup.canSave("abc", "0"))
    }

    @Test fun testIsTypingDecimalRecognisesIntermediateState() {
        assertTrue(BudgetSetup.isTypingDecimal("3000."))
        assertTrue(BudgetSetup.isTypingDecimal("-3000."))
        assertTrue(BudgetSetup.isTypingDecimal("-"))
        assertTrue(BudgetSetup.isTypingDecimal("0."))
        assertFalse(BudgetSetup.isTypingDecimal("3000"))
        assertFalse(BudgetSetup.isTypingDecimal("3000.5"))
        assertFalse(BudgetSetup.isTypingDecimal("abc"))
    }

    @Test fun testRemainingDaysNeverThrowsOnIllegalMonth() {
        assertEquals(1, BudgetSetup.remainingDaysOf("bad-key"))
        assertTrue(BudgetSetup.remainingDaysOf("2026-11") in 1..30)
    }

    @Test fun testDailyQuotaSupportsNegativeAndReturnsNullWhenIncomplete() {
        assertEquals(-10_000L, BudgetSetup.dailyQuotaCents(100_000L, 200_000L, 10))
        assertNull(BudgetSetup.dailyQuotaCents(null, 0L, 10))
        assertNull(BudgetSetup.dailyQuotaCents(100_000L, null, 10))
    }

    @Test fun testDailyQuotaDividesByRemainingDays() {
        assertEquals(10_000L, BudgetSetup.dailyQuotaCents(100_000L, 0L, 10))
        assertEquals(10_000L, BudgetSetup.dailyQuotaCents(150_000L, 50_000L, 10))
        assertEquals(6_000L, BudgetSetup.dailyQuotaCents(150_000L, 50_000L, 10, spentCents = 40_000L))
        assertEquals(-2_000L, BudgetSetup.dailyQuotaCents(100_000L, 20_000L, 10, spentCents = 100_000L))
        // 除零保护：剩余天数 <= 0 时按 1 天算，不抛 ArithmeticException。
        assertEquals(100_000L, BudgetSetup.dailyQuotaCents(100_000L, 0L, 0))
    }
}
