package com.quietledger.app.feature.ledger.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.core.ui.theme.tabularNumbers
import com.quietledger.app.feature.ledger.common.GlyphKind
import com.quietledger.app.feature.ledger.common.LedgerGlyph
import com.quietledger.app.feature.ledger.common.QuietCloseHitArea
import com.quietledger.app.feature.ledger.ledger.SheetSpec

private val PinePrimaryLight = Color(0xFF194336)
private val PineSoftLight = Color(0xFFE9F2EE)
private val CardEmbedLight = Color(0xFFF3F1EA)

/** 单钱包当前余额编辑弹层：支持负数校准与点击铅笔内联修改卡片名称。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WalletBalanceEditSheet(
    wallet: WalletCardModel,
    onDismiss: () -> Unit,
    onSave: (Long) -> Unit,
    onRename: ((String) -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary,
        scrimColor = colors.scrim,
        tonalElevation = 0.dp,
        dragHandle = null,
    ) {
        WalletBalanceEditContent(wallet, onDismiss, onSave, onRename)
    }
}

@Composable
fun WalletBalanceEditContent(
    wallet: WalletCardModel,
    onDismiss: () -> Unit,
    onSave: (Long) -> Unit,
    onRename: ((String) -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val pinePrimary = if (isDark) colors.green else PinePrimaryLight
    val pineSoft = if (isDark) colors.green.copy(alpha = 0.14f) else PineSoftLight
    val embedBg = if (isDark) colors.fill else CardEmbedLight

    var currentName by remember(wallet.accountId, wallet.name) { mutableStateOf(wallet.name) }
    var isRenaming by remember(wallet.accountId) { mutableStateOf(false) }
    var nameField by remember(wallet.accountId) {
        mutableStateOf(TextFieldValue(currentName, selection = TextRange(currentName.length)))
    }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(isRenaming) {
        if (isRenaming) {
            nameField = TextFieldValue(currentName, selection = TextRange(currentName.length))
            focusRequester.requestFocus()
        }
    }

    var draft by remember(wallet.accountId, wallet.balanceCents) {
        mutableStateOf(wallet.balanceCents?.let(BudgetSetup::toInput) ?: "")
    }
    val parsed = Money.fromYuan(draft)
    val invalid = draft.isNotEmpty() && !BudgetSetup.isTypingDecimal(draft) && parsed == null
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX,
                top = SheetSpec.PADDING_TOP, bottom = Dimens.sheetPaddingBottom),
    ) {
        SheetGrabber()
        // 标题行：副标保留银行与尾号，主标题直接展示卡名 + 铅笔改名图标
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                QuietLedgerText(
                    wallet.subtitle,
                    token = TypeTokens.labelSmall,
                    color = colors.labelSecondary,
                    modifier = Modifier.padding(bottom = SheetSpec.TITLE_GAP),
                )
                if (!isRenaming) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        QuietLedgerText(
                            currentName,
                            token = TypeTokens.sheetTitle,
                            color = colors.label,
                            tabular = false,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (onRename != null) {
                            Box(
                                Modifier.size(Dimens.touchTargetMin)
                                    .semantics { contentDescription = "修改卡片名称" }
                                    .clickable(role = Role.Button) { isRenaming = true },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    Modifier.size(28.dp).clip(CircleShape).background(pineSoft),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    LedgerGlyph(GlyphKind.EDIT, pinePrimary, Modifier.size(14.dp))
                                }
                            }
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                                .clip(RoundedCornerShape(12.dp)).background(embedBg)
                                .border(1.dp, pinePrimary.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            BasicTextField(
                                value = nameField,
                                onValueChange = { nameField = it },
                                singleLine = true,
                                textStyle = TypeTokens.subheadline.style.copy(color = colors.label),
                                cursorBrush = SolidColor(pinePrimary),
                                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                            )
                        }
                        val validRename = nameField.text.trim().isNotEmpty()
                        Box(
                            Modifier.heightIn(min = Dimens.touchTargetMin)
                                .clip(RoundedCornerShape(10.dp))
                                .background(pinePrimary.copy(alpha = if (validRename) 1f else 0.4f))
                                .clickable(enabled = validRename, role = Role.Button) {
                                    val trimmed = nameField.text.trim()
                                    currentName = trimmed
                                    isRenaming = false
                                    onRename?.invoke(trimmed)
                                }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            QuietLedgerText("确定", token = TypeTokens.footnote.copy(weight = 650), color = Color.White, tabular = false)
                        }
                        Box(
                            Modifier.heightIn(min = Dimens.touchTargetMin)
                                .clip(RoundedCornerShape(10.dp))
                                .background(embedBg)
                                .clickable(role = Role.Button) { isRenaming = false }
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            QuietLedgerText("取消", token = TypeTokens.footnote.copy(weight = 600), color = colors.labelSecondary, tabular = false)
                        }
                    }
                }
            }
            Box(
                Modifier.size(SheetSpec.CLOSE_SIZE).semantics { contentDescription = "关闭" }
                    .clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(SheetSpec.CLOSE_FRAME).clip(RoundedCornerShape(Dimens.radiusPill)).background(colors.fill),
                    contentAlignment = Alignment.Center,
                ) {
                    LedgerGlyph(GlyphKind.CLOSE, colors.labelSecondary, Modifier.size(15.dp))
                }
            }
        }
        Spacer(Modifier.height(Dimens.cardGap))
        SignedAmountField(
            label = "当前余额（元，可为负）",
            hint = "例如 1200 或 -200",
            value = draft,
            onValueChange = { draft = it },
            invalid = invalid,
        )
        val currentCents = wallet.balanceCents
        val (hintText, hintColor) = when {
            invalid -> "金额格式不正确（支持负数，最多两位小数）" to colors.red
            currentCents != null && parsed != null -> {
                val diff = parsed - currentCents
                when {
                    diff < 0L -> "比账面少 ¥${Money.format(-diff)}（可能有漏记支出，建议先同步）" to androidx.compose.ui.graphics.Color(0xFFA55D14)
                    diff > 0L -> "比账面多 ¥${Money.format(diff)}（可能有未同步收入或退款）" to colors.green
                    else -> "与当前账面一致" to colors.labelTertiary
                }
            }
            else -> "保存后立刻参与右上角总净资产计算。" to colors.labelTertiary
        }
        QuietLedgerText(
            text = hintText,
            token = TypeTokens.caption2,
            color = hintColor,
            tabular = false,
            modifier = Modifier.padding(top = SheetSpec.ROW_GAP),
        )
        Spacer(Modifier.height(SheetSpec.ROW_GAP))
        ActionSubmitButton(
            label = "保存余额",
            enabled = parsed != null,
            onClick = { parsed?.let(onSave) },
        )
    }
}

/**
 * 「存款基金」专属双交互弹层（纯手动转入/转出 + 顶部铅笔内联校准余额）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SavingsFundSheet(
    totalCents: Long,
    records: List<SavingsFundRecord> = emptyList(),
    onDismiss: () -> Unit,
    onApplyDelta: (Long, String) -> Unit,
    onSetTargetTotal: (Long) -> Unit,
    onOpenLedgerSavings: (() -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary,
        scrimColor = colors.scrim,
        tonalElevation = 0.dp,
        dragHandle = null,
    ) {
        SavingsFundContent(
            totalCents = totalCents,
            records = records,
            onDismiss = onDismiss,
            onApplyDelta = onApplyDelta,
            onSetTargetTotal = onSetTargetTotal,
            onOpenLedgerSavings = onOpenLedgerSavings,
        )
    }
}

@Composable
fun SavingsFundContent(
    totalCents: Long,
    records: List<SavingsFundRecord> = emptyList(),
    onDismiss: () -> Unit,
    onApplyDelta: (Long, String) -> Unit,
    onSetTargetTotal: (Long) -> Unit,
    onOpenLedgerSavings: (() -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val pinePrimary = if (isDark) colors.green else PinePrimaryLight
    val pineSoft = if (isDark) colors.green.copy(alpha = 0.14f) else PineSoftLight
    val embedBg = if (isDark) colors.fill else CardEmbedLight

    var transferDraft by remember { mutableStateOf("") }
    var noteDraft by remember { mutableStateOf("") }
    var isCalibrating by remember { mutableStateOf(false) }
    var directField by remember(totalCents) {
        val text = BudgetSetup.toInput(totalCents)
        mutableStateOf(TextFieldValue(text, selection = TextRange(text.length)))
    }
    val calibrateFocusRequester = remember { FocusRequester() }
    LaunchedEffect(isCalibrating) {
        if (isCalibrating) {
            val text = BudgetSetup.toInput(totalCents)
            directField = TextFieldValue(text, selection = TextRange(text.length))
            calibrateFocusRequester.requestFocus()
        }
    }

    val transferCents = Money.fromYuan(transferDraft)
    val directCents = Money.fromYuan(directField.text)
    val transferInvalid = transferDraft.isNotEmpty() && !BudgetSetup.isTypingDecimal(transferDraft) && transferCents == null
    val directInvalid = directField.text.isNotEmpty() && !BudgetSetup.isTypingDecimal(directField.text) && directCents == null

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(
                start = Dimens.sheetPaddingX,
                end = Dimens.sheetPaddingX,
                top = SheetSpec.PADDING_TOP,
                bottom = Dimens.sheetPaddingBottom,
            ),
    ) {
        SheetGrabber()
        SheetHeader(kicker = "纯手动储蓄信封 · 不计入总净资产", title = "存款基金", onClose = onDismiss)
        Column(
            Modifier.fillMaxWidth().padding(top = Dimens.cardGap)
                .clip(RoundedCornerShape(SheetSpec.SPLIT_RADIUS)).background(colors.fill)
                .padding(horizontal = SheetSpec.SPLIT_PADDING_X, vertical = SheetSpec.SPLIT_PADDING_Y),
        ) {
            QuietLedgerText("当前存款基金", token = TypeTokens.labelSmall, color = colors.labelSecondary, tabular = false)
            if (!isCalibrating) {
                Row(
                    Modifier.fillMaxWidth().padding(top = SheetSpec.SPLIT_LABEL_GAP),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    QuietLedgerText(
                        Money.formatYuan(totalCents),
                        token = TypeTokens.largeTitle,
                        color = if (totalCents < 0L) colors.red else colors.label,
                        modifier = Modifier.tabularNumbers(),
                    )
                    Box(
                        Modifier.size(Dimens.touchTargetMin)
                            .semantics { contentDescription = "修改存款基金余额" }
                            .clickable(role = Role.Button) { isCalibrating = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(30.dp).clip(CircleShape).background(pineSoft),
                            contentAlignment = Alignment.Center,
                        ) {
                            LedgerGlyph(GlyphKind.EDIT, pinePrimary, Modifier.size(14.dp))
                        }
                    }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                            .clip(RoundedCornerShape(12.dp)).background(colors.bgSecondary)
                            .border(
                                1.dp,
                                if (directInvalid) colors.red else pinePrimary.copy(alpha = 0.5f),
                                RoundedCornerShape(12.dp),
                            )
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (directField.text.isEmpty()) {
                            QuietLedgerText("目标余额（支持负数）", token = TypeTokens.subheadline, color = colors.labelTertiary, tabular = false)
                        }
                        BasicTextField(
                            value = directField,
                            onValueChange = { directField = it },
                            singleLine = true,
                            textStyle = TypeTokens.amount.style.tabularNumbers().copy(color = colors.label),
                            cursorBrush = SolidColor(pinePrimary),
                            modifier = Modifier.fillMaxWidth().focusRequester(calibrateFocusRequester),
                        )
                    }
                    val canSave = directCents != null
                    Box(
                        Modifier.heightIn(min = Dimens.touchTargetMin)
                            .clip(RoundedCornerShape(10.dp))
                            .background(pinePrimary.copy(alpha = if (canSave) 1f else 0.4f))
                            .clickable(enabled = canSave, role = Role.Button) {
                                val target = directCents ?: return@clickable
                                isCalibrating = false
                                onSetTargetTotal(target)
                            }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText("确定", token = TypeTokens.footnote.copy(weight = 650), color = Color.White, tabular = false)
                    }
                    Box(
                        Modifier.heightIn(min = Dimens.touchTargetMin)
                            .clip(RoundedCornerShape(10.dp))
                            .background(embedBg)
                            .clickable(role = Role.Button) { isCalibrating = false }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText("取消", token = TypeTokens.footnote.copy(weight = 600), color = colors.labelSecondary, tabular = false)
                    }
                }
                if (directInvalid) {
                    QuietLedgerText(
                        "请输入有效数字（支持负数、最多两位小数）",
                        token = TypeTokens.caption2,
                        color = colors.red,
                        tabular = false,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            QuietLedgerText(
                if (records.isNotEmpty()) {
                    "纯手动管理 · 共 ${records.size} 笔流水"
                } else {
                    "点右侧铅笔直接校准余额，或在下方手动记一笔"
                },
                token = TypeTokens.caption2,
                color = colors.labelTertiary,
                tabular = false,
                modifier = Modifier.padding(top = SheetSpec.SPLIT_LABEL_GAP),
            )
        }

        Spacer(Modifier.height(SheetSpec.ROW_GAP))
        QuietLedgerText("备注（选填）", token = TypeTokens.labelSmall, color = colors.labelSecondary, tabular = false)
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                .clip(RoundedCornerShape(12.dp)).background(embedBg)
                .padding(horizontal = 12.dp, vertical = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (noteDraft.isEmpty()) {
                QuietLedgerText(
                    "例如：工资存一笔 / 应急取出（留空自动填充）",
                    token = TypeTokens.subheadline,
                    color = colors.labelTertiary,
                    tabular = false,
                )
            }
            BasicTextField(
                value = noteDraft,
                onValueChange = { if (it.length <= 40) noteDraft = it },
                singleLine = true,
                textStyle = TypeTokens.subheadline.style.copy(color = colors.label),
                cursorBrush = SolidColor(pinePrimary),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Spacer(Modifier.height(SheetSpec.ROW_GAP))
        SignedAmountField(
            label = "手动转入 / 转出（正数转入，负数转出）",
            hint = "例如 500 或 -200",
            value = transferDraft,
            onValueChange = { transferDraft = it },
            invalid = transferInvalid,
        )
        Spacer(Modifier.height(Dimens.inboxActionGap))
        ActionSubmitButton(
            label = "确认转入 / 转出",
            enabled = transferCents != null && transferCents != 0L,
            onClick = {
                val cents = transferCents ?: return@ActionSubmitButton
                if (cents == 0L) return@ActionSubmitButton
                val cleanNote = noteDraft.trim()
                transferDraft = ""
                noteDraft = ""
                onApplyDelta(cents, cleanNote)
            },
        )

        if (onOpenLedgerSavings != null) {
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier.fillMaxWidth()
                    .heightIn(min = Dimens.touchTargetMin)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button) {
                        onDismiss()
                        onOpenLedgerSavings()
                    },
                contentAlignment = Alignment.Center,
            ) {
                QuietLedgerText(
                    "前往「账单 · 存款」查看与管理全部记录 →",
                    token = TypeTokens.footnote.copy(weight = 600),
                    color = pinePrimary,
                    tabular = false,
                )
            }
        }
    }
}

@Composable
internal fun SheetGrabber() {
    Box(
        Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.padding(top = SheetSpec.GRABBER_TOP, bottom = SheetSpec.GRABBER_BOTTOM)
                .width(SheetSpec.GRABBER_WIDTH).height(SheetSpec.GRABBER_HEIGHT)
                .clip(RoundedCornerShape(SheetSpec.GRABBER_RADIUS)).background(QuietLedgerTheme.colors.separator),
        )
    }
}

@Composable
internal fun SheetHeader(kicker: String, title: String, onClose: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            QuietLedgerText(
                kicker,
                token = TypeTokens.labelSmall,
                color = colors.labelSecondary,
                modifier = Modifier.padding(bottom = SheetSpec.TITLE_GAP),
            )
            QuietLedgerText(title, token = TypeTokens.sheetTitle, color = colors.label, tabular = false, maxLines = 2)
        }
        QuietCloseHitArea(onClose = onClose, innerSize = SheetSpec.CLOSE_FRAME)
    }
}

@Composable
internal fun ActionSubmitButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val submitBg = if (QuietLedgerTheme.isDark) colors.green else PinePrimaryLight
    Box(
        Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
            .clip(RoundedCornerShape(Dimens.radiusCard))
            .background(submitBg.copy(alpha = if (enabled) 1f else 0.4f))
            .semantics { contentDescription = label }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        QuietLedgerText(label, token = TypeTokens.buttonLarge, color = colors.white, tabular = false)
    }
}
