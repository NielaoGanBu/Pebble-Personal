package com.quietledger.app.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.quietledger.app.core.backup.BackupPasswordField
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.core.work.AutoBackupConfig
import com.quietledger.app.core.work.AutoBackupError
import com.quietledger.app.core.work.AutoBackupInterval
import com.quietledger.app.core.work.AutoBackupPasswordVault
import com.quietledger.app.core.work.AutoBackupPolicy
import com.quietledger.app.core.work.AutoBackupRetention
import com.quietledger.app.core.work.SafAutoBackupGateway
import com.quietledger.app.feature.ledger.common.GlyphKind
import com.quietledger.app.feature.ledger.common.LedgerGlyph
import com.quietledger.app.feature.ledger.common.pressScale
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val TIME_PRESETS = listOf(3 to 0, 12 to 0, 21 to 30, 23 to 0)
private val SHORT_DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")
private val FULL_DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
private val HH_MM_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

@Composable
private fun Modifier.pressClickable(
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    return this
        .pressScale(interaction)
        .clickable(
            interactionSource = interaction,
            indication = null,
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
}

/** 设置页「自动备份」摘要与配置 Sheet 共用的时间格式化工具。 */
internal fun formatAutoBackupTime(
    millis: Long,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = LedgerZone.current,
): String {
    if (millis <= 0L) return "未安排"
    val target = Instant.ofEpochMilli(millis).atZone(zone)
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val hhmm = target.format(HH_MM_FMT)
    return when (target.toLocalDate()) {
        today -> "今天 $hhmm"
        today.plusDays(1L) -> "明天 $hhmm"
        else -> if (target.year == today.year) target.format(SHORT_DATE_TIME_FMT) else target.format(FULL_DATE_TIME_FMT)
    }
}

/** 构造「我的 → 自动备份」列表行动态副标题与状态徽标。 */
internal fun autoBackupRowSummary(
    config: AutoBackupConfig,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = LedgerZone.current,
): Pair<String, String> {
    val error = AutoBackupError.sanitize(config.lastError)
    if (error == AutoBackupError.PASSWORD_REQUIRED) return error to "请设口令"
    if (error != null) {
        return error to "异常"
    }
    if (!config.enabled) {
        val hint = if (config.lastBackupAt > 0L) {
            "已关闭 · 上次 ${formatAutoBackupTime(config.lastBackupAt, nowMillis, zone)} · 不含存款基金"
        } else {
            "仅加密备份主账本 · 不含存款基金"
        }
        return hint to "未开启"
    }
    val timeText = "%02d:%02d".format(config.hour, config.minute)
    val nextText = if (config.nextScheduledAt > 0L) {
        "下次 ${formatAutoBackupTime(config.nextScheduledAt, nowMillis, zone)}"
    } else {
        "待触发"
    }
    val retentionText = if (config.retentionCount <= 0) "全部" else "${config.retentionCount}份"
    return "${config.cadenceSummary()} · $timeText · $nextText · 留 $retentionText" to "已开启"
}

/**
 * 紧凑型「我的 → 自动备份」底部配置面板（宣纸 × 墨松绿）：
 * - 合并「开关 + 保存目录 + 保留份数（5/10/20/不限）」为一张轻分隔分组卡；
 * - 单行 5 等分分段条切换 3h / 6h / 12h / 每天 / 自定义（1~30 天）；
 * - 横向紧凑时间微调条 + 快捷预设，一屏完整展示无遮挡。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AutoBackupSheet(
    config: AutoBackupConfig,
    isRunning: Boolean,
    onRunNow: () -> Unit,
    onSave: suspend (AutoBackupConfig, CharArray?) -> String?,
    onDismiss: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val onAccentFg = colors.white
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var draftEnabled by remember { mutableStateOf(config.enabled) }
    var draftIntervalKey by remember { mutableStateOf(config.interval.key) }
    var draftCustomDays by remember { mutableIntStateOf(config.customDays) }
    var draftHour by remember { mutableIntStateOf(config.hour) }
    var draftMinute by remember { mutableIntStateOf(config.minute) }
    var draftRetention by remember { mutableIntStateOf(config.retentionCount) }

    // 临时授权和口令只在当前弹窗内使用，关闭或取消不触碰配置、排程或持久授权。
    var draftTree by remember { mutableStateOf(config.treeUri) }
    val password = remember { TextFieldState() }
    val confirmation = remember { TextFieldState() }
    fun clearInputs() {
        password.clearText()
        confirmation.clearText()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { clearInputs() }
    DisposableEffect(Unit) { onDispose { clearInputs() } }
    LaunchedEffect(password.text.length, confirmation.text.length) { saveError = null }
    val hasPassword = config.hasPassword && config.lastError != AutoBackupError.PASSWORD_REQUIRED
    val changingPassword = password.text.isNotEmpty() || confirmation.text.isNotEmpty()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            draftTree = uri.toString()
            saveError = null
        }
    }
    val previewName by produceState<String?>(null, draftTree) {
        val selected = draftTree
        value = when (selected) {
            null -> null
            config.treeUri -> config.folderName
            else -> withContext(Dispatchers.IO) { SafAutoBackupGateway.resolveFolderName(context, selected) }
        }
    }
    val draftInterval = AutoBackupInterval.fromKey(draftIntervalKey)
    val previewConfig = config.copy(
        enabled = draftEnabled,
        treeUri = draftTree,
        folderName = previewName,
        interval = draftInterval,
        customDays = draftCustomDays,
        hour = draftHour,
        minute = draftMinute,
        retentionCount = draftRetention,
    ).sanitized()
    val nowMillis = remember(previewConfig) { System.currentTimeMillis() }

    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
        sheetState = sheetState,
        containerColor = colors.bgSecondary,
        contentColor = colors.label,
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        dragHandle = null,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = Dimens.sheetPaddingX, vertical = 8.dp),
        ) {
            Box(
                Modifier
                    .align(Alignment.CenterHorizontally)
                    .size(width = 32.dp, height = 3.5.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(colors.separator),
            )
            Spacer(Modifier.height(6.dp))

            // 1. 紧凑头部：标题 + 主账本标签 + 轻巧关闭圆钮
            AutoBackupHeader(
                onAccentFg = colors.blue,
                onDismiss = { if (!saving) onDismiss() },
            )

            Spacer(Modifier.height(8.dp))

            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AutoBackupError.sanitize(config.lastError)?.let { error ->
                    QuietLedgerText(error, token = TypeTokens.footnote, color = colors.red, tabular = false)
                }

                AutoBackupCoreSettingsCard(
                    enabled = draftEnabled,
                    folderName = previewName,
                    hasUri = draftTree != null,
                    retentionCount = draftRetention,
                    onAccentFg = onAccentFg,
                    onToggle = { draftEnabled = it },
                    onPickFolder = {
                        if (!saving) try {
                            picker.launch(null)
                        } catch (_: Exception) {
                            saveError = "无法打开目录选择器"
                        }
                    },
                    onSelectRetention = { draftRetention = it },
                )
                if (draftTree != null) {
                    QuietLedgerText(
                        "解除目录绑定",
                        token = TypeTokens.footnote, color = colors.red, tabular = false,
                        modifier = Modifier.clickable(enabled = !saving, role = Role.Button) {
                            draftTree = null
                            draftEnabled = false
                            clearInputs()
                            saveError = null
                        }.padding(vertical = 6.dp),
                    )
                    BackupPasswordField(
                        label = if (hasPassword) "新备份口令（留空沿用）" else "设置备份口令（至少 8 个字符）",
                        state = password,
                        enabled = !saving,
                    )
                    if (!hasPassword || changingPassword) {
                        BackupPasswordField(
                            label = "确认备份口令",
                            state = confirmation,
                            enabled = !saving,
                        )
                    }
                    QuietLedgerText(
                        "口令在本机加密保存。恢复时需输入备份当时的口令，遗忘后无法找回。旧文件保持原样，可能仍是明文。",
                        token = TypeTokens.caption2, color = colors.labelSecondary, tabular = false,
                    )
                }
                QuietLedgerText(
                    when {
                        draftTree == null && config.treeUri != null -> "保存后将关闭定时备份、释放目录授权并清除本机口令。已有备份将保留。"
                        draftTree == null -> "请先选择目录并设置备份口令。"
                        draftTree != config.treeUri -> "保存后将授权读写所选目录。云盘或共享目录可能同步备份文件。"
                        !draftEnabled -> "关闭定时备份后仍可立即备份。要释放授权，请解除目录绑定并保存。"
                        else -> "云盘或共享目录可能同步备份文件。"
                    },
                    token = TypeTokens.caption2, color = colors.labelSecondary, tabular = false,
                )

                // 3. 分组卡二：间隔与时间（含右上角实时下次预测）
                AutoBackupScheduleCard(
                    previewConfig = previewConfig,
                    nowMillis = nowMillis,
                    interval = draftInterval,
                    customDays = draftCustomDays,
                    hour = draftHour,
                    minute = draftMinute,
                    onAccentFg = onAccentFg,
                    onSelectInterval = { draftIntervalKey = it.key },
                    onChangeCustomDays = {
                        draftCustomDays = it.coerceIn(
                            AutoBackupConfig.MIN_CUSTOM_DAYS,
                            AutoBackupConfig.MAX_CUSTOM_DAYS,
                        )
                    },
                    onHourChange = { draftHour = (it + 24) % 24 },
                    onMinuteChange = { draftMinute = (it + 60) % 60 },
                    onPresetSelect = { h, m ->
                        draftHour = h
                        draftMinute = m
                    },
                )
            }

            Spacer(Modifier.height(8.dp))

            saveError?.let { error ->
                QuietLedgerText(error, token = TypeTokens.footnote, color = colors.red, tabular = false)
            }
            AutoBackupFooterBar(
                config = previewConfig,
                nowMillis = nowMillis,
                isRunning = isRunning,
                saving = saving,
                canRunNow = !isRunning && !saving && draftTree != null && draftTree == config.treeUri &&
                    hasPassword && !changingPassword,
                onAccentFg = onAccentFg,
                onRunNow = onRunNow,
                onSave = {
                    saveError = when {
                        draftEnabled && draftTree == null -> "请选择保存目录"
                        !hasPassword && (draftEnabled || draftTree != null && draftTree != config.treeUri) &&
                            !changingPassword -> "请设置备份口令"
                        changingPassword && (password.text.length < AutoBackupPasswordVault.MIN_LENGTH || password.text.isBlank()) ->
                            "请输入至少 8 个字符的备份口令"
                        !password.text.contentEquals(confirmation.text) -> "两次输入的口令不一致"
                        else -> null
                    }
                    if (saveError == null && !saving) {
                        saving = true
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            val value = password.text
                            val secret = if (value.isEmpty()) null else CharArray(value.length) { value[it] }
                            try {
                                saveError = onSave(previewConfig, secret)
                                if (saveError == null) {
                                    clearInputs()
                                    onDismiss()
                                }
                            } finally {
                                secret?.fill('\u0000')
                                saving = false
                            }
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun AutoBackupHeader(
    onAccentFg: Color,
    onDismiss: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).padding(end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuietLedgerText(
                "自动备份",
                token = TypeTokens.sheetTitle.copy(sizeSp = 18, lineHeightSp = 24),
                tabular = false,
            )
            Box(
                Modifier
                    .clip(RoundedCornerShape(Dimens.radiusPill))
                    .background(onAccentFg.copy(alpha = 0.11f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                QuietLedgerText(
                    "主账本 · 加密 JSON",
                    token = TypeTokens.caption2.copy(weight = 600),
                    color = onAccentFg,
                    tabular = false,
                )
            }
        }
        Box(
            Modifier
                .size(40.dp)
                .pressClickable(onClick = onDismiss)
                .semantics { contentDescription = "关闭自动备份设置" },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(Dimens.radiusPill))
                    .background(colors.fill),
                contentAlignment = Alignment.Center,
            ) {
                LedgerGlyph(GlyphKind.CLOSE, colors.labelSecondary, Modifier.size(13.dp))
            }
        }
    }
}

@Composable
private fun AutoBackupCoreSettingsCard(
    enabled: Boolean,
    folderName: String?,
    hasUri: Boolean,
    retentionCount: Int,
    onAccentFg: Color,
    onToggle: (Boolean) -> Unit,
    onPickFolder: () -> Unit,
    onSelectRetention: (Int) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val cardShape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(colors.fill.copy(alpha = 0.42f))
            .border(1.dp, colors.separatorSoft, cardShape),
    ) {
        // 行 1：开关
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                QuietLedgerText(
                    "开启定时备份",
                    token = TypeTokens.buttonLarge.copy(sizeSp = 14, weight = 650),
                    tabular = false,
                )
                QuietLedgerText(
                    "静默写入 · 不含存款基金 · 仅失败提醒",
                    token = TypeTokens.caption2.copy(weight = 400),
                    color = colors.labelSecondary,
                    tabular = false,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                modifier = Modifier.scale(0.86f),
                colors = SwitchDefaults.colors(
                    checkedThumbColor = onAccentFg,
                    checkedTrackColor = QuietLedgerTheme.accentFill,
                    uncheckedThumbColor = colors.labelSecondary,
                    uncheckedTrackColor = colors.fillStrong,
                    uncheckedBorderColor = colors.separator,
                ),
            )
        }

        SheetHairlineDivider()

        // 行 2：目录选择（键值同行）
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onPickFolder)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuietLedgerText(
                "保存目录",
                token = TypeTokens.button.copy(weight = 550),
                tabular = false,
                modifier = Modifier.padding(end = 12.dp),
            )
            Row(
                Modifier.weight(1f, fill = false),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QuietLedgerText(
                    if (hasUri) (folderName ?: "已选目录") else "未选择文件夹",
                    token = TypeTokens.footnote.copy(weight = 600),
                    color = if (hasUri) colors.blue else colors.labelTertiary,
                    tabular = false,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                QuietLedgerText(
                    if (hasUri) "更换 ›" else "选择 ›",
                    token = TypeTokens.labelSmall.copy(weight = 400),
                    color = colors.labelTertiary,
                    tabular = false,
                )
            }
        }

        SheetHairlineDivider()

        // 行 3：保留份数（左标题 + 右侧 4 档紧凑胶囊）
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuietLedgerText(
                "保留份数",
                token = TypeTokens.button.copy(weight = 550),
                tabular = false,
            )
            Row(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.fill)
                    .padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                for (option in AutoBackupRetention.entries) {
                    val active = option.count == retentionCount
                    val shortText = if (option.count <= 0) "不限" else "${option.count}份"
                    Box(
                        Modifier
                            .heightIn(min = 28.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (active) QuietLedgerTheme.accentFill else Color.Transparent)
                            .clickable(role = Role.Button) { onSelectRetention(option.count) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText(
                            shortText,
                            token = TypeTokens.labelSmall.copy(weight = if (active) 700 else 550),
                            color = if (active) onAccentFg else colors.labelSecondary,
                            tabular = true,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AutoBackupScheduleCard(
    previewConfig: AutoBackupConfig,
    nowMillis: Long,
    interval: AutoBackupInterval,
    customDays: Int,
    hour: Int,
    minute: Int,
    onAccentFg: Color,
    onSelectInterval: (AutoBackupInterval) -> Unit,
    onChangeCustomDays: (Int) -> Unit,
    onHourChange: (Int) -> Unit,
    onMinuteChange: (Int) -> Unit,
    onPresetSelect: (Int, Int) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val nextLabel = when {
        !previewConfig.enabled -> "未开启"
        previewConfig.treeUri.isNullOrBlank() -> "需选目录"
        else -> {
            val nextAt = AutoBackupPolicy.computeNextTriggerAt(nowMillis, previewConfig, afterBackupSuccess = false)
            "下次：${formatAutoBackupTime(nextAt, nowMillis)}"
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuietLedgerText(
                "间隔与时间",
                token = TypeTokens.labelSmall.copy(weight = 600),
                color = colors.labelSecondary,
                tabular = false,
            )
            QuietLedgerText(
                nextLabel,
                token = TypeTokens.labelSmall.copy(weight = 650),
                color = if (previewConfig.enabled && !previewConfig.treeUri.isNullOrBlank()) colors.blue else colors.labelTertiary,
                tabular = true,
            )
        }

        val cardShape = RoundedCornerShape(16.dp)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(colors.fill.copy(alpha = 0.42f))
                .border(1.dp, colors.separatorSoft, cardShape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 单行 5 等分分段选择条：3小时 / 6小时 / 12小时 / 每天 / 自定义
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.fill)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                for (option in AutoBackupInterval.entries) {
                    val active = option == interval
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 32.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (active) QuietLedgerTheme.accentFill else Color.Transparent)
                            .clickable(role = Role.Button) { onSelectInterval(option) }
                            .padding(vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText(
                            option.shortLabel,
                            token = TypeTokens.labelSmall.copy(weight = if (active) 700 else 550),
                            color = if (active) onAccentFg else colors.label,
                            tabular = false,
                            maxLines = 1,
                        )
                    }
                }
            }

            // 选「自定义」时紧凑展开单行天数微调
            AnimatedVisibility(visible = interval == AutoBackupInterval.CUSTOM_DAYS) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    QuietLedgerText(
                        "自定义周期（1～30 天）",
                        token = TypeTokens.footnote.copy(weight = 550),
                        color = colors.label,
                        tabular = false,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompactStepButton("−", enabled = customDays > AutoBackupConfig.MIN_CUSTOM_DAYS) {
                            onChangeCustomDays(customDays - 1)
                        }
                        Box(Modifier.widthIn(min = 48.dp), contentAlignment = Alignment.Center) {
                            QuietLedgerText(
                                "每 $customDays 天",
                                token = TypeTokens.footnote.copy(weight = 700),
                                tabular = true,
                            )
                        }
                        CompactStepButton("+", enabled = customDays < AutoBackupConfig.MAX_CUSTOM_DAYS) {
                            onChangeCustomDays(customDays + 1)
                        }
                    }
                }
            }

            // 横向紧凑时间选择器
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QuietLedgerText(
                    if (interval.isHourly) "对齐时间" else "触发时间",
                    token = TypeTokens.footnote.copy(weight = 550),
                    tabular = false,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    InlineTimeUnitCapsule(
                        value = hour,
                        onDecrement = { onHourChange(hour - 1) },
                        onIncrement = { onHourChange(hour + 1) },
                    )
                    QuietLedgerText(
                        ":",
                        token = TypeTokens.buttonLarge.copy(weight = 700),
                        color = colors.labelSecondary,
                        tabular = true,
                    )
                    InlineTimeUnitCapsule(
                        value = minute,
                        onDecrement = { onMinuteChange(minute - 1) },
                        onIncrement = { onMinuteChange(minute + 1) },
                    )
                }
            }

            // 常用时间快选（单行 4 等分）
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for ((presetH, presetM) in TIME_PRESETS) {
                    val active = hour == presetH && minute == presetM
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (active) colors.blue.copy(alpha = 0.12f) else colors.bgSecondary)
                            .border(
                                width = 1.dp,
                                color = if (active) colors.blue else colors.separatorSoft,
                                shape = RoundedCornerShape(8.dp),
                            )
                            .clickable(role = Role.Button) { onPresetSelect(presetH, presetM) },
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText(
                            "%02d:%02d".format(presetH, presetM),
                            token = TypeTokens.labelSmall.copy(weight = if (active) 700 else 550),
                            color = if (active) colors.blue else colors.labelSecondary,
                            tabular = true,
                        )
                    }
                }
            }

            if (interval.periodHours != null) {
                val period = interval.periodHours
                val slots = remember(hour, minute, period) {
                    buildHourlyPreviewLabels(hour, minute, period)
                }
                QuietLedgerText(
                    "对齐时段：$slots",
                    token = TypeTokens.caption2.copy(weight = 400),
                    color = colors.labelSecondary,
                    tabular = true,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun InlineTimeUnitCapsule(
    value: Int,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .clip(shape)
            .background(colors.bgSecondary)
            .border(1.dp, colors.separatorSoft, shape)
            .padding(horizontal = 3.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompactTimeStepButton("−", onClick = onDecrement)
        Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) {
            QuietLedgerText(
                "%02d".format(value),
                token = TypeTokens.subheadline.copy(weight = 700),
                tabular = true,
            )
        }
        CompactTimeStepButton("+", onClick = onIncrement)
    }
}

@Composable
private fun CompactTimeStepButton(
    symbol: String,
    onClick: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    Box(
        Modifier
            .size(28.dp)
            .clip(RoundedCornerShape(7.dp))
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        QuietLedgerText(
            symbol,
            token = TypeTokens.buttonLarge.copy(weight = 650),
            color = colors.labelSecondary,
            tabular = false,
        )
    }
}

@Composable
private fun CompactStepButton(
    symbol: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier
            .size(28.dp)
            .clip(shape)
            .background(if (enabled) colors.bgSecondary else colors.fill)
            .border(1.dp, colors.separatorSoft, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        QuietLedgerText(
            symbol,
            token = TypeTokens.button.copy(weight = 700),
            color = if (enabled) colors.label else colors.labelTertiary,
            tabular = false,
        )
    }
}

@Composable
private fun SheetHairlineDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .height(Dimens.tabBarTopLine)
            .background(QuietLedgerTheme.colors.separatorSoft),
    )
}

@Composable
private fun AutoBackupFooterBar(
    config: AutoBackupConfig,
    nowMillis: Long,
    isRunning: Boolean,
    saving: Boolean,
    canRunNow: Boolean,
    onAccentFg: Color,
    onRunNow: () -> Unit,
    onSave: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val lastText = if (config.lastBackupAt > 0L) {
        "上次成功：${formatAutoBackupTime(config.lastBackupAt, nowMillis)}"
    } else {
        "上次成功：尚未备份"
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            QuietLedgerText(
                lastText,
                token = TypeTokens.caption2.copy(weight = 400),
                color = colors.labelTertiary,
                tabular = true,
            )
            QuietLedgerText(
                "仅清理加密备份",
                token = TypeTokens.caption2.copy(weight = 400),
                color = colors.labelTertiary,
                tabular = false,
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .height(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.fill)
                    .pressClickable(enabled = canRunNow, onClick = onRunNow)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                val label = when {
                    isRunning -> "备份中…"
                    config.treeUri.isNullOrBlank() -> "先选目录"
                    else -> "立即备份"
                }
                QuietLedgerText(
                    label,
                    token = TypeTokens.button.copy(weight = 650),
                    color = if (canRunNow) colors.label else colors.labelTertiary,
                    tabular = false,
                )
            }

            Box(
                Modifier
                    .weight(1.4f)
                    .height(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(QuietLedgerTheme.accentFill)
                    .pressClickable(enabled = !saving && !isRunning, onClick = onSave)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                QuietLedgerText(
                    if (saving) "保存中…" else "保存设置",
                    token = TypeTokens.button.copy(sizeSp = 15, weight = 700),
                    color = onAccentFg,
                    tabular = false,
                )
            }
        }
    }
}

private fun buildHourlyPreviewLabels(anchorHour: Int, anchorMinute: Int, periodHours: Int): String {
    val count = (24 / periodHours).coerceAtLeast(1)
    val startHour = anchorHour % periodHours
    return (0 until count).joinToString(" · ") { idx ->
        val h = (startHour + idx * periodHours) % 24
        "%02d:%02d".format(h, anchorMinute)
    }
}
