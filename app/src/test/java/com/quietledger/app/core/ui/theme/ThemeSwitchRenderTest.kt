package com.quietledger.app.core.ui.theme

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.quietledger.app.core.ui.ComposeFrames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 真实渲染：证明「换档 → 整个 App 换色」这条链真的生效，而不只是纯函数算得对。
 *
 * 做法与 `HomeSpecTest` 一致：Robolectric 起一个 Compose 宿主，把
 * [ThemePreference.isDark] 的结果喂给 `QuietLedgerTheme(darkTheme = …)`，再读回
 * `QuietLedgerTheme.isDark`（即 `LocalQuietLedgerDark`）与语义色板，确认两者一起变。
 * `night` 限定符用于模拟「系统处于深色」，这是「跟随系统」档唯一的外部输入。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThemeSwitchRenderTest {
    @get:Rule val frames = ComposeFrames()

    private data class Rendered(val isDark: Boolean, val bgGrouped: Color)

    /** 渲染一次主题，返回 App 里真正被消费的两个值：是否深色 + 分组背景色。 */
    private fun render(mode: ThemeMode, systemDarkOverride: Boolean? = null): Rendered {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var out = Rendered(false, Color.Unspecified)
        activity.setContent {
            // 真实代码里这个系统值来自 isSystemInDarkTheme()；需要固定它时用 override 覆盖。
            val systemDark = systemDarkOverride ?: isSystemInDarkTheme()
            QuietLedgerTheme(darkTheme = ThemePreference.isDark(mode, systemDark)) {
                out = Rendered(QuietLedgerTheme.isDark, QuietLedgerTheme.colors.bgGrouped)
            }
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        return out
    }

    private fun argb(c: Color): Long = c.toArgb().toLong() and 0xFFFFFFFFL

    @Test
    fun testDarkModeRendersDarkPaletteEvenWhenSystemIsLight() {
        assertTrue("选深色时即使系统是浅色也必须深色",
            render(ThemeMode.DARK, systemDarkOverride = false).isDark)
    }

    @Test
    fun testLightModeRendersLightPaletteEvenWhenSystemIsDark() {
        assertFalse("选浅色时即使系统是深色也必须浅色",
            render(ThemeMode.LIGHT, systemDarkOverride = true).isDark)
    }

    @Test
    fun testSystemModeFollowsSystemInBothDirections() {
        assertTrue("跟随系统 + 系统深色", render(ThemeMode.SYSTEM, systemDarkOverride = true).isDark)
        assertFalse("跟随系统 + 系统浅色", render(ThemeMode.SYSTEM, systemDarkOverride = false).isDark)
    }

    /** 用 `night` 限定符模拟真实系统深色：这是「跟随系统」在真机上的输入来源。 */
    @Test
    @Config(sdk = [34], qualifiers = "night")
    fun testSystemModeOnRealNightQualifierIsDark() {
        assertTrue("night 限定符下 isSystemInDarkTheme() 应为 true", render(ThemeMode.SYSTEM).isDark)
        // 同一 night 环境下选「浅色」，必须压过系统。
        assertFalse("night 限定符下选浅色仍须浅色", render(ThemeMode.LIGHT).isDark)
    }

    /** 语义色板必须跟着换：深色 bgGrouped 是纯黑，浅色是 #F2F2F7，两者不能相同。 */
    @Test
    fun testPaletteSwitchesWithMode() {
        val dark = render(ThemeMode.DARK, systemDarkOverride = false).bgGrouped
        val light = render(ThemeMode.LIGHT, systemDarkOverride = true).bgGrouped
        assertNotEquals("深色与浅色的 bgGrouped 必须不同", argb(dark), argb(light))
        assertEquals("深色底取令牌 dark.bgGrouped", ColorTokens.dark.getValue("bgGrouped"), argb(dark))
        assertEquals("浅色底取令牌 light.bgGrouped", ColorTokens.light.getValue("bgGrouped"), argb(light))
    }

    /**
     * 进程内切换档位：同一棵 Compose 树里改状态，必须在不重建 Activity 的情况下换色。
     * 这条对应验收标准里的「切换后整个 App 立刻变色，不重启 Activity」。
     */
    @Test
    fun testSwitchingModeRecomposesWithoutRecreatingActivity() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var mode by mutableStateOf(ThemeMode.LIGHT)
        val seen = mutableListOf<Boolean>()
        activity.setContent {
            QuietLedgerTheme(darkTheme = ThemePreference.isDark(mode, systemDark = false)) {
                seen += QuietLedgerTheme.isDark
            }
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("首帧应为浅色", listOf(false), seen.distinct())

        mode = ThemeMode.DARK
        // 提交状态变化并推进测试时钟，让 Compose 完成下一帧后再读颜色。
        frames.advance(activity.window.decorView)
        assertTrue("改档后须重组成深色", seen.last())
        assertFalse("切换过程不得结束 Activity", activity.isFinishing)
    }

    @Test
    fun testMaterialColorSchemeOverridesPurpleDefaultsInLightAndDark() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var lightScheme: androidx.compose.material3.ColorScheme? = null
        var darkScheme: androidx.compose.material3.ColorScheme? = null
        activity.setContent {
            QuietLedgerTheme(darkTheme = false) {
                lightScheme = androidx.compose.material3.MaterialTheme.colorScheme
            }
            QuietLedgerTheme(darkTheme = true) {
                darkScheme = androidx.compose.material3.MaterialTheme.colorScheme
            }
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val l = lightScheme!!
        assertEquals(QuietLedgerLightColors.bgSecondary, l.surfaceContainer)
        assertEquals(QuietLedgerLightColors.bgSecondary, l.surfaceContainerHigh)
        assertEquals(QuietLedgerLightColors.bgGrouped, l.surfaceContainerLow)
        assertEquals(QuietLedgerLightColors.fill, l.surfaceContainerHighest)
        assertEquals(QuietLedgerLightColors.green.copy(alpha = 0.12f), l.secondaryContainer)

        val d = darkScheme!!
        assertEquals(QuietLedgerDarkColors.bgSecondary, d.surfaceContainer)
        assertEquals(QuietLedgerDarkColors.bgSecondary, d.surfaceContainerHigh)
        assertEquals(QuietLedgerDarkColors.bgGrouped, d.surfaceContainerLow)
        assertEquals(QuietLedgerDarkColors.fill, d.surfaceContainerHighest)
        assertEquals(QuietLedgerDarkColors.green.copy(alpha = 0.12f), d.secondaryContainer)
    }
}
