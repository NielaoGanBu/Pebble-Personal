package com.quietledger.app.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 金额口径守卫：全流程 Long 整数分，解析必须拒绝浮点、科学计数法与任何溢出。 */
class MoneyTest {

    @Test
    fun testParseRejectsFloatAndOverflow() {
        // 三位小数即浮点口径，一律拒绝且不四舍五入
        assertNull(Money.fromYuan("12.345"))
        assertNull(Money.fromYuan("0.001"))
        // 科学计数法是 Float/Double 的典型输入形态
        assertNull(Money.fromYuan("1e5"))
        assertNull(Money.fromYuan("1.2E3"))
        // 溢出必须返回 null，不能回绕成负数
        assertNull(Money.fromYuan("99999999999999999999"))
        assertNull(Money.fromYuan("92233720368547758.08"))
        assertNull(Money.fromYuan("-92233720368547759"))
        // 非金额文本
        assertNull(Money.fromYuan(""))
        assertNull(Money.fromYuan("   "))
        assertNull(Money.fromYuan("abc"))
        assertNull(Money.fromYuan("1,23.45"))
        assertNull(Money.fromYuan("-"))
        assertNull(Money.fromYuan("NaN"))
        assertNull(Money.fromYuan("Infinity"))
    }

    @Test
    fun testParseAcceptsRealFormats() {
        assertEquals(123_456L, Money.fromYuan("¥1,234.56"))
        assertEquals(123_456L, Money.fromYuan("1234.56"))
        assertEquals(-1_200L, Money.fromYuan("-12.00"))
        assertEquals(1_200L, Money.fromYuan("12"))
        assertEquals(50L, Money.fromYuan("0.5"))
        assertEquals(50L, Money.fromYuan("+0.50"))
        assertEquals(1_001L, Money.fromYuan("¥10.01"))
        assertEquals(0L, Money.fromYuan("0.00"))
        // Long 上限附近仍可解析，且不因乘 100 溢出
        assertEquals(9_223_372_036_854_775_807L, Money.fromYuan("92233720368547758.07"))
    }

    @Test
    fun testFormatUsesThousandsAndTwoDecimals() {
        assertEquals("1,234.56", Money.format(123_456L))
        assertEquals("0.05", Money.format(5L))
        assertEquals("-12.00", Money.format(-1_200L))
        assertEquals("1,000,000.00", Money.format(100_000_000L))
        assertEquals("0.00", Money.format(0L))
        assertEquals("3,268.50", Money.format(requireNotNull(Money.fromYuan("¥3,268.50"))))
    }

    @Test
    fun testFormatSignedFollowsAccountingConvention() {
        assertEquals("-¥11.00", Money.formatSigned(1_100L, TxType.EXPENSE))
        assertEquals("+¥80.00", Money.formatSigned(8_000L, TxType.INCOME))
        assertEquals("+¥80.00", Money.formatSigned(8_000L, TxType.TRANSFER))
        assertEquals("-¥1,234.56", Money.formatSigned(123_456L, TxType.EXPENSE))
        assertNotEquals(
            Money.formatSigned(1_100L, TxType.EXPENSE),
            Money.formatSigned(1_100L, TxType.INCOME)
        )
        // 符号只由 TxType 决定，不因传入负数出现双负号
        assertTrue(Money.formatSigned(-1_100L, TxType.EXPENSE).startsWith("-¥"))
    }
}
