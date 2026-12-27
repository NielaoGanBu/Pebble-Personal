package com.quietledger.app.feature.capture.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 服务 A（微信 / 支付宝 / 招行采集 `SelectToSpeakService`）的配置回归。
 */
class PaymentAccessibilityConfigTest {

    private val config: String by lazy {
        val candidates = listOf(
            "src/main/res/xml/accessibility_wechat_bill_config.xml",
            "app/src/main/res/xml/accessibility_wechat_bill_config.xml",
        )
        candidates.map { java.io.File(it) }.firstOrNull { it.exists() }
            ?.readText(Charsets.UTF_8)
            ?: error("找不到 accessibility_wechat_bill_config.xml")
    }

    private val withoutComments: String
        get() = config.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

    @Test fun bankSyncHasNoScreenCapturePermissionOrImageEngine() {
        assertFalse(withoutComments.contains("canTakeScreenshot"))
        val path = "com/quietledger/app/feature/capture/accessibility"
        listOf("com/google/android/accessibility/selecttospeak/SelectToSpeakService.kt",
            "$path/WalletSyncCoordinator.kt", "$path/CmbNodeDriver.kt", "$path/CmbAccessibilityPatrol.kt").forEach {
            val code = mainSource(it)
            assertFalse(it, code.contains("takeScreenshot") || code.contains("engine.ocr") || code.contains("MediaProjection"))
        }
    }

    @Test fun testPackageNamesNarrowedToThreeCaptureApps() {
        assertTrue("必须包含微信", withoutComments.contains("com.tencent.mm"))
        assertTrue("必须包含支付宝", withoutComments.contains("com.eg.android.AlipayGphone"))
        assertFalse("已移除云闪付包名", withoutComments.contains("com.unionpay"))
        assertTrue("必须包含招商银行（交易查询）", withoutComments.contains("cmb.pb"))
        assertTrue("使用 packageNames 属性", withoutComments.contains("android:packageNames="))
        assertFalse("不应包含智慧东大", withoutComments.contains("com.sunyt.testdemo"))
    }


    /** 读主源码（兼容从项目根或 app 模块目录运行单测）。 */
    private fun mainSource(relative: String): String =
        listOf("src/main/java/$relative", "app/src/main/java/$relative")
            .map { java.io.File(it) }.firstOrNull { it.exists() }
            ?.readText(Charsets.UTF_8)
            ?: error("找不到 $relative")

    private val clickApis = listOf("dispatchGesture", "performAction", "RpaGesture")

    /**
     * 旧断言只在整份 XML（含注释）里找 `canPerformGestures="false"`，实际只命中了过时注释、真实属性早已是 `true`，属于假通过。
     * 现状：服务 A 需要手势给微信钱包导航与招行 交易查询用，所以护栏改为「支付宝处理器源码里不出现任何点击/手势 API」。
     */
    @Test fun testGestureOnlyForWeChatAndCmb_alipayStaysReadOnly() {
        assertTrue("微信导航与招行 交易查询依赖手势能力", withoutComments.contains("android:canPerformGestures=\"true\""))
        val handlers = mainSource("com/quietledger/app/feature/capture/accessibility/PaymentAccessibilityHandlers.kt")
        val start = handlers.indexOf("class AlipayAccessibilityHandler")
        val end = handlers.indexOf("class CmbAccessibilityHandler")
        assertTrue("无法定界支付宝处理器", start >= 0 && end > start)
        val readOnlyPart = handlers.substring(start, end)
        clickApis.forEach { api ->
            assertFalse("支付宝处理器不得调用 $api（主动点击触发风控）", readOnlyPart.contains(api))
        }
        val src = mainSource("com/quietledger/app/feature/capture/accessibility/AlipayBillWriter.kt")
        clickApis.forEach { api -> assertFalse("AlipayBillWriter.kt 不得调用 $api", src.contains(api)) }
    }

    @Test fun testIncludeNotImportantViewsStillRequired() {
        assertTrue(
            "微信/支付宝/云闪付账单与支付页均依赖 flagIncludeNotImportantViews",
            config.contains("flagIncludeNotImportantViews"),
        )
    }

    @Test fun testSubscribesWindowContentAndScrollEvents() {
        assertTrue(config.contains("typeWindowContentChanged"))
        assertTrue(config.contains("typeWindowStateChanged"))
        assertTrue(config.contains("typeViewScrolled"))
    }
}
