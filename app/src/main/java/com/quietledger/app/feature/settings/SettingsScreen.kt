package com.quietledger.app.feature.settings

import com.quietledger.app.feature.capture.IngestFailures
import android.content.Context; import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background; import androidx.compose.foundation.border; import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*; import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable; import androidx.compose.foundation.shape.RoundedCornerShape; import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog; import androidx.compose.material3.ExperimentalMaterial3Api; import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch; import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text; import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.*; import androidx.compose.ui.Alignment; import androidx.compose.ui.Modifier
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip; import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription; import androidx.compose.ui.semantics.heading; import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp;
import androidx.lifecycle.ViewModel; import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.quietledger.app.core.backup.BackupRepository; import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.backup.BackupDocument
import com.quietledger.app.core.backup.BackupEncryption
import com.quietledger.app.core.backup.rememberManualBackupActions
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase; import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.CategoryEntity; import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.privacy.SensitiveText
import com.quietledger.app.core.model.ClassifyTier; import com.quietledger.app.core.model.ReviewStatus; import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.feature.ledger.common.*
import kotlinx.coroutines.CancellationException; import kotlinx.coroutines.Dispatchers; import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow; import kotlinx.coroutines.flow.SharingStarted; import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow; import kotlinx.coroutines.flow.stateIn; import kotlinx.coroutines.launch; import kotlinx.coroutines.withContext
/** 令牌 `components.listGroup`：12dp 圆角卡、54dp 行高、0.5dp 分隔线、11sp 副标题、chevron 15dp。 */
object SettingsSpec {
    val ROW_HEIGHT = 54.dp; val ROW_GAP = 11.dp; val ROW_PADDING_X = 13.dp
    val ICON = 28.dp; val ICON_RADIUS = 8.dp; val GLYPH = 15.dp; val CHEVRON = 15.dp
    /** listGroup.title：16sp / 400；subtitle：11sp / 500 / labelTertiary。 */
    val TITLE = TypeTokens.buttonLarge.copy(sizeSp = 16, weight = 400, letterSpacingSp = -0.2f)
    val SUBTITLE = TypeTokens.caption2.copy(weight = 500, letterSpacingSp = 0f)
    /** 「我的」分组列表：行内说明、分组标题与组尾说明统一 13sp。 */
    val DETAIL = TypeTokens.footnote.copy(lineHeightSp = 18)
    val GROUP_TITLE = TypeTokens.footnote.copy(weight = 600)
    val GROUP_GAP = 24.dp; val GROUP_INSET = 13.dp
    /** 分隔线与标题左缘对齐：行内边距 + 图标 + 间距。 */
    val DIVIDER_INSET = ROW_PADDING_X + ICON + ROW_GAP
}
/** 设置页可触发动作；UI 只把用户意图翻译为 SAF 请求。 */
enum class SettingsAction { BACKUP, RESTORE, AUTO_BACKUP, EXPORT_CSV, IMPORT_CSV, ABOUT, OPEN_CAPTURE, OPEN_MERCHANT_MEMORY, RELEASE_NOTES, CHECK_UPDATE }
/** 一行设置项：图标 + 标题 + 可选说明 + 可选当前值 + chevron。 */
data class SettingsRow(
    val title: String, val glyph: GlyphKind, val tint: LedgerTint, val action: SettingsAction,
    val subtitle: String? = null, val value: String? = null, val alert: Boolean = false,
)
/** 设置页一次性反馈：原型 `.toast` 只承载不需决策的信息。 */
data class SettingsUiState(
    val toast: String? = null,
    val autoBackup: com.quietledger.app.core.work.AutoBackupConfig = com.quietledger.app.core.work.AutoBackupConfig(),
    val autoBackupRunning: Boolean = false,
)
/** 「我的」页动作：SAF 选择 URI 由 Compose launcher 负责，这里只做真实读写与回放。 */
class SettingsViewModel(
    private val repo: BackupRepository,
    private val db: AppDatabase,
    private val appContext: Context? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(
        SettingsUiState(
            autoBackup = appContext?.let { com.quietledger.app.core.work.AutoBackupStore.load(it) }
                ?: com.quietledger.app.core.work.AutoBackupConfig(),
        ),
    )
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()
    val merchantMemories: StateFlow<List<MerchantMemoryEntity>> = db.ledgerExtrasDao()
        .observeAllMerchantMemories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val categories: StateFlow<List<CategoryEntity>> = db.accountDao()
        .observeCategories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val accounts: StateFlow<List<AccountEntity>> = db.accountDao()
        .observeVisibleAccounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    suspend fun backupJson(): String = repo.exportText()
    fun exportCsv(uri: Uri) = run("导出 CSV") { repo.exportCsvTo(uri) }
    fun restore(text: String) = run("恢复") {
        repo.restoreText(text).also { if (it is RestoreResult.Restored) QuietLedgerApp.notifyLedgerChanged() }
    }
    suspend fun previewCsvImport(csvText: String): com.quietledger.app.core.backup.CsvImportPreview =
        withContext(Dispatchers.IO) {
            com.quietledger.app.core.backup.CsvBillImporter.preview(db, csvText)
        }
    fun importCsv(csvText: String, updateBalance: Boolean, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    com.quietledger.app.core.backup.CsvBillImporter.import(db, csvText, updateBalance)
                }
            }
            result.onSuccess { out ->
                _state.value = _state.value.copy(
                    toast = out.summary(),
                )
                onDone(true)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _state.value = _state.value.copy(toast = "增量导入失败，请检查 CSV 格式与内容")
                onDone(false)
            }
        }
    }
    fun showToast(message: String) { _state.value = _state.value.copy(toast = message) }
    fun dismissToast() { _state.value = _state.value.copy(toast = null) }

    init {
        if (appContext != null) {
            viewModelScope.launch {
                com.quietledger.app.core.work.AutoBackupStore.revision.collect {
                    _state.value = _state.value.copy(
                        autoBackup = com.quietledger.app.core.work.AutoBackupStore.load(appContext),
                    )
                }
            }
        }
    }

    suspend fun saveAutoBackupConfig(
        draft: com.quietledger.app.core.work.AutoBackupConfig,
        password: CharArray?,
    ): String? {
        val ctx = appContext ?: run {
            password?.fill('\u0000')
            return com.quietledger.app.core.work.AutoBackupError.SAVE
        }
        val updated = try {
            com.quietledger.app.core.work.AutoBackupRunner.saveSettings(ctx, draft, password)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return com.quietledger.app.core.work.AutoBackupError.SAVE
        }
        val toastText = when {
            updated.lastError != null -> updated.lastError
            updated.treeUri == null -> "自动备份已关闭，未绑定目录"
            updated.enabled -> "已开启加密自动备份 · ${updated.cadenceSummary()}"
            else -> "已关闭定时备份，保留目录授权"
        }
        _state.value = _state.value.copy(autoBackup = updated, toast = toastText)
        return null
    }

    fun runAutoBackupNow() {
        val ctx = appContext ?: return
        if (_state.value.autoBackupRunning) return
        _state.value = _state.value.copy(autoBackupRunning = true)
        viewModelScope.launch {
            val result = try {
                com.quietledger.app.core.work.AutoBackupRunner.runNow(ctx, db)
            } finally {
                _state.value = _state.value.copy(autoBackupRunning = false)
            }
            val latest = com.quietledger.app.core.work.AutoBackupStore.load(ctx)
            val toastText = when (result) {
                is com.quietledger.app.core.work.AutoBackupRunResult.Success -> "主账本已备份至 ${result.fileName}"
                is com.quietledger.app.core.work.AutoBackupRunResult.Failure -> "自动备份失败：${result.reason}"
                com.quietledger.app.core.work.AutoBackupRunResult.Skipped -> null
            }
            _state.value = _state.value.copy(autoBackup = latest, toast = toastText)
        }
    }

    fun checkAutoBackupOverdue() {
        val ctx = appContext ?: return
        if (!com.quietledger.app.core.work.AutoBackupPolicy.isOverdue(
                com.quietledger.app.core.work.AutoBackupStore.load(ctx),
                System.currentTimeMillis(),
            )
        ) {
            return
        }
        viewModelScope.launch {
            runCatching { com.quietledger.app.core.work.AutoBackupRunner.runIfOverdue(ctx, db) }
        }
    }

    fun updateMerchantMemoryCategory(memory: MerchantMemoryEntity, categoryId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            updateMerchantMemoryCategoryInTx(memory, categoryId)
            QuietLedgerApp.notifyLedgerChanged()
        }
    }
    suspend fun updateMerchantMemoryCategoryInTx(
        memory: MerchantMemoryEntity,
        categoryId: String,
        nowMillis: Long = System.currentTimeMillis(),
    ) = db.withTransaction {
        val current = currentMemory(memory) ?: return@withTransaction
        db.ledgerExtrasDao().upsertMerchantMemory(
            current.copy(categoryId = categoryId, lastUsedAt = nowMillis),
        )
        val txType = TxType.entries.firstOrNull { it.name == memory.txType }
        if (memory.accountId == 0L || txType == null) {
            db.transactionDao().batchUpdateCategoryByLegacyFallback(
                merchantNormalized = memory.merchantNormalized,
                categoryId = categoryId,
                tier = ClassifyTier.TIER1_MEMORY,
                status = ReviewStatus.USER_CONFIRMED,
            )
        } else {
            db.transactionDao().batchUpdateCategoryByScope(
                merchantNormalized = memory.merchantNormalized,
                accountId = memory.accountId,
                txType = txType,
                categoryId = categoryId,
                tier = ClassifyTier.TIER1_MEMORY,
                status = ReviewStatus.USER_CONFIRMED,
            )
        }
    }
    fun updateMerchantMemoryAlias(memory: MerchantMemoryEntity, newAlias: String) {
        if (SensitiveText.isSensitive(newAlias)) {
            showToast("别名包含敏感信息，请修改后重试")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            updateMerchantMemoryAliasInTx(memory, newAlias)
            QuietLedgerApp.notifyLedgerChanged()
        }
    }
    suspend fun updateMerchantMemoryAliasInTx(
        memory: MerchantMemoryEntity,
        newAlias: String,
        nowMillis: Long = System.currentTimeMillis(),
    ) = db.withTransaction {
        val current = currentMemory(memory) ?: return@withTransaction
        if (SensitiveText.isSensitive(newAlias)) return@withTransaction
        val trimmed = newAlias.trim()
        val cleanAlias = if (trimmed == memory.merchantNormalized) "" else trimmed
        db.ledgerExtrasDao().upsertMerchantMemory(
            current.copy(
                displayAlias = cleanAlias,
                lastUsedAt = nowMillis,
            ),
        )
        val txType = TxType.entries.firstOrNull { it.name == memory.txType }
        if (memory.accountId == 0L || txType == null) {
            db.transactionDao().batchUpdateAliasByLegacyFallback(memory.merchantNormalized, cleanAlias)
        } else {
            db.transactionDao().batchUpdateAliasByScope(
                merchantNormalized = memory.merchantNormalized,
                accountId = memory.accountId,
                txType = txType,
                alias = cleanAlias,
            )
        }
    }

    // 仅编辑仍存在的记忆，防止打开的旧对话框在用户清理后重新写入原文。
    private suspend fun currentMemory(key: MerchantMemoryEntity): MerchantMemoryEntity? {
        val row = db.ledgerExtrasDao().findExactMerchantMemory(key.merchantNormalized, key.accountId, key.txType)
            ?: return null
        if (SensitiveText.isSensitive(row.merchantNormalized) || SensitiveText.isSensitive(row.rawSample)) return null
        return row.copy(
            hitCount = row.hitCount.coerceAtLeast(1),
            rawSample = "",
            displayAlias = row.displayAlias.takeUnless(SensitiveText::isSensitive).orEmpty(),
        )
    }
    fun deleteMerchantMemory(memory: MerchantMemoryEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            db.ledgerExtrasDao().deleteMerchantMemory(
                memory.merchantNormalized,
                memory.accountId,
                memory.txType,
            )
            QuietLedgerApp.notifyLedgerChanged()
        }
    }
    fun deleteMerchantMemories(memories: List<MerchantMemoryEntity>) {
        if (memories.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            db.withTransaction {
                db.ledgerExtrasDao().deleteMerchantMemoryEntities(memories)
            }
            QuietLedgerApp.notifyLedgerChanged()
        }
    }
    /** 文件提供方或数据库的异常可能含路径或账单片段，仅展示受控文案。 */
    private fun run(label: String, block: suspend () -> RestoreResult) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try { block() }
                catch (c: CancellationException) { throw c } // 协程取消必须透传，不能伪装成业务失败
                catch (_: Exception) { RestoreResult.Failed("请检查文件和可用空间") }
            }
            when (result) {
                is RestoreResult.Failed -> _state.value = _state.value.copy(toast = "${label}失败：${result.reason}")
                is RestoreResult.Restored -> {
                    _state.value = _state.value.copy(toast = "${label}完成 · 共 ${result.rowCount} 行")
                }
            }
        }
    }
}
/** 「我的」页包含记账、备份与导出、恢复、应用更新和关于等设置，全程零存储权限。 */
@Composable
fun SettingsContent(
    state: SettingsUiState, onAction: (SettingsAction) -> Unit, onDismissToast: () -> Unit,
    modifier: Modifier = Modifier,
    /** 打开「采集与权限」二级页。null 时该行不显示（保持既有测试与调用点可用）。 */
    onOpenCapturePermissions: (() -> Unit)? = null,
    /** 打开「商户记忆」二级页。null 时该行不显示。 */
    onOpenMerchantMemory: (() -> Unit)? = null,
    merchantMemoryCount: Int = 0,
    /** 打开「增量导入账单（CSV）」回调：传入 null 时不显示，传给真实 App 时打开导入面板。 */
    onOpenCsvImport: (() -> Unit)? = null,
    /** 打开「自动备份」配置弹窗：null 时隐藏入口（保持既有用例兼容）。 */
    onOpenAutoBackup: (() -> Unit)? = null,
    /** 手动检查 GitHub 正式版更新。null 时隐藏更新分组。 */
    onCheckForUpdate: (() -> Unit)? = null,
    /** 启动时检查更新开关。 */
    updateStartupCheckEnabled: Boolean = false,
    onToggleUpdateStartupCheck: ((Boolean) -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    var showPrivacySheet by remember { mutableStateOf(false) }
    var showReleaseNotes by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val versionBadge = remember(context) { readAppVersionBadge(context) }
    val handleAction: (SettingsAction) -> Unit = { action ->
        when (action) {
            SettingsAction.ABOUT -> showPrivacySheet = true
            SettingsAction.RELEASE_NOTES -> showReleaseNotes = true
            else -> onAction(action)
        }
    }
    // 令牌 `components.toast.position = "底部 104dp，水平居中"`：toast 必须叠加在内容之上（原型 `.toast{position:absolute}`），
    // 放进滚动 Column 会随内容漂移、滚动后甚至移出视口。
    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Dimens.screenPaddingX,
            Dimens.pageHeadTop, Dimens.screenPaddingX, Dimens.screenPaddingBottom)) {
            QuietPageHead(eyebrow = "", title = "我的")
            IngestFailureHistory()
            SettingsGroup("记账") {
                if (onOpenCapturePermissions != null) {
                    SettingsRowView(SettingsRow("采集与权限", GlyphKind.RADAR, LedgerTint.BLUE,
                        SettingsAction.OPEN_CAPTURE), onOpenCapturePermissions)
                    SettingsDivider()
                }
                if (onOpenMerchantMemory != null) {
                    SettingsRowView(SettingsRow("商户记忆", GlyphKind.TAG, LedgerTint.PURPLE,
                        SettingsAction.OPEN_MERCHANT_MEMORY, value = "$merchantMemoryCount 条"), onOpenMerchantMemory)
                    SettingsDivider()
                }
                EveningReminderRows()
            }
            ScreenPrivacySection()
            PrivacyCleanupSection()
            SettingsGroup("备份与导出", footer = "备份不含存款基金，存款请在账单页单独导出。") {
                if (onOpenAutoBackup != null) {
                    val (summary, status) = autoBackupRowSummary(state.autoBackup)
                    val failed = status == "异常"
                    SettingsRowView(SettingsRow("自动备份", GlyphKind.BACKUP_RESTORE,
                        if (failed) LedgerTint.RED else LedgerTint.TEAL, SettingsAction.AUTO_BACKUP,
                        subtitle = summary.takeIf { state.autoBackup.enabled || state.autoBackup.lastBackupAt > 0L }, value = status, alert = failed),
                        onOpenAutoBackup)
                    SettingsDivider()
                }
                SettingsRowView(SettingsRow("备份账本", GlyphKind.BACKUP_RESTORE, LedgerTint.BLUE, SettingsAction.BACKUP)) {
                    handleAction(SettingsAction.BACKUP)
                }
                SettingsDivider()
                SettingsRowView(SettingsRow("导出 CSV", GlyphKind.CSV_TABLE, LedgerTint.TEAL, SettingsAction.EXPORT_CSV,
                    subtitle = "明文文件，包含交易和账户信息")) { handleAction(SettingsAction.EXPORT_CSV) }
                if (onOpenCsvImport != null) {
                    SettingsDivider()
                    SettingsRowView(SettingsRow("导入 CSV", GlyphKind.CSV_TABLE, LedgerTint.BLUE, SettingsAction.IMPORT_CSV,
                        subtitle = "支持本应用导出的普通收支和中文模板"), onOpenCsvImport)
                }
            }
            // 恢复会替换整个账本，单独成组并用红色图标，避免与备份误触。
            SettingsGroup(footer = "恢复会替换当前账本并清除本机商家归并，失败时保留原数据。") {
                SettingsRowView(SettingsRow("恢复账本", GlyphKind.BACKUP_RESTORE, LedgerTint.RED, SettingsAction.RESTORE)) {
                    handleAction(SettingsAction.RESTORE)
                }
            }
            if (onCheckForUpdate != null && onToggleUpdateStartupCheck != null) {
                SettingsGroup("应用更新", footer = "检查和下载时访问 GitHub，不上传账本数据。下载和安装均需确认。") {
                    SettingsRowView(
                        SettingsRow(
                            "检查更新",
                            GlyphKind.GIFT,
                            LedgerTint.BLUE,
                            SettingsAction.CHECK_UPDATE,
                            subtitle = "从 GitHub Releases 获取正式版",
                        ),
                        onCheckForUpdate,
                    )
                    SettingsDivider()
                    SettingsLine(
                        title = "启动时检查更新",
                        subtitle = "默认关闭，开启后每 24 小时最多检查一次",
                        glyph = GlyphKind.GIFT,
                        tint = LedgerTint.TEAL,
                        modifier = Modifier.toggleable(
                            value = updateStartupCheckEnabled,
                            role = Role.Switch,
                            onValueChange = onToggleUpdateStartupCheck,
                        ),
                    ) {
                        Switch(
                            checked = updateStartupCheckEnabled,
                            onCheckedChange = null,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = colors.white,
                                checkedTrackColor = QuietLedgerTheme.accentFill,
                            ),
                        )
                    }
                }
            }
            SettingsGroup("关于") {
                SettingsRowView(SettingsRow("更新说明", GlyphKind.GIFT, LedgerTint.BLUE, SettingsAction.RELEASE_NOTES)) {
                    handleAction(SettingsAction.RELEASE_NOTES)
                }
                SettingsDivider()
                SettingsRowView(SettingsRow("隐私说明", GlyphKind.PRIVACY, LedgerTint.GRAY, SettingsAction.ABOUT)) {
                    handleAction(SettingsAction.ABOUT)
                }
            }
            versionBadge?.let { badge ->
                QuietLedgerText(badge.formattedLabel(), token = SettingsSpec.DETAIL, color = colors.labelSecondary,
                    modifier = Modifier.align(Alignment.CenterHorizontally))
            }
        }
        // toast 与滚动 Column 平级（都是 Box 子项），不得挪进 Column。
        state.toast?.let { SettingsToast(it, onDismissToast) }
    }
    if (showPrivacySheet) {
        PrivacyAboutSheet(onDismiss = { showPrivacySheet = false })
    }
    if (showReleaseNotes) {
        ReleaseNotesSheet(startWithHistory = true) {
            showReleaseNotes = false
            versionBadge?.let { ReleaseNotesReminder.acknowledge(context, it) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PrivacyAboutSheet(onDismiss: () -> Unit) {
    val colors = QuietLedgerTheme.colors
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
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(
                start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX,
                top = 8.dp, bottom = Dimens.sheetPaddingBottom,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier.padding(top = 5.dp, bottom = 6.dp).width(36.dp).height(5.dp)
                    .clip(RoundedCornerShape(3.dp)).background(colors.separator)
                    .align(Alignment.CenterHorizontally),
            )
            QuietLedgerText("Pebble · 隐私说明", token = TypeTokens.sheetTitle, color = colors.label, tabular = false)
            QuietLedgerText(
                "账本与操作诊断记录保存在本机。操作诊断只记录流程、耗时和统计结果，不写入金额、交易时间、商户或账号。备份使用口令加密，CSV 为明文。请妥善保管文件和口令。\n\n" +
                    "授权后仅从支持的通知和银行新短信提取交易信息。短信按服务号过滤，不读取历史收件箱。微信、支付宝和招行不再读取页面。可关闭短信记账，在系统设置撤销通知使用权。开机恢复和断线重连均可关闭，不能恢复已撤销的权限。\n\n" +
                    "仅检查更新和下载时查看网络状态、访问 GitHub。服务端可见 IP 地址和请求的资源，不上传账本、短信、通知或备份。启动检查默认关闭。安装更新需你授权并在系统中确认，可随时撤销安装未知应用权限。选择云盘作为备份或导出位置时，文件可由对应的存储服务同步。",
                token = TypeTokens.footnote,
                color = colors.labelSecondary,
                tabular = false,
            )
            Box(
                Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(min = Dimens.touchTargetMin)
                    .clip(RoundedCornerShape(Dimens.radiusCard)).background(colors.fill)
                    .clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                QuietLedgerText("我知道了", token = TypeTokens.buttonLarge, color = colors.label, tabular = false)
            }
        }
    }
}
internal data class AppVersionBadge(
    val versionName: String,
    val versionCode: Long,
    val isUpgrade: Boolean = false,
) {
    fun formattedLabel(): String = "Pebble 静账  v$versionName ($versionCode)"
}

@Suppress("DEPRECATION")
internal fun readAppVersionBadge(context: Context): AppVersionBadge? = runCatching {
    val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        context.packageManager.getPackageInfo(
            context.packageName,
            android.content.pm.PackageManager.PackageInfoFlags.of(0L),
        )
    } else {
        context.packageManager.getPackageInfo(context.packageName, 0)
    }
    val name = info.versionName?.trim()?.takeIf { it.isNotEmpty() } ?: return@runCatching null
    val code = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
        info.longVersionCode
    } else {
        info.versionCode.toLong()
    }
    AppVersionBadge(versionName = name, versionCode = code, isUpgrade = info.lastUpdateTime > info.firstInstallTime)
}.getOrNull()

