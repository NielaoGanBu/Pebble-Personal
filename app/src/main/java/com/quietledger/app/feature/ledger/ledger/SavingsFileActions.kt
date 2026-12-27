package com.quietledger.app.feature.ledger.ledger

import android.content.ContentResolver
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.feature.ledger.home.SavingsFundStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

private const val MAX_BYTES = 16 * 1024 * 1024

internal fun readSavingsFile(resolver: ContentResolver, uri: Uri): String {
    val input = resolver.openInputStream(uri) ?: error("无法打开文件")
    return input.use {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = it.read(buffer)
            if (n < 0) break
            require(out.size() + n <= MAX_BYTES) { "文件超过 16 MB" }
            out.write(buffer, 0, n)
        }
        out.toByteArray().decodeToString(throwOnInvalidSequence = true)
    }
}

internal fun writeSavingsFile(resolver: ContentResolver, uri: Uri, text: String) {
    val bytes = text.encodeToByteArray()
    require(bytes.size <= MAX_BYTES) { "文件超过 16 MB" }
    val output = resolver.openOutputStream(uri, "wt") ?: error("无法创建文件")
    output.use { it.write(bytes) }
}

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
                val reason = when (e) {
                    is IllegalArgumentException, is IllegalStateException -> e.message
                    is org.json.JSONException, is java.nio.charset.CharacterCodingException -> "存款文件格式错误"
                    is ArithmeticException -> "余额超出范围"
                    else -> "无法读写文件，请检查位置与可用空间"
                }
                Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) perform {
            writeSavingsFile(context.contentResolver, uri, SavingsFundStore.exportText(context))
            null to "已导出存款记录"
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform {
            SavingsFundStore.preview(context, readSavingsFile(context.contentResolver, uri)) to null
        }
    }

    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            QuietLedgerText("存款记录文件", token = TypeTokens.subheadline, color = colors.label)
            QuietLedgerText(problem ?: "单独备份全部存款流水和备注。文件为明文，请妥善保管。",
                token = TypeTokens.footnote, color = if (problem == null) colors.labelSecondary else colors.red)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton(enabled = !busy && problem == null, onClick = {
                    save.launch("存款基金-${System.currentTimeMillis()}.json")
                }) { QuietLedgerText("导出文件", token = TypeTokens.button,
                    color = if (busy || problem != null) colors.labelTertiary else colors.green) }
                TextButton(enabled = !busy, onClick = {
                    open.launch(arrayOf("application/json", "text/*", "application/octet-stream"))
                }) { QuietLedgerText("导入文件", token = TypeTokens.button, color = colors.green) }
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
                }) { QuietLedgerText("确认导入", token = TypeTokens.button, color = colors.green) }
            },
            dismissButton = { TextButton(onClick = { pending = null }) {
                QuietLedgerText("取消", token = TypeTokens.button, color = colors.labelSecondary)
            } },
        )
    }
}
