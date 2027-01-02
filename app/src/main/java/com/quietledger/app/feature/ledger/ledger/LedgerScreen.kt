package com.quietledger.app.feature.ledger.ledger
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.background; import androidx.compose.foundation.border; import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll; import androidx.compose.foundation.interaction.MutableInteractionSource; import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*; import androidx.compose.foundation.lazy.LazyColumn; import androidx.compose.foundation.lazy.items; import androidx.compose.foundation.lazy.itemsIndexed; import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape; import androidx.compose.foundation.shape.RoundedCornerShape; import androidx.compose.foundation.text.BasicText; import androidx.compose.foundation.text.BasicTextField; import androidx.compose.foundation.text.KeyboardActions; import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowLeft; import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog; import androidx.compose.material3.ExperimentalMaterial3Api; import androidx.compose.material3.Icon; import androidx.compose.material3.ModalBottomSheet; import androidx.compose.material3.TextButton; import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.window.Dialog; import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment; import androidx.compose.ui.Modifier; import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent; import androidx.compose.ui.focus.onFocusChanged; import androidx.compose.ui.geometry.CornerRadius; import androidx.compose.ui.geometry.Offset; import androidx.compose.ui.geometry.Size; import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color; import androidx.compose.ui.graphics.Path; import androidx.compose.ui.graphics.PathEffect; import androidx.compose.ui.graphics.PathMeasure; import androidx.compose.ui.graphics.RectangleShape; import androidx.compose.ui.graphics.SolidColor; import androidx.compose.ui.graphics.StrokeCap; import androidx.compose.ui.graphics.StrokeJoin; import androidx.compose.ui.graphics.drawscope.Stroke; import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.Brush; import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout; import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.Role; import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics; import androidx.compose.ui.text.font.FontWeight; import androidx.compose.ui.text.input.ImeAction; import androidx.compose.ui.text.input.KeyboardType; import androidx.compose.ui.text.style.TextAlign; import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp; import androidx.compose.ui.unit.sp; import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.model.LedgerZone; import com.quietledger.app.core.model.Money
import com.quietledger.app.core.ui.theme.*; import com.quietledger.app.core.ui.theme.tabularNumbers
import com.quietledger.app.feature.ledger.home.FitAmountText
import com.quietledger.app.feature.ledger.home.ManualEntryFlow
import com.quietledger.app.feature.ledger.home.manualEntrySession
import com.quietledger.app.feature.ledger.home.ManualLedger
import com.quietledger.app.feature.ledger.home.SavingsFundRecord
import com.quietledger.app.feature.ledger.home.SavingsFundSheet
import com.quietledger.app.feature.ledger.home.WalletCardModel
import java.time.Instant
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import com.quietledger.app.feature.ledger.common.*
/** 账单页规格：逐项取自 `design/ui_tokens.json` 的 `components.filterChip` / `components.sheet` 与原型 `.page`。 */
object LedgerSpec {
    val MONTH_LABEL = TypeTokens.subheadline.copy(weight = 650); val MONTH_BTN = 48.dp
    val MONTH_RADIUS = Dimens.radiusCard; val MONTH_GLYPH = 18.dp
    /** 年月是列表的定位标题，比正文大一档；左右翻月按钮并排放在行尾。 */
    val MONTH_TITLE = MONTH_LABEL.copy(sizeSp = 17, lineHeightSp = 22); val MONTH_BOTTOM_GAP = 4.dp
    val CHIP_HEIGHT = 32.dp; val CHIP_HIT_HEIGHT = 44.dp; val CHIP_MIN_WIDTH = 62.dp
    val CHIP_RADIUS = 999.dp; val CHIP_GAP = 8.dp
    val CHIP_PADDING_X = 12.dp; val CHIP_COUNT_GAP = 5.dp; val CHIP_TOP = 2.dp; val CHIP_BOTTOM = 14.dp
    /** 令牌 `filterChip.overflow`：两端 13dp 渐隐遮罩；原型 `.filter-row{margin:0 -13px;padding:2px 13px 14px}` 同期出血。 */
    val CHIP_FADE = 13.dp
    val CHIP_TEXT = TypeTokens.footnote.copy(weight = 600); val CHIP_COUNT = TypeTokens.caption2.copy(weight = 700)
    const val CHIP_COUNT_ALPHA = 0.6f
    val SUMMARY_PADDING_X = 16.dp; val SUMMARY_PADDING_TOP = 15.dp; val SUMMARY_PADDING_BOTTOM = 14.dp
    val SUMMARY_LABEL_GAP = 4.dp; val SUMMARY_INCOME_GAP = 4.dp; val SUMMARY_NOTE_GAP = 4.dp
    val SUMMARY_FOOT_TOP_GAP = 11.dp; val SUMMARY_FOOT_PADDING_TOP = 10.dp; val SUMMARY_FOOT_GAP = 14.dp
    /** 汇总卡主数字：净支出；净收入与日均用下面 19sp 的次级字号。 */
    val SUMMARY_NET = TypeTokens.overviewValue.copy(lineHeightSp = 36)
    val SUMMARY_TITLE = TypeTokens.labelSmall.copy(sizeSp = 12, weight = 550, lineHeightSp = 16)
    val SUMMARY_VALUE = TypeTokens.netWorth.copy(sizeSp = 19, weight = 700, lineHeightSp = 24)
    val SUMMARY_INCOME = TypeTokens.netWorth.copy(sizeSp = 19, weight = 700, lineHeightSp = 24)
    val DAY_HEAD_TOP = 16.dp; val DAY_HEAD_BOTTOM = 8.dp; val DAY_HEAD_X = 3.dp
    val DAY_TITLE = TypeTokens.labelSmall.copy(weight = 650); val DAY_SPEND = TypeTokens.caption2.copy(weight = 600)
}
private enum class RangePickerTarget {
    EXPENSE,
    SAVINGS,
}

