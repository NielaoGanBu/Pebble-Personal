package com.quietledger.app.feature.capture.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.quietledger.app.core.engine.notify.PackageWhitelist
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 模拟系统仍返回旧招行节点，但实际焦点已经切到验证弹窗的时序。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@Suppress("DEPRECATION")
class CmbNodeDriverTest {
    class TestService : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }

    private lateinit var service: TestService
    private lateinit var root: AccessibilityNodeInfo
    private lateinit var bank: AccessibilityWindowInfo
    private lateinit var driver: CmbNodeDriver

    private fun window(id: Int, type: Int) = AccessibilityWindowInfo.obtain().also {
        shadowOf(it).apply {
            setId(id)
            setType(type)
            setFocused(true)
            setActive(true)
        }
    }

    @Before fun setUp() {
        service = Robolectric.buildService(TestService::class.java).create().get()
        bank = window(1, AccessibilityWindowInfo.TYPE_APPLICATION)
        root = AccessibilityNodeInfo.obtain().apply {
            packageName = PackageWhitelist.CMB
            text = "交易查询"
            isVisibleToUser = true
            setBoundsInScreen(Rect(0, 0, 120, 100))
        }
        shadowOf(root).setAccessibilityWindowInfo(bank)
        shadowOf(service).apply {
            setRootInActiveWindow(root)
            setWindows(listOf(bank))
            setCanDispatchGestures(true)
        }
        driver = CmbNodeDriver(service)
    }

    private fun event(name: String) {
        driver.observe(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = PackageWhitelist.CMB
            className = name
        })
    }

    private fun blocked(previous: CmbScreen) {
        assertFalse(driver.click(previous, 0))
        assertFalse(driver.scroll(previous, true))
        assertFalse(driver.back(previous))
        assertFalse(driver.refresh(previous))
        assertTrue(shadowOf(service).globalActionsPerformed.isEmpty())
        assertTrue(shadowOf(service).gesturesDispatched.isEmpty())
        assertTrue(shadowOf(root).performedActions.isEmpty())
    }

    @Test fun systemDialogTakingFocusBlocksEvenTheAlreadyLocatedTarget() {
        val previous = driver.read()
        assertEquals(listOf("交易查询"), previous.texts)
        val prompt = window(2, AccessibilityWindowInfo.TYPE_SYSTEM)
        shadowOf(service).setWindows(listOf(prompt, bank))
        blocked(previous)
        shadowOf(service).setWindows(listOf(bank))
        blocked(previous)
        shadowOf(service).setWindows(listOf(prompt))
        val pending = driver.read()
        assertTrue(pending.login && pending.nodes.isEmpty())
        shadowOf(service).setWindows(listOf(bank))
        val fresh = driver.read()
        assertEquals(previous.texts, fresh.texts)
        assertTrue(driver.back(fresh))
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), shadowOf(service).globalActionsPerformed)
    }

    @Test fun loginWindowDoesNotExposeBehindItOrReplayOldActionsAfterReturning() {
        val previous = driver.read()
        assertFalse(previous.login)
        event("cmb.pb.PBLoginActivity")
        blocked(previous)
        event("android.widget.FrameLayout")
        assertTrue(driver.read().login)
        event("cmb.pb.PBWebContainerActivity")
        blocked(previous)
        assertEquals(previous.texts, driver.read().texts)
    }

    @Test fun securityWarningAlwaysWinsEvenWhileAuthenticating() {
        val previous = driver.read()
        event("cmb.pb.PBLoginActivity")
        event("cmb.pb.ScreenShareWaringActivity")
        event("cmb.pb.PBMainActivity")
        assertEquals(CmbScreen.Block.SECURITY, driver.read().block)
        blocked(previous)
    }

    @Test fun passwordControlIsNotExposedAsAnEmptyOrdinaryPage() {
        root.isPassword = true
        shadowOf(service).setRootInActiveWindow(root)
        val page = driver.read()
        assertTrue(page.login)
        assertTrue(page.nodes.isEmpty())
        blocked(page)
    }
}
