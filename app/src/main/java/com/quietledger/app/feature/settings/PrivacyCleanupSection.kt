package com.quietledger.app.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.privacy.PrivacyCleanup
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.feature.ledger.common.GlyphKind
import com.quietledger.app.feature.ledger.common.LedgerGlyph
import com.quietledger.app.feature.ledger.common.LedgerTint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun PrivacyCleanupSection() {
    val context = LocalContext.current.applicationContext
    val colors = QuietLedgerTheme.colors
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<PrivacyCleanup.Preview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("先查看清理范围，确认后才会修改本机数据") }

    fun runCleanup(expected: PrivacyCleanup.Preview? = null) {
        if (busy) return
        busy = true
        preview = null
        status = if (expected == null) "正在检查本机账本…" else "正在清理…"
        scope.launch {
            try {
                val db = QuietLedgerApp.sharedDatabase(context)
                val groups = QuietLedgerApp.containerOf(context).merchantGroups
                if (expected == null) {
                    val result = withContext(Dispatchers.IO) { PrivacyCleanup.preview(db, groups = groups) }
                    preview = result.takeIf { it.total > 0 }
                    status = if (result.total == 0) "没有发现需要清理的记录" else "发现 ${result.total} 条可清理记录，尚未修改"
                } else if (withContext(Dispatchers.IO) { PrivacyCleanup.confirm(db, expected, groups = groups) }) {
                    status = "已清理 ${expected.total} 条记录，账单和余额已保留"
                    QuietLedgerApp.notifyLedgerChanged()
                } else {
                    status = "清理范围已变化，未做修改。请重新预览"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status = "操作未完成，请稍后重新预览"
            } finally {
                busy = false
            }
        }
    }

    SettingsGroup("历史隐私清理") {
        SettingsLine("预览清理范围", status, GlyphKind.PRIVACY, LedgerTint.TEAL,
            Modifier.clickable(enabled = !busy, role = Role.Button) { runCleanup() }) {
            LedgerGlyph(GlyphKind.CHEVRON, colors.labelTertiary, Modifier.size(SettingsSpec.CHEVRON))
        }
    }
    preview?.let { plan ->
        AlertDialog(
            onDismissRequest = { preview = null },
            containerColor = colors.bgSecondary,
            titleContentColor = colors.label,
            textContentColor = colors.labelSecondary,
            title = { Text("清理 ${plan.total} 条本机记录？") },
            text = {
                Text(plan.description(), Modifier.verticalScroll(rememberScrollState()))
            },
            dismissButton = {
                TextButton(onClick = { preview = null }) { Text("取消", color = colors.label) }
            },
            confirmButton = {
                TextButton(onClick = { runCleanup(plan) }) { Text("确认清理", color = colors.red) }
            },
        )
    }
}

private fun PrivacyCleanup.Preview.description() = buildString {
    if (transactions > 0) appendLine("清除 $transactions 笔账单中的敏感商户名、标题或同步记录")
    if (memories > 0) appendLine("清除 $memories 条商户记忆中的原始样本或敏感别名")
    if (forgotten > 0) appendLine("删除 $forgotten 条含敏感商户名或不再使用的自动记忆")
    if (budgets > 0) appendLine("删除 $budgets 条含敏感商户名的预算规则")
    if (merchantGroups > 0) appendLine("清理 $merchantGroups 组商家归并中的敏感成员，名称敏感或清理后不足两家的归并会解除")
    if (reviews > 0) appendLine("清除 $reviews 条核对记录中的敏感字段或已处理的商户名")
    if (signals > 0) appendLine("删除 $signals 条过期、已用或含敏感信息的临时记录")
    if (receipts > 0) appendLine("精简或删除 $receipts 条采集摘要")
    if (otherNamesAndNotes > 0) appendLine("清除 $otherNamesAndNotes 条记录中的敏感账户名、分类名或 AA 备注")
    append("\n保留账单、余额、正常分类和必要的去重凭证。清理无法撤销，已导出的文件需另行处理。")
}