@Composable
fun LedgerContent(
    state: LedgerUiState, onPrevMonth: () -> Unit, onNextMonth: () -> Unit, onSelectFilter: (String) -> Unit,
    onOpenTx: (Long) -> Unit, onOpenSettings: () -> Unit, modifier: Modifier = Modifier,
    onOpenCapturePermissions: (() -> Unit)? = null,
    onDeleteTxs: ((Set<Long>) -> Unit)? = null,
    onSelectMonth: ((YearMonth) -> Unit)? = null,
    selectedSubTab: LedgerSubTab? = null,
    onSelectSubTab: ((LedgerSubTab) -> Unit)? = null,
    onApplySavingsTransfer: ((Long, String) -> Unit)? = null,
    onCalibrateSavingsBalance: ((Long) -> Unit)? = null,
    onDeleteSavingsRecord: ((String) -> Unit)? = null,
    onSelectExpenseRange: ((MonthRange) -> Unit)? = null,
    onResetExpenseRange: (() -> Unit)? = null,
    onSelectSavingsRange: ((MonthRange) -> Unit)? = null,
    onResetSavingsRange: (() -> Unit)? = null,
    manualAccounts: List<WalletCardModel> = emptyList(),
    manualCategories: List<Pair<String, String>> = emptyList(),
    onRecordManual: ((ManualEntry.Draft, (ManualLedger.Result) -> Unit) -> Unit)? = null,
    openManualTrigger: Int = 0,
    onConsumedManualTrigger: () -> Unit = {},
    onOpenSearch: (() -> Unit)? = null,
    merchantViewModel: LedgerViewModel? = null,
) {
    var internalSubTab by remember { mutableStateOf(LedgerSubTab.DETAILS) }
    val activeSubTab = selectedSubTab ?: internalSubTab
    // 商家使用独立列表。把滑块位置留在两张列表外，换页时从当前位置继续滑动。
    val sliderPosition = animateFloatAsState(
        targetValue = activeSubTab.ordinal.toFloat(),
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
        visibilityThreshold = 0.001f,
        label = "ledger_mode_slider",
    )
    val switchSubTab: (LedgerSubTab) -> Unit = { next ->
        internalSubTab = next
        onSelectSubTab?.invoke(next)
    }

    var selectionModeActive by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var confirmingBatchDelete by remember { mutableStateOf(false) }
    var showMonthPicker by remember { mutableStateOf(false) }
    var showSavingsSheet by remember { mutableStateOf(false) }
    var openedSavingsRecordId by remember { mutableStateOf<String?>(null) }
    var pendingDeleteSavings by remember { mutableStateOf<SavingsFundRecord?>(null) }
    var rangePickerTarget by remember { mutableStateOf<RangePickerTarget?>(null) }
    var manualSheet by manualEntrySession().visible
    LaunchedEffect(openManualTrigger) {
        if (openManualTrigger > 0 && onRecordManual != null) {
            manualSheet = true
            onConsumedManualTrigger()
        }
    }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    var jumpDayInput by remember { mutableStateOf("") }
    var statsExpenseMode by rememberSaveable { mutableStateOf(CategoryExpenseMode.NET) }

    val selectionMode = activeSubTab == LedgerSubTab.DETAILS && (selectionModeActive || selectedIds.isNotEmpty())
    val visibleIds = remember(state.groups) {
        state.groups.flatMap { g -> g.rows.map { it.txId } }.toSet()
    }
    val dailyTrendPoints = remember(state.groups) {
        state.groups.sortedBy { it.dateKey }.map { it.dateKey to it.spendCents }
    }
    val onJumpToDay: () -> Unit = {
        focusManager.clearFocus()
        when (val resolution = LedgerDayJumpPlanner.resolve(jumpDayInput, state.monthKey, state.groups)) {
            is DayJumpResolution.Invalid -> QuietToastController.show(resolution.message, ToastTone.WARNING)
            is DayJumpResolution.EmptyMonth -> QuietToastController.show(resolution.message, ToastTone.WARNING)
            is DayJumpResolution.Exact -> {
                val targetIndex = LedgerDayJumpPlanner.lazyItemIndexForDayGroup(
                    groups = state.groups,
                    targetGroupIndex = resolution.groupIndex,
                    hasSelectionBar = selectionMode,
                )
                scope.launch { listState.animateScrollToItem(targetIndex) }
                QuietToastController.show(resolution.message, ToastTone.SUCCESS)
            }
            is DayJumpResolution.Nearest -> {
                val targetIndex = LedgerDayJumpPlanner.lazyItemIndexForDayGroup(
                    groups = state.groups,
                    targetGroupIndex = resolution.groupIndex,
                    hasSelectionBar = selectionMode,
                )
                scope.launch { listState.animateScrollToItem(targetIndex) }
                QuietToastController.show(resolution.message, ToastTone.WARNING)
            }
        }
    }
    LaunchedEffect(state.monthKey) {
        selectionModeActive = false
        selectedIds = emptySet()
        confirmingBatchDelete = false
        jumpDayInput = ""
    }
    LaunchedEffect(activeSubTab) {
        if (activeSubTab != LedgerSubTab.DETAILS) {
            selectionModeActive = false
            selectedIds = emptySet()
        }
        if (activeSubTab != LedgerSubTab.SAVINGS) {
            openedSavingsRecordId = null
        }
    }
    BackHandler(enabled = selectionMode) { selectionModeActive = false; selectedIds = emptySet() }

    if (activeSubTab == LedgerSubTab.MERCHANTS) {
        val book = merchantViewModel?.shopBook?.collectAsState()?.value
        MerchantPages(book, merchantViewModel?.merchantGroups, onOpenTx, modifier) { search ->
            LedgerPageHead(showSearchAction = true, searchLabel = "搜索商家", onOpenSearch = search)
            LedgerModeSwitch(activeTab = activeSubTab, sliderPosition = sliderPosition, onSelectTab = switchSubTab)
        }
        return
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Dimens.screenPaddingX,
            end = Dimens.screenPaddingX,
            top = Dimens.pageHeadTop,
            bottom = Dimens.screenPaddingBottom,
        ),
    ) {
        item(key = "ledger_head", contentType = "ledger_head") {
            LedgerPageHead(
                showSearchAction = onOpenSearch != null && activeSubTab == LedgerSubTab.DETAILS && !selectionMode,
                onOpenSearch = { onOpenSearch?.invoke() },
                showManualAction = onRecordManual != null && activeSubTab == LedgerSubTab.DETAILS && !selectionMode,
                onOpenManual = { manualSheet = true },
                // 空月份由空态卡承担主操作，页头按钮退为浅色。
                manualProminent = state.groups.isNotEmpty(),
            )
            LedgerModeSwitch(
                activeTab = activeSubTab,
                sliderPosition = sliderPosition,
                onSelectTab = switchSubTab,
            )
            Spacer(Modifier.height(Dimens.cardGap))
            if (activeSubTab != LedgerSubTab.SAVINGS) {
                MonthSwitch(
                    label = state.monthLabel,
                    canGoNext = state.canGoNext,
                    onPrev = onPrevMonth,
                    onNext = onNextMonth,
                    onOpenPicker = if (onSelectMonth != null) { { showMonthPicker = true } } else null,
                )
                MonthSummary(state.summary)
                Spacer(Modifier.height(10.dp))
            }
            if (activeSubTab == LedgerSubTab.DETAILS) {
                FilterChips(state.filters, onSelectFilter)
            }
        }

        when (activeSubTab) {
            LedgerSubTab.MERCHANTS -> Unit // 使用独立列表，保留明细滚动位置。
            LedgerSubTab.DETAILS -> {
                if (selectionMode) {
                    item(key = "ledger_selection_bar", contentType = "selection_bar") {
                        SelectionActionBar(
                            selectedCount = selectedIds.size,
                            allSelected = visibleIds.isNotEmpty() && selectedIds.containsAll(visibleIds),
                            onToggleSelectAll = {
                                selectedIds = if (visibleIds.isNotEmpty() && selectedIds.containsAll(visibleIds)) emptySet() else visibleIds
                            },
                            onCancel = { selectionModeActive = false; selectedIds = emptySet() },
                            onDelete = { if (selectedIds.isNotEmpty()) confirmingBatchDelete = true },
                        )
                        Spacer(Modifier.height(Dimens.cardGap))
                    }
                }
                if (state.groups.isEmpty()) {
                    item(key = "ledger_empty", contentType = "empty_card") {
                        LedgerEmptyCard(
                            onOpenSettings = onOpenCapturePermissions ?: onOpenSettings,
                            onOpenManual = if (onRecordManual != null) { { manualSheet = true } } else null,
                        )
                    }
                } else {
                    state.groups.forEachIndexed { groupIndex, group ->
                        item(key = "day_header_${group.dateKey}", contentType = "day_header") {
                            DayHeaderRow(
                                dateLabel = group.dateLabel,
                                spendCents = group.spendCents,
                                showDayJump = groupIndex == 0,
                                jumpDayInput = jumpDayInput,
                                onJumpDayInputChange = { raw ->
                                    jumpDayInput = raw.filter { it.isDigit() }.take(2)
                                },
                                onJumpSubmit = onJumpToDay,
                                onStartSelection = if (onDeleteTxs != null && !selectionMode) {
                                    { selectionModeActive = true }
                                } else null,
                            )
                        }
                        itemsIndexed(
                            items = group.rows,
                            key = { _, row -> "tx_${row.txId}" },
                            contentType = { _, _ -> "tx_row" },
                        ) { rowIndex, row ->
                            FlattenedDayTransactionRow(
                                row = row,
                                isFirst = rowIndex == 0,
                                isLast = rowIndex == group.rows.lastIndex,
                                selectionMode = selectionMode,
                                selected = row.txId in selectedIds,
                                onClick = {
                                    if (selectionMode) {
                                        selectedIds = if (row.txId in selectedIds) selectedIds - row.txId else selectedIds + row.txId
                                    } else {
                                        onOpenTx(row.txId)
                                    }
                                },
                                onLongClick = onDeleteTxs?.let {
                                    {
                                        selectionModeActive = true
                                        selectedIds = selectedIds + row.txId
                                    }
                                },
                            )
                        }
                    }
                }
            }

            LedgerSubTab.SAVINGS -> {
                item(key = "savings_overview", contentType = "savings_overview") {
                    if (state.savingsProblem == null) SavingsOverviewCard(
                        balanceCents = state.savingsBalanceCents,
                        recordCount = state.savingsRecords.size,
                        onOpenTransferSheet = { showSavingsSheet = true },
                    )
                    Spacer(Modifier.height(12.dp))
                    SavingsFileActions(state.savingsProblem)
                    if (state.savingsProblem != null) return@item
                    Spacer(Modifier.height(12.dp))
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QuietLedgerText("存款交易记录", token = LedgerSpec.DAY_TITLE, color = QuietLedgerTheme.colors.labelSecondary, tabular = false)
                        QuietLedgerText(
                            "共 ${state.savingsRecords.size} 笔 · 左滑可删",
                            token = LedgerSpec.DAY_SPEND,
                            color = QuietLedgerTheme.colors.labelTertiary,
                        )
                    }
                }
                if (state.savingsProblem == null && state.savingsRecords.isEmpty()) {
                    item(key = "savings_empty", contentType = "savings_empty") {
                        SavingsEmptyCard(onOpenTransferSheet = { showSavingsSheet = true })
                    }
                } else {
                    items(
                        items = state.savingsRecords,
                        key = { it.id },
                        contentType = { "savings_row" },
                    ) { record ->
                        SwipeableSavingsRecordRow(
                            record = record,
                            isOpened = openedSavingsRecordId == record.id,
                            onDraggingOpen = { openedSavingsRecordId = record.id },
                            onOpenChanged = { open ->
                                openedSavingsRecordId = if (open) record.id else {
                                    if (openedSavingsRecordId == record.id) null else openedSavingsRecordId
                                }
                            },
                            onRequestDelete = { pendingDeleteSavings = record },
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }

            LedgerSubTab.STATS -> {
                val isTotalMode = statsExpenseMode == CategoryExpenseMode.TOTAL
                val statsTrendPoints = if (isTotalMode) state.dailyTotalTrendPoints else dailyTrendPoints
                val statsTotalCents = if (isTotalMode) state.summary.totalExpenseCents else state.summary.netExpenseCents
                item(key = "ledger_stats_trend", contentType = "stats_trend") {
                    DailySpendTrendCard(
                        points = statsTrendPoints,
                        monthKey = state.monthKey,
                        totalExpenseCents = statsTotalCents,
                        isTotalMode = isTotalMode,
                    )
                    Spacer(Modifier.height(Dimens.cardGap))
                }
                item(key = "ledger_stats_cashflow", contentType = "stats_cashflow") {
                    MonthlyCashflowCard(
                        bars = state.monthlyCashflow,
                        currentMonthKey = state.monthKey,
                        range = state.expenseChartRange,
                        isDefaultRange = state.isDefaultExpenseChartRange,
                        onOpenRangePicker = if (onSelectExpenseRange != null) {
                            { rangePickerTarget = RangePickerTarget.EXPENSE }
                        } else null,
                        onResetRange = onResetExpenseRange,
                    )
                    Spacer(Modifier.height(Dimens.cardGap))
                }
                item(key = "ledger_stats_category", contentType = "stats_category") {
                    CategoryBreakdownCard(
                        items = if (isTotalMode) state.totalCategoryBreakdown else state.categoryBreakdown,
                        mode = statsExpenseMode,
                        totalCents = statsTotalCents,
                        onModeChange = { statsExpenseMode = it },
                    )
                    Spacer(Modifier.height(Dimens.cardGap))
                }
                item(key = "ledger_stats_expense_bars", contentType = "stats_expense_bars") {
                    MonthlyExpenseBarCard(
                        bars = state.sixMonthBars,
                        currentMonthKey = state.monthKey,
                        range = state.expenseChartRange,
                        isDefaultRange = state.isDefaultExpenseChartRange,
                        onOpenRangePicker = if (onSelectExpenseRange != null) {
                            { rangePickerTarget = RangePickerTarget.EXPENSE }
                        } else null,
                        onResetRange = onResetExpenseRange,
                    )
                    Spacer(Modifier.height(Dimens.cardGap))
                }
                item(key = "ledger_stats_savings_bars", contentType = "stats_savings_bars") {
                    if (state.savingsProblem != null) QuietLedgerText(state.savingsProblem, token = TypeTokens.footnote, color = QuietLedgerTheme.colors.red) else MonthlySavingsBarCard(
                        bars = state.savingsBars,
                        range = state.savingsChartRange,
                        isDefaultRange = state.isDefaultSavingsChartRange,
                        onOpenRangePicker = if (onSelectSavingsRange != null) {
                            { rangePickerTarget = RangePickerTarget.SAVINGS }
                        } else null,
                        onResetRange = onResetSavingsRange,
                    )
                }
            }
        }
    }
    if (confirmingBatchDelete && onDeleteTxs != null) {
        val colors = QuietLedgerTheme.colors
        AlertDialog(
            onDismissRequest = { confirmingBatchDelete = false },
            title = { QuietLedgerText("确认批量删除", token = TypeTokens.sheetTitle, color = colors.label) },
            text = {
                QuietLedgerText(
                    "将删除已选中的 ${selectedIds.size} 笔流水，已校准账户余额将同步回滚，删除后不可恢复",
                    token = TypeTokens.footnote,
                    color = colors.labelSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val toDelete = selectedIds
                    confirmingBatchDelete = false
                    selectionModeActive = false
                    selectedIds = emptySet()
                    onDeleteTxs(toDelete)
                }) { QuietLedgerText("删除", token = TypeTokens.button, color = colors.red) }
            },
            dismissButton = {
                TextButton(onClick = { confirmingBatchDelete = false }) {
                    QuietLedgerText("取消", token = TypeTokens.button, color = colors.labelSecondary)
                }
            },
        )
    }
    if (showMonthPicker && onSelectMonth != null) {
        MonthYearPickerDialog(
            currentMonthKey = state.monthKey,
            onSelectMonth = onSelectMonth,
            onDismiss = { showMonthPicker = false },
        )
    }
    if (showSavingsSheet && state.savingsProblem == null) {
        SavingsFundSheet(
            totalCents = state.savingsBalanceCents,
            records = state.savingsRecords,
            onDismiss = { showSavingsSheet = false },
            onApplyDelta = { delta, note -> onApplySavingsTransfer?.invoke(delta, note) },
            onSetTargetTotal = { target -> onCalibrateSavingsBalance?.invoke(target) },
            onOpenLedgerSavings = null,
        )
    }
    pendingDeleteSavings?.takeIf { state.savingsProblem == null }?.let { target ->
        val colors = QuietLedgerTheme.colors
        val sign = if (target.deltaCents >= 0L) "+" else "-"
        AlertDialog(
            onDismissRequest = { pendingDeleteSavings = null },
            title = { QuietLedgerText("确认删除该笔存款记录？", token = TypeTokens.sheetTitle, color = colors.label) },
            text = {
                QuietLedgerText(
                    "「${target.note}（$sign${Money.formatYuan(abs(target.deltaCents))}）」删除后，将回退该笔变更并重算余额。",
                    token = TypeTokens.footnote,
                    color = colors.labelSecondary,
                    tabular = false,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val id = target.id
                    pendingDeleteSavings = null
                    openedSavingsRecordId = null
                    onDeleteSavingsRecord?.invoke(id)
                }) { QuietLedgerText("确认删除", token = TypeTokens.button, color = colors.red) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteSavings = null }) {
                    QuietLedgerText("取消", token = TypeTokens.button, color = colors.labelSecondary)
                }
            },
        )
    }
    rangePickerTarget?.let { target ->
        val currentRange = when (target) {
            RangePickerTarget.EXPENSE -> state.expenseChartRange
            RangePickerTarget.SAVINGS -> state.savingsChartRange
        }
        MonthRangePickerSheet(
            initialRange = currentRange,
            onConfirmRange = { chosen ->
                rangePickerTarget = null
                when (target) {
                    RangePickerTarget.EXPENSE -> onSelectExpenseRange?.invoke(chosen)
                    RangePickerTarget.SAVINGS -> onSelectSavingsRange?.invoke(chosen)
                }
            },
            onResetToDefault = {
                rangePickerTarget = null
                when (target) {
                    RangePickerTarget.EXPENSE -> onResetExpenseRange?.invoke()
                    RangePickerTarget.SAVINGS -> onResetSavingsRange?.invoke()
                }
            },
            onDismiss = { rangePickerTarget = null },
        )
    }
    if (manualSheet && onRecordManual != null) {
        ManualEntryFlow(manualAccounts, manualCategories, onRecordManual) { manualSheet = false }
    }
}

