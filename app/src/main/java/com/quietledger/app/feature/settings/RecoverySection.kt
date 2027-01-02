package com.quietledger.app.feature.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerCard
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.capture.CaptureStatus
import com.quietledger.app.feature.capture.ListenerRecovery

internal data class RecoveryOptions(
    val boot: Boolean, val reconnect: Boolean, val status: Boolean, val canPost: Boolean, val hidden: Boolean,
) {
    companion object {
        fun read(context: Context): RecoveryOptions {
            val recovery = ListenerRecovery.get(context)
            return RecoveryOptions(recovery.boot, recovery.reconnect, recovery.showStatus,
                CaptureStatus.allowed(context), RecentTaskVisibility.hidden(context))
        }
    }
}

@Composable
internal fun RecoverySection(options: RecoveryOptions, recovery: ListenerRecovery, onRefresh: () -> Unit) {
    val context = LocalContext.current
    val colors = QuietLedgerTheme.colors
    var error by remember { mutableStateOf<String?>(null) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        recovery.showStatus = it && CaptureStatus.allowed(context)
        onRefresh()
    }
    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            QuietLedgerText("后台与任务卡片", token = TypeTokens.captionStrong, color = colors.label)
            QuietLedgerText("全部可选。仅在已有授权时请求连接，系统决定是否连接。不能保证常驻或补回错过的通知。",
                token = TypeTokens.footnote, color = colors.labelSecondary, modifier = Modifier.padding(top = 6.dp))
            RecoverySwitch("开机恢复", "收到开机完成广播后，若未连接，向系统请求一次重连。", options.boot) {
                error = if (recovery.setBoot(it)) null else "系统未能更改开机恢复，请重试。"
                onRefresh()
            }
            RecoverySwitch("断线自动重连", "收到断开回调后，进程存活时最多尝试三次。", options.reconnect) {
                recovery.reconnect = it
                onRefresh()
            }
            RecoverySwitch("常驻状态通知", "只显示上次检查结果。「停止恢复和提示」会关闭本项和上面两项，系统授权和短信开关保持不变。", options.status) {
                if (it && Build.VERSION.SDK_INT >= 33 &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    recovery.showStatus = it && CaptureStatus.allowed(context)
                    onRefresh()
                }
            }
            if (!options.canPost) {
                TextButton(onClick = {
                    val channel = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        .putExtra(Settings.EXTRA_CHANNEL_ID, CaptureStatus.CHANNEL)
                    launchSettings(context, if (options.status) listOf(channel) + grantSettings(context, GrantItem.POST)
                        else grantSettings(context, GrantItem.POST))
                }) {
                    QuietLedgerText("无法显示状态通知，检查发送权限和通知渠道", token = TypeTokens.footnote, color = colors.blue)
                }
            }
            RecoverySwitch("隐藏最近任务卡片", "仅隐藏本应用的任务卡。仍可从桌面图标或通知返回，关闭即可恢复。", options.hidden) {
                error = if (RecentTaskVisibility.apply(context, it)) null else "系统未能更改任务卡片，请重试。"
                onRefresh()
            }
            error?.let { QuietLedgerText(it, token = TypeTokens.footnote, color = colors.orange) }
        }
    }
}

@Composable
private fun RecoverySwitch(title: String, body: String, on: Boolean, update: (Boolean) -> Unit) {
    val colors = QuietLedgerTheme.colors
    Row(Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
        .toggleable(value = on, role = Role.Switch, onValueChange = update)
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            QuietLedgerText(title, token = TypeTokens.captionStrong, color = colors.label)
            QuietLedgerText(body, token = TypeTokens.footnote, color = colors.labelSecondary,
                modifier = Modifier.padding(top = 4.dp))
        }
        Switch(checked = on, onCheckedChange = null, colors = SwitchDefaults.colors(
            checkedTrackColor = QuietLedgerTheme.accentFill, checkedThumbColor = colors.white))
    }
}
