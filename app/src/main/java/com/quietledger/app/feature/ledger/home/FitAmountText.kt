package com.quietledger.app.feature.ledger.home

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.TypeToken
import com.quietledger.app.core.ui.theme.tabularNumbers

/** 单行金额：默认用 [token] 字号，宽度不足（长金额或大字号）时逐级缩小到 [minSizeSp]，不换行也不截断数字。 */
@Composable
internal fun FitAmountText(
    text: String,
    token: TypeToken,
    color: Color,
    modifier: Modifier = Modifier,
    minSizeSp: Int = 11,
) {
    BoxWithConstraints(modifier) {
        val measurer = rememberTextMeasurer()
        val maxWidthPx = constraints.maxWidth
        val fitted = remember(measurer, text, token, maxWidthPx, minSizeSp) {
            var candidate = token
            while (candidate.sizeSp > minSizeSp &&
                measurer.measure(text, candidate.style.tabularNumbers(), softWrap = false, maxLines = 1).size.width > maxWidthPx
            ) {
                candidate = candidate.copy(sizeSp = candidate.sizeSp - 1)
            }
            candidate
        }
        QuietLedgerText(text, token = fitted, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
