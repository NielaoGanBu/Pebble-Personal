package com.quietledger.app.feature.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.backup.CsvBillImporter
import com.quietledger.app.core.backup.CsvImportOutcome
import com.quietledger.app.core.backup.CsvImportPreview
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.ledger.common.GlyphKind
import com.quietledger.app.feature.ledger.common.LedgerGlyph
import com.quietledger.app.feature.ledger.common.QuietCloseHitArea
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 提供方和解析器的异常可能包含完整 URI 或账单原文。只向界面返回固定提示。
internal fun readCsvForImport(onShowHint: (String) -> Unit, open: () -> InputStream?): String? =
    try {
        open()?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        onShowHint("读取 CSV 文件失败，请检查文件和读取权限")
        null
    }

internal suspend fun previewCsvForImport(
    csvText: String,
    onPreview: suspend (String) -> CsvImportPreview,
): CsvImportPreview = try {
    withContext(Dispatchers.IO) { onPreview(csvText) }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    CsvImportPreview(headerError = "解析 CSV 失败，请检查表头和文件格式")
}

internal fun CsvImportPreview.summary(): String = headerError ?: buildString {
    if (isPebbleExport) append("本应用 CSV · 北京时间 · 金额单位为元\n")
    append("识别有效流水 $validCount 条，预计新增 $newCount 条，跳过重复 ${duplicateCount - skippedMoneyFundCount} 条")
    if (skippedMoneyFundCount > 0) append("，跳过理财划转 $skippedMoneyFundCount 条")
    if (invalidCount > 0) append("，格式异常或账户、分类无法匹配 $invalidCount 条")
    if (isPebbleExport) {
        append("\n仅导入已确认普通收支。跳过转账、退款、AA、待核对、已忽略或其他无法还原的记录共 $skippedUnsupportedCount 条。")
        append("旧文件可能缺少关联标记，请先核对。完整迁移请使用账本备份。")
    }
}

internal fun CsvImportOutcome.summary(): String = buildString {
    append("增量导入完成，新增 $insertedCount 条，跳过重复 ${skippedDuplicateCount - skippedMoneyFundCount} 条")
    if (skippedMoneyFundCount > 0) append("，跳过理财划转 $skippedMoneyFundCount 条")
    if (skippedUnsupportedCount > 0) append("，跳过转账、退款等无法还原的记录 $skippedUnsupportedCount 条")
    if (invalidCount > 0) append("，格式或匹配异常 $invalidCount 条")
    if (failedCount > 0) append("，写入失败 $failedCount 条，详见我的")
}

