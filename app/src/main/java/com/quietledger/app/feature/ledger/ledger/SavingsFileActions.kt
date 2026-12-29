package com.quietledger.app.feature.ledger.ledger

import android.content.ContentResolver
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.backup.BackupDocument
import com.quietledger.app.core.backup.rememberManualBackupActions
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.feature.ledger.home.SavingsFundStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_BYTES = 16 * 1024 * 1024

internal fun readSavingsFile(resolver: ContentResolver, uri: Uri): String =
    BackupDocument.read(resolver, uri, MAX_BYTES)

internal fun writeSavingsFile(resolver: ContentResolver, uri: Uri, text: String) =
    BackupDocument.write(resolver, uri, text, MAX_BYTES)

@Composable
internal fun SavingsFileActions(problem: String?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = QuietLedgerTheme.colors
    var pending by remember { mutableStateOf<SavingsFundStore.Preview?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun perform(action: () -> Pair<SavingsFundStore.Preview?, String?>) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val (preview, message) = withContext(Dispatchers.IO) { action() }
                pending = preview
                if (message != null) Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(context, savingsImportError(e), Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }

    val files = rememberManualBackupActions(
        name = "存款基金",
        fileName = { "存款基金-${System.currentTimeMillis()}.json" },
        maxBytes = MAX_BYTES,
        exportText = { SavingsFundStore.exportText(context) },
        onImport = { text -> perform { SavingsFundStore.preview(context, text) to null } },
        onMessage = { Toast.makeText(context, it, Toast.LENGTH_LONG).show() },
        read = { readSavingsFile(context.contentResolver, it) },
        write = { uri, text -> writeSavingsFile(context.contentResolver, uri, text) },
    )
    val ready = !busy && !files.busy

    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            QuietLedgerText("存款记录文件", token = TypeTokens.subheadline, color = colors.label)
            QuietLedgerText(problem ?: "用口令加密备份全部存款流水和备注，也可导入旧版明文文件。",
                token = TypeTokens.footnote, color = if (problem == null) colors.labelSecondary else colors.red)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton(enabled = ready && problem == null, onClick = files.backup) {
                    QuietLedgerText("加密导出", token = TypeTokens.button,
                        color = if (!ready || problem != null) colors.labelTertiary else colors.blue)
                }
                TextButton(enabled = ready, onClick = files.restore) {
                    QuietLedgerText("导入文件", token = TypeTokens.button, color = if (ready) colors.blue else colors.labelTertiary)
                }
            }
        }
    }
    pending?.let { plan ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { QuietLedgerText("核对存款文件", token = TypeTokens.sheetTitle, color = colors.label) },
            text = {
                val summary = if (plan.recovering) "将保留损坏原文，按文件恢复存款。"
                    else "补入 ${plan.added} 笔，跳过相同的 ${plan.count - plan.added} 笔。本机记录保留，已删除的记录可能重新出现。"
                QuietLedgerText("文件共 ${plan.count} 笔 · ${Money.formatYuan(plan.fileBalance)}\n$summary\n导入后余额 ${Money.formatYuan(plan.balance)}",
                    token = TypeTokens.subheadline, color = colors.label)
            },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    perform {
                        val result = SavingsFundStore.confirm(context, plan)
                        null to (result.problem ?: "存款已更新，新增 ${plan.added} 笔")
                    }
                }) { QuietLedgerText("确认导入", token = TypeTokens.button, color = colors.blue) }
            },
            dismissButton = { TextButton(onClick = { pending = null }) {
                QuietLedgerText("取消", token = TypeTokens.button, color = colors.labelSecondary)
            } },
        )
    }
}

/** 只展示应用定义的操作提示，不把解析器、存储服务或系统返回的异常原文交给 Toast。 */
internal fun savingsImportError(error: Exception): String = when (error) {
    is ArithmeticException -> "余额超出范围"
    is org.json.JSONException, is java.nio.charset.CharacterCodingException -> "存款文件格式错误"
    is IllegalStateException, is IllegalArgumentException -> when (error.message) {
        "本机记录已变化，请重新选择文件核对" -> "本机记录已变化，请重新选择文件核对"
        "同一笔存款内容冲突，未导入" -> "同一笔存款内容冲突，未导入"
        "不可使用空文件恢复损坏的存款记录" -> "不可使用空文件恢复损坏的存款记录"
        else -> "存款文件不受支持或校验失败，请检查文件"
    }
    else -> "无法读写文件，请检查位置与可用空间"
}