@Composable
private fun SelectionActionBar(
    selectedCount: Int,
    allSelected: Boolean,
    onToggleSelectAll: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val barBg = Color(0xFF1C1C1E)
    val barFg = Color.White
    val barSub = Color(0xFFAEAEB2)
    val barFill = Color(0xFF3A3A3C)
    val accentDot = Color(0xFF409CFF)
    val coral = Color(0xFFFB7185)
    Row(
        Modifier.fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(barBg)
            .border(Dimens.cardBorderWidth, Color.White.copy(alpha = 0.08f), RoundedCornerShape(16.dp))
            .padding(start = 14.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(accentDot))
            QuietLedgerText("已选 $selectedCount 项", token = TypeTokens.button, color = barFg, maxLines = 1)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SelectionBarPill(
                text = if (allSelected) "取消全选" else "全选",
                token = TypeTokens.footnote,
                background = barFill,
                foreground = barFg,
                enabled = true,
                onClick = onToggleSelectAll,
            )
            SelectionBarPill(
                text = "取消",
                token = TypeTokens.footnote,
                background = barFill,
                foreground = barSub,
                enabled = true,
                onClick = onCancel,
            )
            SelectionBarPill(
                text = "删除 ($selectedCount)",
                token = TypeTokens.button,
                background = coral.copy(alpha = 0.18f),
                foreground = if (selectedCount > 0) coral else coral.copy(alpha = 0.45f),
                enabled = selectedCount > 0,
                onClick = onDelete,
            )
        }
    }
}

@Composable
private fun SelectionBarPill(
    text: String,
    token: TypeToken,
    background: Color,
    foreground: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .heightIn(min = 44.dp)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .height(32.dp)
                .pressScale(interaction)
                .clip(RoundedCornerShape(999.dp))
                .background(background)
                .padding(horizontal = 11.dp),
            contentAlignment = Alignment.Center,
        ) {
            QuietLedgerText(text, token = token, color = foreground, tabular = false, maxLines = 1)
        }
    }
}

/** 账单页头：大标题 + 右侧搜索与「记一笔」；批量删除属低频操作，放在列表工具行。 */
@Composable private fun LedgerPageHead(
    showSearchAction: Boolean = false,
    searchLabel: String = "搜索账单",
    onOpenSearch: () -> Unit = {},
    showManualAction: Boolean = false,
    onOpenManual: () -> Unit = {},
    manualProminent: Boolean = true,
) {
    val colors = QuietLedgerTheme.colors
    QuietPageHead(
        eyebrow = "",
        title = "账单",
        trailing = {
            Row(
                // 没有右侧操作的分页也留出明细页按钮的高度，标题仍能跟随系统字号增高。
                modifier = Modifier.heightIn(min = Dimens.touchTargetMin),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (showSearchAction) {
                    val searchInteraction = remember { MutableInteractionSource() }
                    val searchBorderColor = if (QuietLedgerTheme.isDark) {
                        Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK)
                    } else {
                        Color(ColorTokens.CARD_BORDER_LIGHT)
                    }
                    Box(
                        Modifier.sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
                            .semantics { contentDescription = searchLabel }
                            .clickable(
                                interactionSource = searchInteraction,
                                indication = null,
                                role = Role.Button,
                                onClick = onOpenSearch,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(38.dp)
                                .pressScale(searchInteraction)
                                .clip(CircleShape)
                                .background(colors.bgSecondary)
                                .border(Dimens.cardBorderWidth, searchBorderColor, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                tint = colors.label,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
                if (showManualAction) {
                    val manualInteraction = remember { MutableInteractionSource() }
                    Box(
                        Modifier.heightIn(min = Dimens.touchTargetMin)
                            .semantics { contentDescription = "记一笔" }
                            .clickable(
                                interactionSource = manualInteraction,
                                indication = null,
                                role = Role.Button,
                                onClick = onOpenManual,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        val manualFg = if (manualProminent) colors.white else colors.blue
                        Row(
                            Modifier.heightIn(min = 38.dp)
                                .pressScale(manualInteraction)
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (manualProminent) QuietLedgerTheme.accentFill else colors.blue.copy(alpha = 0.10f))
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            LedgerGlyph(GlyphKind.PLUS, manualFg, Modifier.size(16.dp))
                            QuietLedgerText("记一笔", token = TypeTokens.button, color = manualFg, tabular = false, maxLines = 1)
                        }
                    }
                }
            }
        },
    )
}
/** 年月导航：左侧年月标题点按选月，右侧并排上/下个月。 */
@Composable
fun MonthSwitch(
    label: String,
    canGoNext: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onOpenPicker: (() -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    Row(Modifier.fillMaxWidth().padding(bottom = LedgerSpec.MONTH_BOTTOM_GAP),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            val titleModifier = if (onOpenPicker != null) {
                Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button, onClick = onOpenPicker)
                    .semantics { contentDescription = "选择年月，当前$label" }
            } else {
                Modifier.heightIn(min = 48.dp)
            }
            Row(
                titleModifier.padding(start = LedgerSpec.DAY_HEAD_X, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                QuietLedgerText(label, token = LedgerSpec.MONTH_TITLE, color = colors.label,
                    modifier = Modifier.weight(1f, fill = false))
                if (onOpenPicker != null) {
                    Icon(
                        imageVector = Icons.Filled.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = colors.blue,
                    )
                }
            }
        }
        MonthButton(Icons.Filled.KeyboardArrowLeft, "上个月", true, onPrev)
        MonthButton(Icons.Filled.KeyboardArrowRight, "下个月", canGoNext, onNext)
    }
}

@Composable
internal fun MonthYearPickerDialog(
    currentMonthKey: String,
    onSelectMonth: (YearMonth) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val nowYm = remember { YearMonth.now(LedgerZone.current) }
    val selectedYm = remember(currentMonthKey) {
        runCatching { YearMonth.parse(currentMonthKey) }.getOrDefault(nowYm)
    }
    var browsingYear by remember(currentMonthKey) { mutableIntStateOf(selectedYm.year) }

    val cardBg = colors.bgSecondary
    val accent = colors.blue
    val accentSoft = colors.blue.copy(alpha = 0.12f)
    val inkPrimary = colors.label
    val inkMuted = colors.labelTertiary
    val cellBg = colors.fill
    val cardBorder = if (isDark) Color.White.copy(alpha = 0.08f) else Color(0x1415241E)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = true, dismissOnBackPress = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(cardBg)
                .border(1.dp, cardBorder, RoundedCornerShape(24.dp))
                .padding(horizontal = 18.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 顶部：左右切换箭头 + 相邻年份胶囊
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val canPrevYear = browsingYear > 2000
                val canNextYear = browsingYear < nowYm.year
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .semantics { contentDescription = "上一年" }
                        .clickable(enabled = canPrevYear, role = Role.Button) { browsingYear-- },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.KeyboardArrowLeft,
                        contentDescription = null,
                        tint = if (canPrevYear) inkPrimary else inkMuted.copy(alpha = 0.3f),
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    listOf(browsingYear - 1, browsingYear, browsingYear + 1).forEach { y ->
                        val isCurrentYear = y == browsingYear
                        val isYearEnabled = y in 2000..nowYm.year
                        val yearBg = when {
                            isCurrentYear -> QuietLedgerTheme.accentFill
                            isYearEnabled -> cellBg
                            else -> Color.Transparent
                        }
                        Box(
                            modifier = Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(999.dp))
                                .background(yearBg)
                                .clickable(enabled = isYearEnabled && !isCurrentYear, role = Role.Button) { browsingYear = y }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            QuietLedgerText(
                                text = "${y}年",
                                token = TypeTokens.footnote.copy(weight = if (isCurrentYear) 700 else 500),
                                color = when {
                                    isCurrentYear -> Color.White
                                    isYearEnabled -> inkPrimary
                                    else -> inkMuted.copy(alpha = 0.35f)
                                },
                            )
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .semantics { contentDescription = "下一年" }
                        .clickable(enabled = canNextYear, role = Role.Button) { browsingYear++ },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = if (canNextYear) inkPrimary else inkMuted.copy(alpha = 0.3f),
                    )
                }
            }

            // 4x3 月份网格
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (row in 0 until 3) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (col in 0 until 4) {
                            val monthNum = row * 4 + col + 1
                            val ym = YearMonth.of(browsingYear, monthNum)
                            val isFuture = ym > nowYm
                            val isSelected = ym == selectedYm
                            val isNaturalNow = ym == nowYm
                            val cellFill = when {
                                isSelected -> QuietLedgerTheme.accentFill
                                isFuture -> Color.Transparent
                                else -> cellBg
                            }
                            Box(
                                modifier = Modifier.weight(1f).height(48.dp)
                                    .clip(RoundedCornerShape(14.dp)).background(cellFill)
                                    .clickable(enabled = !isFuture, role = Role.Button) {
                                        onSelectMonth(ym)
                                        onDismiss()
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    QuietLedgerText(
                                        text = "${monthNum}月",
                                        token = TypeTokens.footnote.copy(weight = if (isSelected) 700 else 500),
                                        color = when {
                                            isSelected -> Color.White
                                            isFuture -> inkMuted.copy(alpha = 0.32f)
                                            else -> inkPrimary
                                        },
                                    )
                                    if (isNaturalNow) {
                                        Spacer(Modifier.height(2.dp))
                                        Box(
                                            Modifier
                                                .size(4.dp)
                                                .clip(CircleShape)
                                                .background(if (isSelected) Color.White else accent),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 底部：回到本月快捷按钮
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(accentSoft)
                    .clickable(role = Role.Button) {
                        onSelectMonth(nowYm)
                        onDismiss()
                    },
                contentAlignment = Alignment.Center,
            ) {
                QuietLedgerText(
                    text = "回到本月",
                    token = TypeTokens.buttonLarge,
                    color = accent,
                )
            }
        }
    }
}

@Composable private fun MonthButton(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val interaction = remember { MutableInteractionSource() }
    Box(Modifier.size(LedgerSpec.MONTH_BTN)
        .semantics { contentDescription = label }
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(36.dp).pressScale(interaction).clip(CircleShape).background(colors.bgSecondary),
            contentAlignment = Alignment.Center,
        ) {
            // 原型 `.month-btn:disabled{opacity:.3}`：禁用时降透明度，外层热区恒 48dp、内层圆形缩放无方形灰框。
            Icon(icon, contentDescription = null, modifier = Modifier.size(LedgerSpec.MONTH_GLYPH),
                tint = if (enabled) colors.labelSecondary else colors.labelSecondary.copy(alpha = 0.3f))
        }
    }
}

/** 月度汇总卡：净支出为主数字，总支出仅在口径不同时补充；下方两列为净收入与日均，整月无收支时省略。 */
@Composable
fun MonthSummary(
    summary: MonthSummaryModel,
) {
    val colors = QuietLedgerTheme.colors
    val hasExpense = summary.netExpenseCents != 0L || summary.totalExpenseCents != 0L
    val hasIncome = summary.netIncomeCents != 0L || summary.totalIncomeCents != 0L
    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(LedgerSpec.SUMMARY_PADDING_X, LedgerSpec.SUMMARY_PADDING_TOP,
            LedgerSpec.SUMMARY_PADDING_X, LedgerSpec.SUMMARY_PADDING_BOTTOM)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                QuietLedgerText("净支出", token = TypeTokens.subheadline, color = colors.labelSecondary,
                    tabular = false, modifier = Modifier.weight(1f))
                if (summary.pendingCount > 0) {
                    QuietLedgerText("待核对 ${summary.pendingCount} 笔", token = TypeTokens.footnote.copy(weight = 600),
                        color = colors.orange)
                }
            }
            AnimatedContent(
                targetState = summary.netExpenseCents,
                transitionSpec = {
                    (slideInVertically { it / 4 } + fadeIn(tween(220))) togetherWith
                        (slideOutVertically { -it / 4 } + fadeOut(tween(180)))
                },
                label = "ledger_month_expense",
            ) { cents ->
                FitAmountText("¥" + Money.format(cents), token = LedgerSpec.SUMMARY_NET, color = colors.label,
                    modifier = Modifier.fillMaxWidth().padding(top = LedgerSpec.SUMMARY_LABEL_GAP).tabularNumbers())
            }
            if (summary.totalExpenseCents != summary.netExpenseCents) {
                QuietLedgerText("总支出 ¥" + Money.format(summary.totalExpenseCents), token = TypeTokens.footnote,
                    color = colors.labelSecondary, modifier = Modifier.padding(top = 2.dp))
            }
            if (hasExpense || hasIncome) {
                Spacer(Modifier.height(12.dp))
                Box(Modifier.fillMaxWidth().height(Dimens.tabBarTopLine).background(colors.separator))
                Spacer(Modifier.height(LedgerSpec.SUMMARY_FOOT_TOP_GAP))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(LedgerSpec.SUMMARY_FOOT_GAP)) {
                    Column(Modifier.weight(1f)) {
                        QuietLedgerText("净收入", token = LedgerSpec.SUMMARY_TITLE, color = colors.labelSecondary, tabular = false)
                        FitAmountText((if (summary.netIncomeCents > 0L) "+¥" else "¥") + Money.format(summary.netIncomeCents),
                            token = LedgerSpec.SUMMARY_INCOME,
                            color = if (summary.netIncomeCents > 0L) colors.green else colors.label,
                            modifier = Modifier.fillMaxWidth().padding(top = LedgerSpec.SUMMARY_INCOME_GAP).tabularNumbers())
                        if (summary.totalIncomeCents != summary.netIncomeCents) {
                            QuietLedgerText("总收入 ¥" + Money.format(summary.totalIncomeCents), token = LedgerSpec.SUMMARY_TITLE,
                                color = colors.labelSecondary, modifier = Modifier.padding(top = 2.dp))
                        }
                    }
                    if (hasExpense) {
                        Column(Modifier.weight(1f)) {
                            QuietLedgerText("日均净支出", token = LedgerSpec.SUMMARY_TITLE, color = colors.labelSecondary, tabular = false)
                            FitAmountText("¥" + Money.format(summary.dailyAverageCents),
                                token = LedgerSpec.SUMMARY_VALUE, color = colors.label,
                                modifier = Modifier.fillMaxWidth().padding(top = LedgerSpec.SUMMARY_LABEL_GAP).tabularNumbers())
                        }
                    }
                }
            }
        }
    }
}


