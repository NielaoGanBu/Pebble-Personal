package com.quietledger.app.feature.settings

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.core.update.UpdateInstaller
import kotlinx.coroutines.launch

@Composable
fun UpdateHost(state: UpdateUiState, viewModel: UpdateViewModel) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    fun open(intent: Intent) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        runCatching { context.startActivity(intent) }.onFailure { viewModel.launchFailed() }
    }

    UpdateSheet(
        state = state,
        onDismiss = viewModel::dismiss,
        onRetry = viewModel::retry,
        onDownload = viewModel::download,
        onInstall = { scope.launch { viewModel.prepareInstall()?.let(::open) } },
        onOpenUnknownSources = { open(UpdateInstaller.unknownSourcesIntent(context)) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateSheet(
    state: UpdateUiState,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    onDownload: () -> Unit,
    onInstall: () -> Unit,
    onOpenUnknownSources: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    var confirmInstall by remember { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary,
        scrimColor = colors.scrim,
        tonalElevation = 0.dp,
        dragHandle = null,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 22.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            QuietLedgerText("应用更新", token = TypeTokens.sheetTitle, color = colors.label)
            when (state.status) {
                UpdateStatus.CHECKING -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        QuietLedgerText(state.message ?: "正在检查 GitHub 正式版", color = colors.labelSecondary)
                    }
                }
                UpdateStatus.UP_TO_DATE -> {
                    QuietLedgerText(state.message ?: "当前已是最新正式版", color = colors.labelSecondary)
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
                UpdateStatus.AVAILABLE -> {
                    val release = state.release
                    if (release != null) {
                        QuietLedgerText(
                            "Pebble Personal v${release.versionName}",
                            token = TypeTokens.subheadline,
                            color = colors.label,
                        )
                        QuietLedgerText(
                            "版本代码 ${release.versionCode} · ${release.apkName}",
                            token = TypeTokens.footnote,
                            color = colors.labelSecondary,
                        )
                        ReleaseNotesText(release.releaseNotes)
                        Button(onClick = onDownload, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("下载更新")
                        }
                        TextButton(onClick = onDismiss, Modifier.fillMaxWidth()) { Text("稍后") }
                    }
                }
                UpdateStatus.DOWNLOADING -> {
                    QuietLedgerText(state.message ?: "正在下载更新", color = colors.labelSecondary)
                    val progress = state.progress
                    if (progress == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(
                            progress = { progress / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        QuietLedgerText("下载进度 $progress%", color = colors.labelSecondary)
                    }
                    TextButton(onClick = onDismiss, Modifier.fillMaxWidth()) { Text("收起，稍后在「检查更新」查看") }
                }
                UpdateStatus.READY_TO_INSTALL -> {
                    state.release?.let { release ->
                        QuietLedgerText(
                            "v${release.versionName} 已下载完成",
                            token = TypeTokens.subheadline,
                            color = colors.label,
                        )
                    }
                    if (state.unknownSourcesRequired) {
                        QuietLedgerText(
                            "请在系统设置中允许 Pebble 安装未知应用，返回后仍需确认安装。可随时撤销授权。",
                            color = colors.labelSecondary,
                        )
                        Button(onClick = onOpenUnknownSources, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("前往系统授权")
                        }
                    } else {
                        Button(
                            onClick = { confirmInstall = true },
                            enabled = !state.verifying,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text(if (state.verifying) "正在核对更新包…" else "安装更新") }
                    }
                    state.message?.let { QuietLedgerText(it, color = colors.labelSecondary, token = TypeTokens.footnote) }
                    TextButton(onClick = onDismiss, Modifier.fillMaxWidth()) { Text("稍后") }
                }
                UpdateStatus.OFFLINE, UpdateStatus.FAILED -> {
                    QuietLedgerText(
                        state.message ?: "更新暂时不可用",
                        color = if (state.status == UpdateStatus.OFFLINE) colors.labelSecondary else colors.red,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onDismiss) { Text("关闭") }
                        TextButton(onClick = onRetry) { Text("重试") }
                    }
                }
                UpdateStatus.IDLE -> TextButton(onClick = onDismiss) { Text("关闭") }
            }
        }
    }
    if (confirmInstall) {
        AlertDialog(
            onDismissRequest = { confirmInstall = false },
            title = { QuietLedgerText("确认安装更新", token = TypeTokens.subheadline) },
            text = { QuietLedgerText("将打开 Android 系统安装器。请核对应用并在系统中确认，也可以取消。", tabular = false) },
            confirmButton = {
                TextButton(onClick = {
                    confirmInstall = false
                    onInstall()
                }) { QuietLedgerText("确认安装", tabular = false) }
            },
            dismissButton = { TextButton(onClick = { confirmInstall = false }) { QuietLedgerText("取消", tabular = false) } },
        )
    }
}

@Composable
private fun ReleaseNotesText(notes: String) {
    val colors = QuietLedgerTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        QuietLedgerText("版本说明", token = TypeTokens.footnote.copy(weight = 600), color = colors.label)
        QuietLedgerText(
            remember(notes) { notes.replace(Regex("""(?m)^#{1,6} +"""), "").replace("**", "").replace("`", "") },
            modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
            token = TypeTokens.footnote,
            color = colors.labelSecondary,
            tabular = false,
        )
    }
}