/** 每晚核对提醒：开关与时间各占一行，时间不再和说明、开关挤在同一行。 */
@Composable
private fun EveningReminderRows() {
    val context = LocalContext.current
    val colors = QuietLedgerTheme.colors
    var enabled by remember { mutableStateOf(com.quietledger.app.core.work.EveningReviewReminderStore.isEnabled(context)) }
    var reminderTime by remember {
        mutableStateOf(com.quietledger.app.core.work.EveningReviewReminderStore.getReminderTime(context))
    }
    var showTimePicker by remember { mutableStateOf(false) }
    val timeLabel = "%02d:%02d".format(reminderTime.hour, reminderTime.minute)

    SettingsLine(
        title = "每晚核对提醒", subtitle = "仅在有待核对账单时通知", glyph = GlyphKind.CHECK, tint = LedgerTint.BLUE,
        modifier = Modifier.toggleable(value = enabled, role = Role.Switch) { next ->
            enabled = next
            com.quietledger.app.core.work.EveningReviewReminderStore.setEnabled(context, next)
            com.quietledger.app.core.work.EveningReviewReminderWorker.syncSchedule(context)
        },
    ) {
        Switch(
            checked = enabled,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.white,
                checkedTrackColor = QuietLedgerTheme.accentFill,
            ),
        )
    }
    SettingsDivider()
    SettingsLine(
        title = "提醒时间", subtitle = null, glyph = null, tint = LedgerTint.BLUE,
        modifier = Modifier.clickable(role = Role.Button) { showTimePicker = true },
    ) {
        QuietLedgerText(timeLabel, token = SettingsSpec.TITLE, color = colors.blue, maxLines = 1)
        LedgerGlyph(GlyphKind.CHEVRON, colors.labelTertiary, Modifier.size(SettingsSpec.CHEVRON))
    }
    if (showTimePicker) {
        EveningReminderTimePickerDialog(
            initialHour = reminderTime.hour,
            initialMinute = reminderTime.minute,
            onConfirm = { hour, minute ->
                com.quietledger.app.core.work.EveningReviewReminderStore.setReminderTime(context, hour, minute)
                reminderTime = com.quietledger.app.core.work.EveningReviewReminderStore.getReminderTime(context)
                com.quietledger.app.core.work.EveningReviewReminderWorker.syncSchedule(context)
                showTimePicker = false
            },
            onDismiss = { showTimePicker = false },
        )
    }
}

