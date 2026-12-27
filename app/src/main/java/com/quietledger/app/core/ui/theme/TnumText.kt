package com.quietledger.app.core.ui.theme

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.TxType

/**
 * 等宽数字（tnum）工具。Compose 的 `fontFeatureSettings` 只能落在 [TextStyle] 上，真正的注入点是
 * [tabularNumbers] 与 [QuietLedgerText]；[Modifier.tabularNumbers] 只是调用侧的显式声明锚点。
 */
const val TABULAR_NUMBERS_FEATURE = "tnum"

/** 金额 / 日期 / 计数专用：强行打开 tnum，保证小数点与千分位垂直对齐。 */
fun TextStyle.tabularNumbers(): TextStyle = copy(fontFeatureSettings = TABULAR_NUMBERS_FEATURE)

/** 显式声明「此处渲染的是数字」。真正的 tnum 由 [QuietLedgerText] 统一注入。 */
fun Modifier.tabularNumbers(): Modifier = this

/** 主题化文本：字号取 [TypeToken]，颜色取语义色板，默认打开 tnum。 */
@Composable
fun QuietLedgerText(
    text: String,
    modifier: Modifier = Modifier,
    token: TypeToken = TypeTokens.body,
    color: Color = QuietLedgerTheme.colors.label,
    tabular: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) = RenderText(AnnotatedString(text), modifier, token, color, tabular, maxLines, overflow)

/** 同 [QuietLedgerText]，但接受 [AnnotatedString]（行内强调/删除线场景）。 */
@Composable
fun QuietLedgerText(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    token: TypeToken = TypeTokens.body,
    color: Color = QuietLedgerTheme.colors.label,
    tabular: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) = RenderText(text, modifier, token, color, tabular, maxLines, overflow)

@Composable
private fun RenderText(
    text: AnnotatedString,
    modifier: Modifier,
    token: TypeToken,
    color: Color,
    tabular: Boolean,
    maxLines: Int,
    overflow: TextOverflow,
) {
    val style = if (tabular) token.style.tabularNumbers() else token.style
    BasicText(text, modifier, style.copy(color = color), maxLines = maxLines, overflow = overflow)
}

/**
 * 金额文本：符号只由 [TxType] 决定（支出 `-¥`、收入/转账 `+¥`），
 * 颜色同理（支出用 label，收入 green，转账 blue），且始终 tnum。
 */
@Composable
fun MoneyText(
    cents: Long,
    type: TxType,
    modifier: Modifier = Modifier,
    token: TypeToken = TypeTokens.amount,
    colorOverride: Color? = null,
) {
    val color = colorOverride ?: when (type) {
        TxType.EXPENSE -> QuietLedgerTheme.colors.label
        TxType.INCOME -> QuietLedgerTheme.colors.green
        TxType.TRANSFER -> QuietLedgerTheme.colors.blue
    }
    QuietLedgerText(
        Money.formatSigned(cents, type), modifier.tabularNumbers(), token, color,
        tabular = true, maxLines = 1,
    )
}
