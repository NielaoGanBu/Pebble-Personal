package com.quietledger.app.core.backup

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ManualBackupActions(val busy: Boolean, val backup: () -> Unit, val restore: () -> Unit)

// 文件选择器打开期间可能旋转屏幕。仅让密文跨配置变更，不写入 SavedState 或临时文件。
private class PendingExport : ViewModel() {
    var encrypted: String? = null
}

@Composable
internal fun rememberManualBackupActions(
    name: String,
    fileName: () -> String,
    maxBytes: Int = BackupEncryption.MAX_PLAIN_BYTES,
    replaceLedger: Boolean = false,
    exportText: suspend () -> String,
    onImport: (String) -> Unit,
    onMessage: (String) -> Unit,
    read: (Uri) -> String,
    write: (Uri, String) -> Unit,
): ManualBackupActions {
    val scope = rememberCoroutineScope()
    val pending = viewModel<PendingExport>(key = "manual-backup-$name") { PendingExport() }
    var creating by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun perform(password: CharArray? = null, action: suspend () -> Unit) {
        if (busy) {
            password?.fill('\u0000')
            return
        }
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: BackupEncryption.TooLarge) {
                onMessage("备份内容超过 ${maxBytes / 1024 / 1024} MB")
            } catch (_: Exception) {
                onMessage("无法处理备份，请检查文件、所选位置和可用空间")
            } finally {
                password?.fill('\u0000')
                busy = false
            }
        }
    }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val encrypted = pending.encrypted
        pending.encrypted = null
        if (uri != null) {
            if (encrypted == null) onMessage("备份已中断，文件未写入，请重新备份")
            else perform {
                withContext(Dispatchers.IO) { write(uri, encrypted) }
                onMessage("${name}已加密备份")
            }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform {
            // 一次读取后一直核对同一份内容，避免授权过期或文件被替换。
            val text = withContext(Dispatchers.IO) { read(uri) }
            if (replaceLedger || BackupEncryption.isEncrypted(text)) selected = text
            else onImport(text)
        }
    }

    val source = selected
    if (creating || source != null) {
        val encrypted = source != null && BackupEncryption.isEncrypted(source)
        val warning = if (replaceLedger) "恢复会替换当前主账本并清除本机商家归并，存款基金不受影响。请先备份当前账本，归并设置不随备份保存。" else "解密后请先核对存款记录。"
        val dismiss = { creating = false; selected = null }
        if (source == null || encrypted) {
            BackupPasswordDialog(
                title = if (source == null) "加密备份$name" else "解密$name",
                description = if (source == null) "请设置至少 8 位口令并妥善保管，遗忘后无法恢复。下一步请选择可信位置，云盘可能同步该文件。" else warning,
                creating = source == null,
                action = if (source == null) "加密并选择位置" else if (replaceLedger) "确认恢复" else "解密并核对",
                onDismiss = dismiss,
            ) { password ->
                dismiss()
                perform(password) {
                    if (source == null) {
                        val encryptedText = withContext(Dispatchers.IO) {
                            BackupEncryption.encrypt(exportText(), password, maxBytes)
                        }
                        pending.encrypted = encryptedText
                        try {
                            save.launch(fileName())
                        } catch (e: Exception) {
                            pending.encrypted = null
                            throw e
                        }
                    } else {
                        val plain = try {
                            withContext(Dispatchers.Default) { BackupEncryption.decrypt(source, password, maxBytes) }
                        } catch (_: IllegalArgumentException) {
                            onMessage("口令错误、文件损坏或版本不受支持，未导入")
                            return@perform
                        }
                        onImport(plain)
                    }
                }
            }
        } else {
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text("恢复旧版明文备份？") },
                text = { Text("此文件未经加密验证，请确认来源可信。$warning") },
                confirmButton = { TextButton(onClick = { dismiss(); onImport(source) }) { Text("确认恢复") } },
                dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
            )
        }
    }
    return ManualBackupActions(
        busy = busy,
        backup = { if (!busy && pending.encrypted == null) creating = true },
        restore = {
            if (!busy && pending.encrypted == null) try {
                open.launch(arrayOf("application/json", "text/*", "application/octet-stream"))
            } catch (_: Exception) {
                onMessage("无法打开文件选择器")
            }
        },
    )
}

@Composable
private fun BackupPasswordDialog(
    title: String,
    description: String,
    creating: Boolean,
    action: String,
    onDismiss: () -> Unit,
    onConfirm: (CharArray) -> Unit,
) {
    // rememberTextFieldState 会自动保存到 Bundle。这里显式使用 remember，退出或后台时丢弃输入。
    val password = remember { TextFieldState() }
    val confirmation = remember { TextFieldState() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { onDismiss() }
    DisposableEffect(Unit) {
        onDispose {
            password.clearText()
            confirmation.clearText()
        }
    }
    val mismatch = creating && confirmation.text.isNotEmpty() && !password.text.contentEquals(confirmation.text)
    val valid = password.text.isNotBlank() && (!creating || password.text.length >= 8 && password.text.contentEquals(confirmation.text))
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(description)
                BackupPasswordField("备份口令", password)
                if (creating) BackupPasswordField("再次输入口令", confirmation)
                if (mismatch) Text("两次输入的口令不一致", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                val value = password.text
                onConfirm(CharArray(value.length) { value[it] })
            }) { Text(action) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun BackupPasswordField(label: String, state: TextFieldState, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    Text(label, style = MaterialTheme.typography.labelLarge)
    BasicSecureTextField(
        state = state,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().background(colors.surfaceVariant, RoundedCornerShape(8.dp)).padding(14.dp),
        textObfuscationMode = TextObfuscationMode.Hidden,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurfaceVariant),
        cursorBrush = SolidColor(colors.primary),
    )
}