/** 统计 Tab 顶部：本月每日消费趋势折线图卡（随分类卡口径联动净支出/总支出）。 */
@Composable
private fun DailySpendTrendCard(
    points: List<Pair<String, Long>>,
    monthKey: String,
    totalExpenseCents: Long,
    isTotalMode: Boolean,
) {
    val colors = QuietLedgerTheme.colors
    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QuietLedgerText("本月每日消费趋势", token = TypeTokens.captionStrong, color = colors.labelSecondary, tabular = false)
                QuietLedgerText(
                    "${if (isTotalMode) "总支出累计" else "净支出累计"} ¥${Money.format(totalExpenseCents)}",
                    token = TypeTokens.footnote.copy(weight = 650),
                    color = colors.blue,
                    modifier = Modifier.tabularNumbers(),
                )
            }
            if (points.isEmpty()) {
                QuietLedgerText(
                    if (isTotalMode) "本月暂无支出记录" else "本月暂无有效净支出",
                    token = TypeTokens.footnote,
                    color = colors.labelTertiary,
                    tabular = false,
                )
            } else {
                MonthlySparkline(
                    points = points.map { it.second.toFloat() },
                    monthKey = monthKey,
                    lineColor = colors.blue,
                    fillColor = colors.blue.copy(alpha = 0.14f),
                )
                val labels = when {
                    points.size == 1 -> listOf(formatShortDate(points.first().first))
                    points.size == 2 -> listOf(formatShortDate(points.first().first), formatShortDate(points.last().first))
                    else -> listOf(
                        formatShortDate(points.first().first),
                        formatShortDate(points[points.size / 2].first),
                        formatShortDate(points.last().first),
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = if (labels.size == 1) Arrangement.Center else Arrangement.SpaceBetween,
                ) {
                    labels.forEach { label ->
                        QuietLedgerText(label, token = TypeTokens.caption2, color = colors.labelTertiary)
                    }
                }
            }
        }
    }
}


private fun formatShortDate(dateKey: String): String =
    dateKey.split("-").takeIf { it.size == 3 }?.let { "${it[1].toIntOrNull() ?: it[1]}/${it[2].toIntOrNull() ?: it[2]}" } ?: dateKey

@Composable
private fun MonthlySparkline(points: List<Float>, monthKey: String, lineColor: Color, fillColor: Color) {
    var started by remember(monthKey, points) { mutableStateOf(false) }
    LaunchedEffect(monthKey, points) { started = true }
    val progress by animateFloatAsState(
        targetValue = if (started) 1f else 0f,
        animationSpec = tween(durationMillis = 700, easing = FastOutSlowInEasing),
        label = "sparkline_progress",
    )
    Canvas(Modifier.fillMaxWidth().height(72.dp)) {
        val w = size.width
        val h = size.height
        val series = if (points.size >= 2) points else listOf(points.firstOrNull() ?: 0f, points.firstOrNull() ?: 0f)
        val maxVal = series.maxOrNull()?.takeIf { it > 0f } ?: 1f
        val stepX = w / (series.size - 1).coerceAtLeast(1)
        val fullPath = Path().apply {
            series.forEachIndexed { idx, v ->
                val x = idx * stepX
                val y = h - 4.dp.toPx() - (v / maxVal) * (h - 8.dp.toPx())
                if (idx == 0) moveTo(x, y) else lineTo(x, y)
            }
        }
        val measure = PathMeasure().apply { setPath(fullPath, false) }
        val drawPath = Path()
        measure.getSegment(0f, measure.length * progress, drawPath, true)
        drawLine(fillColor, Offset(0f, h - 2.dp.toPx()), Offset(w, h - 2.dp.toPx()), strokeWidth = 1.dp.toPx())
        drawPath(
            path = drawPath,
            color = lineColor,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}
/** 原型 `.filter-row`：横向滚动不换行，chip 48dp 高 / 圆角 11 / 间距 8，右上角 11sp/700 计数。 */
@Composable
fun FilterChips(chips: List<FilterChipModel>, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    val fadePx = with(androidx.compose.ui.platform.LocalDensity.current) { LedgerSpec.CHIP_FADE.toPx() }
    Row(modifier.fillMaxWidth().filterRowBleed(LedgerSpec.CHIP_FADE).filterRowFade(fadePx)
        .horizontalScroll(rememberScrollState())
        .padding(start = LedgerSpec.CHIP_FADE, end = LedgerSpec.CHIP_FADE,
            top = LedgerSpec.CHIP_TOP, bottom = LedgerSpec.CHIP_BOTTOM),
        horizontalArrangement = Arrangement.spacedBy(LedgerSpec.CHIP_GAP)) {
        chips.forEach { chip -> FilterChip(chip) { onSelect(chip.id) } }
    }
}
/** 原型 `margin:0 -13px` 的横向出血：内容可越出 13dp，布局宽度仍归还父级，滚动条随之贴边。 */
private fun Modifier.filterRowBleed(bleed: Dp): Modifier = layout { measurable, constraints ->
    val pad = bleed.roundToPx()
    val room = if (constraints.maxWidth == Int.MAX_VALUE) constraints.maxWidth else constraints.maxWidth + 2 * pad
    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = room))
    layout((placeable.width - 2 * pad).coerceAtLeast(0), placeable.height) { placeable.place(-pad, 0) }
}
/** 令牌 `filterChip.overflow`：两端 13dp 渐隐遮罩，`DstIn` 蒙版只削透明度、不改色值。 */
private fun Modifier.filterRowFade(fadePx: Float): Modifier =
    this.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
        drawContent()
        val edge = if (size.width <= 0f) 0f else (fadePx / size.width).coerceIn(0f, 0.5f)
        drawRect(
            brush = Brush.horizontalGradient(
                0f to Color.Transparent, edge to Color.Black,
                1f - edge to Color.Black, 1f to Color.Transparent,
            ),
            blendMode = BlendMode.DstIn,
        )
    }
