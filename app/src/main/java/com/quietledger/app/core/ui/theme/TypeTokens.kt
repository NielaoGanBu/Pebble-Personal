package com.quietledger.app.core.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 字号阶梯：逐项对齐 `design/ui_tokens.json` 的 `typography.scale`。
 * 字重只允许 400 / 550 / 600 / 650 / 700，最小 11sp 为硬下限。
 */
@Immutable
data class TypeToken(
    val token: String,
    val sizeSp: Int,
    val weight: Int,
    val lineHeightSp: Int,
    val letterSpacingSp: Float,
) {
    val style: TextStyle get() = TextStyle(
        fontFamily = FontFamily.Default,
        fontSize = sizeSp.sp,
        fontWeight = FontWeight(weight),
        lineHeight = lineHeightSp.sp,
        letterSpacing = letterSpacingSp.sp,
    )
}

object TypeTokens {

    /** typography.rules：最小字号 11sp，任何非空文本不得更小。 */
    const val MIN_FONT_SIZE_SP = 11

    /** 允许的字重白名单：禁止 Ultralight / Thin / Light。 */
    val ALLOWED_WEIGHTS = setOf(400, 550, 600, 650, 700)

    val largeTitle = TypeToken("largeTitle", 34, 700, 38, -0.9f)
    val overviewValue = TypeToken("overviewValue", 30, 700, 33, -1.1f)
    val walletBalance = TypeToken("walletBalance", 27, 700, 30, -0.9f)
    val sheetTitle = TypeToken("sheetTitle", 20, 700, 26, -0.5f)
    val netWorth = TypeToken("netWorth", 19, 650, 24, -0.4f)
    val amount = TypeToken("amount", 17, 650, 22, -0.3f)
    val body = TypeToken("body", 17, 400, 24, -0.2f)
    val subheadline = TypeToken("subheadline", 15, 550, 20, -0.15f)
    val button = TypeToken("button", 14, 650, 18, -0.1f)
    val buttonLarge = TypeToken("buttonLarge", 16, 650, 20, -0.1f)
    val footnote = TypeToken("footnote", 13, 400, 20, -0.1f)
    val captionStrong = TypeToken("captionStrong", 13, 700, 18, 0.4f)
    val labelSmall = TypeToken("labelSmall", 12, 600, 17, 0.2f)
    val caption2 = TypeToken("caption2", 11, 650, 15, 0.1f)

    /** 仅用于 dedupHash 指纹、包名列表等机器串。 */
    val mono = TypeToken("mono", 12, 400, 16, 0f)
    /** 阶梯顺序严格等于 ui_tokens.json 的 typography.scale 顺序（mono 为额外项）。 */
    val scale: Map<String, TypeToken> get() = linkedMapOf(
        "largeTitle" to largeTitle, "overviewValue" to overviewValue,
        "walletBalance" to walletBalance, "sheetTitle" to sheetTitle,
        "netWorth" to netWorth, "amount" to amount, "body" to body,
        "subheadline" to subheadline, "button" to button, "buttonLarge" to buttonLarge,
        "footnote" to footnote, "captionStrong" to captionStrong,
        "labelSmall" to labelSmall, "caption2" to caption2, "mono" to mono,
    )

    fun byToken(token: String): TypeToken? = scale[token]
}
