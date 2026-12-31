package com.quietledger.app.feature.ledger.home

import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.os.bundleOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.QuietLedgerLightColors
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.core.ui.theme.tabularNumbers
import com.quietledger.app.feature.ledger.common.QuietToastController
import com.quietledger.app.feature.ledger.common.ToastTone
import com.quietledger.app.feature.ledger.common.GlyphKind
import com.quietledger.app.feature.ledger.common.LedgerGlyph
import com.quietledger.app.feature.ledger.common.LedgerVisuals
import com.quietledger.app.feature.ledger.common.QuietCloseHitArea
import com.quietledger.app.feature.ledger.ledger.SheetSpec
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/**
 * 「记一笔」的表单状态与纯校验——不含任何 Android UI 类型，可被纯 JVM 单测直接驱动。
 *
 * 与 [ManualEntry] 的分工：[ManualEntry] 是落库前的最终校验与翻译；本对象只管
 * 「表单当前值 + 时间格合法性 + 能不能点保存 + 点下去要提交什么」。
 */
object ManualEntryForm {

    /** 时间快捷胶囊：重置全部为「现在」，或仅将年月日切回「今天」（保留时分）。 */
    enum class TimeShortcut { NOW, TODAY }

    data class TimeDraft(
        val year: String,
        val month: String,
        val day: String,
        val hour: String,
        val minute: String,
    )

    data class State(
        val amountDraft: String = "",
        val type: TxType = TxType.EXPENSE,
        val accountId: Long? = null,
        val categoryId: String = "",
        val merchant: String = "",
        val timeDraft: TimeDraft = timeDraftFromMillis(System.currentTimeMillis()),
    )

    /** 金额草稿 → 分。空串、非数字、0 与负数一律 null（0 元没有意义）。 */
    fun parseAmount(draft: String): Long? {
        val trimmed = draft.trim()
        if (trimmed.isEmpty()) return null
        val cents = Money.fromYuan(trimmed) ?: return null
        return cents.takeIf { it > 0L }
    }

    /** 是不是「正在输入小数」的合法中间态（`9.` / `9.9`）。中间态只置灰按钮，不闪红。 */
    fun isTypingDecimal(draft: String): Boolean {
        val t = draft.trim()
        if (t.isEmpty()) return false
        return t.matches(Regex("^\\d+(\\.\\d{0,2})?$"))
    }

    /** 金额填错（而非还在输入）才标红。 */
    fun amountInvalid(draft: String): Boolean =
        draft.isNotEmpty() && parseAmount(draft) == null && !isTypingDecimal(draft)

    fun timeDraftFromMillis(
        millis: Long,
        zone: ZoneId = LedgerZone.current,
    ): TimeDraft {
        val dt = Instant.ofEpochMilli(millis).atZone(zone).toLocalDateTime()
        return TimeDraft(
            year = String.format(Locale.US, "%04d", dt.year),
            month = String.format(Locale.US, "%02d", dt.monthValue),
            day = String.format(Locale.US, "%02d", dt.dayOfMonth),
            hour = String.format(Locale.US, "%02d", dt.hour),
            minute = String.format(Locale.US, "%02d", dt.minute),
        )
    }

    /** 「今天」快捷胶囊：仅将年/月/日切回今天，保留用户当前填写的时/分。 */
    fun todayPreservingTime(
        current: TimeDraft,
        nowMillis: Long,
        zone: ZoneId = LedgerZone.current,
    ): TimeDraft {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        return current.copy(
            year = String.format(Locale.US, "%04d", today.year),
            month = String.format(Locale.US, "%02d", today.monthValue),
            day = String.format(Locale.US, "%02d", today.dayOfMonth),
        )
    }

