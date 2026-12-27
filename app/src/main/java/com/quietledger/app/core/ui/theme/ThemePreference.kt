package com.quietledger.app.core.ui.theme

import java.util.Locale

/**
 * 外观档位：跟随系统 / 浅色 / 深色。
 *
 * 之所以要三档而不是一个「深色」开关：系统深色与用户偏好是两件事——
 * 用户选「浅色」时不应该因为系统切到深色就跟着变深，反之亦然。
 */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * 外观偏好的**纯函数层**：档位换算、持久化键名与默认值全在这里，Composable 不参与判定。
 *
 * 与 `BudgetSetup` / `AaSplit` 同一写法：`object` + 无 Android 依赖 + 可在纯 JVM 单测里直接跑。
 * SharedPreferences 的读写单独放在 [ThemeModeStore]，本对象不认识 `Context`。
 */
object ThemePreference {

    /** SharedPreferences 文件名。与 `CaptureHealthNotifier` 一样用独立文件，不混进账本配置。 */
    const val PREFS_NAME = "theme_preference"

    /** 存档键。值就是 [ThemeMode] 的 `name`（`SYSTEM` / `LIGHT` / `DARK`），不做本地化。 */
    const val KEY_MODE = "mode"

    /** 默认档：读不到、读坏了、从没设置过，一律按「跟随系统」处理。 */
    val DEFAULT: ThemeMode = ThemeMode.SYSTEM

    /** 弹层展示顺序：跟随系统在最前（默认档优先），其次浅色、深色。 */
    val all: List<ThemeMode> = ThemeMode.entries

    /**
     * 存档字符串 → 档位。容忍前后空格与大小写；空串、null、未知值一律回落 [DEFAULT]，绝不抛异常。
     *
     * 用户可能从旧版本或手工改过的 XML 里读到任意字符串，这里必须能兜住，
     * 否则启动时一次解码失败就是整个 App 起不来。
     */
    fun decode(raw: String?): ThemeMode {
        val key = raw?.trim()?.uppercase(Locale.ROOT).orEmpty()
        return all.firstOrNull { it.name == key } ?: DEFAULT
    }

    /** 档位 → 存档字符串；与 [decode] 互为逆运算。 */
    fun encode(mode: ThemeMode): String = mode.name

    /**
     * 档位 → 此刻是否用深色。**唯一**的判定入口：Composable 只负责取系统值并调这里。
     *
     * @param systemDark 系统的 `isSystemInDarkTheme()` 结果，仅在 [ThemeMode.SYSTEM] 时参与判定。
     */
    fun isDark(mode: ThemeMode, systemDark: Boolean): Boolean = when (mode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    /** 档位的中文名（弹层选项与无障碍文案共用，避免两处各写一套）。 */
    fun label(mode: ThemeMode): String = when (mode) {
        ThemeMode.SYSTEM -> "跟随系统"
        ThemeMode.LIGHT -> "浅色"
        ThemeMode.DARK -> "深色"
    }
}
