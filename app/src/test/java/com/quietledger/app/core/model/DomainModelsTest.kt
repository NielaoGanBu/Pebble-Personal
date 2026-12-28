package com.quietledger.app.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 契约守卫：金额恒正、TRANSFER 必须有转入账户、AA 算术闭合、净资产与预算口径。 */
class DomainModelsTest {

    private fun expense(amount: Long = 12_000L, effective: Long = amount) = Transaction(
        type = TxType.EXPENSE, amountCents = amount, effectiveAmountCents = effective,
        accountId = 1L, merchantRaw = "瑞幸咖啡"
    )

    @Test
    fun testEnumsMatchSpec() {
        assertEquals(5, AccountType.entries.size)
        assertEquals(13, CaptureSource.entries.size)
        assertEquals(6, SignalSource.entries.size)
        assertEquals(AccountType.CAMPUS_CARD, AccountType.valueOf("CAMPUS_CARD"))
        assertEquals("NEU_CAMPUS_A11Y", CaptureSource.NEU_CAMPUS_A11Y.name)
    }

    @Test
    fun testAmountAndTransferContracts() {
        assertEquals(12_000L, expense().amountCents)
        assertThrows(IllegalArgumentException::class.java) { expense(amount = 0L) }
        assertThrows(IllegalArgumentException::class.java) { expense(amount = 100L, effective = 101L) }
        val transfer = Transaction(
            type = TxType.TRANSFER, amountCents = 20_000L, effectiveAmountCents = 20_000L,
            accountId = 1L, targetAccountId = 2L
        )
        assertEquals(2L, transfer.targetAccountId)
        // 转账不可自转，非转账不可带转入账户
        assertThrows(IllegalArgumentException::class.java) { transfer.copy(targetAccountId = 1L) }
        assertThrows(IllegalArgumentException::class.java) { transfer.copy(type = TxType.EXPENSE) }
    }

    @Test
    fun testAaArithmeticAndRepayment() {
        val aa = AaReceivable(
            originTxId = 10L, totalPaidCents = 12_000L,
            selfShareCents = 4_000L, remainingCents = 8_000L
        )
        assertEquals(0L, aa.repaidCents)
        val settled = aa.applyRepayment(8_000L)
        assertEquals(AaStatus.SETTLED, settled.status)
        assertEquals(8_000L, settled.repaidCents)
        assertEquals(4_000L, aa.applyRepayment(4_000L).remainingCents)
        assertThrows(IllegalArgumentException::class.java) { aa.copy(remainingCents = 9_000L) }
    }

    @Test
    fun testAccountAndBudget() {
        val account = Account(
            name = "招行卡", type = AccountType.BANK_CARD, kind = AccountKind.ASSET,
            accountKey = "CMB_4601", balanceCents = 328_650L
        )
        assertTrue(account.countsInNetWorth)
        assertFalse(account.copy(balanceCents = null).countsInNetWorth)
        val budget = BudgetConfig(
            monthKey = "2026-11", monthlyLimitCents = 300_000L, fixedReserveCents = 100_000L
        )
        assertEquals(200_000L, budget.allocatableCents)
        assertThrows(IllegalArgumentException::class.java) { budget.copy(monthKey = "2026-13") }
    }
}