    /** 使用 [LocalDateTime.of] 严格校验年/月/日/时/分并按 [LedgerZone] 转为毫秒；非法返回 null。 */
    fun parseOccurredAt(
        draft: TimeDraft,
        zone: ZoneId = LedgerZone.current,
    ): Long? {
        val y = draft.year.trim().toIntOrNull() ?: return null
        val m = draft.month.trim().toIntOrNull() ?: return null
        val d = draft.day.trim().toIntOrNull() ?: return null
        val h = draft.hour.trim().toIntOrNull() ?: return null
        val min = draft.minute.trim().toIntOrNull() ?: return null
        if (y !in 1970..2100) return null
        return runCatching {
            LocalDateTime.of(y, m, d, h, min).atZone(zone).toInstant().toEpochMilli()
        }.getOrNull()
    }

    fun timeInvalid(draft: TimeDraft, zone: ZoneId = LedgerZone.current): Boolean =
        parseOccurredAt(draft, zone) == null

    fun canSave(
        state: State,
        accountExists: Boolean,
        zone: ZoneId = LedgerZone.current,
    ): Boolean =
        parseAmount(state.amountDraft) != null &&
            state.accountId != null &&
            accountExists &&
            state.categoryId.isNotBlank() &&
            parseOccurredAt(state.timeDraft, zone) != null

    /** 表单 → 待落库草稿。调用方必须先确认 [canSave] 为真。 */
    fun toDraft(
        state: State,
        zone: ZoneId = LedgerZone.current,
    ): ManualEntry.Draft? {
        val cents = parseAmount(state.amountDraft) ?: return null
        val accountId = state.accountId ?: return null
        val occurredAt = parseOccurredAt(state.timeDraft, zone) ?: return null
        return ManualEntry.Draft(
            amountCents = cents,
            type = state.type,
            accountId = accountId,
            categoryId = state.categoryId,
            merchant = state.merchant,
            occurredAt = occurredAt,
        )
    }

    /** 文案：每类校验失败都说人话，不写「操作失败」。 */
    fun rejectionText(reason: ManualEntry.Rejection): String = when (reason) {
        ManualEntry.Rejection.AMOUNT_NOT_POSITIVE -> "金额必须大于 0"
        ManualEntry.Rejection.TYPE_NOT_ALLOWED -> "只能记支出或收入"
        ManualEntry.Rejection.ACCOUNT_MISSING -> "选中的钱包不存在或已停用"
        ManualEntry.Rejection.CATEGORY_BLANK -> "请先选一个分类"
        ManualEntry.Rejection.TIME_INVALID -> "时间不能是未来"
    }
}

/** 保留未完成的输入（包括空时间格），不把提交动作或回调放进实例状态。 */
class ManualEntryEditor internal constructor(
    initial: ManualEntryForm.State,
    shortcut: ManualEntryForm.TimeShortcut? = ManualEntryForm.TimeShortcut.NOW,
) {
    internal val form = mutableStateOf(initial)
    internal val timeShortcut = mutableStateOf(shortcut)
    internal var saving by mutableStateOf(false)

    internal fun snapshot(): Bundle = with(form.value) {
        bundleOf(
            "amount" to amountDraft, "type" to type.name,
            "category" to categoryId, "merchant" to merchant,
            "time" to with(timeDraft) { arrayOf(year, month, day, hour, minute) },
            "shortcut" to timeShortcut.value?.name,
        ).apply { accountId?.let { putLong("account", it) } }
    }

    internal companion object {
        fun restore(data: Bundle): ManualEntryEditor {
            val time = requireNotNull(data.getStringArray("time"))
            return ManualEntryEditor(
                ManualEntryForm.State(
                    amountDraft = data.getString("amount").orEmpty(),
                    type = TxType.valueOf(requireNotNull(data.getString("type"))),
                    accountId = if (data.containsKey("account")) data.getLong("account") else null,
                    categoryId = data.getString("category").orEmpty(),
                    merchant = data.getString("merchant").orEmpty(),
                    timeDraft = ManualEntryForm.TimeDraft(time[0], time[1], time[2], time[3], time[4]),
                ),
                data.getString("shortcut")?.let { ManualEntryForm.TimeShortcut.valueOf(it) },
            )
        }
    }
}

internal val LocalManualEntryActive = staticCompositionLocalOf { true }
internal val LocalManualEntryKey = staticCompositionLocalOf { "manual" }