/**
 * 增量导入账单（中文模板与本应用导出 CSV）底部面板：
 * 1. 一键复制标准 AI 整理提示词；
 * 2. 支持选择 `.csv` 文件或直接粘贴 CSV 文本，并实时展示新增/重复/异常预览统计；
 * 3. 支持勾选是否同步变动账户余额（默认关闭），确认后单事务增量入库。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CsvImportSheet(
    onPreview: suspend (String) -> CsvImportPreview,
    onConfirmImport: (csvText: String, updateBalance: Boolean) -> Unit,
    onShowHint: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val colors = QuietLedgerTheme.colors
    val embedBg = colors.fill
    val accent = colors.blue
    val accentSoft = colors.blue.copy(alpha = 0.12f)

    // 只在面板的当前组合中保留正文，输入框也不向系统保存状态注册内容。
    var csvText by remember { mutableStateOf("") }
    // 换文件或修改内容后，需要重新预览并重新确认是否影响余额。
    var updateBalance by remember(csvText) { mutableStateOf(false) }
    var preview by remember(csvText) { mutableStateOf(CsvImportPreview()) }
    val previewError = preview.headerError
    var importing by remember { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            readCsvForImport(onShowHint) { context.contentResolver.openInputStream(uri) }
                ?.let { csvText = it }
        }
    }

    LaunchedEffect(csvText) {
        preview = if (csvText.isBlank()) CsvImportPreview() else previewCsvForImport(csvText, onPreview)
    }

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
            Modifier.fillMaxWidth().padding(
                start = Dimens.sheetPaddingX,
                end = Dimens.sheetPaddingX,
                top = 8.dp,
                bottom = Dimens.sheetPaddingBottom,
            ),
        ) {
            Box(
                Modifier.padding(top = 5.dp, bottom = 12.dp)
                    .widthHandle()
                    .align(Alignment.CenterHorizontally),
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    QuietLedgerText("账本与备份", token = TypeTokens.labelSmall, color = colors.labelSecondary, tabular = false)
                    QuietLedgerText("增量导入账单（CSV）", token = TypeTokens.sheetTitle, color = colors.label, tabular = false)
                }
                QuietCloseHitArea(onClose = onDismiss)
            }

            Spacer(Modifier.height(10.dp))
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 1. 复制 AI 整理提示词 + 选择 .csv 文件
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                            .clip(RoundedCornerShape(12.dp))
                            .background(accentSoft)
                            .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                            .clickable(role = Role.Button) {
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("quietledger_csv_prompt", CsvBillImporter.AI_PROMPT))
                                onShowHint("已复制 AI 整理提示词")
                            }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText("复制 AI 整理提示词", token = TypeTokens.button, color = accent, tabular = false)
                    }
                    Box(
                        Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                            .clip(RoundedCornerShape(12.dp))
                            .background(embedBg)
                            .border(1.dp, colors.separatorSoft, RoundedCornerShape(12.dp))
                            .clickable(role = Role.Button) {
                                filePicker.launch(arrayOf("text/csv", "text/comma-separated-values", "text/plain", "*/*"))
                            }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText("选择 .csv 文件", token = TypeTokens.button, color = colors.label, tabular = false)
                    }
                }

                // 2. 直接粘贴 CSV 文本区
                Box(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 120.dp, max = 180.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(embedBg)
                        .border(1.dp, colors.separatorSoft, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                ) {
                    if (csvText.isEmpty()) {
                        QuietLedgerText(
                            "粘贴或选择本应用导出的英文八列 CSV，也可使用中文模板\n${CsvBillImporter.EXPECTED_HEADER}",
                            token = TypeTokens.footnote,
                            color = colors.labelTertiary,
                            tabular = false,
                        )
                    }
                    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                        BasicTextField(
                            value = csvText,
                            onValueChange = { csvText = it },
                            textStyle = TypeTokens.mono.style.copy(color = colors.label),
                            cursorBrush = SolidColor(accent),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
                        )
                    }
                }

                // 3. 预览统计条
                if (csvText.isNotBlank()) {
                    val hasErr = previewError != null
                    Box(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (hasErr) colors.red.copy(alpha = 0.1f) else accentSoft)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        QuietLedgerText(
                            text = preview.summary(),
                            token = TypeTokens.footnote.copy(weight = 600),
                            color = if (hasErr) colors.red else accent,
                        )
                    }
                }

                // 4. 是否同步变动账户余额（默认关闭）
                val checkInteraction = remember { MutableInteractionSource() }
                Row(
                    Modifier.fillMaxWidth()
                        .heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(12.dp))
                        .background(embedBg)
                        .clickable(interactionSource = checkInteraction, indication = null, role = Role.Checkbox) {
                            updateBalance = !updateBalance
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier.size(18.dp).clip(RoundedCornerShape(5.dp))
                            .background(if (updateBalance) QuietLedgerTheme.accentFill else Color.Transparent)
                            .border(1.5.dp, if (updateBalance) accent else colors.labelTertiary, RoundedCornerShape(5.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (updateBalance) {
                            LedgerGlyph(GlyphKind.CHECK, Color.White, Modifier.size(12.dp))
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        QuietLedgerText("同步变动账户余额", token = TypeTokens.footnote.copy(weight = 650), color = colors.label, tabular = false)
                        QuietLedgerText(
                            "默认关闭，补录历史账单时不打乱当前已校准余额",
                            token = TypeTokens.caption2,
                            color = colors.labelTertiary,
                            tabular = false,
                        )
                    }
                }

                // 5. 确认导入按钮
                val canConfirm = !importing && previewError == null && preview.newCount > 0
                Box(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 50.dp)
                        .clip(RoundedCornerShape(Dimens.radiusCard))
                        .background(QuietLedgerTheme.accentFill.copy(alpha = if (canConfirm) 1f else 0.35f))
                        .clickable(enabled = canConfirm, role = Role.Button) {
                            importing = true
                            onConfirmImport(csvText, updateBalance)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText(
                        if (importing) "正在导入…" else if (preview.newCount > 0) "确认导入（${preview.newCount} 条）" else "确认导入",
                        token = TypeTokens.buttonLarge,
                        color = Color.White,
                    )
                }
            }
        }
    }
}

@Composable
private fun Modifier.widthHandle(): Modifier =
    this.then(
        Modifier.size(width = 36.dp, height = 5.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(QuietLedgerTheme.colors.separator),
    )
