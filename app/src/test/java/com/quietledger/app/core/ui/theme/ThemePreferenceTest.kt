package com.quietledger.app.core.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 外观档位纯函数回归。
 *
 * 钉死的是首页齿轮图标的「假按钮」缺陷根因：无障碍文案是「切换外观」，却没有任何
 * 「档位 → 是否深色」的换算实现，主题只能跟着系统走。这里把三档换算、存档键名、
 * 非法值回落全部钉住，防止以后有人把判定搬回 Composable 里。
 */
class ThemePreferenceTest {

    // ---------------- 三档 → 是否深色 ----------------

    @Test
    fun testSystemModeFollowsSystemDark() {
        // 「跟随系统」是唯一会去问系统的一档：系统深 → 深，系统浅 → 浅。
        assertTrue("系统深色时跟随系统应为深色", ThemePreference.isDark(ThemeMode.SYSTEM, systemDark = true))
        assertFalse("系统浅色时跟随系统应为浅色", ThemePreference.isDark(ThemeMode.SYSTEM, systemDark = false))
    }

    @Test
    fun testLightModeIgnoresSystemDark() {
        // 用户明确选浅色后，系统切深色也不能跟着变深。
        assertFalse("固定浅色 + 系统深色", ThemePreference.isDark(ThemeMode.LIGHT, systemDark = true))
        assertFalse("固定浅色 + 系统浅色", ThemePreference.isDark(ThemeMode.LIGHT, systemDark = false))
    }

    @Test
    fun testDarkModeIgnoresSystemLight() {
        // 同理：用户明确选深色后，系统是浅色也仍然是深色。
        assertTrue("固定深色 + 系统浅色", ThemePreference.isDark(ThemeMode.DARK, systemDark = false))
        assertTrue("固定深色 + 系统深色", ThemePreference.isDark(ThemeMode.DARK, systemDark = true))
    }

    @Test
    fun testAllThreeModesExistInDisplayOrder() {
        // 弹层按这个顺序渲染：跟随系统（默认档）在最前。
        assertEquals("外观必须是三档", 3, ThemePreference.all.size)
        assertEquals(ThemeMode.SYSTEM, ThemePreference.all[0])
        assertEquals(ThemeMode.LIGHT, ThemePreference.all[1])
        assertEquals(ThemeMode.DARK, ThemePreference.all[2])
        assertEquals("默认档必须是跟随系统", ThemeMode.SYSTEM, ThemePreference.DEFAULT)
    }

    @Test
    fun testLabelsAreDistinctAndNonEmpty() {
        val labels = ThemePreference.all.map { ThemePreference.label(it) }
        assertEquals("三档文案不能重复", 3, labels.distinct().size)
        assertTrue("三档文案不能为空", labels.all { it.isNotBlank() })
        assertEquals("跟随系统", labels[0])
        assertEquals("浅色", labels[1])
        assertEquals("深色", labels[2])
    }

    // ---------------- 存档字符串 ↔ 档位 ----------------

    @Test
    fun testRoundTripIsIdentity() {
        // 写进去再读出来必须是同一个档。
        ThemePreference.all.forEach { mode ->
            assertEquals("$mode 往返不一致", mode, ThemePreference.decode(ThemePreference.encode(mode)))
        }
    }

    @Test
    fun testEncodeUsesEnumName() {
        // 存档值不做本地化：换成中文会让以后改文案时把老用户的设置读坏。
        assertEquals("SYSTEM", ThemePreference.encode(ThemeMode.SYSTEM))
        assertEquals("LIGHT", ThemePreference.encode(ThemeMode.LIGHT))
        assertEquals("DARK", ThemePreference.encode(ThemeMode.DARK))
    }

    @Test
    fun testDecodeToleratesCaseAndWhitespace() {
        assertEquals(ThemeMode.DARK, ThemePreference.decode("dark"))
        assertEquals(ThemeMode.LIGHT, ThemePreference.decode("  Light  "))
    }

    @Test
    fun testInvalidOrDefaultValuesFallBackToSystem() {
        // 非法值一律回落「跟随系统」，且绝不抛异常（否则启动时读坏一次就是整个 App 起不来）。
        listOf(null, "", "   ", "auto", "跟随系统", "DARK!", "1", "systemm", "null")
            .forEach { bad ->
                assertEquals("非法值 ${bad ?: "null"} 应回落跟随系统", ThemeMode.SYSTEM, ThemePreference.decode(bad))
            }
    }

    @Test
    fun testDecodeIsTotalForEveryInput() {
        // 穷举几个含特殊字符的串，证明解码是全函数而不是会崩的部分函数。
        val weird = listOf("\u0000", "ＳＹＳＴＥＭ", "DARK\n", "DARK ", "light ", "…")
        weird.forEach { raw -> ThemePreference.decode(raw) }
    }

    @Test
    fun testPreferenceKeysAreStable() {
        // 键名一旦改动，老用户的外观选择就丢了，因此把字面量钉死在这里。
        assertEquals("theme_preference", ThemePreference.PREFS_NAME)
        assertEquals("mode", ThemePreference.KEY_MODE)
    }
}