@Composable
internal fun manualEntrySession(key: String = LocalManualEntryKey.current): ManualEntrySession =
    viewModel(key = "manual-entry-$key")

/** 同一主页面和异步入账回调共用实例。切走页面后完成的入账也能清掉原草稿。 */
internal class ManualEntrySession(savedState: SavedStateHandle) : ViewModel() {
    val visible: MutableState<Boolean>
    private var current: ManualEntryEditor?

    init {
        val restored = savedState.remove<Bundle>("sheet")
        visible = mutableStateOf(restored?.getBoolean("open") == true)
        current = restored?.getBundle("draft")?.let { ManualEntryEditor.restore(it) }
        savedState.setSavedStateProvider("sheet") {
            // 进程被回收后无法确定在途交易是否已落库，不能把它恢复成可再次提交的草稿。
            if (!visible.value || current?.saving == true) Bundle()
            else bundleOf("open" to true, "draft" to current?.snapshot())
        }
    }

    fun editor(): ManualEntryEditor = current ?: ManualEntryEditor(ManualEntryForm.State()).also { current = it }

    fun startSaving(editor: ManualEntryEditor): Boolean {
        if (current !== editor || editor.saving) return false
        editor.saving = true
        return true
    }

    fun close(editor: ManualEntryEditor): Boolean {
        if (current !== editor) return false
        editor.saving = false
        current = null
        visible.value = false
        return true
    }
}

private val editorSaver = Saver<ManualEntryEditor, Bundle>(
    save = { it.snapshot() },
    restore = { ManualEntryEditor.restore(it) },
)

@Composable
private fun rememberEditor(nowMillis: () -> Long, zone: ZoneId) = rememberSaveable(saver = editorSaver) {
    ManualEntryEditor(ManualEntryForm.State(timeDraft = ManualEntryForm.timeDraftFromMillis(nowMillis(), zone)))
}

