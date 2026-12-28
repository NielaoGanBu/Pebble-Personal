package com.quietledger.app

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 根返回键行为（AppRoot.resolveRootBackAction）边界测试。
 * 这套逻辑是本次改动新加的，此前没有任何测试覆盖。
 */
class RootBackActionTest {

    @Test
    fun secondaryPagesWinOverTabBack() {
        assertEquals(
            MainBackAction.CloseCapturePermissions,
            resolveRootBackAction(
                showCapturePermissions = true,
                showMerchantMemory = true,
                currentTab = AppTab.LEDGER,
                lastHomeBackAtMs = 0L,
                nowMs = 1_000L,
            ),
        )
        assertEquals(
            MainBackAction.CloseMerchantMemory,
            resolveRootBackAction(
                showCapturePermissions = false,
                showMerchantMemory = true,
                currentTab = AppTab.LEDGER,
                lastHomeBackAtMs = 0L,
                nowMs = 1_000L,
            ),
        )
    }

    @Test
    fun nonHomeTabGoesBackToHome() {
        assertEquals(
            MainBackAction.BackToHome,
            resolveRootBackAction(
                showCapturePermissions = false,
                showMerchantMemory = false,
                currentTab = AppTab.LEDGER,
                lastHomeBackAtMs = 0L,
                nowMs = 1_000L,
            ),
        )
    }

    @Test
    fun homeFirstPressPromptsExitAgain() {
        assertEquals(
            MainBackAction.PromptExitAgain(1_000L),
            resolveRootBackAction(
                showCapturePermissions = false,
                showMerchantMemory = false,
                currentTab = AppTab.HOME,
                lastHomeBackAtMs = 0L,
                nowMs = 1_000L,
            ),
        )
    }

    @Test
    fun homeSecondPressWithinWindowExits() {
        assertEquals(
            MainBackAction.ExitApp,
            resolveRootBackAction(
                showCapturePermissions = false,
                showMerchantMemory = false,
                currentTab = AppTab.HOME,
                lastHomeBackAtMs = 1_000L,
                nowMs = 2_000L,
            ),
        )
        // 边界：正好 2000ms 仍算「两次内」（in 0L..2000L）
        assertEquals(
            MainBackAction.ExitApp,
            resolveRootBackAction(
                showCapturePermissions = false,
                showMerchantMemory = false,
                currentTab = AppTab.HOME,
                lastHomeBackAtMs = 1_000L,
                nowMs = 3_000L,
            ),
        )
    }

    @Test
    fun homeSecondPressOutsideWindowPromptsAgain() {
        assertEquals(
            MainBackAction.PromptExitAgain(3_001L),
            resolveRootBackAction(
                showCapturePermissions = false,
                showMerchantMemory = false,
                currentTab = AppTab.HOME,
                lastHomeBackAtMs = 1_000L,
                nowMs = 3_001L,
            ),
        )
    }

    @Test
    fun negativeElapsedIsNotTreatedAsExit() {
        // 时钟回拨（now < last）不应误触发退出：(now-last) in 0..2000 为 false
        assertEquals(
            MainBackAction.PromptExitAgain(500L),
            resolveRootBackAction(
                showCapturePermissions = false,
                showMerchantMemory = false,
                currentTab = AppTab.HOME,
                lastHomeBackAtMs = 1_000L,
                nowMs = 500L,
            ),
        )
    }
}
