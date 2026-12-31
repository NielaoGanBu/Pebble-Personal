package com.quietledger.app.feature.settings

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.quietledger.app.core.ui.theme.QuietLedgerCard
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TypeTokens
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun BackgroundProtectionSection(
    snapshot: BackgroundSnapshot,
    onRefresh: () -> Unit,
    newSession: (Context) -> BackgroundSession = ::ShizukuGrantSession,
    read: (Context) -> BackgroundSnapshot = { BackgroundSnapshot.read(it) },
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val colors = QuietLedgerTheme.colors
    var confirming by remember { mutableStateOf<BatteryAction?>(null) }
    var running by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    // Android 不记录豁免来源。只在本页连续可见、可证明刚由本次点击添加时提供直接撤销。
    var owned by remember { mutableStateOf(false) }
    var generation by remember { mutableStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                generation++
                if (owned && running != null) {
                    message = "已离开页面，请核对当前系统状态"
                    running?.cancel()
                }
                owned = false
                confirming = null
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(snapshot.exempt, snapshot.eligible) {
        if (snapshot.exempt != true || !snapshot.eligible) owned = false
    }
    val action = when {
        !snapshot.eligible -> null
        snapshot.exempt == false -> BatteryAction.ENABLE
        snapshot.exempt == true && owned -> BatteryAction.UNDO
        else -> null
    }
    val status = when (snapshot.exempt) {
        true -> "已豁免电池优化"
        false -> "未豁免电池优化"
        null -> "电池优化状态未知"
    }
    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            QuietLedgerText("后台运行保护 · $status", token = TypeTokens.captionStrong, color = colors.label)
            QuietLedgerText("可选，默认不申请。豁免可减少部分待机限制，可能增加耗电。无法保证常驻或绕过强行停止，不会开启短信记账。",
                token = TypeTokens.footnote, color = colors.labelSecondary, modifier = Modifier.padding(top = 6.dp))
            QuietLedgerText(if (snapshot.connected) "Shizuku 已连接，操作时检查许可" else "Shizuku 未连接，可手动设置",
                token = TypeTokens.footnote, color = colors.labelSecondary, modifier = Modifier.padding(top = 6.dp))
            if (!snapshot.eligible || snapshot.exempt == null) {
                QuietLedgerText("协助仅适用于 Android 12 及以上、可核实的单用户设备。请在系统中查看。",
                    token = TypeTokens.footnote, color = colors.labelSecondary)
            } else if (snapshot.exempt == true && !owned) {
                QuietLedgerText("保留已有豁免。若要关闭，请在系统设置中为 Pebble 恢复电池优化。",
                    token = TypeTokens.footnote, color = colors.labelSecondary)
            }
            message?.let {
                QuietLedgerText("上次操作 · $it", token = TypeTokens.labelSmall, color = colors.labelSecondary)
            }
            if (running != null) {
                QuietLedgerText("正在等待许可和系统回读。取消后已提交的操作仍可能生效。",
                    token = TypeTokens.footnote, color = colors.labelSecondary)
                TextButton(onClick = { message = "已取消，请核对当前系统状态"; running?.cancel() }) { Text("取消本次协助") }
            } else {
                if (action != null) {
                    TextButton(onClick = { onRefresh(); confirming = action }) {
                        Text(if (action == BatteryAction.ENABLE) "用 Shizuku 申请豁免" else "撤销本次豁免")
                    }
                }
                TextButton(onClick = {
                    owned = false
                    launchSettings(context, listOf(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)))
                }) { Text("系统电池优化设置") }
            }
        }
    }
    val pending = confirming ?: return
    val enable = pending == BatteryAction.ENABLE
    AlertDialog(
        onDismissRequest = { confirming = null },
        containerColor = colors.bgSecondary,
        titleContentColor = colors.label,
        textContentColor = colors.labelSecondary,
        title = { Text(if (enable) "允许 Pebble 减少待机限制？" else "恢复 Pebble 的电池优化？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(if (enable) "只为本机的 Pebble 申请电池优化豁免，可能增加耗电。豁免可在重启后保留。离开本页后请在系统设置中关闭。"
                    else "只撤销本页刚为 Pebble 添加的豁免。恢复优化后，系统可能延迟后台任务。")
                Text("首次使用需允许 Shizuku 的高权限请求。许可可能持续有效，撤销许可不会还原豁免。不修改采集开关或其他应用。")
            }
        },
        dismissButton = { TextButton(onClick = { confirming = null }) { Text("取消", color = colors.label) } },
        confirmButton = {
            TextButton(enabled = running == null && action == pending, onClick = {
                if (running != null || action != pending) return@TextButton
                confirming = null
                message = null
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    var dispatchGeneration = -1
                    try {
                        val result = changeBackground(pending, newSession(context), { read(context) }, { owned },
                            beforeChange = {
                                lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
                                dispatchGeneration = generation
                            })
                        if (result == GrantResult.GRANTED) {
                            owned = enable && dispatchGeneration == generation
                        } else if (enable || result == GrantResult.ALREADY) {
                            owned = false
                        }
                        message = when (result) {
                            GrantResult.GRANTED -> if (enable) "已核实豁免" else "已核实恢复优化"
                            GrantResult.ALREADY -> "系统状态已变，无需操作"
                            GrantResult.UNCHANGED -> "未核实生效，请到系统设置确认"
                            GrantResult.RESTRICTED -> "无法核实单用户或受系统限制，请手动确认"
                            GrantResult.FAILED -> "操作失败，请手动设置"
                            else -> result.label
                        }
                    } finally {
                        running = null
                        onRefresh()
                    }
                }
                running = job
                job.start()
            }) { Text(if (enable) "确认申请" else "确认撤销") }
        },
    )
}