/** 「记一笔」一屏紧凑弹层。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManualEntrySheet(
    accounts: List<WalletCardModel>,
    categories: List<Pair<String, String>>,
    onDismiss: () -> Unit,
    onSubmit: (ManualEntry.Draft) -> Unit,
    nowMillis: () -> Long = System::currentTimeMillis,
    saving: Boolean = false,
    editor: ManualEntryEditor = rememberEditor(nowMillis, LedgerZone.current),
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val canvasBg = QuietLedgerTheme.colors.bgSecondary
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = canvasBg,
        scrimColor = QuietLedgerTheme.colors.scrim,
        tonalElevation = 0.dp,
        dragHandle = null,
    ) {
        ManualEntryContent(accounts, categories, onDismiss, onSubmit, nowMillis, saving = saving, editor = editor)
    }
}

/** 弹层内容独立成 Composable：不依赖 Dialog 窗口，可被单测直接测量与点击。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ManualEntryContent(
    accounts: List<WalletCardModel>,
    categories: List<Pair<String, String>>,
    onDismiss: () -> Unit,
    onSubmit: (ManualEntry.Draft) -> Unit,
    nowMillis: () -> Long = System::currentTimeMillis,
    zone: ZoneId = LedgerZone.current,
    saving: Boolean = false,
    editor: ManualEntryEditor = rememberEditor(nowMillis, zone),
) {
    val colors = QuietLedgerTheme.colors
    val embedBg = colors.fill
    val cardBg = colors.bgSecondary
    val accent = colors.blue
    val accentSoft = colors.blue.copy(alpha = 0.12f)
    val incomeGreen = colors.green
    val errorRed = colors.red

    val pickable = accounts.filter { it.isEnabled && !it.isLiability }
    val defaultAccount = pickable.firstOrNull()?.accountId
    val defaultCategory = categories.firstOrNull()?.first.orEmpty()
    // 一个弹层只初始化一次。时钟前进、账户刷新和保存反馈都不能覆盖用户的草稿。
    var form by editor.form
    // 小组件直达记账时，账户和分类可能在弹层打开后才加载。
    LaunchedEffect(editor, defaultAccount, defaultCategory) {
        if (form.accountId == null || form.categoryId.isBlank()) {
            form = form.copy(
                accountId = form.accountId ?: defaultAccount,
                categoryId = form.categoryId.ifBlank { defaultCategory },
            )
        }
    }
    var timeShortcut by editor.timeShortcut

    val cents = ManualEntryForm.parseAmount(form.amountDraft)
    val amountBad = ManualEntryForm.amountInvalid(form.amountDraft)
    val timeBad = ManualEntryForm.timeInvalid(form.timeDraft, zone)
    val selectedWallet = pickable.firstOrNull { it.accountId == form.accountId }
    val saveEnabled = !saving && categories.any { it.first == form.categoryId } &&
        ManualEntryForm.canSave(form, selectedWallet != null, zone)
    val amountInk = if (form.type == TxType.INCOME) incomeGreen else colors.label

    Column(
        Modifier.fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(
                start = Dimens.sheetPaddingX,
                end = Dimens.sheetPaddingX,
                top = 8.dp,
                bottom = Dimens.sheetPaddingBottom,
            ),
    ) {
        Box(
            Modifier.padding(top = 4.dp, bottom = 10.dp)
                .width(SheetSpec.GRABBER_WIDTH)
                .height(SheetSpec.GRABBER_HEIGHT)
                .clip(RoundedCornerShape(SheetSpec.GRABBER_RADIUS))
                .background(colors.separator)
                .align(Alignment.CenterHorizontally),
        )

        // 1. 顶栏合并：「记一笔」 + 紧邻紧凑「支出 / 收入」切换 + 最右圆形 ×
        Row(
            Modifier.fillMaxWidth().padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuietLedgerText("记一笔", token = TypeTokens.sheetTitle, color = colors.label, tabular = false)
            Spacer(Modifier.width(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                TypeCapsuleButton(
                    label = "支出",
                    active = form.type == TxType.EXPENSE,
                    activeBg = QuietLedgerTheme.accentFill,
                    inactiveBg = embedBg,
                    onClick = { form = form.copy(type = TxType.EXPENSE) },
                )
                TypeCapsuleButton(
                    label = "收入",
                    active = form.type == TxType.INCOME,
                    activeBg = QuietLedgerLightColors.green,
                    inactiveBg = embedBg,
                    onClick = { form = form.copy(type = TxType.INCOME) },
                )
            }
            Spacer(Modifier.weight(1f))
            SheetCloseButton(onDismiss)
        }

        // 2. 金额 + 说明二合一内嵌卡
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(embedBg)
                .border(
                    1.dp,
                    if (amountBad) errorRed.copy(alpha = 0.45f) else colors.separatorSoft,
                    RoundedCornerShape(16.dp),
                ),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                QuietLedgerText(
                    "¥",
                    token = TypeTokens.amount.copy(sizeSp = 28, weight = 700),
                    color = if (form.type == TxType.INCOME) incomeGreen else colors.labelTertiary,
                    tabular = false,
                )
                BasicTextField(
                    value = form.amountDraft,
                    onValueChange = { form = form.copy(amountDraft = it) },
                    singleLine = true,
                    textStyle = TypeTokens.amount.style.tabularNumbers().copy(
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = amountInk,
                    ),
                    cursorBrush = SolidColor(if (amountBad) errorRed else accent),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f).semantics { contentDescription = "金额" },
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                            if (form.amountDraft.isEmpty()) {
                                QuietLedgerText(
                                    "0.00",
                                    token = TypeTokens.amount.copy(sizeSp = 28, weight = 700),
                                    color = colors.labelTertiary,
                                )
                            }
                            inner()
                        }
                    },
                )
            }
            Box(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(0.8.dp).background(colors.separatorSoft),
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                QuietLedgerText(
                    "说明",
                    token = TypeTokens.caption2.copy(weight = 650),
                    color = colors.labelSecondary,
                    tabular = false,
                )
                BasicTextField(
                    value = form.merchant,
                    onValueChange = { form = form.copy(merchant = it) },
                    singleLine = true,
                    textStyle = TypeTokens.footnote.style.copy(color = colors.label),
                    cursorBrush = SolidColor(accent),
                    modifier = Modifier.weight(1f).semantics { contentDescription = "商户或说明" },
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                            if (form.merchant.isEmpty()) {
                                QuietLedgerText(
                                    "商户或备注（选填，例：二食堂）",
                                    token = TypeTokens.footnote,
                                    color = colors.labelTertiary,
                                    tabular = false,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    },
                )
            }
        }
        if (amountBad) {
            QuietLedgerText(
                "金额须大于 0 元，最多两位小数",
                token = TypeTokens.caption2,
                color = errorRed,
                tabular = false,
                modifier = Modifier.padding(top = 4.dp, start = 4.dp),
            )
        }

        Spacer(Modifier.height(10.dp))

        // 3. 钱包自适应紧凑胶囊（FlowRow）
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuietLedgerText("钱包", token = TypeTokens.caption2.copy(weight = 650), color = colors.labelSecondary, tabular = false)
            Spacer(Modifier.weight(1f))
            QuietLedgerText(
                when {
                    selectedWallet == null -> "请选择可用钱包"
                    selectedWallet.balanceCents == null -> "记为已确认，未校准，余额不变"
                    form.type == TxType.INCOME -> "记为已确认并增加余额"
                    else -> "记为已确认并扣减余额"
                },
                token = TypeTokens.caption2,
                color = colors.labelTertiary,
                tabular = false,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            pickable.forEach { card ->
                val active = card.accountId == form.accountId
                Box(
                    Modifier.heightIn(min = Dimens.touchTargetMin)
                        .widthIn(min = Dimens.touchTargetMin)
                        .clickable(role = Role.RadioButton) { form = form.copy(accountId = card.accountId) },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.height(32.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (active) QuietLedgerTheme.accentFill else cardBg)
                            .border(1.dp, if (active) accent else colors.separatorSoft, RoundedCornerShape(999.dp))
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText(
                            card.name,
                            token = TypeTokens.caption2.copy(weight = if (active) 650 else 500),
                            color = if (active) Color.White else colors.label,
                            tabular = false,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // 4. 分类 5×2 对称图标网格
        QuietLedgerText(
            "分类",
            token = TypeTokens.caption2.copy(weight = 650),
            color = colors.labelSecondary,
            tabular = false,
            modifier = Modifier.padding(start = 2.dp, bottom = 6.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            categories.chunked(5).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { (id, name) ->
                        val active = id == form.categoryId
                        val style = LedgerVisuals.ofCategory(id)
                        val shortName = if (name == "水电/通讯") "水电" else name
                        Column(
                            Modifier.weight(1f)
                                .heightIn(min = 54.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (active) accentSoft else cardBg)
                                .border(1.dp, if (active) accent else colors.separatorSoft, RoundedCornerShape(12.dp))
                                .clickable(role = Role.RadioButton) { form = form.copy(categoryId = id) }
                                .padding(vertical = 6.dp, horizontal = 3.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            LedgerGlyph(
                                style.kind,
                                if (active) accent else colors.labelSecondary,
                                Modifier.size(17.dp),
                            )
                            Spacer(Modifier.height(3.dp))
                            QuietLedgerText(
                                shortName,
                                token = TypeTokens.caption2.copy(weight = if (active) 650 else 500),
                                color = if (active) accent else colors.label,
                                tabular = false,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // 5. 时间区：「现在」 / 「今天」双快捷胶囊 + 5 个白圆角数字小格
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuietLedgerText("时间", token = TypeTokens.caption2.copy(weight = 650), color = colors.labelSecondary, tabular = false)
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                TimeShortcutCapsule(
                    label = "现在",
                    active = timeShortcut == ManualEntryForm.TimeShortcut.NOW,
                    accent = accent,
                    inactiveBg = cardBg,
                    onClick = {
                        timeShortcut = ManualEntryForm.TimeShortcut.NOW
                        form = form.copy(timeDraft = ManualEntryForm.timeDraftFromMillis(nowMillis(), zone))
                    },
                )
                TimeShortcutCapsule(
                    label = "今天",
                    active = timeShortcut == ManualEntryForm.TimeShortcut.TODAY,
                    accent = accent,
                    inactiveBg = cardBg,
                    onClick = {
                        timeShortcut = ManualEntryForm.TimeShortcut.TODAY
                        form = form.copy(
                            timeDraft = ManualEntryForm.todayPreservingTime(form.timeDraft, nowMillis(), zone),
                        )
                    },
                )
            }
        }
        Row(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(embedBg)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TimeNumberBox(
                value = form.timeDraft.year,
                unit = "年",
                maxLen = 4,
                invalid = timeBad,
                boxBg = cardBg,
                cursorColor = accent,
                errorBorderColor = errorRed,
                modifier = Modifier.weight(1.45f),
                onValueChange = { digits ->
                    timeShortcut = null
                    form = form.copy(timeDraft = form.timeDraft.copy(year = digits))
                },
            )
            TimeNumberBox(
                value = form.timeDraft.month,
                unit = "月",
                maxLen = 2,
                invalid = timeBad,
                boxBg = cardBg,
                cursorColor = accent,
                errorBorderColor = errorRed,
                modifier = Modifier.weight(1f),
                onValueChange = { digits ->
                    timeShortcut = null
                    form = form.copy(timeDraft = form.timeDraft.copy(month = digits))
                },
            )
            TimeNumberBox(
                value = form.timeDraft.day,
                unit = "日",
                maxLen = 2,
                invalid = timeBad,
                boxBg = cardBg,
                cursorColor = accent,
                errorBorderColor = errorRed,
                modifier = Modifier.weight(1f),
                onValueChange = { digits ->
                    timeShortcut = null
                    form = form.copy(timeDraft = form.timeDraft.copy(day = digits))
                },
            )
            TimeNumberBox(
                value = form.timeDraft.hour,
                unit = "时",
                maxLen = 2,
                invalid = timeBad,
                boxBg = cardBg,
                cursorColor = accent,
                errorBorderColor = errorRed,
                modifier = Modifier.weight(1f),
                onValueChange = { digits ->
                    timeShortcut = null
                    form = form.copy(timeDraft = form.timeDraft.copy(hour = digits))
                },
            )
            TimeNumberBox(
                value = form.timeDraft.minute,
                unit = "分",
                maxLen = 2,
                invalid = timeBad,
                boxBg = cardBg,
                cursorColor = accent,
                errorBorderColor = errorRed,
                modifier = Modifier.weight(1f),
                onValueChange = { digits ->
                    timeShortcut = null
                    form = form.copy(timeDraft = form.timeDraft.copy(minute = digits))
                },
            )
        }
        if (timeBad) {
            QuietLedgerText(
                "日期或时间不合法，请检查后重试",
                token = TypeTokens.caption2,
                color = errorRed,
                tabular = false,
                modifier = Modifier.padding(top = 4.dp, start = 4.dp),
            )
        }

        Spacer(Modifier.height(14.dp))

        // 6. 底部满宽主按钮「记下」
        Box(
            Modifier.fillMaxWidth()
                .heightIn(min = 50.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(if (saveEnabled) QuietLedgerTheme.accentFill else colors.fillStrong)
                .clickable(role = Role.Button, enabled = saveEnabled) {
                    val draft = ManualEntryForm.toDraft(form, zone) ?: return@clickable
                    onSubmit(draft)
                },
            contentAlignment = Alignment.Center,
        ) {
            QuietLedgerText(
                when {
                    saving -> "正在记账…"
                    cents != null -> "记下 ${Money.formatSigned(cents, form.type)}"
                    else -> "记下"
                },
                token = TypeTokens.buttonLarge,
                color = if (saveEnabled) Color.White else colors.labelTertiary,
            )
        }
    }
}

@Composable
private fun SheetCloseButton(onClose: () -> Unit) = QuietCloseHitArea(onClose = onClose, innerSize = 32.dp)

@Composable
private fun TypeCapsuleButton(
    label: String,
    active: Boolean,
    activeBg: Color,
    inactiveBg: Color,
    onClick: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    Box(
        Modifier.heightIn(min = Dimens.touchTargetMin)
            .widthIn(min = Dimens.touchTargetMin)
            .clickable(role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.height(30.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(if (active) activeBg else inactiveBg)
                .border(1.dp, if (active) activeBg else colors.separatorSoft, RoundedCornerShape(999.dp))
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            QuietLedgerText(
                label,
                token = TypeTokens.caption2.copy(weight = 650),
                color = if (active) Color.White else colors.labelSecondary,
                tabular = false,
            )
        }
    }
}

@Composable
private fun TimeShortcutCapsule(
    label: String,
    active: Boolean,
    accent: Color,
    inactiveBg: Color,
    onClick: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    Box(
        Modifier.heightIn(min = Dimens.touchTargetMin)
            .widthIn(min = Dimens.touchTargetMin)
            .clickable(role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.height(28.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(if (active) QuietLedgerTheme.accentFill else inactiveBg)
                .border(1.dp, if (active) accent else colors.separatorSoft, RoundedCornerShape(999.dp))
                .padding(horizontal = 11.dp),
            contentAlignment = Alignment.Center,
        ) {
            QuietLedgerText(
                label,
                token = TypeTokens.caption2.copy(weight = if (active) 650 else 500),
                color = if (active) Color.White else colors.labelSecondary,
                tabular = false,
            )
        }
    }
}

@Composable
private fun TimeNumberBox(
    value: String,
    unit: String,
    maxLen: Int,
    invalid: Boolean,
    boxBg: Color,
    cursorColor: Color,
    errorBorderColor: Color,
    modifier: Modifier = Modifier,
    onValueChange: (String) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    Column(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(boxBg)
            .border(
                1.dp,
                if (invalid) errorBorderColor.copy(alpha = 0.55f) else colors.separatorSoft,
                RoundedCornerShape(10.dp),
            )
            .padding(vertical = 6.dp, horizontal = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicTextField(
            value = value,
            onValueChange = { raw -> onValueChange(raw.filter { it.isDigit() }.take(maxLen)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            textStyle = TypeTokens.footnote.style.tabularNumbers().copy(
                color = colors.label,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            ),
            cursorBrush = SolidColor(cursorColor),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = unit },
        )
        Spacer(Modifier.height(2.dp))
        QuietLedgerText(
            unit,
            token = TypeTokens.caption2.copy(weight = 500),
            color = colors.labelTertiary,
            tabular = false,
        )
    }
}

/** 首页与账单页共享提交逻辑；失败或重复时保留表单内容。 */
@Composable internal fun ManualEntryFlow(
    accounts: List<WalletCardModel>,
    categories: List<Pair<String, String>>,
    onRecord: (ManualEntry.Draft, (ManualLedger.Result) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    // 邻页可以跟手预览，但草稿弹窗只属于已选中的页面。
    if (!LocalManualEntryActive.current) return
    val session = manualEntrySession()
    val editor = session.editor()
    ManualEntrySheet(
        accounts = accounts,
        categories = categories,
        editor = editor,
        saving = editor.saving,
        onDismiss = { if (session.close(editor)) onDismiss() },
        onSubmit = submit@ { draft ->
            if (!session.startSaving(editor)) return@submit
            onRecord(draft) { result ->
                // 用户主动关闭后，旧回调不能再关闭新打开的表单。
                if (!editor.saving) return@onRecord
                editor.saving = false
                when (result) {
                    is ManualLedger.Result.Inserted -> {
                        if (session.close(editor)) onDismiss()
                        QuietToastController.show("已记一笔 ${Money.formatSigned(draft.amountCents, draft.type)}")
                    }
                    is ManualLedger.Result.Duplicated -> QuietToastController.show(
                        "相同时间、金额和商户的流水已存在，未重复记账", ToastTone.WARNING,
                    )
                    is ManualLedger.Result.Rejected -> QuietToastController.show(
                        "未记账，${ManualEntryForm.rejectionText(result.reason)}", ToastTone.ERROR,
                    )
                }
            }
        },
    )
}
