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

/** 系统蓝 × 中性灰 语义色板（文字类颜色取高对比档，小字可达 4.5:1）：浅色与深色各 17 个语义令牌。 */
object ColorTokens {
    /** 浅色卡片 1dp 细描边：rgba(60, 60, 67, 0.08)。 */
    const val CARD_BORDER_LIGHT = 0x143C3C43L
    /** 深色卡片分层：不投影，改用 1dp 白色 8% 描边。 */
    const val CARD_BORDER_ALPHA_DARK = 0.08f

    /** 实心按钮底色：深浅主题下白字均可读；[QuietLedgerColors.blue] 只作文字与图标前景。 */
    const val ACCENT_FILL_LIGHT = 0xFF0066D6L
    const val ACCENT_FILL_DARK = 0xFF0A6CDBL

    /** 浅色（白卡片 + 浅灰分组底）。 */
    val light: Map<String, Long> = linkedMapOf(
        "bgGrouped" to 0xFFF2F2F7L, "bgSecondary" to 0xFFFFFFFFL, "label" to 0xFF1C1C1EL,
        "labelSecondary" to 0xFF545458L, "labelTertiary" to 0xFF6A6A6EL,
        "separator" to 0x4A3C3C43L, "separatorSoft" to 0x1F3C3C43L, "fill" to 0xFFEDEDF2L,
        "fillStrong" to 0xFFE5E5EAL, "blue" to 0xFF0066D6L, "green" to 0xFF1F7A36L,
        "red" to 0xFFD70015L, "orange" to 0xFFA84B00L, "purple" to 0xFF8944ABL,
        "teal" to 0xFF0B6E85L, "white" to 0xFFFFFFFFL, "scrim" to 0x61000000L,
    )

    /** 深色（纯黑底 + 深灰卡片）。 */
    val dark: Map<String, Long> = linkedMapOf(
        "bgGrouped" to 0xFF000000L, "bgSecondary" to 0xFF1C1C1EL, "label" to 0xFFFFFFFFL,
        "labelSecondary" to 0xFFAEAEB2L, "labelTertiary" to 0xFF98989DL,
        "separator" to 0xA6545458L, "separatorSoft" to 0x52545458L, "fill" to 0xFF2C2C2EL,
        "fillStrong" to 0xFF3A3A3CL, "blue" to 0xFF409CFFL, "green" to 0xFF30D158L,
        "red" to 0xFFFF6961L, "orange" to 0xFFFFB340L, "purple" to 0xFFDA8FFFL,
        "teal" to 0xFF5DE6FFL, "white" to 0xFFFFFFFFL, "scrim" to 0x8C000000L,
    )

    /** 账户图标底色（浅色）：蓝 10%、绿 11%、橙 12%、红 11%。 */
    val accountTintsLight: Map<String, Long> = linkedMapOf(
        "BANK_CARD" to 0x1A0066D6L, "WECHAT_BALANCE" to 0x1C1F7A36L,
        "ALIPAY_BALANCE" to 0x1A0066D6L, "CAMPUS_CARD" to 0x1FA84B00L,
        "ALIPAY_HUABEI" to 0x1CD70015L,
    )

    /** 账户图标底色（深色）。 */
    val accountTintsDark: Map<String, Long> = linkedMapOf(
        "BANK_CARD" to 0x2B409CFFL, "WECHAT_BALANCE" to 0x2B30D158L,
        "ALIPAY_BALANCE" to 0x2B409CFFL, "CAMPUS_CARD" to 0x2BFFB340L,
        "ALIPAY_HUABEI" to 0x2BFF6961L,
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
    val ALIPAY_BALANCE: AccountTint = of("ALIPAY_BALANCE", "blue")
    val CAMPUS_CARD: AccountTint = of("CAMPUS_CARD", "orange")

    /** Phase 4 才启用，标签显示「待还」。 */
    val ALIPAY_HUABEI: AccountTint = of("ALIPAY_HUABEI", "red")

    val all: Map<String, AccountTint> get() = linkedMapOf(
        "BANK_CARD" to BANK_CARD, "WECHAT_BALANCE" to WECHAT_BALANCE,
        "ALIPAY_BALANCE" to ALIPAY_BALANCE, "CAMPUS_CARD" to CAMPUS_CARD, "ALIPAY_HUABEI" to ALIPAY_HUABEI,
    )
}
