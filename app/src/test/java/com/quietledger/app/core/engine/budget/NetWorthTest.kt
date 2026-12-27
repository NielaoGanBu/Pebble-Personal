package com.quietledger.app.core.engine.budget

import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC §4.2 净资产 `ASSET - LIABILITY` 与 §4.3 校园卡平账 200 元安全阀。 */
class NetWorthTest {
    private fun acc(
        key: String, type: AccountType = AccountType.BANK_CARD, kind: AccountKind = AccountKind.ASSET,
        balance: Long? = null, included: Boolean = true, enabled: Boolean = true
    ) = Account(
        name = key, type = type, kind = kind, accountKey = key, balanceCents = balance,
        isIncludedInNetWorth = included, isEnabled = enabled,
        cardLast4 = if (type == AccountType.BANK_CARD) "4601" else null
    )

    private val campus = acc("NEU_CAMPUS", AccountType.CAMPUS_CARD, balance = 9_655L)
    private fun reconcile(computed: Long, actual: Long) = CampusReconcile.reconcile(campus, computed, actual)

    /** 四资产 + 一个负债：净资产 = 资产 - 待还；负债正数存储不参与加法。 */
    @Test fun testNetWorthSubtractsLiabilitiesStoredAsPositive() {
        val s = NetWorth.compute(
            listOf(
                acc("CMB_4601", balance = 326_850L), acc("WECHAT_BALANCE", AccountType.WECHAT_BALANCE, balance = 43_218L),
                acc("ALIPAY_BALANCE", AccountType.ALIPAY_BALANCE, balance = 118_000L), campus,
                acc("ALIPAY_HUABEI", AccountType.ALIPAY_HUABEI, AccountKind.LIABILITY, balance = 50_000L)
            )
        )
        assertEquals(326_850L + 43_218L + 118_000L + 9_655L, s.assetCents); assertEquals(50_000L, s.liabilityCents)
        assertEquals(s.assetCents - 50_000L, s.netCents); assertEquals(4, s.assetAccountCount)
        assertEquals(1, s.liabilityAccountCount); assertTrue(s.skippedAccountKeys.isEmpty())
    }

    /** 未校准（null）、已关闭、不计入净资产三类一律排除，并记录被跳过账户。 */
    @Test fun testUncalibratedDisabledAndExcludedAccountsAreSkipped() {
        val s = NetWorth.compute(
            listOf(
                acc("CMB_4601", balance = 100_000L), acc("WECHAT_BALANCE", AccountType.WECHAT_BALANCE),
                acc("ALIPAY_BALANCE", AccountType.ALIPAY_BALANCE, balance = 7_000L, enabled = false),
                acc("NEU_CAMPUS", AccountType.CAMPUS_CARD, balance = 3_000L, included = false),
                acc("ALIPAY_HUABEI", AccountType.ALIPAY_HUABEI, AccountKind.LIABILITY, balance = 20_000L, enabled = false)
            )
        )
        assertEquals(100_000L, s.netCents); assertEquals(0L, s.liabilityCents)
        assertEquals(listOf("WECHAT_BALANCE", "ALIPAY_BALANCE", "NEU_CAMPUS", "ALIPAY_HUABEI"), s.skippedAccountKeys)
    }

    /** 待还大于资产时净资产为负——允许负数，不夹零。 */
    @Test fun testNetWorthCanGoNegative() {
        val s = NetWorth.compute(
            listOf(
                acc("WECHAT_BALANCE", AccountType.WECHAT_BALANCE, balance = 1_200L),
                acc("ALIPAY_HUABEI", AccountType.ALIPAY_HUABEI, AccountKind.LIABILITY, balance = 8_000L)
            )
        )
        assertEquals(-6_800L, s.netCents)
    }

    /** 空账本：净资产 0 且 `isEmpty`，UI 走「点击校准余额」引导。 */
    @Test fun testEmptyLedgerIsZeroAndEmpty() {
        val s = NetWorth.compute(listOf(acc("CMB_4601"), acc("WECHAT_BALANCE", AccountType.WECHAT_BALANCE)))
        assertEquals(0L, s.netCents); assertTrue(s.isEmpty); assertEquals(2, s.skippedAccountKeys.size)
    }

    /** 差额恰 200 元（闭区间）走待确认条目；低于推算则为 EXPENSE，差额符号仅作信息。 */
    @Test fun testReconcileWithinThresholdCreatesPendingEntry() {
        val e = reconcile(9_655L, 29_655L) as CampusReconcile.Outcome.PendingEntry
        assertEquals(CampusReconcile.THRESHOLD_CENTS, e.amountCents); assertEquals(TxType.INCOME, e.type)
        assertEquals(ReviewStatus.PENDING, e.reviewStatus); assertEquals("uncategorized", e.categoryId)
        assertEquals("待分类（校园卡平账）", e.merchantRaw)
        val expense = reconcile(9_655L, 4_655L) as CampusReconcile.Outcome.PendingEntry
        assertEquals(-5_000L, expense.diffCents); assertEquals(TxType.EXPENSE, expense.type)
    }

    /** 差额为零视为已平账；超 200 元一分（正负皆然）拒绝自动归类并带提示。 */
    @Test fun testReconcileBalancedAndAboveThreshold() {
        assertTrue(reconcile(9_655L, 9_655L) == CampusReconcile.Outcome.Balanced)
        val s = reconcile(9_655L, 29_656L) as CampusReconcile.Outcome.RequiresManualSplit
        assertEquals(20_001L, s.diffCents); assertEquals("NEU_CAMPUS", s.accountKey); assertTrue(s.hint.isNotBlank())
        assertEquals(-21_000L, (reconcile(30_000L, 9_000L) as CampusReconcile.Outcome.RequiresManualSplit).diffCents)
    }
}
