package com.quietledger.app.feature.ledger.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerCard
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.ThemeMode
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.ledger.common.GlyphKind
import com.quietledger.app.feature.ledger.common.LedgerGlyph
import com.quietledger.app.feature.ledger.ledger.SheetSpec

/** 首页右上角小齿轮弹出的设置页：两个独立小卡片，分别嵌套「外观」与「修改预算和存款」。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeSettingsSheet(
    currentTheme: ThemeMode,
    monthKey: String,
    currentBudget: BudgetConfigEntity?,
    onDismiss: () -> Unit,
    onSelectTheme: (ThemeMode) -> Unit,
    onSaveBudget: (BudgetConfigEntity) -> Unit,
    initialExpandedBudget: Boolean = false,
    budgetPoolSpentCents: Long = 0L,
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
        HomeSettingsContent(
            currentTheme = currentTheme,
            monthKey = monthKey,
            currentBudget = currentBudget,
            onDismiss = onDismiss,
            onSelectTheme = onSelectTheme,
            onSaveBudget = onSaveBudget,
            initialExpandedBudget = initialExpandedBudget,
            budgetPoolSpentCents = budgetPoolSpentCents,
        )
    }
}

private enum class SettingsSection { THEME, BUDGET }

@Composable
fun HomeSettingsContent(
    currentTheme: ThemeMode,
    monthKey: String,
    currentBudget: BudgetConfigEntity?,
    onDismiss: () -> Unit,
    onSelectTheme: (ThemeMode) -> Unit,
    onSaveBudget: (BudgetConfigEntity) -> Unit,
    initialExpandedBudget: Boolean = false,
    budgetPoolSpentCents: Long = 0L,
) {
    val colors = QuietLedgerTheme.colors
    var expandedSection by remember(initialExpandedBudget) {
        mutableStateOf(if (initialExpandedBudget) SettingsSection.BUDGET else null)
    }
    var limitDraft by remember(monthKey, currentBudget) {
        mutableStateOf(currentBudget?.let { BudgetSetup.toInput(it.monthlyLimitCents) } ?: "")
    }
    var reserveDraft by remember(monthKey, currentBudget) {
        mutableStateOf(currentBudget?.let { BudgetSetup.toInput(it.fixedReserveCents) } ?: "")
    }

    val themeLabel = when (currentTheme) {
        ThemeMode.SYSTEM -> "跟随系统"
        ThemeMode.LIGHT -> "浅色"
        ThemeMode.DARK -> "深色"
    }
    val budgetSummary = if (currentBudget != null) {
        "月预算 ${Money.formatYuan(currentBudget.monthlyLimitCents)} · 固定存款 ${Money.formatYuan(currentBudget.fixedReserveCents)}"
    } else {
        "尚未配置"
    }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX,
                top = SheetSpec.PADDING_TOP, bottom = Dimens.sheetPaddingBottom),
    ) {
        SheetGrabber()
        SheetHeader(kicker = BudgetSetup.monthLabel(monthKey), title = "设置", onClose = onDismiss)
        Spacer(Modifier.height(Dimens.cardGap))

        // 小卡片 1：外观设置（手风琴互斥展开）
        SettingsAccordionCard(
            title = "外观",
            subtitle = "当前：$themeLabel",
            expanded = expandedSection == SettingsSection.THEME,
            onToggle = {
                expandedSection = if (expandedSection == SettingsSection.THEME) null else SettingsSection.THEME
            },
        ) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    ThemeMode.SYSTEM to "跟随系统",
                    ThemeMode.LIGHT to "浅色外观",
                    ThemeMode.DARK to "深色外观",
                ).forEach { (mode, title) ->
                    val selected = mode == currentTheme
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                            .clip(RoundedCornerShape(Dimens.radiusCard))
                            .background(if (selected) colors.green.copy(alpha = 0.14f) else colors.fill)
                            .semantics { contentDescription = title }
                            .clickable(role = Role.RadioButton) { onSelectTheme(mode) }
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QuietLedgerText(
                            title,
                            token = TypeTokens.footnote.copy(weight = if (selected) 600 else 500),
                            color = if (selected) colors.green else colors.label,
                            tabular = false,
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            LedgerGlyph(GlyphKind.CHECK, colors.green, Modifier.size(16.dp))
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(Dimens.cardGap))

        // 小卡片 2：修改预算和存款（手风琴互斥展开，复用 BudgetConfigFormFields，支持负数）
        SettingsAccordionCard(
            title = "修改预算和存款",
            subtitle = budgetSummary,
            expanded = expandedSection == SettingsSection.BUDGET,
            onToggle = {
                expandedSection = if (expandedSection == SettingsSection.BUDGET) null else SettingsSection.BUDGET
            },
        ) {
            BudgetConfigFormFields(
                limitDraft = limitDraft,
                onLimitChange = { limitDraft = it },
                reserveDraft = reserveDraft,
                onReserveChange = { reserveDraft = it },
                monthKey = monthKey,
                onSave = onSaveBudget,
                spentCents = budgetPoolSpentCents,
            )
        }
    }
}

@Composable
private fun SettingsAccordionCard(
    title: String,
    subtitle: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            SettingsCardToggleRow(
                title = title,
                subtitle = subtitle,
                expanded = expanded,
                onToggle = onToggle,
            )
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(animationSpec = tween(220)) + fadeIn(animationSpec = tween(180)),
                exit = shrinkVertically(animationSpec = tween(220)) + fadeOut(animationSpec = tween(150)),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                    content = content,
                )
            }
        }
    }
}

@Composable
private fun SettingsCardToggleRow(
    title: String,
    subtitle: String,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 270f else 90f,
        animationSpec = tween(durationMillis = 220),
        label = "settings_arrow_rotation",
    )
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = Dimens.touchTargetMin)
            .semantics { contentDescription = title }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onToggle,
            )
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            QuietLedgerText(title, token = TypeTokens.subheadline.copy(weight = 600), color = colors.label, tabular = false)
            QuietLedgerText(
                subtitle,
                token = TypeTokens.caption2,
                color = colors.labelSecondary,
                tabular = false,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Box(Modifier.padding(start = 8.dp)) {
            LedgerGlyph(
                kind = GlyphKind.CHEVRON,
                color = colors.labelSecondary,
                modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = arrowRotation },
            )
        }
    }
}