@Composable private fun FilterChip(chip: FilterChipModel, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val chipShape = RoundedCornerShape(LedgerSpec.CHIP_RADIUS)
    val cardBorder = if (isDark) {
        Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK)
    } else {
        Color(ColorTokens.CARD_BORDER_LIGHT)
    }
    val bg = if (chip.selected) colors.label else colors.bgSecondary
    val fg = if (chip.selected) colors.bgGrouped else colors.labelSecondary
    val borderColor = if (chip.selected) colors.label else cardBorder
    val badgeBg = if (chip.selected) colors.bgGrouped.copy(alpha = 0.16f) else colors.fill
    val badgeFg = if (chip.selected) colors.bgGrouped else colors.labelSecondary
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .heightIn(min = LedgerSpec.CHIP_HIT_HEIGHT)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .heightIn(min = LedgerSpec.CHIP_HEIGHT)
                .widthIn(min = LedgerSpec.CHIP_MIN_WIDTH)
                .pressScale(interaction)
                .clip(chipShape)
                .background(bg)
                .border(1.dp, borderColor, chipShape)
                .padding(horizontal = LedgerSpec.CHIP_PADDING_X),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LedgerSpec.CHIP_COUNT_GAP, Alignment.CenterHorizontally),
        ) {
            QuietLedgerText(
                chip.label,
                token = LedgerSpec.CHIP_TEXT,
                color = fg,
                tabular = false,
                maxLines = 1,
            )
            if (chip.count > 0) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(badgeBg)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText(
                        chip.count.toString(),
                        token = LedgerSpec.CHIP_COUNT,
                        color = badgeFg,
                        maxLines = 1,
                        modifier = Modifier.tabularNumbers(),
                    )
                }
            }
        }
    }
}
/** 原型 `#ledger-slot`：`.day-head` 分组标题 + `.card.list-card` 分组卡；行复用 [TransactionRow]。 */
@Composable
fun LedgerList(
    groups: List<DayGroupModel>,
    onOpenTx: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onLongClickTx: ((Long) -> Unit)? = null,
    selectionMode: Boolean = false,
    selectedIds: Set<Long> = emptySet(),
) {
    Column(modifier.fillMaxWidth()) {
        groups.forEach { group -> DayGroup(group, onOpenTx, onLongClickTx, selectionMode, selectedIds) }
    }
}
/** 日期分组标题。首个分组上方另起一行放「跳到某日」与「批量删除」，不与日期、金额挤在同一行。 */
@Composable
private fun DayHeaderRow(
    dateLabel: String,
    spendCents: Long,
    showDayJump: Boolean = false,
    jumpDayInput: String = "",
    onJumpDayInputChange: (String) -> Unit = {},
    onJumpSubmit: () -> Unit = {},
    onStartSelection: (() -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = LedgerSpec.DAY_HEAD_X)) {
        if (showDayJump) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                DayJumpInlineControl(
                    dayText = jumpDayInput,
                    onDayTextChange = onJumpDayInputChange,
                    onJump = onJumpSubmit,
                )
                Spacer(Modifier.weight(1f))
                if (onStartSelection != null) {
                    val interaction = remember { MutableInteractionSource() }
                    Box(
                        Modifier.heightIn(min = Dimens.touchTargetMin)
                            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onStartSelection),
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText("批量删除", token = TypeTokens.footnote.copy(weight = 550), color = colors.labelSecondary,
                            tabular = false, maxLines = 1, modifier = Modifier.pressScale(interaction))
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(
                top = if (showDayJump) 2.dp else LedgerSpec.DAY_HEAD_TOP,
                bottom = LedgerSpec.DAY_HEAD_BOTTOM,
            ),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            QuietLedgerText(
                dateLabel,
                token = LedgerSpec.DAY_TITLE,
                color = colors.labelSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            QuietLedgerText(
                "净支出 ¥" + Money.format(spendCents),
                token = LedgerSpec.DAY_SPEND,
                color = colors.labelTertiary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun DayJumpInlineControl(
    dayText: String,
    onDayTextChange: (String) -> Unit,
    onJump: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    var focused by remember { mutableStateOf(false) }
    val borderColor = if (focused) colors.blue else colors.separator
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        QuietLedgerText("跳到", token = TypeTokens.footnote, color = colors.labelSecondary, tabular = false,
            modifier = Modifier.padding(end = 4.dp))
        Box(
            Modifier
                .width(38.dp * LocalDensity.current.fontScale.coerceIn(1f, 2f))
                .heightIn(min = 28.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(colors.bgSecondary)
                .border(1.dp, borderColor, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            BasicTextField(
                value = dayText,
                onValueChange = onDayTextChange,
                singleLine = true,
                textStyle = TypeTokens.captionStrong.style.copy(
                    color = colors.label,
                    textAlign = TextAlign.Center,
                    fontFeatureSettings = TABULAR_NUMBERS_FEATURE,
                ),
                cursorBrush = SolidColor(colors.blue),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(onGo = { onJump() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused }
                    .padding(horizontal = 4.dp),
                decorationBox = { innerTextField ->
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        if (dayText.isEmpty()) {
                            QuietLedgerText(
                                "15",
                                token = TypeTokens.captionStrong,
                                color = colors.labelTertiary.copy(alpha = 0.65f),
                                modifier = Modifier.tabularNumbers(),
                            )
                        }
                        innerTextField()
                    }
                },
            )
        }
        QuietLedgerText(
            "日",
            token = TypeTokens.footnote,
            color = colors.labelSecondary,
            tabular = false,
            modifier = Modifier.padding(start = 2.dp),
        )
        val confirmInteraction = remember { MutableInteractionSource() }
        Box(
            Modifier
                .size(Dimens.touchTargetMin)
                .clickable(
                    interactionSource = confirmInteraction,
                    indication = null,
                    role = Role.Button,
                    onClick = onJump,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(26.dp)
                    .pressScale(confirmInteraction)
                    .clip(CircleShape)
                    .background(QuietLedgerTheme.accentFill),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = "按日跳转",
                    tint = Color.White,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}


@Composable
private fun FlattenedDayTransactionRow(
    row: LedgerRowModel,
    isFirst: Boolean,
    isLast: Boolean,
    selectionMode: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
) {
    val isDark = QuietLedgerTheme.isDark
    val colors = QuietLedgerTheme.colors
    val r = Dimens.radiusCard
    val shape = when {
        isFirst && isLast -> RoundedCornerShape(r)
        isFirst -> RoundedCornerShape(topStart = r, topEnd = r)
        isLast -> RoundedCornerShape(bottomStart = r, bottomEnd = r)
        else -> RectangleShape
    }
    val borderColor = if (isDark) {
        Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK)
    } else {
        Color(ColorTokens.CARD_BORDER_LIGHT)
    }
    val rowSurfaceModifier = if (isFirst && isLast) {
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.bgSecondary)
            .border(Dimens.cardBorderWidth, borderColor, shape)
    } else {
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.bgSecondary)
            .drawBehind {
                val strokePx = Dimens.cardBorderWidth.toPx()
                val half = strokePx / 2f
                val rPx = r.toPx()
                val topY = if (isFirst) half else -rPx
                val extraH = (if (isFirst) 0f else rPx) + (if (isLast) 0f else rPx)
                val rectH = size.height + extraH - (if (isFirst) half else 0f) - (if (isLast) half else 0f)
                drawRoundRect(
                    color = borderColor,
                    topLeft = Offset(half, topY),
                    size = Size(size.width - strokePx, rectH),
                    cornerRadius = CornerRadius(rPx, rPx),
                    style = Stroke(width = strokePx),
                )
            }
    }
    val rowSelected = selectionMode && selected
    val selectionTint = if (rowSelected) {
        colors.blue.copy(alpha = if (isDark) 0.11f else 0.075f)
    } else {
        null
    }
    Box(
        rowSurfaceModifier.then(
            if (selectionTint != null) Modifier.background(selectionTint) else Modifier,
        ),
    ) {
        if (rowSelected) {
            Box(Modifier.matchParentSize()) {
                Box(
                    Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 5.dp, top = 14.dp, bottom = 14.dp)
                        .width(3.dp)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(QuietLedgerTheme.accentFill),
                )
            }
        }
        TransactionRow(
            title = row.title,
            subtitle = row.subtitle,
            amountCents = row.amountCents,
            type = row.type,
            categoryId = row.categoryId,
            isIgnored = row.isIgnored,
            modifier = Modifier.fillMaxWidth(),
            horizontalPadding = Dimens.listCardPaddingX,
            showSeparator = !isFirst,
            onClick = onClick,
            onLongClick = onLongClick,
            selectionMode = selectionMode,
            selected = selected,
            aaBadgeText = row.aaBadgeText,
            aaSettled = row.aaSettled,
            excludeFromBudget = row.excludeFromBudget, monthlySpread = row.monthlySpread,
            excludeFromStats = row.excludeFromStats,
            fullyRefunded = row.fullyRefunded,
            partialRefundText = row.partialRefundText,
        )
    }
}

@Composable private fun DayGroup(
    group: DayGroupModel,
    onOpenTx: (Long) -> Unit,
    onLongClickTx: ((Long) -> Unit)? = null,
    selectionMode: Boolean = false,
    selectedIds: Set<Long> = emptySet(),
) {
    DayHeaderRow(dateLabel = group.dateLabel, spendCents = group.spendCents)
    group.rows.forEachIndexed { index, row ->
        FlattenedDayTransactionRow(
            row = row,
            isFirst = index == 0,
            isLast = index == group.rows.lastIndex,
            selectionMode = selectionMode,
            selected = row.txId in selectedIds,
            onClick = { onOpenTx(row.txId) },
            onLongClick = onLongClickTx?.let { cb -> { cb(row.txId) } },
        )
    }
}
/** 空月份：主按钮直接打开手记表单；自动采集未开启时作为次级文字入口。 */
@Composable private fun LedgerEmptyCard(onOpenSettings: () -> Unit, onOpenManual: (() -> Unit)?) {
    val colors = QuietLedgerTheme.colors
    val active = com.quietledger.app.feature.settings.CapturePermissions.hasAnyEffective(
        androidx.compose.ui.platform.LocalContext.current,
    )
    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 34.dp, bottom = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(64.dp).clip(RoundedCornerShape(Dimens.radiusPill)).background(colors.fill),
                contentAlignment = Alignment.Center) {
                LedgerGlyph(GlyphKind.SCAN, colors.labelTertiary, Modifier.size(28.dp))
            }
            Spacer(Modifier.height(14.dp))
            QuietLedgerText("这个月还没有账单", token = TypeTokens.amount, color = colors.label)
            Spacer(Modifier.height(5.dp))
            QuietLedgerText(
                if (active) "新账单会自动汇总到这里" else "记下第一笔，或开启自动采集",
                token = TypeTokens.footnote, color = colors.labelSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(16.dp))
            if (onOpenManual != null) {
                Box(Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    .clip(RoundedCornerShape(Dimens.radiusCard)).background(QuietLedgerTheme.accentFill)
                    .clickable(role = Role.Button, onClick = onOpenManual), contentAlignment = Alignment.Center) {
                    QuietLedgerText("记一笔", token = TypeTokens.buttonLarge, color = Color.White, tabular = false)
                }
                Spacer(Modifier.height(if (active) 14.dp else 4.dp))
            }
            if (active) {
                AutoCaptureActivePill()
            } else {
                Box(Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(Dimens.radiusCard))
                    .clickable(role = Role.Button, onClick = onOpenSettings), contentAlignment = Alignment.Center) {
                    QuietLedgerText("去开启自动采集", token = TypeTokens.buttonLarge, color = colors.blue, tabular = false)
                }
            }
        }
    }
}


/** 账单四个分页共用一个滑块：灰色轨道 + 浮起的选中段，用底色与字重区分，不占用操作蓝。 */
@Composable
private fun LedgerModeSwitch(
    activeTab: LedgerSubTab,
    sliderPosition: State<Float>,
    onSelectTab: (LedgerSubTab) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val trackColor = if (isDark) colors.bgSecondary else colors.fillStrong
    val thumbColor = if (isDark) colors.fillStrong else colors.bgSecondary
    val tabs = LedgerSubTab.entries
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(trackColor)
            .padding(3.dp),
    ) {
        val tabWidth = maxWidth / tabs.size
        Box(
            Modifier.offset { IntOffset((tabWidth * sliderPosition.value).roundToPx(), 0) }
                .width(tabWidth)
                .fillMaxHeight()
                .clip(RoundedCornerShape(11.dp))
                .background(thumbColor),
        )
        Row(Modifier.fillMaxSize()) {
            tabs.forEach { tab ->
                val selected = activeTab == tab
                Box(
                    Modifier.weight(1f).fillMaxHeight()
                        .selectable(selected = selected, role = Role.Tab, indication = null,
                            interactionSource = remember { MutableInteractionSource() }) { onSelectTab(tab) },
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText(
                        tab.label,
                        token = TypeTokens.footnote.copy(weight = if (selected) 650 else 550),
                        color = if (selected) colors.label else colors.labelSecondary,
                        tabular = false,
                    )
                }
            }
        }
    }
}


private val SAVINGS_ROW_TIME_SAME_YEAR_FMT = DateTimeFormatter.ofPattern("MM/dd HH:mm", Locale.CHINA)
private val SAVINGS_ROW_TIME_FULL_FMT = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.CHINA)

@Composable
private fun SavingsOverviewCard(
    balanceCents: Long,
    recordCount: Int,
    onOpenTransferSheet: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors

    Row(
        Modifier.fillMaxWidth()
            .quietLedgerCard(QuietLedgerTheme.isDark)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            QuietLedgerText("当前存款基金", token = TypeTokens.labelSmall, color = colors.labelSecondary, tabular = false)
            QuietLedgerText(
                Money.formatYuan(balanceCents),
                token = TypeTokens.largeTitle,
                color = if (balanceCents < 0L) colors.red else colors.label,
                modifier = Modifier.tabularNumbers(),
            )
            QuietLedgerText(
                "共 $recordCount 笔手动记录 · 不计入总净资产",
                token = TypeTokens.caption2,
                color = colors.labelSecondary,
                tabular = false,
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val interaction = remember { MutableInteractionSource() }
            Box(
                Modifier.heightIn(min = Dimens.touchTargetMin)
                    .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onOpenTransferSheet),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.heightIn(min = 38.dp)
                        .pressScale(interaction)
                        .clip(RoundedCornerShape(999.dp))
                        .background(QuietLedgerTheme.accentFill)
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText(
                        "转入 / 转出",
                        token = TypeTokens.footnote.copy(weight = 650),
                        color = colors.white,
                        tabular = false,
                    )
                }
            }
        }
    }
}


@Composable
private fun SavingsEmptyCard(onOpenTransferSheet: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            QuietLedgerText("暂无存款记录", token = TypeTokens.amount, color = colors.label, tabular = false)
            QuietLedgerText(
                "点击上方「转入 / 转出」记录手动存入、取出或余额校准",
                token = TypeTokens.footnote,
                color = colors.labelSecondary,
                tabular = false,
            )
            Spacer(Modifier.height(4.dp))
            Box(
                Modifier.heightIn(min = Dimens.touchTargetMin)
                    .clip(RoundedCornerShape(14.dp))
                    .background(QuietLedgerTheme.accentFill)
                    .clickable(role = Role.Button, onClick = onOpenTransferSheet)
                    .padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center,
            ) {
                QuietLedgerText("立即记一笔", token = TypeTokens.button, color = colors.white, tabular = false)
            }
        }
    }
}


