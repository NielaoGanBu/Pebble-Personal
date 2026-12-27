package com.quietledger.app.core.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/** 语义色板：字段名与 `design/ui_tokens.json` 的 `colors.modes.light|dark` 一一对应。 */
@Immutable
data class QuietLedgerColors(
    val bgGrouped: Color, val bgSecondary: Color, val label: Color, val labelSecondary: Color,
    val labelTertiary: Color, val separator: Color, val separatorSoft: Color, val fill: Color,
    val fillStrong: Color, val blue: Color, val green: Color, val red: Color, val orange: Color,
    val purple: Color, val teal: Color, val white: Color, val scrim: Color,
) {
    /** 顺序与 ui_tokens.json 一致，便于逐项核对。 */
    val asMap: Map<String, Color> get() = linkedMapOf(
        "bgGrouped" to bgGrouped, "bgSecondary" to bgSecondary, "label" to label,
        "labelSecondary" to labelSecondary, "labelTertiary" to labelTertiary,
        "separator" to separator, "separatorSoft" to separatorSoft, "fill" to fill,
        "fillStrong" to fillStrong, "blue" to blue, "green" to green, "red" to red,
        "orange" to orange, "purple" to purple, "teal" to teal, "white" to white, "scrim" to scrim,
    )
}

/** 宣纸微暖 × 墨松绿 语义色板：浅色与深色各 17 个语义令牌。 */
object ColorTokens {
    /** 浅色卡片 1dp 细描边：rgba(24, 32, 28, 0.08)。 */
    const val CARD_BORDER_LIGHT = 0x1418201CL
    /** 深色卡片分层：不投影，改用 1dp 白色 8% 描边。 */
    const val CARD_BORDER_ALPHA_DARK = 0.08f

    /** 首页深色主卡渐变色值：#131D19 -> #1B2A24 -> #243830。 */
    val heroGradientStops = listOf(0xFF131D19L, 0xFF1B2A24L, 0xFF243830L)

    /** 浅色（宣纸微暖）。 */
    val light: Map<String, Long> = linkedMapOf(
        "bgGrouped" to 0xFFF6F4EFL, "bgSecondary" to 0xFFFFFFFFL, "label" to 0xFF141B18L,
        "labelSecondary" to 0xFF5B6660L, "labelTertiary" to 0xFF8B958FL,
        "separator" to 0x1F18201CL, "separatorSoft" to 0x1418201CL, "fill" to 0xFFEFECE5L,
        "fillStrong" to 0xFFE4E0D7L, "blue" to 0xFF2358C8L, "green" to 0xFF0E7C66L,
        "red" to 0xFFD6453AL, "orange" to 0xFFB86E08L, "purple" to 0xFF6B4EFFL,
        "teal" to 0xFF0E7C66L, "white" to 0xFFFFFFFFL, "scrim" to 0x61000000L,
    )

    /** 深色（墨松深色）。 */
    val dark: Map<String, Long> = linkedMapOf(
        "bgGrouped" to 0xFF0D100FL, "bgSecondary" to 0xFF151A18L, "label" to 0xFFF3F2EDL,
        "labelSecondary" to 0xFF98A39DL, "labelTertiary" to 0xFF65706AL,
        "separator" to 0x26FFFFFFL, "separatorSoft" to 0x14FFFFFFL, "fill" to 0xFF1D2421L,
        "fillStrong" to 0xFF27302CL, "blue" to 0xFF60A5FAL, "green" to 0xFF34D399L,
        "red" to 0xFFFB7185L, "orange" to 0xFFFBBF24L, "purple" to 0xFFA78BFAL,
        "teal" to 0xFF34D399L, "white" to 0xFFFFFFFFL, "scrim" to 0x8C000000L,
    )

    /** 账户图标底色（浅色）：钴蓝 10%、墨松绿 11%、琥珀金 12%、珊瑚红 11%。 */
    val accountTintsLight: Map<String, Long> = linkedMapOf(
        "BANK_CARD" to 0x1A2358C8L, "WECHAT_BALANCE" to 0x1C0E7C66L,
        "ALIPAY_BALANCE" to 0x1A2358C8L, "CAMPUS_CARD" to 0x1FB86E08L,
        "ALIPAY_HUABEI" to 0x1CD6453AL,
    )

    /** 账户图标底色（深色）。 */
    val accountTintsDark: Map<String, Long> = linkedMapOf(
        "BANK_CARD" to 0x2B60A5FAL, "WECHAT_BALANCE" to 0x2B34D399L,
        "ALIPAY_BALANCE" to 0x2B60A5FAL, "CAMPUS_CARD" to 0x2BFBBF24L,
        "ALIPAY_HUABEI" to 0x2BFB7185L,
    )

    fun palette(source: Map<String, Long>): QuietLedgerColors = QuietLedgerColors(
        Color(source.getValue("bgGrouped")), Color(source.getValue("bgSecondary")),
        Color(source.getValue("label")), Color(source.getValue("labelSecondary")),
        Color(source.getValue("labelTertiary")), Color(source.getValue("separator")),
        Color(source.getValue("separatorSoft")), Color(source.getValue("fill")),
        Color(source.getValue("fillStrong")), Color(source.getValue("blue")),
        Color(source.getValue("green")), Color(source.getValue("red")),
        Color(source.getValue("orange")), Color(source.getValue("purple")),
        Color(source.getValue("teal")), Color(source.getValue("white")), Color(source.getValue("scrim")),
    )
}

val QuietLedgerLightColors: QuietLedgerColors = ColorTokens.palette(ColorTokens.light)

val QuietLedgerDarkColors: QuietLedgerColors = ColorTokens.palette(ColorTokens.dark)

/**
 * 账户图标底色：浅/深两套 + 令牌里的语义前景色键。
 * `foreground` 取浅色解析值，深色请用 [foregroundIn]。
 */
@Immutable
data class AccountTint(val key: String, val light: Color, val dark: Color, val foregroundKey: String) {
    val foreground: Color get() = Color(ColorTokens.light.getValue(foregroundKey))

    fun foregroundIn(dark: Boolean): Color =
        Color((if (dark) ColorTokens.dark else ColorTokens.light).getValue(foregroundKey))

    fun backgroundIn(dark: Boolean): Color = if (dark) this.dark else this.light
}

object AccountTints {
    private fun of(key: String, foregroundKey: String) = AccountTint(
        key,
        Color(ColorTokens.accountTintsLight.getValue(key)),
        Color(ColorTokens.accountTintsDark.getValue(key)),
        foregroundKey,
    )

    val BANK_CARD: AccountTint = of("BANK_CARD", "blue")
    val WECHAT_BALANCE: AccountTint = of("WECHAT_BALANCE", "green")
    val ALIPAY_BALANCE: AccountTint = of("ALIPAY_BALANCE", "teal")
    val CAMPUS_CARD: AccountTint = of("CAMPUS_CARD", "orange")

    /** Phase 4 才启用，标签显示「待还」。 */
    val ALIPAY_HUABEI: AccountTint = of("ALIPAY_HUABEI", "red")

    val all: Map<String, AccountTint> get() = linkedMapOf(
        "BANK_CARD" to BANK_CARD, "WECHAT_BALANCE" to WECHAT_BALANCE,
        "ALIPAY_BALANCE" to ALIPAY_BALANCE, "CAMPUS_CARD" to CAMPUS_CARD, "ALIPAY_HUABEI" to ALIPAY_HUABEI,
    )
}
