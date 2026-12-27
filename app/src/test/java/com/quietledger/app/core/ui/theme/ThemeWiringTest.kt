package com.quietledger.app.core.ui.theme

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫：钉死「齿轮假按钮」这个缺陷不再复发。
 *
 * 原缺陷是首页齿轮图标的无障碍文案写着「切换外观」，回调却和头像按钮完全一样（跳「我的」页），
 * 于是按钮承诺了一个动作、实际什么也没做。纯函数测试证明不了「有没有接上」，
 * 所以这里直接扫源码，盯住三处接线：
 * 1. 首页齿轮按钮必须绑到 `onOpenTheme`，不能又退回 `onOpenSettings`；
 * 2. `MainActivity` 必须把档位换算结果真正传给 `QuietLedgerTheme(darkTheme = …)`；
 * 3. `AppRoot` 必须把档位与切换回调透传进 `HomeContent`。
 */
class ThemeWiringTest {

    private val root: File by lazy { locateRoot() }

    private fun locateRoot(): File {
        var dir: File? = File("").absoluteFile
        repeat(6) {
            if (dir != null && File(dir, "app/src/main/java/com/quietledger/app/AppRoot.kt").isFile) return dir
            dir = dir?.parentFile
        }
        throw AssertionError("未找到项目根：${File("").absolutePath}")
    }

    private fun source(relative: String): String = File(root, relative).readText()

    private val homeScreen by lazy { source("app/src/main/java/com/quietledger/app/feature/ledger/home/HomeScreen.kt") }
    private val mainActivity by lazy { source("app/src/main/java/com/quietledger/app/MainActivity.kt") }
    private val appRoot by lazy { source("app/src/main/java/com/quietledger/app/AppRoot.kt") }

    @Test
    fun testGearButtonOpensThemeSheetInsteadOfSettings() {
        // 齿轮按钮的无障碍文案仍是「切换外观」（既有 HomeSpecTest 也钉了 R.string.head_theme）。
        assertTrue("齿轮按钮仍须使用「切换外观」文案", homeScreen.contains("R.string.head_theme"))
        // 关键回归位：它绑定的必须是 onOpenTheme，而不是和头像按钮一样的 onOpenSettings。
        assertTrue(
            "齿轮按钮必须绑到 onOpenTheme",
            Regex("""HeadIconButton\(Icons\.Filled\.Settings,\s*stringResource\(R\.string\.head_theme\),\s*onOpenTheme\)""")
                .containsMatchIn(homeScreen),
        )
        assertFalse(
            "齿轮按钮不得再退回 onOpenSettings（那正是「假按钮」的原样）",
            Regex("""HeadIconButton\(Icons\.Filled\.Settings,\s*stringResource\(R\.string\.head_theme\),\s*onOpenSettings\)""")
                .containsMatchIn(homeScreen),
        )
        // 右上角已移除冗余「我的」头像按钮（由底部 TabBar 承接）。
        assertFalse(
            "首页右上角不得再渲染「我的」人像按钮",
            homeScreen.contains("Icons.Filled.Person"),
        )
    }

    @Test
    fun testHomeContentAcceptsThemeModeAndSelectionCallback() {
        assertTrue("首页须接收当前档位", homeScreen.contains("themeMode: ThemeMode = ThemePreference.DEFAULT"))
        assertTrue("首页须接收切换回调", homeScreen.contains("onSelectThemeMode: ((ThemeMode) -> Unit)? = null"))
        assertTrue("首页须真的打开内嵌外观与预算的双卡片设置弹层", homeScreen.contains("HomeSettingsSheet("))
        // 弹层弹开时把当前档位传进去，选中态才有依据。
        assertTrue("弹层须收到当前档位", homeScreen.contains("currentTheme = themeMode"))
    }

    @Test
    fun testActivityPassesDarkDecisionIntoTheme() {
        // 「档位 → 是否深色」只能经 ThemePreference.isDark，不许在 Activity/Composable 里重写 when。
        assertTrue("必须用 ThemePreference.isDark 换算", mainActivity.contains("ThemePreference.isDark("))
        assertTrue("必须把换算结果传给主题", mainActivity.contains("QuietLedgerTheme(darkTheme = darkTheme)"))
        assertTrue("系统深色只能在 SYSTEM 档参与判定", mainActivity.contains("isSystemInDarkTheme()"))
        assertTrue("档位须从持久化层读初值", mainActivity.contains("ThemeModeStore.read("))
        assertTrue("切换后须写盘", mainActivity.contains("ThemeModeStore.write("))
        // 切换只改 Compose 状态，绝不重建 Activity。
        assertFalse("切换外观不得重启 Activity", mainActivity.contains("recreate()"))
    }

    @Test
    fun testAppRootForwardsThemeModeIntoHome() {
        assertTrue("AppRoot 须接收档位入参", appRoot.contains("themeMode: ThemeMode"))
        assertTrue("AppRoot 须接收切换回调", appRoot.contains("onSelectThemeMode: (ThemeMode) -> Unit"))
        assertTrue("AppRoot 须把档位透传给首页", appRoot.contains("themeMode = themeMode"))
        assertTrue("AppRoot 须把回调透传给首页", appRoot.contains("onSelectThemeMode = onSelectThemeMode"))
    }

    @Test
    fun testThemeSheetOffersThreeModesWithSelectionMarker() {
        val sheet = source("app/src/main/java/com/quietledger/app/core/ui/theme/ThemeModeSheet.kt")
        // 遍历 ThemePreference.all 而不是手写三行，避免以后加档位时弹层漏掉。
        assertTrue("弹层须遍历全部档位", sheet.contains("ThemePreference.all.forEach"))
        assertTrue("选中行须有可读的「当前」标识", sheet.contains("\"当前\""))
        assertTrue("选中行须有勾选图标（不只靠颜色）", sheet.contains("Icons.Filled.Check"))
        assertTrue("整行须 48dp 热区", sheet.contains("heightIn(min = Dimens.touchTargetMin)"))
        // 判定逻辑不许写进 Composable。
        assertFalse("文案不得在弹层里硬编码系统深色判断", sheet.contains("isSystemInDarkTheme"))
    }

    @Test
    fun testThemePackageKeepsDecisionOutOfComposables() {
        // ThemePreference 必须是纯函数（不 import Context / Compose），才能被纯 JVM 单测直接跑。
        val preference = source("app/src/main/java/com/quietledger/app/core/ui/theme/ThemePreference.kt")
        assertFalse("ThemePreference 不得依赖 Android Context", preference.contains("import android."))
        assertFalse("ThemePreference 不得依赖 Compose", preference.contains("import androidx.compose"))
    }
}