@Composable
private fun SwipeableSavingsRecordRow(
    record: SavingsFundRecord,
    isOpened: Boolean,
    onDraggingOpen: () -> Unit,
    onOpenChanged: (Boolean) -> Unit,
    onRequestDelete: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }
    val snapSpring = remember { spring<Float>(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium) }

    val maxDragPx = with(density) { 92.dp.toPx() }
    val rowShiftPx = with(density) { 84.dp.toPx() }
    val pillSlidePx = with(density) { 92.dp.toPx() }

    LaunchedEffect(isOpened) {
        if (!isOpened && progress.value > 0f) {
            progress.animateTo(0f, snapSpring)
        }
    }

    val p = progress.value
    val expandedState = p > 0.55f
    val targetBg = when {
        isDark -> colors.bgSecondary
        expandedState -> colors.fill
        else -> colors.bgSecondary
    }
    val targetBorder = when {
        expandedState -> Color(0x2ED1433A)
        isDark -> Color.White.copy(alpha = 0.08f)
        else -> Color(0x1415241E)
    }
    val animatedBg by animateColorAsState(targetValue = targetBg, label = "savings_row_bg")
    val animatedBorder by animateColorAsState(targetValue = targetBorder, label = "savings_row_border")

    val inkPrimary = colors.label
    val inkMuted = colors.labelSecondary
    val positiveInk = colors.green
    val coralRed = if (isDark) colors.red else Color(0xFFC84B31)
    val handleColor = if (isDark) colors.separator else Color(0x2415241E)
    val pillBg = if (isDark) colors.red.copy(alpha = 0.16f) else Color(0xFFFCECEB)
    val pillBorder = if (isDark) colors.red.copy(alpha = 0.30f) else Color(0x3DD1433A)
    val pillFg = if (isDark) colors.red else Color(0xFFD1433A)

    val isCalibration = record.note.contains("校准")
    val iconTileBg = when {
        isCalibration -> colors.fill
        record.deltaCents >= 0L -> positiveInk.copy(alpha = if (isDark) 0.18f else 0.10f)
        else -> if (isDark) coralRed.copy(alpha = 0.18f) else Color(0xFFFBECE8)
    }
    val iconGlyphColor = when {
        isCalibration -> colors.labelSecondary
        record.deltaCents >= 0L -> positiveInk
        else -> coralRed
    }

    val timeLabel = remember(record.occurredAt) {
        val zdt = Instant.ofEpochMilli(record.occurredAt).atZone(LedgerZone.current)
        val currentYear = YearMonth.now(LedgerZone.current).year
        if (zdt.year == currentYear) {
            SAVINGS_ROW_TIME_SAME_YEAR_FMT.format(zdt)
        } else {
            SAVINGS_ROW_TIME_FULL_FMT.format(zdt)
        }
    }
    val deltaPrefix = if (record.deltaCents >= 0L) "+" else "-"
    val deltaText = "$deltaPrefix${Money.formatYuan(abs(record.deltaCents))}"
    val deltaColor = if (record.deltaCents >= 0L) positiveInk else coralRed
    val titleText = record.note.ifBlank { if (record.deltaCents >= 0L) "手动转入" else "手动转出" }

    Box(
        Modifier.fillMaxWidth()
            .heightIn(min = Dimens.touchTargetMin)
            .heightIn(min = 72.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(animatedBg)
            .border(1.dp, animatedBorder, RoundedCornerShape(16.dp))
            .pointerInput(record.id) {
                detectHorizontalDragGestures(
                    onHorizontalDrag = { change, dragAmount ->
                        if (dragAmount < 0f || progress.value > 0f) {
                            change.consume()
                            val next = (progress.value - dragAmount / maxDragPx).coerceIn(0f, 1f)
                            if (next > 0.02f) onDraggingOpen()
                            scope.launch { progress.snapTo(next) }
                        }
                    },
                    onDragEnd = {
                        val open = progress.value >= 0.38f
                        onOpenChanged(open)
                        scope.launch { progress.animateTo(if (open) 1f else 0f, snapSpring) }
                    },
                    onDragCancel = {
                        val open = progress.value >= 0.38f
                        onOpenChanged(open)
                        scope.launch { progress.animateTo(if (open) 1f else 0f, snapSpring) }
                    },
                )
            }
            .clickable(enabled = p > 0.08f, role = Role.Button) {
                onOpenChanged(false)
                scope.launch { progress.animateTo(0f, snapSpring) }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            Modifier.fillMaxWidth()
                .offset { IntOffset(-(p * rowShiftPx).roundToInt(), 0) }
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(40.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(iconTileBg),
                contentAlignment = Alignment.Center,
            ) {
                if (isCalibration) {
                    LedgerGlyph(GlyphKind.EDIT, iconGlyphColor, Modifier.size(18.dp))
                } else {
                    SavingsFlowArrowGlyph(
                        isDeposit = record.deltaCents >= 0L,
                        color = iconGlyphColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                QuietLedgerText(
                    titleText,
                    token = TypeTokens.subheadline.copy(sizeSp = 15, weight = 650),
                    color = inkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    tabular = false,
                )
                QuietLedgerText(
                    "$timeLabel · 余额 ${Money.formatYuan(record.balanceAfterCents)}",
                    token = TypeTokens.caption2.copy(sizeSp = 12),
                    color = inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.tabularNumbers(),
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.graphicsLayer {
                    alpha = (1f - p * 1.45f).coerceIn(0f, 1f)
                },
            ) {
                QuietLedgerText(
                    deltaText,
                    token = TypeTokens.amount.copy(sizeSp = 16, weight = 700),
                    color = deltaColor,
                    modifier = Modifier.tabularNumbers(),
                )
                Box(
                    Modifier.width(3.dp).height(18.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(handleColor),
                )
            }
        }

        if (p >= 0.08f) {
            val delInteraction = remember { MutableInteractionSource() }
            Box(
                Modifier.align(Alignment.CenterEnd)
                    .padding(end = 10.dp)
                    .sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
                    .graphicsLayer {
                        alpha = ((p - 0.08f) / 0.6f).coerceIn(0f, 1f)
                        translationX = (1f - p) * pillSlidePx
                        val scale = 0.88f + 0.12f * p
                        scaleX = scale
                        scaleY = scale
                    }
                    .semantics { contentDescription = "删除记录 ${record.note}" }
                    .clickable(
                        interactionSource = delInteraction,
                        indication = null,
                        enabled = p > 0.55f,
                        role = Role.Button,
                        onClick = onRequestDelete,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier.height(36.dp)
                        .pressScale(delInteraction)
                        .clip(RoundedCornerShape(999.dp))
                        .background(pillBg)
                        .border(1.dp, pillBorder, RoundedCornerShape(999.dp))
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    LedgerGlyph(GlyphKind.TRASH, pillFg, Modifier.size(14.dp))
                    BasicText(
                        text = "删除",
                        style = TypeTokens.footnote.style.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = pillFg,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}


@Composable
private fun SavingsFlowArrowGlyph(
    isDeposit: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.9.dp.toPx()
        val cx = w * 0.5f
        if (isDeposit) {
            // 存入：向上箭头
            drawLine(color, Offset(cx, h * 0.80f), Offset(cx, h * 0.22f), strokeWidth = sw, cap = StrokeCap.Round)
            drawLine(color, Offset(cx - w * 0.24f, h * 0.44f), Offset(cx, h * 0.20f), strokeWidth = sw, cap = StrokeCap.Round)
            drawLine(color, Offset(cx + w * 0.24f, h * 0.44f), Offset(cx, h * 0.20f), strokeWidth = sw, cap = StrokeCap.Round)
        } else {
            // 取出：向下箭头
            drawLine(color, Offset(cx, h * 0.20f), Offset(cx, h * 0.78f), strokeWidth = sw, cap = StrokeCap.Round)
            drawLine(color, Offset(cx - w * 0.24f, h * 0.56f), Offset(cx, h * 0.80f), strokeWidth = sw, cap = StrokeCap.Round)
            drawLine(color, Offset(cx + w * 0.24f, h * 0.56f), Offset(cx, h * 0.80f), strokeWidth = sw, cap = StrokeCap.Round)
        }
    }
}

/** 本月分类支出占比卡（全部有效分类）：支持右上角切换净支出/总支出与点击展开高频商户。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryBreakdownCard(
    items: List<CategorySpendModel>,
    mode: CategoryExpenseMode,
    totalCents: Long,
    onModeChange: (CategoryExpenseMode) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val onGreenFg = colors.white
    val isTotalMode = mode == CategoryExpenseMode.TOTAL
    var expandedId by remember(mode) { mutableStateOf<String?>(null) }
    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    QuietLedgerText(
                        if (isTotalMode) "本月分类总支出" else "本月分类净支出",
                        token = TypeTokens.captionStrong,
                        color = colors.labelSecondary,
                        tabular = false,
                    )
                    QuietLedgerText(
                        if (isTotalMode) "含非本月支出与 AA，已扣退款" else "已扣退款、AA 与非本月支出",
                        token = TypeTokens.caption2.copy(weight = 400),
                        color = colors.labelTertiary,
                        tabular = false,
                    )
                }
                Row(
                    Modifier
                        .drawBehind {
                            val trackH = 32.dp.toPx()
                            val top = (size.height - trackH) / 2f
                            drawRoundRect(
                                color = colors.fill,
                                topLeft = Offset(0f, top),
                                size = Size(size.width, trackH),
                                cornerRadius = CornerRadius(10.dp.toPx(), 10.dp.toPx()),
                            )
                        }
                        .padding(horizontal = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CategoryExpenseMode.entries.forEach { option ->
                        val active = option == mode
                        Box(
                            Modifier
                                .heightIn(min = Dimens.touchTargetMin)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    role = Role.Button,
                                ) { onModeChange(option) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .heightIn(min = 28.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (active) QuietLedgerTheme.accentFill else Color.Transparent)
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText(
                                    option.label,
                                    token = TypeTokens.labelSmall.copy(weight = if (active) 700 else 550),
                                    color = if (active) onGreenFg else colors.labelSecondary,
                                    tabular = false,
                                )
                            }
                        }
                    }
                }
            }
            FlowRow(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.fill)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                QuietLedgerText(
                    if (isTotalMode) "本月总支出合计" else "本月净支出合计",
                    token = TypeTokens.footnote,
                    color = colors.labelSecondary,
                    tabular = false,
                )
                QuietLedgerText(
                    "¥${Money.format(totalCents)}",
                    token = TypeTokens.footnote.copy(weight = 700),
                    color = colors.label,
                    modifier = Modifier.tabularNumbers(),
                )
            }
            if (items.isEmpty()) {
                QuietLedgerText(
                    if (isTotalMode) "本月暂无支出记录" else "本月暂无有效净支出",
                    token = TypeTokens.footnote,
                    color = colors.labelTertiary,
                    tabular = false,
                )
            } else {
                items.forEach { item ->
                    val style = LedgerVisuals.ofCategory(item.categoryId)
                    val dotColor = LedgerVisuals.foreground(style.tint)
                    val targetFrac = (item.percent / 100f).coerceIn(0.03f, 1f)
                    val animatedFrac by animateFloatAsState(
                        targetValue = targetFrac,
                        animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
                        label = "cat_bar_${item.categoryId}",
                    )
                    val expanded = expandedId == item.categoryId
                    Column(
                        Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { expandedId = if (expanded) null else item.categoryId }
                            .padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                                Spacer(Modifier.width(8.dp))
                                QuietLedgerText(item.categoryName, token = TypeTokens.subheadline, color = colors.label,
                                    tabular = false, modifier = Modifier.padding(end = 6.dp))
                            }
                            QuietLedgerText(
                                "¥${Money.format(item.amountCents)} · ${"%.1f".format(item.percent)}%",
                                token = TypeTokens.footnote.copy(weight = 600),
                                color = colors.labelSecondary,
                                modifier = Modifier.tabularNumbers(),
                            )
                        }
                        Box(Modifier.fillMaxWidth().height(6.dp).clip(Dimens.pillShape).background(colors.fill)) {
                            Box(Modifier.fillMaxWidth(animatedFrac).fillMaxHeight().clip(Dimens.pillShape).background(dotColor))
                        }
                        AnimatedVisibility(visible = expanded) {
                            Box(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                    .background(colors.fill).padding(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                QuietLedgerText(
                                    "共 ${item.txCount} 笔 · 最高频商户：${item.topMerchant}",
                                    token = TypeTokens.caption2,
                                    color = colors.labelSecondary,
                                    tabular = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}


@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChartRangeHeader(
    title: String,
    range: MonthRange,
    isDefaultRange: Boolean,
    onOpenRangePicker: (() -> Unit)?,
    onResetRange: (() -> Unit)?,
) {
    val colors = QuietLedgerTheme.colors
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        QuietLedgerText(
            title,
            token = TypeTokens.captionStrong,
            color = colors.labelSecondary,
            tabular = false,
            modifier = Modifier.align(Alignment.CenterVertically).padding(end = 4.dp),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            if (!isDefaultRange && onResetRange != null) {
                val resetInteraction = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
                        .clickable(
                            interactionSource = resetInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = onResetRange,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .pressScale(resetInteraction)
                            .clip(Dimens.pillShape)
                            .background(colors.blue.copy(alpha = 0.12f))
                            .padding(horizontal = 9.dp, vertical = 5.dp),
                    ) {
                        QuietLedgerText(
                            "近6月",
                            token = TypeTokens.caption2.copy(weight = 650),
                            color = colors.blue,
                            tabular = false,
                        )
                    }
                }
            }
            val rangeInteraction = remember { MutableInteractionSource() }
            Box(
                Modifier
                    .sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
                    .clickable(
                        interactionSource = rangeInteraction,
                        indication = null,
                        enabled = onOpenRangePicker != null,
                        role = Role.Button,
                        onClick = { onOpenRangePicker?.invoke() },
                    ),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Row(
                    Modifier
                        .pressScale(rangeInteraction)
                        .clip(Dimens.pillShape)
                        .background(colors.fill)
                        .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    QuietLedgerText(
                        range.formatShort(),
                        token = TypeTokens.caption2.copy(weight = 600),
                        color = colors.labelSecondary,
                        modifier = Modifier.tabularNumbers(),
                    )
                    if (onOpenRangePicker != null) {
                        Icon(
                            imageVector = Icons.Filled.KeyboardArrowDown,
                            contentDescription = "选择起止年月",
                            tint = colors.labelSecondary,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }
        }
    }
}


/** 月度收入/支出趋势卡。每个月保留一组收入与支出柱，空月份显示为零，点击后查看本月汇总。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MonthlyCashflowCard(
    bars: List<MonthlyCashflowModel>,
    currentMonthKey: String,
    range: MonthRange,
    isDefaultRange: Boolean,
    onOpenRangePicker: (() -> Unit)?,
    onResetRange: (() -> Unit)?,
) {
    val colors = QuietLedgerTheme.colors
    val incomeColor = colors.green
    val expenseColor = colors.blue
    var selectedKey by remember(bars, currentMonthKey) {
        mutableStateOf(
            bars.lastOrNull { it.monthKey == currentMonthKey }?.monthKey
                ?: bars.lastOrNull()?.monthKey.orEmpty(),
        )
    }
    val selectedBar = bars.firstOrNull { it.monthKey == selectedKey } ?: bars.lastOrNull()
    val maxValue = (bars.maxOfOrNull { maxOf(it.incomeCents, it.expenseCents) } ?: 0L).coerceAtLeast(1L)
    val totalIncome = bars.sumOf { it.incomeCents }
    val totalExpense = bars.sumOf { it.expenseCents }
    val barWidth = when (bars.size) {
        1 -> 42.dp
        2 -> 36.dp
        3 -> 30.dp
        else -> 22.dp
    }
    val title = if (isDefaultRange) "近 6 个月收支趋势" else "月度收支趋势"

    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ChartRangeHeader(
                title = title,
                range = range,
                isDefaultRange = isDefaultRange,
                onOpenRangePicker = onOpenRangePicker,
                onResetRange = onResetRange,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CashflowLegendDot(color = incomeColor, label = "净收入")
                CashflowLegendDot(color = expenseColor, label = "净支出")
                QuietLedgerText(
                    "转账不计入",
                    token = TypeTokens.caption2,
                    color = colors.labelTertiary,
                    tabular = false,
                )
            }
            if (bars.isEmpty()) {
                QuietLedgerText("暂无区间数据", token = TypeTokens.footnote, color = colors.labelTertiary)
            } else {
                Row(
                    Modifier.fillMaxWidth().height(144.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    bars.forEach { bar ->
                        val isSelected = bar.monthKey == selectedBar?.monthKey
                        fun fraction(cents: Long) = if (cents <= 0L) 0f else (cents.toFloat() / maxValue).coerceIn(0.035f, 1f)
                        val incomeFraction = fraction(bar.incomeCents)
                        val expenseFraction = fraction(bar.expenseCents)
                        val incomeHeight by animateFloatAsState(
                            targetValue = incomeFraction,
                            animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
                            label = "income_bar_${bar.monthKey}",
                        )
                        val expenseHeight by animateFloatAsState(
                            targetValue = expenseFraction,
                            animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
                            label = "expense_bar_${bar.monthKey}",
                        )
                        val interaction = remember { MutableInteractionSource() }
                        Column(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .heightIn(min = Dimens.touchTargetMin)
                                .semantics {
                                    contentDescription = "${bar.monthKey} 净收入 ${Money.format(bar.incomeCents)}，净支出 ${Money.format(bar.expenseCents)}"
                                }
                                .clickable(
                                    interactionSource = interaction,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = { selectedKey = bar.monthKey },
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom,
                        ) {
                            Row(
                                Modifier.weight(1f).fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.Bottom,
                            ) {
                                Box(
                                    Modifier
                                        .width(barWidth / 2)
                                        .fillMaxHeight(incomeHeight)
                                        .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp))
                                        .background(if (isSelected) incomeColor else incomeColor.copy(alpha = 0.28f)),
                                )
                                Spacer(Modifier.width(2.dp))
                                Box(
                                    Modifier
                                        .width(barWidth / 2)
                                        .fillMaxHeight(expenseHeight)
                                        .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp))
                                        .background(if (isSelected) expenseColor else expenseColor.copy(alpha = 0.28f)),
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            QuietLedgerText(
                                bar.monthKey.takeLast(2).trimStart('0'),
                                token = TypeTokens.caption2.copy(weight = if (isSelected) 700 else 500),
                                color = if (isSelected) colors.label else colors.labelSecondary,
                                tabular = false,
                                maxLines = 1,
                            )
                        }
                    }
                }
                selectedBar?.let { bar ->
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(colors.fill)
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val netSign = if (bar.netCents >= 0L) "+" else "−"
                        QuietLedgerText(
                            "${bar.monthKey}  净结余 $netSign¥${Money.format(abs(bar.netCents))}",
                            token = TypeTokens.footnote.copy(weight = 650),
                            color = if (bar.netCents >= 0L) incomeColor else colors.red,
                            modifier = Modifier.tabularNumbers(),
                        )
                        QuietLedgerText(
                            "净收入 ¥${Money.format(bar.incomeCents)} · 净支出 ¥${Money.format(bar.expenseCents)}",
                            token = TypeTokens.footnote,
                            color = colors.label,
                            modifier = Modifier.tabularNumbers(),
                        )
                        if (bars.size > 1) {
                            QuietLedgerText(
                                "区间合计  净收入 ¥${Money.format(totalIncome)} · 净支出 ¥${Money.format(totalExpense)}",
                                token = TypeTokens.caption2,
                                color = colors.labelSecondary,
                                modifier = Modifier.tabularNumbers(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CashflowLegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        QuietLedgerText(label, token = TypeTokens.caption2, color = QuietLedgerTheme.colors.labelSecondary, tabular = false)
    }
}


/** 月度净支出柱状图卡（1–6 个月自适应，支持独立起止年月筛选）。 */
@Composable
private fun MonthlyExpenseBarCard(
    bars: List<MonthlyExpenseBarModel>,
    currentMonthKey: String,
    range: MonthRange,
    isDefaultRange: Boolean,
    onOpenRangePicker: (() -> Unit)?,
    onResetRange: (() -> Unit)?,
) {
    val colors = QuietLedgerTheme.colors
    var selectedKey by remember(bars, currentMonthKey) {
        mutableStateOf(
            bars.lastOrNull { it.monthKey == currentMonthKey }?.monthKey
                ?: bars.lastOrNull()?.monthKey.orEmpty(),
        )
    }
    val maxVal = (bars.maxOfOrNull { it.netExpenseCents } ?: 0L).coerceAtLeast(1L)
    val selectedBar = bars.firstOrNull { it.monthKey == selectedKey } ?: bars.lastOrNull()
    val avgCents = if (bars.isNotEmpty()) bars.sumOf { it.netExpenseCents } / bars.size else 0L
    val barWidth = when (bars.size) {
        1 -> 38.dp
        2 -> 34.dp
        3 -> 30.dp
        else -> 24.dp
    }
    val title = if (isDefaultRange) "近 6 个月净支出对比" else "月度净支出对比"

    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ChartRangeHeader(
                title = title,
                range = range,
                isDefaultRange = isDefaultRange,
                onOpenRangePicker = onOpenRangePicker,
                onResetRange = onResetRange,
            )
            if (bars.isEmpty()) {
                QuietLedgerText("暂无区间数据", token = TypeTokens.footnote, color = colors.labelTertiary)
            } else {
                Row(
                    Modifier.fillMaxWidth().height(126.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    bars.forEach { bar ->
                        val isSelected = bar.monthKey == selectedBar?.monthKey
                        val targetFrac = if (bar.netExpenseCents <= 0L) 0.03f
                        else (bar.netExpenseCents.toFloat() / maxVal.toFloat()).coerceIn(0.08f, 1f)
                        val animatedFrac by animateFloatAsState(
                            targetValue = targetFrac,
                            animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
                            label = "exp_bar_${bar.monthKey}",
                        )
                        val barColor = if (isSelected) colors.blue else colors.blue.copy(alpha = 0.24f)
                        val interaction = remember { MutableInteractionSource() }
                        Column(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .heightIn(min = Dimens.touchTargetMin)
                                .clickable(
                                    interactionSource = interaction,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = { selectedKey = bar.monthKey },
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom,
                        ) {
                            if (isSelected && bar.netExpenseCents > 0L) {
                                QuietLedgerText(
                                    formatCompactMoney(bar.netExpenseCents),
                                    token = TypeTokens.caption2.copy(sizeSp = 10, weight = 700),
                                    color = colors.blue,
                                    modifier = Modifier.padding(bottom = 3.dp).tabularNumbers(),
                                )
                            } else {
                                Spacer(Modifier.height(16.dp))
                            }
                            Box(
                                Modifier.weight(1f).fillMaxWidth(),
                                contentAlignment = Alignment.BottomCenter,
                            ) {
                                Box(
                                    Modifier
                                        .width(barWidth)
                                        .fillMaxHeight(animatedFrac)
                                        .pressScale(interaction)
                                        .clip(RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp))
                                        .background(barColor),
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            QuietLedgerText(
                                bar.label,
                                token = TypeTokens.caption2.copy(
                                    weight = if (isSelected) 700 else 500,
                                ),
                                color = if (isSelected) colors.label else colors.labelSecondary,
                                tabular = false,
                            )
                        }
                    }
                }
                if (selectedBar != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.fill)
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            QuietLedgerText(
                                "${selectedBar.label} 净支出 ¥${Money.format(selectedBar.netExpenseCents)}",
                                token = TypeTokens.footnote.copy(weight = 650),
                                color = colors.label,
                                modifier = Modifier.tabularNumbers(),
                            )
                            val mom = selectedBar.momChangePercent
                            val momText = if (mom == null) "环比 暂无对比" else {
                                val sign = if (mom >= 0f) "+" else ""
                                "环比 $sign${"%.1f".format(mom)}%"
                            }
                            QuietLedgerText(
                                momText,
                                token = TypeTokens.caption2,
                                color = colors.labelSecondary,
                                modifier = Modifier.tabularNumbers(),
                            )
                        }
                        QuietLedgerText(
                            "区间月均 ¥${Money.format(avgCents)}",
                            token = TypeTokens.caption2.copy(weight = 600),
                            color = colors.labelSecondary,
                            modifier = Modifier.tabularNumbers(),
                        )
                    }
                }
            }
        }
    }
}


/** 双向月度存款统计柱状图（中心 0 基准线：正增长松墨绿向上，负净取出珊瑚红向下）。 */
@Composable
private fun MonthlySavingsBarCard(
    bars: List<MonthlySavingsBarModel>,
    range: MonthRange,
    isDefaultRange: Boolean,
    onOpenRangePicker: (() -> Unit)?,
    onResetRange: (() -> Unit)?,
) {
    val colors = QuietLedgerTheme.colors
    val coralRed = Color(0xFFC84B31)
    var selectedKey by remember(bars) {
        mutableStateOf(
            bars.lastOrNull { it.isCurrent }?.monthKey
                ?: bars.lastOrNull()?.monthKey.orEmpty(),
        )
    }
    val selectedBar = bars.firstOrNull { it.monthKey == selectedKey } ?: bars.lastOrNull()
    val maxAbs = (bars.maxOfOrNull { abs(it.netDeltaCents) } ?: 0L).coerceAtLeast(1L)
    val intervalTotal = bars.sumOf { it.netDeltaCents }
    val barWidth = when (bars.size) {
        1 -> 38.dp
        2 -> 34.dp
        3 -> 30.dp
        else -> 24.dp
    }
    val halfPlotHeight = 56.dp

    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ChartRangeHeader(
                title = "月度存款统计",
                range = range,
                isDefaultRange = isDefaultRange,
                onOpenRangePicker = onOpenRangePicker,
                onResetRange = onResetRange,
            )
            if (bars.isEmpty()) {
                QuietLedgerText("暂无区间数据", token = TypeTokens.footnote, color = colors.labelTertiary)
            } else {
                Box(Modifier.fillMaxWidth().height(halfPlotHeight * 2 + 28.dp)) {
                    // 中心 0 虚线基准线
                    val axisColor = colors.labelTertiary.copy(alpha = 0.55f)
                    Canvas(
                        Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                            .align(Alignment.TopStart)
                            .offset(y = halfPlotHeight),
                    ) {
                        drawLine(
                            color = axisColor,
                            start = Offset(0f, size.height / 2f),
                            end = Offset(size.width, size.height / 2f),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 7f), 0f),
                        )
                    }
                    QuietLedgerText(
                        "0",
                        token = TypeTokens.caption2.copy(sizeSp = 10, weight = 600),
                        color = colors.labelTertiary,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset(y = halfPlotHeight - 13.dp)
                            .tabularNumbers(),
                    )
                    Row(
                        Modifier.fillMaxSize().padding(start = 10.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.Top,
                    ) {
                        bars.forEach { bar ->
                            val isSelected = bar.monthKey == selectedBar?.monthKey
                            val rawFrac = if (bar.netDeltaCents == 0L) 0f
                            else (abs(bar.netDeltaCents).toFloat() / maxAbs.toFloat()).coerceIn(0.10f, 1f)
                            val animFrac by animateFloatAsState(
                                targetValue = rawFrac,
                                animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
                                label = "sav_bar_${bar.monthKey}",
                            )
                            val isPos = bar.netDeltaCents > 0L
                            val isNeg = bar.netDeltaCents < 0L
                            val barColor = when {
                                isPos && isSelected -> colors.green
                                isPos -> colors.green.copy(alpha = 0.28f)
                                isNeg && isSelected -> coralRed
                                isNeg -> coralRed.copy(alpha = 0.30f)
                                else -> colors.labelTertiary.copy(alpha = 0.35f)
                            }
                            val interaction = remember { MutableInteractionSource() }
                            Column(
                                Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .heightIn(min = Dimens.touchTargetMin)
                                    .clickable(
                                        interactionSource = interaction,
                                        indication = null,
                                        role = Role.Button,
                                        onClick = { selectedKey = bar.monthKey },
                                    ),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                // 上半区：>= 0 向上生长
                                Box(
                                    Modifier.fillMaxWidth().height(halfPlotHeight),
                                    contentAlignment = Alignment.BottomCenter,
                                ) {
                                    if (isPos) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            if (isSelected) {
                                                QuietLedgerText(
                                                    "+${formatCompactMoney(bar.netDeltaCents)}",
                                                    token = TypeTokens.caption2.copy(sizeSp = 10, weight = 700),
                                                    color = colors.green,
                                                    modifier = Modifier.padding(bottom = 2.dp).tabularNumbers(),
                                                )
                                            }
                                            Box(
                                                Modifier
                                                    .width(barWidth)
                                                    .height((halfPlotHeight - 16.dp) * animFrac)
                                                    .pressScale(interaction)
                                                    .clip(RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp))
                                                    .background(barColor),
                                            )
                                        }
                                    } else if (bar.netDeltaCents == 0L) {
                                        Box(
                                            Modifier
                                                .width(barWidth)
                                                .height(2.dp)
                                                .clip(Dimens.pillShape)
                                                .background(barColor),
                                        )
                                    }
                                }
                                // 下半区：< 0 向下生长
                                Box(
                                    Modifier.fillMaxWidth().height(halfPlotHeight),
                                    contentAlignment = Alignment.TopCenter,
                                ) {
                                    if (isNeg) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            Box(
                                                Modifier
                                                    .width(barWidth)
                                                    .height((halfPlotHeight - 16.dp) * animFrac)
                                                    .pressScale(interaction)
                                                    .clip(RoundedCornerShape(bottomStart = 7.dp, bottomEnd = 7.dp))
                                                    .background(barColor),
                                            )
                                            if (isSelected) {
                                                QuietLedgerText(
                                                    "-${formatCompactMoney(abs(bar.netDeltaCents))}",
                                                    token = TypeTokens.caption2.copy(sizeSp = 10, weight = 700),
                                                    color = coralRed,
                                                    modifier = Modifier.padding(top = 2.dp).tabularNumbers(),
                                                )
                                            }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                QuietLedgerText(
                                    bar.label,
                                    token = TypeTokens.caption2.copy(
                                        weight = if (isSelected) 700 else 500,
                                    ),
                                    color = if (isSelected) colors.label else colors.labelSecondary,
                                    tabular = false,
                                )
                            }
                        }
                    }
                }
                if (selectedBar != null) {
                    val selPos = selectedBar.netDeltaCents >= 0L
                    val selColor = if (selPos) colors.green else coralRed
                    val selSign = if (selPos) "+" else "-"
                    val totalSign = if (intervalTotal >= 0L) "+" else "-"
                    val totalColor = if (intervalTotal >= 0L) colors.green else coralRed
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.fill)
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QuietLedgerText(
                            "${selectedBar.label} 净变更 $selSign¥${Money.format(abs(selectedBar.netDeltaCents))}",
                            token = TypeTokens.footnote.copy(weight = 650),
                            color = selColor,
                            modifier = Modifier.tabularNumbers(),
                        )
                        QuietLedgerText(
                            "区间净计 $totalSign¥${Money.format(abs(intervalTotal))}",
                            token = TypeTokens.caption2.copy(weight = 650),
                            color = totalColor,
                            modifier = Modifier.tabularNumbers(),
                        )
                    }
                }
            }
        }
    }
}


