package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.feature.capture.ecard.CampusEcardSyncCoordinator.SyncOutcome
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.feature.ledger.home.HomePresenter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.ZoneId

class WalletSyncCoordinatorTest {

    @Test
    fun testSequentialRunnerExecutesFourInStrictOrderAndIsolatesFailures() = runBlocking {
        val log = mutableListOf<String>()
        val results = WalletSyncCoordinator.syncAllSequential(
            pauseBetweenStepsMs = 0L,
            onStepStart = { target, idx, total -> log += "start:$idx/$total:${target.name}" },
        ) { target ->
            log += "run:${target.name}"
            if (target == WalletSyncTarget.WECHAT) error("simulated disconnect")
            WalletSyncCoordinator.StepResult(
                target = target,
                started = true,
                inserted = if (target == WalletSyncTarget.CAMPUS) 3 else 1,
                summary = "${target.label}：完成",
            )
        }
        assertEquals(
            listOf(
                "start:1/4:CAMPUS", "run:CAMPUS",
                "start:2/4:WECHAT", "run:WECHAT",
                "start:3/4:ALIPAY", "run:ALIPAY",
                "start:4/4:BANK_CARD", "run:BANK_CARD",
            ),
            log,
        )
        assertEquals(4, results.size)
        assertTrue(results[1].summary.contains("异常"))
        val summary = WalletSyncCoordinator.summarizeAll(results)
        assertTrue(summary.contains("新增 5 笔"))
    }

    @Test fun enabledSubsetsAreOrderedAndNonCmbCardsNeverLaunchCmb() {
        val bank = AccountEntity(name = "储蓄卡", type = AccountType.BANK_CARD, kind = AccountKind.ASSET,
            accountKey = "BANK_5012", bankName = "平安银行")
        val cmb = bank.copy(accountKey = "BANK_4601", bankName = "招商银行")
        val accounts = listOf(
            bank.copy(type = AccountType.CAMPUS_CARD, accountKey = "NEU_CAMPUS"),
            bank.copy(type = AccountType.WECHAT_BALANCE, accountKey = "WECHAT_BALANCE"),
            bank.copy(type = AccountType.ALIPAY_BALANCE, accountKey = "ALIPAY_BALANCE"), cmb)
        val order = listOf(WalletSyncTarget.CAMPUS, WalletSyncTarget.WECHAT, WalletSyncTarget.ALIPAY, WalletSyncTarget.BANK_CARD)
        for (mask in 0..15) {
            val enabled = accounts.mapIndexed { idx, a -> a.copy(isEnabled = mask and (1 shl idx) != 0) }
            val expected = order.filterIndexed { idx, _ -> enabled[idx].isEnabled }
            assertEquals(expected, WalletSyncCoordinator.enabledTargets(enabled.reversed() + bank))
        }
        assertEquals(listOf(WalletSyncTarget.BANK_CARD),
            WalletSyncCoordinator.enabledTargets(listOf(cmb, bank.copy(accountKey = "CMB_4602", bankName = null))))
        assertEquals(120_000L, WalletSyncCoordinator.batchTimeout(WalletSyncTarget.BANK_CARD))
        assertEquals(32_000L, WalletSyncCoordinator.batchTimeout(WalletSyncTarget.ALIPAY))
        assertEquals("当前没有开启可同步的钱包", WalletSyncCoordinator.summarizeAll(emptyList()))
    }

    @Test fun campusOutcomesOnlyReportWebVpnStatus() {
        for ((outcome, message) in listOf(SyncOutcome.NoCookie to "尚未绑定", SyncOutcome.AuthExpired to "过期",
            SyncOutcome.InvalidCredentials("error") to "登录失败", SyncOutcome.NetworkError("timeout") to "网络请求失败")) {
            val result = WalletSyncCoordinator.campusResult(outcome)
            assertTrue(!result.started && result.summary.startsWith("校园卡") && result.summary.contains(message))
            assertEquals(outcome !is SyncOutcome.NetworkError, result.needsCampusLogin)
        }
        val ok = WalletSyncCoordinator.campusResult(SyncOutcome.Success(3, 2, 1, null))
        assertTrue(ok.started && ok.inserted == 2 && ok.summary == "校园卡：新增 2 笔")
    }

    @Test
    fun testHomePresenterEquipsAllFourAssetWalletsWithSyncTargets() {
        val accounts = listOf(
            Account(1L, "招商银行卡", AccountType.BANK_CARD, AccountKind.ASSET, "CMB_4601", "招商银行", "4601", null),
            Account(7L, "平安银行[5012]", AccountType.BANK_CARD, AccountKind.ASSET, "BANK_5012", "平安银行", "5012", null),
            Account(2L, "微信零钱", AccountType.WECHAT_BALANCE, AccountKind.ASSET, "WECHAT_BALANCE", balanceCents = null),
            Account(3L, "支付宝余额", AccountType.ALIPAY_BALANCE, AccountKind.ASSET, "ALIPAY_BALANCE", balanceCents = null),
            Account(4L, "智慧东大校园卡", AccountType.CAMPUS_CARD, AccountKind.ASSET, "NEU_CAMPUS", balanceCents = null),
            Account(5L, "支付宝花呗", AccountType.ALIPAY_HUABEI, AccountKind.LIABILITY, "ALIPAY_HUABEI", isEnabled = true),
        )
        val state = HomePresenter.present(accounts, emptyMap(), emptyList(), null, 1_795_850_000_000L, ZoneId.of("Asia/Shanghai"))
        assertEquals(5, state.wallets.size)
        assertEquals(
            listOf(WalletSyncTarget.BANK_CARD, WalletSyncTarget.WECHAT, WalletSyncTarget.ALIPAY, WalletSyncTarget.CAMPUS, null),
            state.wallets.map { it.syncTarget },
        )
        assertEquals("校园卡", state.wallets.single { it.isCampus }.name)
        assertNull(state.bankCards.single { it.accountId == 7L }.syncTarget)
        for (banks in listOf(listOf(accounts[1]), listOf(accounts[1], accounts[1].copy(id = 8)))) {
            val other = HomePresenter.present(banks, emptyMap(), emptyList(), null, 1_795_850_000_000L)
            assertTrue(other.wallets.all { it.syncTarget == null })
        }
        assertTrue(state.wallets.last().isSavingsFund)
        assertEquals("仅 CAMPUS_CARD 保持 isCampus=true 以兼容现有规格", 1, state.wallets.count { it.isCampus })
        assertNull("负债卡不挂同步巡检目标", state.liability?.syncTarget)
    }

