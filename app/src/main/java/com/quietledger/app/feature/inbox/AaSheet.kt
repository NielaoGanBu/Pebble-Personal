package com.quietledger.app.feature.inbox
import androidx.compose.foundation.background; import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*; import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons; import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ExperimentalMaterial3Api; import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet; import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*; import androidx.compose.ui.Alignment; import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip; import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role; import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics; import androidx.compose.ui.unit.dp
import com.quietledger.app.core.model.Money; import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.core.ui.theme.tabularNumbers
/** AA 拆分弹层规格：逐项取自 `components.stepper`、`components.sheet` 与原型 `.split-summary` / `.stepper`。 */
object AaSpec {
    val ROW_HEIGHT = Dimens.touchTargetMin
    /** 令牌 `components.stepper.button`：44×48、圆角 10、fill 底、blue 前景；减号横线 16×2dp。 */
    val BUTTON_WIDTH = 44.dp; val BUTTON_HEIGHT = 48.dp; val BUTTON_RADIUS = 10.dp; val BUTTON_GLYPH = 16.dp
    val BUTTON_STROKE = 2.dp
    val VALUE_MIN_WIDTH = 96.dp; val VALUE = TypeTokens.amount; val CONTROL_GAP = 2.dp
    val STEPPER_PADDING_V = 13.dp; val STEPPER_LABEL = TypeTokens.subheadline
    val LABEL_NOTE = TypeTokens.caption2.copy(weight = 500); val LABEL_NOTE_GAP = 2.dp
    /** 原型 `.split-box`：圆角 11、fill 底、11/12 内边距、11sp 标签 + 19sp/700 数值。 */
    val SPLIT_TOP_GAP = 14.dp; val SPLIT_GAP = 10.dp; val SPLIT_RADIUS = 11.dp
    val SPLIT_PADDING_X = 12.dp; val SPLIT_PADDING_Y = 11.dp; val SPLIT_LABEL_GAP = 3.dp
    val SPLIT_VALUE = TypeToken("aaSplitValue", 19, 700, 24, -0.5f)
    val DETAIL_AMOUNT = TypeToken("aaDetailAmount", 28, 700, 34, -1.0f)
    const val DISABLED_ALPHA = 0.4f
    val SUBMIT_TOP_GAP = 16.dp; val SUBMIT_GAP = 8.dp
    /** 令牌 `buttons.sizes.regular.radius = 10`，原型 `.btn{border-radius:10px}`（不是卡片 12）。 */
    val SHEET_BUTTON_RADIUS = 10.dp
    val HINT_TOP_GAP = 10.dp; val HINT_RADIUS = 8.dp; val HINT_PADDING_X = 10.dp; val HINT_PADDING_Y = 9.dp
}
/**
 * 拆 AA：原支出 `amountCents` 不变，只把统计净额降为自付额；确认后写 `aa_receivables`。
 * 自付恒被 [AaSplit.clamp] 钳在 `0..amountCents`，到边界时对应步进按钮置灰不可点。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AaSheet(card: InboxCardModel, onDismiss: () -> Unit, onConfirm: (Long) -> Unit) {
    val colors = QuietLedgerTheme.colors
    var selfShare by remember(card.txId) { mutableLongStateOf(AaSplit.initial(card.amountCents)) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary, scrimColor = colors.scrim, tonalElevation = 0.dp, dragHandle = null) {
        Column(Modifier.fillMaxWidth().padding(start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX,
            top = 8.dp, bottom = Dimens.sheetPaddingBottom)) {
            Box(Modifier.padding(top = 5.dp, bottom = 12.dp).width(36.dp).height(5.dp)
                .clip(RoundedCornerShape(3.dp)).background(colors.separator).align(Alignment.CenterHorizontally))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    QuietLedgerText("AA 垫付", token = TypeTokens.labelSmall, color = colors.labelSecondary, tabular = false,
                        modifier = Modifier.padding(bottom = 3.dp))
                    QuietLedgerText("拆 AA · " + card.title, token = TypeTokens.sheetTitle, color = colors.label,
                        tabular = false, maxLines = 2)
                }
                SheetCloseButton(onDismiss)
            }
            QuietLedgerText("¥" + Money.format(card.amountCents), token = AaSpec.DETAIL_AMOUNT, color = colors.label,
                maxLines = 1, modifier = Modifier.padding(top = 10.dp, bottom = 8.dp).tabularNumbers())
            QuietLedgerText("原支出保持不变，统计口径只计你实际承担的部分。", token = TypeTokens.footnote,
                color = colors.labelSecondary, tabular = false, maxLines = 2)
            SplitSummary(selfShare, card.amountCents)
            Stepper(selfShare, card.amountCents) { selfShare = AaSplit.step(selfShare, it, card.amountCents) }
            QuietLedgerText("回款到账若与待收金额完全一致，收件箱会自动预选「这是 AA 回款」，不自动强绑定。",
                token = TypeTokens.labelSmall, color = colors.labelSecondary, tabular = false, maxLines = 3,
                modifier = Modifier.padding(top = AaSpec.HINT_TOP_GAP).fillMaxWidth()
                    .clip(RoundedCornerShape(AaSpec.HINT_RADIUS)).background(colors.fill)
                    .padding(horizontal = AaSpec.HINT_PADDING_X, vertical = AaSpec.HINT_PADDING_Y))
            Row(Modifier.fillMaxWidth().padding(top = AaSpec.SUBMIT_TOP_GAP),
                horizontalArrangement = Arrangement.spacedBy(AaSpec.SUBMIT_GAP)) {
                SheetButton("取消", colors.fill, colors.label, true, Modifier.weight(1f), onDismiss)
                SheetButton("确认拆分", QuietLedgerTheme.accentFill, colors.white, true, Modifier.weight(1f)) { onConfirm(selfShare) }
            }
        }
    }
}
/** 原型 `.split-summary`：左「我自付」label 色、右「待收回」purple。 */
@Composable private fun SplitSummary(selfShare: Long, totalCents: Long) {    val colors = QuietLedgerTheme.colors
    Row(Modifier.fillMaxWidth().padding(top = AaSpec.SPLIT_TOP_GAP),
        horizontalArrangement = Arrangement.spacedBy(AaSpec.SPLIT_GAP)) {
        SplitBox("我自付", "¥" + Money.format(selfShare), colors.label, Modifier.weight(1f))
        SplitBox("待收回", "¥" + Money.format(AaSplit.remaining(totalCents, selfShare)), colors.purple, Modifier.weight(1f))
    }
}
@Composable private fun SplitBox(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    val colors = QuietLedgerTheme.colors
    Column(modifier.clip(RoundedCornerShape(AaSpec.SPLIT_RADIUS)).background(colors.fill)
        .padding(horizontal = AaSpec.SPLIT_PADDING_X, vertical = AaSpec.SPLIT_PADDING_Y)) {
        QuietLedgerText(label, token = TypeTokens.caption2.copy(weight = 650), color = colors.labelTertiary, tabular = false)
        QuietLedgerText(value, token = AaSpec.SPLIT_VALUE, color = color, maxLines = 1,
            modifier = Modifier.padding(top = AaSpec.SPLIT_LABEL_GAP).tabularNumbers())
    }
}
/** 令牌 `components.stepper`：44×48 按钮、`step = 500` 分、数值 minWidth 96 且 17sp/650 tnum。 */
@Composable private fun Stepper(selfShare: Long, totalCents: Long, onStep: (Long) -> Unit) {
    val colors = QuietLedgerTheme.colors
    Row(Modifier.fillMaxWidth().heightIn(min = AaSpec.ROW_HEIGHT)
        .padding(vertical = AaSpec.STEPPER_PADDING_V), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        Column(Modifier.weight(1f)) {
            QuietLedgerText("调整自付金额", token = AaSpec.STEPPER_LABEL, color = colors.label, tabular = false)
            QuietLedgerText("每次 ±¥" + Money.format(AaSplit.STEP_CENTS) + "，待收自动同步",
                token = AaSpec.LABEL_NOTE, color = colors.labelTertiary, tabular = false,
                modifier = Modifier.padding(top = AaSpec.LABEL_NOTE_GAP))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(AaSpec.CONTROL_GAP),
            verticalAlignment = Alignment.CenterVertically) {
            StepButton(true, "减少自付", AaSplit.canDecrease(selfShare)) { onStep(-AaSplit.STEP_CENTS) }
            QuietLedgerText("¥" + Money.format(selfShare), token = AaSpec.VALUE, color = colors.label, maxLines = 1,
                modifier = Modifier.widthIn(min = AaSpec.VALUE_MIN_WIDTH).tabularNumbers())
            StepButton(false, "增加自付", AaSplit.canIncrease(selfShare, totalCents)) { onStep(AaSplit.STEP_CENTS) }
        }
    }
}
/**
 * 令牌 `components.stepper.button`：44×48、圆角 10、fill 底、blue 前景。
 * 加号用 Material Symbols `Add`（核心包内），减号同风格用 16×2dp 实心横线绘制，不引入额外图标依赖。
 */
@Composable private fun StepButton(minus: Boolean, label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val tint = if (enabled) colors.blue else colors.blue.copy(alpha = AaSpec.DISABLED_ALPHA)
    Box(Modifier.size(AaSpec.BUTTON_WIDTH, AaSpec.BUTTON_HEIGHT)
        .clip(RoundedCornerShape(AaSpec.BUTTON_RADIUS))
        .background(colors.fill.copy(alpha = if (enabled) 1f else AaSpec.DISABLED_ALPHA))
        .semantics { contentDescription = label }
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        if (minus) {
            Box(Modifier.width(AaSpec.BUTTON_GLYPH).height(AaSpec.BUTTON_STROKE).background(tint))
        } else {
            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(AaSpec.BUTTON_GLYPH), tint = tint)
        }
    }
}
@Composable private fun SheetButton(text: String, background: Color, foreground: Color, enabled: Boolean,
    modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier.heightIn(min = Dimens.touchTargetMin).clip(RoundedCornerShape(AaSpec.SHEET_BUTTON_RADIUS))
        .background(background).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        QuietLedgerText(text, token = TypeTokens.button, color = foreground, tabular = false, maxLines = 1)
    }
}
