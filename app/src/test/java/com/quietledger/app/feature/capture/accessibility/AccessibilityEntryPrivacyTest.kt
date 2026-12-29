package com.quietledger.app.feature.capture.accessibility

import android.accessibilityservice.AccessibilityService
import android.app.Application
import android.graphics.Rect
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.quietledger.app.core.engine.notify.PackageWhitelist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@Suppress("DEPRECATION")
class AccessibilityEntryPrivacyTest {
    class TestService : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }

    private fun window(id: Int, focused: Boolean = true) = AccessibilityWindowInfo.obtain().also {
        shadowOf(it).apply {
            setId(id)
            setType(AccessibilityWindowInfo.TYPE_APPLICATION)
            setActive(focused)
            setFocused(focused)
        }
    }

    private fun node(label: String, pkg: String = PackageWhitelist.WECHAT) = AccessibilityNodeInfo.obtain().apply {
        packageName = pkg
        text = label
        isVisibleToUser = true
        setBoundsInScreen(Rect(1, 1, 80, 60))
    }

    @Test fun allLabelAndNavigationPathsSkipProtectedSubtreesButKeepSafeSiblings() {
        val controls = listOf<AccessibilityNodeInfo.() -> Unit>(
            { isPassword = true },
            { isAccessibilityDataSensitive = true },
            { isEditable = true },
            { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD },
            { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD },
            { className = "android.widget.EditText" },
            { addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT) },
            { packageName = PackageWhitelist.ALIPAY },
            { shadowOf(this).setAccessibilityWindowInfo(window(88)) },
        )
        val root = node("正常账单")
        for (protect in controls) {
            val input = node("敏感控件").apply(protect)
            val child = node("账单").apply {
                contentDescription = "敏感描述"
                isClickable = true
            }
            shadowOf(input).addChild(child)
            shadowOf(root).addChild(input)
            assertFalse(AccessibilityNodes.matchesLabel(child, PackageWhitelist.WECHAT, root.windowId, "账单"))
            assertTrue(AccessibilityNodes.collectLabels(child, 8, 80).isEmpty())
        }
        shadowOf(root).addChild(node("正常商户"))
        val expected = listOf("正常账单", "正常商户")
        assertEquals(expected, AccessibilityNodes.collectLabels(root, 8, 80))
        assertEquals(expected, AccessibilityNodes.collectVisibleLabels(root, 8, 80, 100, 100))
        assertNull(AccessibilityNodes.findNodeByLabel(root, listOf("敏感描述"), true, 8))
        assertNull(AccessibilityNodes.findBestNavNode(root, listOf("账单"), 100, 100))
        assertTrue(AccessibilityNodes.collectLabels(node("无关", "example.other"), 8, 80).isEmpty())
    }

    @Test fun authenticationStopsDetailScansAndDiscardsPreviousBankTargets() {
        val controller = Robolectric.buildService(TestService::class.java).create()
        try {
            val service = controller.get()
            val bank = window(17)
            val root = node("交易查询", PackageWhitelist.CMB)
            shadowOf(root).setAccessibilityWindowInfo(bank)
            shadowOf(service).setWindows(listOf(bank))
            shadowOf(service).setRootInActiveWindow(root)
            val driver = CmbNodeDriver(service)
            val previous = driver.read()
            assertEquals(listOf("交易查询"), previous.texts)
            val sensitive = node("验证", PackageWhitelist.CMB).apply { isAccessibilityDataSensitive = true }
            shadowOf(sensitive).setAccessibilityWindowInfo(bank)
            shadowOf(root).addChild(sensitive)
            shadowOf(service).setRootInActiveWindow(root)
            val page = driver.read()
            assertTrue(page.login)
            assertTrue(page.nodes.isEmpty())
            assertFalse(driver.back(previous))
            val alipay = node("账单", PackageWhitelist.ALIPAY)
            shadowOf(alipay).addChild(node("验证", PackageWhitelist.ALIPAY).apply { isPassword = true })
            val seen = mutableListOf<String?>()
            val status = AccessibilityNodes.scan(alipay, PackageWhitelist.ALIPAY, 50, 2500, stopOnAuth = true) {
                seen += it.text
                true
            }
            assertEquals(AccessibilityNodes.Scan.AUTH, status)
            assertEquals(listOf("账单"), seen)
        } finally {
            controller.destroy()
        }
    }

    @Test fun retryOnlyReadsTheSameFocusedApplicationWindowAndExpectedPackage() {
        val controller = Robolectric.buildService(TestService::class.java).create()
        try {
            val service = controller.get()
            val current = window(7)
            val background = window(8, focused = false)
            fun attach(label: String, win: AccessibilityWindowInfo, pkg: String = PackageWhitelist.WECHAT) =
                node(label, pkg).also { shadowOf(it).setAccessibilityWindowInfo(win) }
            val root = attach("", current)
            fun labels() = AccessibilityNodes.collectLabelsWithWindowFallback(service, root, 10, 50, PackageWhitelist.WECHAT)
            shadowOf(background).setRoot(attach("后台", background))
            shadowOf(current).setRoot(attach("错误包", current, PackageWhitelist.ALIPAY))
            shadowOf(service).setWindows(listOf(background, current))
            assertTrue(labels().isEmpty())
            shadowOf(current).setRoot(attach("正常账单", current))
            shadowOf(service).setWindows(listOf(background, current))
            assertEquals(listOf("正常账单"), labels())
            root.text = "过期页面"
            shadowOf(service).setWindows(listOf(current, window(9)))
            assertTrue(labels().isEmpty())
            shadowOf(service).setWindows(listOf(window(9)))
            assertTrue(labels().isEmpty())
        } finally {
            controller.destroy()
        }
    }
}