    @Test
    fun testWeChatBalanceMismatchEvaluationAndPendingResumeToast() {
        val wechatEntity = com.quietledger.app.core.database.entity.AccountEntity(
            id = 2L,
            name = "微信零钱",
            type = AccountType.WECHAT_BALANCE,
            kind = AccountKind.ASSET,
            accountKey = "WECHAT_BALANCE",
            balanceCents = 3_500L,
        )
        assertNull(com.quietledger.app.feature.ledger.home.HomeViewModel.evaluateWeChatBalanceMismatch(wechatEntity, 3_500L))
        assertNull(com.quietledger.app.feature.ledger.home.HomeViewModel.evaluateWeChatBalanceMismatch(wechatEntity, null))

        val mismatch = com.quietledger.app.feature.ledger.home.HomeViewModel.evaluateWeChatBalanceMismatch(wechatEntity, 4_115L)!!
        assertEquals(2L, mismatch.accountId)
        assertEquals(3_500L, mismatch.recordedBalanceCents)
        assertEquals(4_115L, mismatch.observedBalanceCents)

        com.quietledger.app.feature.ledger.common.QuietToastController.dismiss()
        com.quietledger.app.feature.ledger.common.QuietToastController.showOrQueueForResume(
            isForeground = false,
            message = "已切出微信，已停止同步",
        )
        assertNull("切出后台期间暂存，不提前消耗展示时间", com.quietledger.app.feature.ledger.common.QuietToastController.current.value)

        com.quietledger.app.feature.ledger.common.QuietToastController.consumePendingOnResume()
        val resumedToast = com.quietledger.app.feature.ledger.common.QuietToastController.current.value!!
        assertEquals("已切出微信，已停止同步", resumedToast.message)
        assertEquals(com.quietledger.app.feature.ledger.common.ToastTone.WARNING, resumedToast.tone)
        com.quietledger.app.feature.ledger.common.QuietToastController.dismiss()
    }

    @Test fun alipayProgressCountsUniqueRowsAndStopsOnNoMoreContent() {
        val run = AlipayPatrol(6)
        val empty = AlipayAccessibilityHandler.PageResult()
        val page = AlipayAccessibilityHandler.PageResult(5, 5, AlipayBillWriter.Outcome(inserted = 1, skipped = 4, held = 2))
        val repeat = AlipayAccessibilityHandler.PageResult(5, 0)
        assertEquals(AlipayPatrol.Action.WAIT, run.page(empty, false))
        assertEquals(AlipayPatrol.Action.SCROLL, run.page(page, false))
        assertEquals(AlipayPatrol.Action.SCROLL, run.page(repeat, false))
        assertEquals(AlipayPatrol.Action.STOP, run.page(repeat, false))
        assertEquals("支付宝：读取 5 笔，新增 1 笔，2 笔待核对", run.report.summary())
    }

    @Test fun alipayStalledLoadingEndsWithAnExplicitWarning() {
        val p = AlipayPatrol(6)
        val rows = AlipayAccessibilityHandler.PageResult(2, 2, markers = setOf("a", "b"))
        assertEquals(AlipayPatrol.Action.SCROLL, p.page(rows, false))
        val stuck = rows.copy(fresh = 0, loading = true)
        repeat(4) { assertEquals(AlipayPatrol.Action.WAIT, p.page(stuck, false)) }
        assertEquals(AlipayPatrol.Action.STOP, p.page(stuck, false))
        assertEquals(2, p.report.read)
        assertTrue(p.report.summary().contains("加载超时"))
        assertTrue(p.report.summary().contains("仅核对"))
    }

    @Test fun alipayTimeoutPartialAndFailureNeverReportCleanZero() {
        val empty = AlipayPatrol(2)
        empty.stop("等待超时")
        assertTrue(empty.report.summary().contains("未读到账单"))
        assertFalse(empty.report.summary().contains("新增"))
        val limited = AlipayPatrol(1)
        val page = AlipayAccessibilityHandler.PageResult(2, 2)
        assertEquals(AlipayPatrol.Action.SCROLL, limited.page(page, false))
        assertEquals(AlipayPatrol.Action.STOP, limited.page(page, false))
        assertTrue(limited.report.summary().contains("上限"))
        assertTrue(limited.report.summary().contains("仅核对"))
        val failed = AlipayPatrol(3)
        assertEquals(AlipayPatrol.Action.STOP, failed.page(page.copy(outcome = AlipayBillWriter.Outcome(failed = 1)), false))
        assertTrue(failed.report.summary().contains("1 笔入账失败"))
        val end = AlipayPatrol(3)
        assertEquals(AlipayPatrol.Action.STOP, end.page(page, true))
        assertEquals("支付宝：读取 2 笔，新增 0 笔", end.report.summary())
    }
}
