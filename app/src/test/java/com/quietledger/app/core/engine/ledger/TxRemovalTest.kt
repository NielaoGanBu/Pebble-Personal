package com.quietledger.app.core.engine.ledger

import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「删除一笔流水」的纯规则回归。
 *
 * 核心不变量：**删除 = 完整撤销**。余额增量必须与扣减逻辑严格镜像，
 * 否则账本与钱包永久对不上——而这类误差事后极难查出原因。
 */
class TxRemovalTest {

    private fun snap(
        type: TxType = TxType.EXPENSE,
        amount: Long = 10_000L,
        accountId: Long = 1L,
        targetAccountId: Long? = null,
        refundOfTxId: Long? = null,
        aaReceivableId: Long? = null,
    ) = TxRemoval.Snapshot(
        id = 7L, type = type, amountCents = amount, accountId = accountId,
        targetAccountId = targetAccountId, reviewStatus = ReviewStatus.USER_CONFIRMED,
        enrichmentState = EnrichmentState.RAW, refundOfTxId = refundOfTxId,
        aaReceivableId = aaReceivableId,
    )

    private fun accepted(tx: TxRemoval.Snapshot, refundIds: List<Long> = emptyList(), aaOpen: Boolean? = null) =
        (TxRemoval.plan(tx, refundIds, aaOpen) as TxRemoval.Outcome.Accepted).plan

    private fun rejected(tx: TxRemoval.Snapshot, refundIds: List<Long> = emptyList(), aaOpen: Boolean? = null) =
        (TxRemoval.plan(tx, refundIds, aaOpen) as TxRemoval.Outcome.Rejected).reason

    // ---- 余额回滚方向：必须与扣减镜像 ----

    /** 删除一笔支出 → 钱退回（正增量）。记账时是 -amount，删时必须 +amount。 */
    @Test
    fun testExpenseDeletionRefundsBalance() {
        val plan = accepted(snap(type = TxType.EXPENSE, amount = 10_000L))
        assertEquals(mapOf(1L to 10_000L), plan.deltas)
    }

    /** 删除一笔收入 → 钱扣回（负增量）。记账时是 +amount，删时必须 -amount。 */
    @Test
    fun testIncomeDeletionDeductsBalance() {
        val plan = accepted(snap(type = TxType.INCOME, amount = 50_000L))
        assertEquals(mapOf(1L to -50_000L), plan.deltas)
    }

    /** 内部转账两侧方向相反：来源加回、目标减掉。少撤一边就是账不平。 */
    @Test
    fun testTransferDeletionRestoresBothSides() {
        val plan = accepted(snap(type = TxType.TRANSFER, amount = 5_000L, accountId = 1L, targetAccountId = 2L))
        assertEquals(mapOf(1L to 5_000L, 2L to -5_000L), plan.deltas)
    }

    /** 转账缺目标账户（脏数据）：只撤来源一侧，不去猜对方是谁。 */
    @Test
    fun testTransferWithoutTargetRestoresSourceOnly() {
        val plan = accepted(snap(type = TxType.TRANSFER, amount = 5_000L, accountId = 1L, targetAccountId = null))
        assertEquals(mapOf(1L to 5_000L), plan.deltas)
    }

    // ---- 关联保护 ----

    /** 被退款行引用的原支出不许删：外键 RESTRICT 会拒绝，表现成「点了没反应」。 */
    @Test
    fun testRejectsWhenReferencedByRefund() {
        assertEquals(TxRemoval.Rejection.REFERENCED_BY_REFUND, rejected(snap(), refundIds = listOf(11L)))
    }

    /** AA 垫付未结清不许删：否则待收回凭空消失。 */
    @Test
    fun testRejectsWhenAaStillOpen() {
        assertEquals(TxRemoval.Rejection.REFERENCED_BY_AA,
            rejected(snap(aaReceivableId = 3L), aaOpen = true))
    }

    /** AA 已结清可以删，并顺手把引用解绑。 */
    @Test
    fun testAllowsWhenAaSettled() {
        val plan = accepted(snap(aaReceivableId = 3L), aaOpen = false)
        assertEquals(3L, plan.detachAaId)
    }

    // ---- 统计口径 ----

    /** 转账不计收支，删它不改任何月度统计数字。 */
    @Test
    fun testTransferDoesNotAffectStatistics() {
        assertFalse(TxRemoval.affectsStatistics(snap(type = TxType.TRANSFER)))
        assertTrue(TxRemoval.affectsStatistics(snap(type = TxType.EXPENSE)))
        assertTrue(TxRemoval.affectsStatistics(snap(type = TxType.INCOME)))
    }

    // ---- 文案 ----

    /** 每种拒绝理由都要能翻成人话，不能出现「操作失败」。 */
    @Test
    fun testRejectionTextIsReadable() {
        TxRemoval.Rejection.entries.forEach { reason ->
            val text = TxRemoval.rejectionText(reason)
            assertTrue("$reason 的文案不能为空", text.isNotBlank())
            assertFalse("$reason 的文案不能是空话", text.contains("操作失败"))
        }
    }
}
