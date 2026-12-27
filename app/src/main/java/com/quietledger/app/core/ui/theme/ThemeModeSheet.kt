package com.quietledger.app.core.ui.theme

import androidx.compose.foundation.background; import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*; import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape; import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons; import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api; import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet; import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable; import androidx.compose.ui.Alignment; import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip; import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription; import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * 外观档位选择弹层：跟随系统 / 浅色 / 深色。
 *
 * 首页齿轮图标的无障碍文案是「切换外观」，此前却只跳到「我的」页——按钮承诺了动作，实际什么也没做。
 * 这里补上真实入口：选中即回调，整 App 由 `AppRoot` 的 `QuietLedgerTheme(darkTheme = …)` 重组变色。
 *
 * 与 `AccountManageSheet` 同一套写法：`ModalBottomSheet` + 项目自有设计令牌，不引入新 UI 库；
 * 弹层内容独立成 [ThemeModeList]，不依赖 Dialog 窗口即可被单测直接测量。
 * **本文件不做任何档位换算**，判定全在 [ThemePreference]，UI 只负责展示与回调。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThemeModeSheet(
    current: ThemeMode,
    onDismiss: () -> Unit,
    onSelect: (ThemeMode) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary, scrimColor = colors.scrim, tonalElevation = 0.dp, dragHandle = null,
    ) {
        ThemeModeList(current, onDismiss, onSelect)
    }
}

/** 弹层内容：三行单选 + 说明 + 「完成」。 */
@Composable
fun ThemeModeList(
    current: ThemeMode,
    onDismiss: () -> Unit,
    onSelect: (ThemeMode) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
        .padding(start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX,
            top = 8.dp, bottom = Dimens.sheetPaddingBottom)) {
        // 拖动条与 `AccountManageSheet` 完全一致：36×5dp、separator 色、3dp 圆角。
        Box(Modifier.padding(top = 5.dp, bottom = 12.dp).width(36.dp).height(5.dp)
            .clip(RoundedCornerShape(3.dp)).background(colors.separator).align(Alignment.CenterHorizontally))
        QuietLedgerText("外观", token = TypeTokens.sheetTitle, color = colors.label, tabular = false)
        QuietLedgerText(
            "「跟随系统」随手机的深色模式自动切换；选「浅色」或「深色」后固定下来，重启 App 仍然生效。",
            token = TypeTokens.footnote, color = colors.labelSecondary, tabular = false, maxLines = 3,
            modifier = Modifier.padding(top = 6.dp, bottom = 10.dp),
        )
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // 顺序取自 ThemePreference.all：默认档（跟随系统）在最前。
            ThemePreference.all.forEach { mode ->
                ThemeModeRow(mode, selected = mode == current, onClick = { onSelect(mode) })
            }
        }
        // 原型 `.btn.btn-text.btn-lg`：透明底、label2 字、min-height 52px、16sp。
        Box(Modifier.fillMaxWidth().padding(top = 14.dp).heightIn(min = 52.dp)
            .clip(RoundedCornerShape(Dimens.radiusCard))
            .clickable(role = Role.Button, onClick = onDismiss), contentAlignment = Alignment.Center) {
            QuietLedgerText("完成", token = TypeTokens.buttonLarge, color = colors.labelSecondary, tabular = false)
        }
    }
}

/**
 * 单档行：整行可点，选中态用「蓝色 12% 底 + 『当前』文案 + 勾选图标」三重标识，
 * 不靠颜色单通道表达状态（色弱用户也能分辨）。
 */
@Composable
private fun ThemeModeRow(mode: ThemeMode, selected: Boolean, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val label = ThemePreference.label(mode)
    Row(Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
        .clip(RoundedCornerShape(Dimens.radiusCard))
        .background(if (selected) colors.blue.copy(alpha = ThemeSheetSpec.SELECTED_TINT) else colors.fill)
        .semantics { contentDescription = "外观 $label" + if (selected) "，已选" else "" }
        .clickable(role = Role.RadioButton, onClick = onClick)
        .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        QuietLedgerText(label, token = TypeTokens.footnote.copy(weight = 550), color = colors.label,
            tabular = false, maxLines = 1, modifier = Modifier.weight(1f))
        if (selected) {
            QuietLedgerText("当前", token = TypeTokens.caption2.copy(weight = 600), color = colors.blue,
                tabular = false, maxLines = 1)
            Icon(Icons.Filled.Check, contentDescription = null, tint = colors.blue,
                modifier = Modifier.size(ThemeSheetSpec.CHECK))
        }
    }
}

/** 弹层局部数值：间距沿用 `Dimens` 既有档位，只把「选中底透明度 / 勾选图标」两个局部值收在这里。 */
private object ThemeSheetSpec {
    const val SELECTED_TINT = 0.12f
    val CHECK = 16.dp
}