private enum class RangeSlotFocus {
    START,
    END,
}

/** 自由起止年月选择器弹窗：支持跨年、自动调换、未来月份禁选与最多连续 6 个月校验。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MonthRangePickerSheet(
    initialRange: MonthRange,
    onConfirmRange: (MonthRange) -> Unit,
    onResetToDefault: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val currentMonth = remember { YearMonth.now(LedgerZone.current) }
    var draftStart by remember(initialRange) { mutableStateOf(initialRange.start) }
    var draftEnd by remember(initialRange) { mutableStateOf(initialRange.end) }
    var activeSlot by remember { mutableStateOf(RangeSlotFocus.START) }
    var displayYear by remember(initialRange) { mutableIntStateOf(initialRange.end.year) }

    val validation = remember(draftStart, draftEnd, currentMonth) {
        MonthRangeSpec.normalizeAndValidate(draftStart, draftEnd, maxAllowedMonth = currentMonth)
    }
    val orderedDraft = if (draftStart <= draftEnd) MonthRange(draftStart, draftEnd) else MonthRange(draftEnd, draftStart)
    val monthFormatter = remember { DateTimeFormatter.ofPattern("yyyy年MM月", Locale.CHINA) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.bgSecondary,
        contentColor = colors.label,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QuietLedgerText("选择起止月份", token = TypeTokens.sheetTitle, color = colors.label)
                val closeInteraction = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .size(Dimens.touchTargetMin)
                        .clickable(
                            interactionSource = closeInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = onDismiss,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(32.dp)
                            .pressScale(closeInteraction)
                            .clip(CircleShape)
                            .background(colors.fill),
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText("×", token = TypeTokens.subheadline, color = colors.labelSecondary)
                    }
                }
            }

            // 起止月槽位切换
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RangeSlotCard(
                    label = "开始月份",
                    valueText = draftStart.format(monthFormatter),
                    selected = activeSlot == RangeSlotFocus.START,
                    onClick = {
                        activeSlot = RangeSlotFocus.START
                        displayYear = draftStart.year
                    },
                    modifier = Modifier.weight(1f),
                )
                QuietLedgerText("->", token = TypeTokens.footnote, color = colors.labelTertiary)
                RangeSlotCard(
                    label = "结束月份",
                    valueText = draftEnd.format(monthFormatter),
                    selected = activeSlot == RangeSlotFocus.END,
                    onClick = {
                        activeSlot = RangeSlotFocus.END
                        displayYear = draftEnd.year
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            // 年份切换 + 一键回到近 6 个月
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val prevYearInteraction = remember { MutableInteractionSource() }
                    Box(
                        Modifier
                            .size(Dimens.touchTargetMin)
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = prevYearInteraction,
                                indication = null,
                                role = Role.Button,
                                onClick = { displayYear -= 1 },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.KeyboardArrowLeft,
                            contentDescription = "上一年",
                            tint = colors.labelSecondary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    QuietLedgerText(
                        "${displayYear}年",
                        token = TypeTokens.sheetTitle,
                        color = colors.label,
                        modifier = Modifier.padding(horizontal = 4.dp).tabularNumbers(),
                    )
                    val canNextYear = displayYear < currentMonth.year
                    val nextYearInteraction = remember { MutableInteractionSource() }
                    Box(
                        Modifier
                            .size(Dimens.touchTargetMin)
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = nextYearInteraction,
                                indication = null,
                                enabled = canNextYear,
                                role = Role.Button,
                                onClick = { if (canNextYear) displayYear += 1 },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.KeyboardArrowRight,
                            contentDescription = "下一年",
                            tint = if (canNextYear) colors.labelSecondary else colors.labelTertiary.copy(alpha = 0.4f),
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                val resetInteraction = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .heightIn(min = Dimens.touchTargetMin)
                        .clickable(
                            interactionSource = resetInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = {
                                val def = MonthRangeSpec.defaultSixMonths(currentMonth)
                                draftStart = def.start
                                draftEnd = def.end
                                displayYear = def.end.year
                                onResetToDefault()
                            },
                        ),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Row(
                        Modifier
                            .pressScale(resetInteraction)
                            .clip(Dimens.pillShape)
                            .background(colors.blue.copy(alpha = 0.12f))
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Filled.Refresh,
                            contentDescription = null,
                            tint = colors.blue,
                            modifier = Modifier.size(14.dp),
                        )
                        QuietLedgerText(
                            "一键回到近 6 个月",
                            token = TypeTokens.caption2.copy(weight = 650),
                            color = colors.blue,
                            tabular = false,
                        )
                    }
                }
            }

            // 4x3 月份网格
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (row in 0..2) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (col in 1..4) {
                            val monthNum = row * 4 + col
                            val ym = YearMonth.of(displayYear, monthNum)
                            val isFuture = ym > currentMonth
                            val isEndpoint = ym == orderedDraft.start || ym == orderedDraft.end
                            val isInRange = ym > orderedDraft.start && ym < orderedDraft.end
                            val bgColor = when {
                                isEndpoint -> QuietLedgerTheme.accentFill
                                isInRange -> colors.blue.copy(alpha = 0.14f)
                                else -> colors.fill
                            }
                            val textColor = when {
                                isFuture -> colors.labelTertiary.copy(alpha = 0.45f)
                                isEndpoint -> Color.White
                                isInRange -> colors.blue
                                else -> colors.label
                            }
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = Dimens.touchTargetMin)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(bgColor)
                                    .clickable(
                                        enabled = !isFuture,
                                        role = Role.Button,
                                        onClick = {
                                            if (activeSlot == RangeSlotFocus.START) {
                                                draftStart = ym
                                                activeSlot = RangeSlotFocus.END
                                            } else {
                                                draftEnd = ym
                                            }
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText(
                                    "${monthNum}月",
                                    token = TypeTokens.subheadline.copy(
                                        weight = if (isEndpoint) 700 else 550,
                                    ),
                                    color = textColor,
                                    modifier = Modifier.tabularNumbers(),
                                )
                            }
                        }
                    }
                }
            }

            // 校验提示条
            when (validation) {
                is MonthRangeValidation.TooLong -> {
                    QuietLedgerText(
                        "${validation.error}（当前跨度 ${validation.monthCount} 个月）",
                        token = TypeTokens.footnote.copy(weight = 600),
                        color = colors.red,
                        tabular = false,
                    )
                }
                is MonthRangeValidation.Invalid -> {
                    QuietLedgerText(
                        validation.error,
                        token = TypeTokens.footnote.copy(weight = 600),
                        color = colors.red,
                        tabular = false,
                    )
                }
                is MonthRangeValidation.Valid -> {
                    QuietLedgerText(
                        "已选 ${validation.range.formatShort()} · 共 ${validation.months.size} 个月",
                        token = TypeTokens.footnote,
                        color = colors.labelSecondary,
                        tabular = false,
                    )
                }
            }

            val canConfirm = validation is MonthRangeValidation.Valid
            val confirmInteraction = remember { MutableInteractionSource() }
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = Dimens.touchTargetMin)
                    .pressScale(confirmInteraction)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (canConfirm) QuietLedgerTheme.accentFill else colors.fill)
                    .clickable(
                        interactionSource = confirmInteraction,
                        indication = null,
                        enabled = canConfirm,
                        role = Role.Button,
                        onClick = {
                            if (validation is MonthRangeValidation.Valid) {
                                onConfirmRange(validation.range)
                            }
                        },
                    )
                    .padding(vertical = 13.dp),
                contentAlignment = Alignment.Center,
            ) {
                QuietLedgerText(
                    "确认时间范围",
                    token = TypeTokens.button,
                    color = if (canConfirm) Color.White else colors.labelTertiary,
                    tabular = false,
                )
            }
        }
    }
}


@Composable
private fun RangeSlotCard(
    label: String,
    valueText: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = QuietLedgerTheme.colors
    val borderColor = if (selected) colors.blue else colors.separator
    val bgColor = if (selected) colors.blue.copy(alpha = 0.08f) else colors.fill
    Column(
        modifier
            .heightIn(min = Dimens.touchTargetMin)
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor)
            .border(if (selected) 1.5.dp else 1.dp, borderColor, RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        QuietLedgerText(
            label,
            token = TypeTokens.caption2,
            color = if (selected) colors.blue else colors.labelSecondary,
            tabular = false,
        )
        QuietLedgerText(
            valueText,
            token = TypeTokens.subheadline.copy(weight = 650),
            color = colors.label,
            modifier = Modifier.tabularNumbers(),
        )
    }
}

private fun formatCompactMoney(cents: Long): String {
    val yuan = cents / 100.0
    return when {
        yuan >= 10000.0 -> "${"%.1f".format(yuan / 10000.0)}w"
        yuan >= 1000.0 -> "${"%.0f".format(yuan)}"
        else -> Money.format(cents)
    }
}
