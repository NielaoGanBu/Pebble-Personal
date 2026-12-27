package com.quietledger.app.core.engine.ledger

import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.wechat.WeChatBillRowParser
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime
import java.util.TimeZone

/**
 * Batch 2 专项单元测试：
 * - #7 `LedgerZone` 统一时区与系统时区切换为 UTC 时的抗干扰验证
 * - #5 `RefundRules` 收紧（禁超额夹零、多候选消歧、拒绝未来消费、同 orderId 解除 7 天窗口）
 * - #10 跨月退款口径（冻结历史月、计入当月净收入）
 */
class RefundAndZoneRulesTest {

    private fun shanghaiMillis(year: Int, month: Int, day: Int, hour: Int = 12, minute: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, LedgerZone.DEFAULT).toInstant().toEpochMilli()

    private fun expense(
        id: Long,
        amountCents: Long,
        occurredAt: Long,
        merchant: String = "盒马鲜生",
        effectiveAmountCents: Long = amountCents,
        orderId: String? = null,
    ) = Transaction(
        id = id,
        type = TxType.EXPENSE,
        amountCents = amountCents,
        effectiveAmountCents = effectiveAmountCents,
        accountId = 1L,
        orderId = orderId,
        merchantRaw = merchant,
        merchantNormalized = merchant,
        categoryId = "shopping",
        reviewStatus = ReviewStatus.AUTO_CONFIRMED,
        dedupHash = "exp-$id",
        occurredAt = occurredAt,
        createdAt = occurredAt,
    )

    private fun refund(
        id: Long,
        amountCents: Long,
        occurredAt: Long,
        merchant: String = "盒马鲜生",
        orderId: String? = null,
    ) = Transaction(
        id = id,
        type = TxType.INCOME,
        amountCents = amountCents,
        effectiveAmountCents = 0L,
        accountId = 1L,
        orderId = orderId,
        merchantRaw = merchant,
        merchantNormalized = merchant,
        categoryId = "shopping",
        reviewStatus = ReviewStatus.AUTO_CONFIRMED,
        dedupHash = "ref-$id",
        occurredAt = occurredAt,
        createdAt = occurredAt,
    )

    @Test
    fun testOverRefundRejectedWithoutSilentClamp() {
        val t0 = shanghaiMillis(2026, 11, 10, 12, 0)
        val origin = expense(1L, amountCents = 5_000L, occurredAt = t0, effectiveAmountCents = 3_000L)
        val tooMuch = refund(2L, amountCents = 4_000L, occurredAt = t0 + 60_000L)

        val outcome = RefundRules.linkRefund(tooMuch, listOf(origin))
        assertTrue("超额退款禁止静默夹零，应无法自动匹配", outcome is RefundRules.Outcome.Unmatched)
    }

    @Test
    fun testMultiCandidateDisambiguationExactMatchWins() {
        val t0 = shanghaiMillis(2026, 11, 10, 10, 0)
        val c1 = expense(1L, amountCents = 5_000L, occurredAt = t0)
        val c2 = expense(2L, amountCents = 3_000L, occurredAt = t0 + 1_000L)
        val r = refund(3L, amountCents = 3_000L, occurredAt = t0 + 60_000L)

        val outcome = RefundRules.linkRefund(r, listOf(c1, c2))
        assertTrue("精确等于上限的候选应唯一命中", outcome is RefundRules.Outcome.Applied)
        assertEquals(2L, (outcome as RefundRules.Outcome.Applied).origin.id)
    }

    @Test
    fun testMultiCandidateStillAmbiguousWhenMultipleEqualOrWithinLimit() {
        val t0 = shanghaiMillis(2026, 11, 10, 10, 0)
        val c1 = expense(1L, amountCents = 5_000L, occurredAt = t0)
        val c2 = expense(2L, amountCents = 8_000L, occurredAt = t0 + 1_000L)
        val r = refund(3L, amountCents = 2_000L, occurredAt = t0 + 60_000L)

        val outcome = RefundRules.linkRefund(r, listOf(c1, c2))
        assertTrue("多候选均非精确匹配时仍应判 Ambiguous", outcome is RefundRules.Outcome.Ambiguous)
    }

    @Test
    fun testRejectsFutureExpenseBeyondTolerance() {
        val t0 = shanghaiMillis(2026, 11, 10, 10, 0)
        val futureOrigin = expense(1L, amountCents = 5_000L, occurredAt = t0 + 600_000L)
        val r = refund(2L, amountCents = 5_000L, occurredAt = t0)

        val outcome = RefundRules.linkRefund(r, listOf(futureOrigin))
        assertTrue("退款不能匹配发生在自己之后的新消费", outcome is RefundRules.Outcome.Unmatched)
    }

    @Test
    fun testSameOrderIdLiftsSevenDayWindowAndFreezesCrossMonthOrigin() {
        val octTime = shanghaiMillis(2026, 10, 1, 12, 0)
        val novTime = shanghaiMillis(2026, 11, 20, 12, 0) // 相差 50 天，远超 7 天窗口
        val origin = expense(1L, amountCents = 10_000L, occurredAt = octTime, merchant = "淘宝", orderId = "TB-9988")
        val r = refund(2L, amountCents = 4_000L, occurredAt = novTime, merchant = "淘宝", orderId = "TB-9988")

        val outcome = RefundRules.linkRefund(r, listOf(origin))
        assertTrue("同 orderId 应解除 7 天窗口限制", outcome is RefundRules.Outcome.Applied)
        val applied = outcome as RefundRules.Outcome.Applied
        assertEquals(1L, applied.refund.refundOfTxId)
        assertEquals("跨月退款不得扣减原支出净额", 10_000L, applied.origin.effectiveAmountCents)
        assertEquals("跨月退款应计入当月净收入", 4_000L, StatsRules.netIncomeCents(listOf(origin, applied.refund)))
    }

    @Test
    fun testLedgerZoneResistantToSystemUtcTimeZone() {
        val originalTz = TimeZone.getDefault()
        try {
            // 在 UTC 下：2026-10-31 16:30 UTC == 北京时间 2026-11-01 00:30（跨月零点边界！）
            val boundaryMillis = ZonedDateTime.of(2026, 10, 31, 16, 30, 0, 0, java.time.ZoneOffset.UTC)
                .toInstant().toEpochMilli()
            val shanghaiMonth = LedgerZone.monthKeyOf(boundaryMillis)
            assertEquals("2026-11", shanghaiMonth)

            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

            assertEquals("切换系统时区为 UTC 后月份归属仍必须按 Asia/Shanghai 为 2026-11", "2026-11", LedgerZone.monthKeyOf(boundaryMillis))
            val wxPage = WeChatBillRowParser.parse(
                listOf("京东,11月1日0点30分,支出16.00元,按钮"),
                pageAt = boundaryMillis,
            )
            assertEquals(1, wxPage.rows.size)
            assertEquals("2026-11", LedgerZone.monthKeyOf(wxPage.rows.single().occurredAt))

            val alipayPage = AlipayBillPageParser.parse(
                listOf("瑞幸咖啡，-18.00元，，餐饮美食，，11-01 00:30"),
                pageAt = boundaryMillis,
            )
            assertEquals(1, alipayPage.rows.size)
            assertEquals("2026-11", LedgerZone.monthKeyOf(alipayPage.rows.single().occurredAt))
        } finally {
            TimeZone.setDefault(originalTz)
        }
    }
}