@Composable
private fun EveningReminderTimePickerDialog(
    initialHour: Int,
    initialMinute: Int,
    onConfirm: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    var draftHour by remember(initialHour) { mutableIntStateOf(initialHour) }
    var draftMinute by remember(initialMinute) { mutableIntStateOf(initialMinute) }
    val presets = listOf(20 to 30, 21 to 0, 21 to 30, 22 to 0)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置每晚提醒时间") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TimeNumberStepper(
                        label = "时",
                        value = draftHour,
                        onDecrement = { draftHour = (draftHour + 23) % 24 },
                        onIncrement = { draftHour = (draftHour + 1) % 24 },
                    )
                    QuietLedgerText(
                        ":",
                        token = TypeTokens.sheetTitle,
                        color = colors.label,
                        modifier = Modifier.padding(horizontal = 10.dp),
                    )
                    TimeNumberStepper(
                        label = "分",
                        value = draftMinute,
                        onDecrement = { draftMinute = (draftMinute + 55) % 60 },
                        onIncrement = { draftMinute = (draftMinute + 5) % 60 },
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    presets.forEach { (h, m) ->
                        val active = draftHour == h && draftMinute == m
                        Box(
                            Modifier.weight(1f).heightIn(min = 36.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) colors.blue.copy(alpha = 0.14f) else colors.fill)
                                .border(
                                    1.dp,
                                    if (active) colors.blue else colors.separatorSoft,
                                    RoundedCornerShape(8.dp),
                                )
                                .clickable(role = Role.Button) {
                                    draftHour = h
                                    draftMinute = m
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            QuietLedgerText(
                                "%02d:%02d".format(h, m),
                                token = TypeTokens.caption2.copy(weight = 600),
                                color = if (active) colors.blue else colors.labelSecondary,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(draftHour, draftMinute) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun TimeNumberStepper(
    label: String,
    value: Int,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            Modifier.size(width = 56.dp, height = 36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(colors.fill)
                .clickable(role = Role.Button, onClick = onIncrement),
            contentAlignment = Alignment.Center,
        ) {
            QuietLedgerText("+", token = TypeTokens.buttonLarge, color = colors.label)
        }
        QuietLedgerText("%02d".format(value), token = TypeTokens.sheetTitle, color = colors.label)
        QuietLedgerText(label, token = TypeTokens.caption2, color = colors.labelTertiary, tabular = false)
        Box(
            Modifier.size(width = 56.dp, height = 36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(colors.fill)
                .clickable(role = Role.Button, onClick = onDecrement),
            contentAlignment = Alignment.Center,
        ) {
            QuietLedgerText("-", token = TypeTokens.buttonLarge, color = colors.label)
        }
    }
}
/** 分组列表：组标题 + 白色圆角卡 + 组尾说明；标题与说明按需出现。 */
@Composable
internal fun SettingsGroup(title: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val colors = QuietLedgerTheme.colors
    Column(Modifier.fillMaxWidth().padding(bottom = SettingsSpec.GROUP_GAP)) {
        title?.let {
            QuietLedgerText(it, token = SettingsSpec.GROUP_TITLE, color = colors.labelSecondary, tabular = false,
                modifier = Modifier.padding(start = SettingsSpec.GROUP_INSET, end = SettingsSpec.GROUP_INSET, bottom = 6.dp)
                    .semantics { heading() })
        }
        QuietLedgerCard(Modifier.fillMaxWidth()) { Column(Modifier.fillMaxWidth(), content = content) }
        footer?.let {
            QuietLedgerText(it, token = SettingsSpec.DETAIL, color = colors.labelSecondary, tabular = false,
                modifier = Modifier.padding(start = SettingsSpec.GROUP_INSET, end = SettingsSpec.GROUP_INSET, top = 6.dp))
        }
    }
}
@Composable
private fun SettingsDivider() {
    Box(Modifier.fillMaxWidth().padding(start = SettingsSpec.DIVIDER_INSET).height(Dimens.tabBarTopLine)
        .background(QuietLedgerTheme.colors.separator))
}
@Composable
private fun SettingsRowView(row: SettingsRow, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val spoken = listOfNotNull(row.title, row.value, row.subtitle).joinToString("，")
    SettingsLine(row.title, row.subtitle, row.glyph, row.tint,
        Modifier.semantics { contentDescription = spoken }.clickable(role = Role.Button, onClick = onClick)) {
        row.value?.let {
            QuietLedgerText(it, token = SettingsSpec.TITLE, color = if (row.alert) colors.red else colors.labelSecondary,
                maxLines = 1)
        }
        LedgerGlyph(GlyphKind.CHEVRON, colors.labelTertiary, Modifier.size(SettingsSpec.CHEVRON))
    }
}
/** 列表行骨架：[glyph] 为 null 时留出图标位，使子项标题与上一行对齐；文字放大时换行增高，不截断。 */
@Composable
internal fun SettingsLine(
    title: String, subtitle: String?, glyph: GlyphKind?, tint: LedgerTint, modifier: Modifier,
    trailing: @Composable RowScope.() -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    Row(modifier.fillMaxWidth().heightIn(min = SettingsSpec.ROW_HEIGHT)
        .padding(horizontal = SettingsSpec.ROW_PADDING_X, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SettingsSpec.ROW_GAP)) {
        if (glyph == null) Spacer(Modifier.width(SettingsSpec.ICON))
        else Box(Modifier.size(SettingsSpec.ICON).clip(RoundedCornerShape(SettingsSpec.ICON_RADIUS))
            .background(tintOf(tint)), contentAlignment = Alignment.Center) {
            LedgerGlyph(glyph, LedgerVisuals.foreground(tint), Modifier.size(SettingsSpec.GLYPH))
        }
        Column(Modifier.weight(1f)) {
            QuietLedgerText(title, token = SettingsSpec.TITLE, color = colors.label, tabular = false)
            subtitle?.let {
                QuietLedgerText(it, token = SettingsSpec.DETAIL, color = colors.labelSecondary,
                    modifier = Modifier.padding(top = 1.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            content = trailing)
    }
}
@Composable private fun tintOf(tint: LedgerTint) = LedgerVisuals.foreground(tint).copy(alpha = 0.14f)
/** 令牌 `components.toast`：12dp 圆角、13sp 白字、2400ms 自动消失；底部 104dp 水平居中叠加在内容之上。 */
@Composable
private fun SettingsToast(message: String, onDismiss: () -> Unit) {
    val bg = if (QuietLedgerTheme.isDark) TOAST_BG_DARK else TOAST_BG_LIGHT
    LaunchedEffect(message) { delay(2_400L); onDismiss() }
    Box(Modifier.fillMaxSize().padding(bottom = TOAST_BOTTOM_INSET), contentAlignment = Alignment.BottomCenter) {
        // 令牌 `components.toast.maxWidth = "82%"`（原型 `.toast{max-width:82%}`）：外层限宽 82% 并居中，
        // 内层仍 wrap-content，短文案不会被迫拉满整行。
        Box(Modifier.fillMaxWidth(TOAST_MAX_WIDTH), contentAlignment = Alignment.Center) {
            // 原型 `.toast{pointer-events:none}`：纯反馈不可点，故不加 clickable/Role.Button（也无需 48dp 热区）。
            Box(Modifier.clip(RoundedCornerShape(Dimens.radiusCard)).background(bg)
                .padding(horizontal = 15.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                QuietLedgerText(message, token = TypeTokens.footnote, color = Color.White, tabular = false)
            }
        }
    }
}
/** 令牌 `components.toast.maxWidth` 的 82%（原型 `.toast{max-width:82%}`）。 */
private const val TOAST_MAX_WIDTH = 0.82f
/** 令牌 `components.toast.position` 的底部内缩 104dp（原型 `.toast{bottom:104px}`）。 */
private val TOAST_BOTTOM_INSET = 104.dp
/** 令牌 `components.toast.bg` 的浅/深两套（`0xEF1C1C1E` / `0xFA3A3A3C`），与冻结令牌逐位一致。 */
private val TOAST_BG_LIGHT = Color(0xEF1C1C1E)
private val TOAST_BG_DARK = Color(0xFA3A3A3C)
/** SAF 宿主：备份/CSV 用 `ACTION_CREATE_DOCUMENT`、恢复用 `ACTION_OPEN_DOCUMENT`，零存储权限。 */
@Composable
fun rememberSettingsActions(viewModel: SettingsViewModel, rulesJson: String): (SettingsAction) -> Unit {
    val resolver = LocalContext.current.contentResolver
    val files = rememberManualBackupActions(
        name = "主账本",
        fileName = { BACKUP_FILE_NAME },
        replaceLedger = true,
        exportText = viewModel::backupJson,
        onImport = viewModel::restore,
        onMessage = viewModel::showToast,
        read = { BackupDocument.read(resolver, it, BackupEncryption.MAX_PLAIN_BYTES) },
        write = { uri, text -> BackupDocument.write(resolver, uri, text, BackupEncryption.MAX_PLAIN_BYTES) },
    )
    var confirmCsv by remember { mutableStateOf(false) }
    val csv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(CSV_MIME)) {
        if (it != null) viewModel.exportCsv(it)
    }
    if (confirmCsv) {
        AlertDialog(
            onDismissRequest = { confirmCsv = false },
            title = { Text("确认导出明文 CSV？") },
            text = { Text("CSV 未加密，能访问文件的人都可查看交易时间、金额、账户和商户。云盘或共享目录可能同步或共享这些信息，请选择可信位置。\n\n回导仅支持已确认的普通收支。转账、退款等关联无法还原，完整迁移请使用账本备份。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmCsv = false
                    try {
                        csv.launch(CSV_FILE_NAME)
                    } catch (_: Exception) {
                        viewModel.showToast("无法打开文件选择器")
                    }
                }) { Text("仍要导出明文") }
            },
            dismissButton = { TextButton(onClick = { confirmCsv = false }) { Text("取消") } },
        )
    }
    return { action ->
        when (action) {
            SettingsAction.BACKUP -> files.backup()
            SettingsAction.RESTORE -> files.restore()
            SettingsAction.EXPORT_CSV -> if (!files.busy) confirmCsv = true
            SettingsAction.RELEASE_NOTES, SettingsAction.CHECK_UPDATE -> Unit
            SettingsAction.ABOUT -> viewModel.dismissToast()
            // 「采集与权限」/「商户分类记忆」/「自动备份」/「增量导入账单」由外部导航或弹层回调接管。
            SettingsAction.OPEN_CAPTURE, SettingsAction.OPEN_MERCHANT_MEMORY, SettingsAction.AUTO_BACKUP, SettingsAction.IMPORT_CSV -> Unit
        }
    }
}
/** assets 里的分类规则；读不到给空串，由调用方如实报错而不是伪造规则。 */
suspend fun readRulesJson(context: Context): String = withContext(Dispatchers.IO) {
    runCatching { context.assets.open(RULES_ASSET).use { it.readBytes().toString(Charsets.UTF_8) } }.getOrDefault("")
}
const val JSON_MIME: String = "application/json"
const val CSV_MIME: String = "text/csv"
const val BACKUP_FILE_NAME: String = "quietledger-backup.json"
const val CSV_FILE_NAME: String = "quietledger-transactions.csv"
/** 与 `assets/rules/categories_v1.json` 一致；设置页只读不改。 */
const val RULES_ASSET: String = "rules/categories_v1.json"

@Composable
private fun IngestFailureHistory() {
    val items by IngestFailures.history.collectAsState()
    var show by remember { mutableStateOf(false) }
    if (items.isEmpty()) return
    val colors = QuietLedgerTheme.colors
    QuietLedgerCard(Modifier.fillMaxWidth().padding(bottom = SettingsSpec.GROUP_GAP).clickable { show = true }) {
        Column(Modifier.padding(16.dp)) {
            QuietLedgerText("入账失败 · ${items.size} 笔", token = TypeTokens.subheadline, color = colors.red)
            QuietLedgerText("成功的已保留，点击查看失败记录", token = TypeTokens.footnote, color = colors.labelSecondary)
        }
    }
    if (show) {
        val fmt = remember { java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(com.quietledger.app.core.model.LedgerZone.current) }
        AlertDialog(
            onDismissRequest = { show = false },
            title = { QuietLedgerText("入账失败记录", token = TypeTokens.sheetTitle) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    QuietLedgerText("请核对流水后手动补记或重新导入原文件。核对后可移除提示，不会删除账单。", color = colors.labelSecondary)
                    items.forEach { item ->
                        key(item.id) {
                            Spacer(Modifier.height(16.dp))
                            QuietLedgerText("${item.source} · ${com.quietledger.app.core.model.Money.formatYuan(item.cents)}",
                                token = TypeTokens.subheadline)
                            QuietLedgerText("${fmt.format(java.time.Instant.ofEpochMilli(item.at))} · ${item.reason}",
                                token = TypeTokens.footnote, color = colors.labelSecondary)
                            TextButton(onClick = {
                                IngestFailures.dismiss(item.id)
                                if (items.size == 1) show = false
                            }) { QuietLedgerText("已核对，移除提示", color = colors.blue) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { show = false }) { QuietLedgerText("关闭", color = colors.blue) } },
        )
    }
}
