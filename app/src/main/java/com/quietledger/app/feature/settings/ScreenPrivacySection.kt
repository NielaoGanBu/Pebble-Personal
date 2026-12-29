package com.quietledger.app.feature.settings

import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerCard
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TypeTokens

@Composable
fun ScreenPrivacySection() {
    val context = LocalContext.current
    val store = remember(context) { ScreenPrivacyStore(context) }
    var secure by remember(store) { mutableStateOf(store.deviceSecure == true) }
    var protect by remember(store) { mutableStateOf(store.protectScreen) }
    var lock by remember(store) { mutableStateOf(store.appLockEnabled) }
    var amounts by remember(store) { mutableStateOf(store.showWidgetAmounts) }
    var count by remember(store) { mutableStateOf(store.showWidgetCount) }
    LifecycleResumeEffect(store) {
        secure = store.deviceSecure == true
        onPauseOrDispose { }
    }
    DisposableEffect(store) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            protect = store.protectScreen
            lock = store.appLockEnabled
            amounts = store.showWidgetAmounts
            count = store.showWidgetCount
        }
        store.prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { store.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    Column(Modifier.fillMaxWidth().padding(bottom = SettingsSpec.GROUP_GAP)) {
        QuietLedgerText("屏幕隐私", token = SettingsSpec.GROUP_TITLE, color = QuietLedgerTheme.colors.labelSecondary,
            modifier = Modifier.padding(start = SettingsSpec.GROUP_INSET, bottom = 6.dp).semantics { heading() })
        QuietLedgerCard(Modifier.fillMaxWidth()) {
            Column {
                PrivacySwitch("屏幕保护", "阻止截图、录屏和最近任务预览", protect) { store.protectScreen = it }
                PrivacyDivider()
                PrivacySwitch("应用锁", if (secure) "打开或返回时验证生物识别或锁屏密码" else "请先在系统设置中设置锁屏密码",
                    lock, enabled = secure || lock) { store.setAppLock(it) }
                PrivacyDivider()
                PrivacySwitch("小组件显示金额", "包括今日可花、预算进度和净资产", amounts) { store.showWidgetAmounts = it }
                PrivacyDivider()
                PrivacySwitch("小组件显示待核对笔数", null, count) { store.showWidgetCount = it }
            }
        }
        QuietLedgerText("应用锁不会遮挡桌面小组件。移除锁屏密码后，需重新设置密码才能解锁。",
            token = SettingsSpec.DETAIL, color = QuietLedgerTheme.colors.labelSecondary,
            modifier = Modifier.padding(horizontal = SettingsSpec.GROUP_INSET).padding(top = 6.dp))
    }
}

@Composable
internal fun AppLockScreen(
    message: String?,
    onUnlock: () -> Unit,
    onCredential: (() -> Unit)?,
    onSecuritySettings: (() -> Unit)?,
) {
    val colors = QuietLedgerTheme.colors
    Column(
        Modifier.fillMaxSize().background(colors.bgGrouped).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        QuietLedgerText("Pebble 已锁定", token = TypeTokens.sheetTitle, color = colors.label)
        QuietLedgerText(message ?: "请验证身份后查看账本", token = TypeTokens.footnote, color = colors.labelSecondary)
        TextButton(onClick = onUnlock) {
            QuietLedgerText("解锁", token = TypeTokens.buttonLarge, color = QuietLedgerTheme.accentFill)
        }
        if (onCredential != null) {
            TextButton(onClick = onCredential) {
                QuietLedgerText("使用锁屏密码", token = TypeTokens.button, color = colors.label)
            }
        }
        if (onSecuritySettings != null) {
            TextButton(onClick = onSecuritySettings) {
                QuietLedgerText("前往系统安全设置", token = TypeTokens.button, color = colors.label)
            }
        }
    }
}

@Composable
private fun PrivacyDivider() {
    Box(Modifier.fillMaxWidth().padding(start = SettingsSpec.ROW_PADDING_X).height(Dimens.tabBarTopLine)
        .background(QuietLedgerTheme.colors.separator))
}

@Composable
private fun PrivacySwitch(title: String, detail: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val colors = QuietLedgerTheme.colors
    Row(Modifier.fillMaxWidth().heightIn(min = SettingsSpec.ROW_HEIGHT)
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
        .padding(horizontal = SettingsSpec.ROW_PADDING_X, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(SettingsSpec.ROW_GAP)) {
        Column(Modifier.weight(1f)) {
            QuietLedgerText(title, token = SettingsSpec.TITLE, color = if (enabled) colors.label else colors.labelSecondary)
            detail?.let { QuietLedgerText(it, token = SettingsSpec.DETAIL, color = colors.labelSecondary) }
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = null,
            colors = SwitchDefaults.colors(checkedThumbColor = colors.white, checkedTrackColor = QuietLedgerTheme.accentFill))
    }
}
