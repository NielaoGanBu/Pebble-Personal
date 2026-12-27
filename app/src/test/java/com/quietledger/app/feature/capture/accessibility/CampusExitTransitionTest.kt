package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.engine.rpa.RpaConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CampusExitTransitionTest {

    @Test
    fun policy_ignoresTransientOverlays_andDetectsExitAndReentry() {
        assertTrue(CampusExitTransitionPolicy.isTransientOverlayPackage("com.android.systemui"))
        assertTrue(CampusExitTransitionPolicy.isTransientOverlayPackage("android"))
        assertTrue(CampusExitTransitionPolicy.isTransientOverlayPackage("com.sohu.inputmethod.sogou"))
        assertFalse(CampusExitTransitionPolicy.isTransientOverlayPackage("com.miui.home"))

        assertEquals(
            CampusExitTransitionPolicy.Decision.IGNORE_TRANSIENT,
            CampusExitTransitionPolicy.evaluate(RpaConfig.TARGET_PACKAGE, "com.android.systemui", isRpaRunning = false),
        )
        assertEquals(
            CampusExitTransitionPolicy.Decision.SCHEDULE_EXIT_SYNC,
            CampusExitTransitionPolicy.evaluate(RpaConfig.TARGET_PACKAGE, "com.miui.home", isRpaRunning = false),
        )
        assertEquals(
            CampusExitTransitionPolicy.Decision.CANCEL_PENDING,
            CampusExitTransitionPolicy.evaluate("com.miui.home", RpaConfig.TARGET_PACKAGE, isRpaRunning = false),
        )
        assertEquals(
            CampusExitTransitionPolicy.Decision.IGNORE_TRANSIENT,
            CampusExitTransitionPolicy.evaluate(RpaConfig.TARGET_PACKAGE, "com.miui.home", isRpaRunning = true),
        )
    }

    @Test
    fun service_schedulesOnExit_ignoresSystemUi_cancelsOnReturn_andExecutesAfterDelay() = runBlocking {
        val controller = Robolectric.buildService(CampusAccessibilityService::class.java).create()
        val service = controller.get()
        var syncCount = 0

        try {
            // 1. 打开智慧东大，再下拉系统状态栏（com.android.systemui）不应触发或覆盖前台包名
            service.handleForegroundExitTransition(RpaConfig.TARGET_PACKAGE, delayMs = 80L) { syncCount++ }
            service.handleForegroundExitTransition("com.android.systemui", delayMs = 80L) { syncCount++ }
            assertFalse(service.hasPendingExitSyncForTest())

            // 2. 切出到桌面 -> 挂起延迟同步任务；随后立刻切回智慧东大 -> 取消待执行同步
            service.handleForegroundExitTransition("com.miui.home", delayMs = 80L) { syncCount++ }
            assertTrue(service.hasPendingExitSyncForTest())
            service.handleForegroundExitTransition(RpaConfig.TARGET_PACKAGE, delayMs = 80L) { syncCount++ }
            assertFalse(service.hasPendingExitSyncForTest())

            delay(140L)
            assertEquals(0, syncCount)

            // 3. 再次从智慧东大切出并停留超过延迟窗口 -> 成功触发一次查账回调
            service.handleForegroundExitTransition("com.miui.home", delayMs = 60L) { syncCount++ }
            assertTrue(service.hasPendingExitSyncForTest())
            delay(160L)
            assertEquals(1, syncCount)
        } finally {
            controller.destroy()
        }
    }
}
