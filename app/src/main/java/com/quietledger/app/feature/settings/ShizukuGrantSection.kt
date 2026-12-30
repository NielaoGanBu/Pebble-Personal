package com.quietledger.app.feature.settings

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerCard
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.capture.LedgerNotificationListener
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal fun grantSettings(context: Context, item: GrantItem): List<Intent> = buildList {
    when (item) {
        GrantItem.SMS -> Unit // 下方统一回退至本应用详情。
        GrantItem.POST -> add(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        GrantItem.LISTENER -> {
            if (Build.VERSION.SDK_INT >= 30) {
                val component = ComponentName(context, LedgerNotificationListener::class.java)
                add(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString()))
            }
            add(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }
}

internal fun openGrantSettings(context: Context, item: GrantItem) =
    launchSettings(context, grantSettings(context, item))

internal fun launchSettings(context: Context, targets: List<Intent>) {
    val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
    for (intent in targets + details) {
        if (runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
    Toast.makeText(context, "无法打开对应页面，请从系统设置中查看 Pebble 的权限", Toast.LENGTH_LONG).show()
}

@Composable
internal fun ShizukuGrantSection(
    snapshot: GrantSnapshot,
    onRefresh: () -> Unit,
    newSession: (Context) -> GrantSession = ::ShizukuGrantSession,
) {
    val context = LocalContext.current
    val colors = QuietLedgerTheme.colors
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var confirming by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf<Job?>(null) }
    var results by remember { mutableStateOf(emptyMap<GrantItem, GrantResult>()) }
    var cancelled by remember { mutableStateOf(false) }
    val sdk = Build.VERSION.SDK_INT
    val choices = GrantItem.entries.filter { it.supported(sdk) && it !in snapshot.granted && it !in snapshot.restricted }

    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            QuietLedgerText("Shizuku 一键授权", token = TypeTokens.captionStrong, color = colors.label)
            QuietLedgerText("可选。需安装并启动 Shizuku（API 13 及以上），也可点下方各项手动设置。授权不会更改银行短信记账开关。",
                token = TypeTokens.footnote, color = colors.labelSecondary, modifier = Modifier.padding(top = 6.dp))
            for (item in GrantItem.entries) {
                val status = when {
                    item == GrantItem.POST && sdk < 33 -> "无需运行时授权"
                    item in snapshot.granted -> "已授权"
                    item in snapshot.restricted -> "受系统限制，请手动确认"
                    !item.supported(sdk) -> "需手动开启"
                    else -> "未授权"
                }
                val actual = if (item == GrantItem.POST && !snapshot.notificationsEnabled) " · 通知已关闭" else ""
                Column(Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                    .clickable(role = Role.Button) { openGrantSettings(context, item) }.padding(vertical = 8.dp)) {
                    QuietLedgerText("${item.title} · $status$actual", token = TypeTokens.footnote, color = colors.blue)
                    results[item]?.let { result ->
                        QuietLedgerText("上次操作 · ${result.label}", token = TypeTokens.labelSmall,
                            color = colors.labelSecondary)
                    }
                }
            }
            if (running != null) {
                QuietLedgerText("正在等待 Shizuku 许可或系统回读。取消会停止后续操作，已提交的授权仍可能生效。",
                    token = TypeTokens.footnote, color = colors.labelSecondary)
                TextButton(onClick = { cancelled = true; running?.cancel() }) { Text("取消本次操作") }
            } else {
                if (cancelled) QuietLedgerText("已取消，请以上方当前权限为准。", token = TypeTokens.footnote,
                    color = colors.labelSecondary)
                TextButton(enabled = choices.isNotEmpty(), onClick = { onRefresh(); confirming = true }) {
                    Text(if (choices.isEmpty()) "没有可协助授权的项目" else "选择本次授权")
                }
            }
        }
    }

    if (confirming) {
        GrantConfirmation(choices, onDismiss = { confirming = false }) { selection ->
            if (running != null) return@GrantConfirmation
            confirming = false
            cancelled = false
            results = emptyMap()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    results = grantSelected(selection, sdk, { it.granted(context) }, newSession(context),
                        beforeGrant = { lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED } })
                } finally {
                    running = null
                    onRefresh()
                }
            }
            running = job
            job.start()
        }
    }
}

@Composable
private fun GrantConfirmation(choices: List<GrantItem>, onDismiss: () -> Unit, onConfirm: (Set<GrantItem>) -> Unit) {
    val colors = QuietLedgerTheme.colors
    var selected by remember(choices) { mutableStateOf(emptySet<GrantItem>()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.bgSecondary,
        titleContentColor = colors.label,
        textContentColor = colors.labelSecondary,
        title = { Text("允许 Shizuku 协助授权？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("仅为当前用户的 Pebble 办理本次勾选项。首次需在 Shizuku 中允许请求。该许可权限较高，可能持续有效。在管理器中撤销此许可不会撤销已授予的系统权限。")
                choices.forEach { item ->
                    Row(Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                        .toggleable(value = item in selected, role = Role.Checkbox) { check ->
                            selected = if (check) selected + item else selected - item
                        }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = item in selected, onCheckedChange = null)
                        Text("${item.title}\n${item.purpose}", Modifier.weight(1f).padding(start = 8.dp))
                    }
                }
                Text("不会打开短信记账开关。无障碍、受限项目和不支持的访问请到系统设置手动确认。")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = colors.label) } },
        confirmButton = {
            TextButton(enabled = selected.isNotEmpty(), onClick = { onConfirm(selected.toSet()) }) {
                Text("确认授权（${selected.size}）")
            }
        },
    )
}
