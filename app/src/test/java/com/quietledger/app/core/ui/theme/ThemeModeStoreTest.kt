package com.quietledger.app.core.ui.theme

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 外观档位的持久化回归（Robolectric + 真 SharedPreferences）。
 *
 * [ThemePreferenceTest] 钉住纯函数层面；这里补上「真的写进 SharedPreferences 再读出来」
 * 这一段——杀进程重启后仍停在用户选的那档，靠的就是这条往返。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThemeModeStoreTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun prefs() = context.getSharedPreferences(ThemePreference.PREFS_NAME, Context.MODE_PRIVATE)

    @Before
    fun clearPrefs() { prefs().edit().clear().commit() }

    @After
    fun tearDown() { prefs().edit().clear().commit() }

    /** 从没设置过 → 默认「跟随系统」，不能因为读不到就崩。 */
    @Test
    fun testReadWithoutSavedValueReturnsSystem() {
        assertNull("前置：存档必须为空", prefs().getString(ThemePreference.KEY_MODE, null))
        assertEquals(ThemeMode.SYSTEM, ThemeModeStore.read(context))
    }

    /** 三档逐一往返：写进去再读出来是同一个档（模拟杀进程后重启读取）。 */
    @Test
    fun testWriteThenReadIsIdentityForEveryMode() {
        ThemePreference.all.forEach { mode ->
            ThemeModeStore.write(context, mode)
            assertEquals("$mode 往返不一致", mode, ThemeModeStore.read(context))
            // 存档里落的必须是枚举名而不是别的形式。
            assertEquals(ThemePreference.encode(mode), prefs().getString(ThemePreference.KEY_MODE, null))
        }
    }

    /** 存档被写坏成一个未知字符串 → 回落「跟随系统」，绝不抛异常。 */
    @Test
    fun testCorruptedValueFallsBackToSystem() {
        prefs().edit().putString(ThemePreference.KEY_MODE, "NOT_A_MODE").commit()
        assertEquals(ThemeMode.SYSTEM, ThemeModeStore.read(context))
    }

    /** 存档被写成空串（某些手工清理会留下空值）→ 同样回落，不许崩。 */
    @Test
    fun testBlankValueFallsBackToSystem() {
        prefs().edit().putString(ThemePreference.KEY_MODE, "").commit()
        assertEquals(ThemeMode.SYSTEM, ThemeModeStore.read(context))
    }

    /** 存的类型不对（有人用 putInt 写了同键）取不到字符串，也不能崩。 */
    @Test
    fun testWrongValueTypeFallsBackToSystem() {
        prefs().edit().putInt(ThemePreference.KEY_MODE, 1).commit()
        // getString 遇到非 String 值会抛 ClassCastException，Store 用 runCatching 兜住。
        assertEquals(ThemeMode.SYSTEM, ThemeModeStore.read(context))
    }

    /** 同一进程内连续改档：后写的必须覆盖先写的（不允许第一次写进去就锁死）。 */
    @Test
    fun testLaterWriteOverridesEarlier() {
        ThemeModeStore.write(context, ThemeMode.DARK)
        assertEquals(ThemeMode.DARK, ThemeModeStore.read(context))
        ThemeModeStore.write(context, ThemeMode.LIGHT)
        assertEquals(ThemeMode.LIGHT, ThemeModeStore.read(context))
    }

    /** 持久化 + 换算串起来：重启后读到的档位必须能直接算出正确的深色值。 */
    @Test
    fun testPersistedModeDrivesDarkDecision() {
        ThemeModeStore.write(context, ThemeMode.DARK)
        val restored = ThemeModeStore.read(context)
        assertTrue("存深色后，即使系统是浅色也应深色", ThemePreference.isDark(restored, systemDark = false))

        ThemeModeStore.write(context, ThemeMode.LIGHT)
        val restoredLight = ThemeModeStore.read(context)
        assertFalse("存浅色后，即使系统是深色也应浅色", ThemePreference.isDark(restoredLight, systemDark = true))
    }
}
