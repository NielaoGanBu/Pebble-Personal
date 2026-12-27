package com.quietledger.app.feature.capture.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 20 观察项 6 的关键回归：无障碍服务**必须能读到 WebView 里的文案**。
 *
 * 真机实测（测试设备 / Android 17 / 智慧东大 v3.1.8）：校园卡页是 Flutter +
 * `flutter_inappwebview` 里的 H5。不配 `flagIncludeNotImportantViews` 时
 * `rootInActiveWindow` 只能读到 WebView 外壳，巡检永远停在 NAVIGATING_TO_ENTRY。
 *
 * 这条用例锁的是「config 里的 flag 不能被顺手删掉」——它一旦丢失，功能会静默退化，
 * 单测不覆盖就只能靠真机才发现。
 */
class AccessibilityConfigTest {

    private val config: String by lazy {
        // Robolectric 下 res/xml 也可读，但这里直接读工程文件，避免依赖资源编译产物。
        val candidates = listOf(
            "src/main/res/xml/accessibility_service_config.xml",
            "app/src/main/res/xml/accessibility_service_config.xml",
        )
        candidates.map { java.io.File(it) }.firstOrNull { it.exists() }
            ?.readText(Charsets.UTF_8)
            ?: error("找不到 accessibility_service_config.xml")
    }

    @Test fun testIncludeNotImportantViewsIsEnabled() {
        assertTrue(
            "WebView 内部节点要靠 flagIncludeNotImportantViews 才可见，丢失会导致巡检静默失效",
            config.contains("flagIncludeNotImportantViews"),
        )
    }

    @Test fun testRequiredFlagsAndCapabilities() {
        assertTrue("需要窗口内容读取能力", config.contains("android:canRetrieveWindowContent=\"true\""))
        assertTrue("节点不可点时要靠手势回退", config.contains("android:canPerformGestures=\"true\""))
        assertTrue("护栏 2 要识别返回键", config.contains("canRequestFilterKeyEvents"))
        assertTrue("要拿到 WebView 所在窗口", config.contains("flagRetrieveInteractiveWindows"))
    }

    @Test fun testPackageNamesNarrowedToCampus() {
        // 服务 B 精确收窄到智慧东大单包，避免日常刷视频、输入法弹窗唤醒服务耗电。
        val withoutComments = config.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        assertTrue(
            "配置必须收窄到智慧东大包名 com.sunyt.testdemo",
            withoutComments.contains("android:packageNames=\"com.sunyt.testdemo\""),
        )
    }

    @Test fun testSubscribesWindowContentAndScroll() {
        assertTrue(config.contains("typeWindowStateChanged"))
        assertTrue(config.contains("typeWindowContentChanged"))
        assertTrue(config.contains("typeViewScrolled"))
        assertEquals(
            "不订阅通知事件（通知走 NotificationListenerService，互不越界）",
            false, config.contains("typeNotificationStateChanged"),
        )
    }
}
