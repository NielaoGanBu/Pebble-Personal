package com.quietledger.app.feature.ledger.ledger

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import androidx.core.content.edit
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.CategoryEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.ColorTokens
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TABULAR_NUMBERS_FEATURE
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.ledger.common.GlyphKind
import com.quietledger.app.feature.ledger.common.LedgerGlyph
import com.quietledger.app.feature.ledger.common.LedgerVisuals
import com.quietledger.app.feature.ledger.common.RefundFolding
import com.quietledger.app.feature.ledger.common.TransactionRow
import com.quietledger.app.feature.ledger.common.pressScale
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/** 搜索页时间范围：默认「本月」。 */
enum class SearchTimeRange(val label: String) {
    THIS_MONTH("本月"),
    LAST_MONTH("上月"),
    ALL("全部");

    fun bounds(nowMillis: Long, zone: ZoneId = LedgerZone.current): Pair<Long, Long> {
        val currentMonth = YearMonth.from(Instant.ofEpochMilli(nowMillis).atZone(zone))
        return when (this) {
            THIS_MONTH -> monthBounds(currentMonth, zone)
            LAST_MONTH -> monthBounds(currentMonth.minusMonths(1), zone)
            ALL -> 0L to Long.MAX_VALUE
        }
    }

    companion object {
        fun monthBounds(month: YearMonth, zone: ZoneId = LedgerZone.current): Pair<Long, Long> {
            val start = month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val end = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
            return start to end
        }
    }
}

/** 搜索页组合筛选条件；[customMonth] 非空时优先于左侧 3 档滑块。 */
data class LedgerSearchFilter(
    val query: String = "",
    val timeRange: SearchTimeRange = SearchTimeRange.THIS_MONTH,
    val customMonth: YearMonth? = null,
    val categoryId: String? = null,
    val accountId: Long? = null,
) {
    val normalizedQuery: String get() = query.trim()
    val isResultMode: Boolean
        get() = normalizedQuery.isNotEmpty() || categoryId != null || accountId != null

    val activeTimeLabel: String
        get() = customMonth?.let { "${it.year}年${it.monthValue}月" } ?: timeRange.label

    val compactMonthLabel: String
        get() = customMonth?.let { "${it.year % 100}年${it.monthValue}月" } ?: "按月"

    fun effectiveBounds(nowMillis: Long, zone: ZoneId = LedgerZone.current): Pair<Long, Long> =
        customMonth?.let { SearchTimeRange.monthBounds(it, zone) } ?: timeRange.bounds(nowMillis, zone)

    /** 年月抽屉选中后的智能联动：本月/上月自动归位到左侧滑块，未来月忽略，更早月进入自定义单月模式。 */
    fun resolveMonthPick(
        picked: YearMonth,
        nowMillis: Long,
        zone: ZoneId = LedgerZone.current,
    ): LedgerSearchFilter {
        val currentMonth = YearMonth.from(Instant.ofEpochMilli(nowMillis).atZone(zone))
        return when {
            picked.isAfter(currentMonth) -> this
            picked == currentMonth -> copy(timeRange = SearchTimeRange.THIS_MONTH, customMonth = null)
            picked == currentMonth.minusMonths(1) -> copy(timeRange = SearchTimeRange.LAST_MONTH, customMonth = null)
            else -> copy(customMonth = picked)
        }
    }
}

data class LedgerSearchCategoryOption(
    val id: String,
    val name: String,
    val sortOrder: Int = 0,
)

data class LedgerSearchAccountOption(
    val id: Long,
    val name: String,
    val typeName: String,
)

data class LedgerSearchCategorySummary(
    val categoryId: String,
    val categoryName: String,
    val txCount: Int,
    val expenseCents: Long,
)

data class LedgerSearchResultItem(
    val txId: Long,
    val title: String,
    val categoryId: String,
    val categoryName: String,
    val accountName: String,
    val dateTimeText: String,
    val amountCents: Long,
    val effectiveAmountCents: Long,
    val type: TxType,
    val occurredAt: Long,
    val isIgnored: Boolean = false,
    val aaBadgeText: String? = null,
    val aaSettled: Boolean = false,
    val excludeFromBudget: Boolean = false,
    val monthlySpread: Boolean = false,
    val excludeFromStats: Boolean = false,
    val fullyRefunded: Boolean = false,
    val partialRefundText: String? = null,
)

data class LedgerSearchMonthGroup(
    val monthKey: String,
    val monthLabel: String,
    val txCount: Int,
    val netExpenseCents: Long,
    val items: List<LedgerSearchResultItem>,
)

data class LedgerSearchSummary(
    val count: Int = 0,
    val netExpenseCents: Long = 0L,
    val netIncomeCents: Long = 0L,
)

data class LedgerSearchResult(
    val groups: List<LedgerSearchMonthGroup> = emptyList(),
    val summary: LedgerSearchSummary = LedgerSearchSummary(),
    val categorySummaries: List<LedgerSearchCategorySummary> = emptyList(),
)

/** 纯 Kotlin 账单搜索与统计引擎（无 Android 依赖，便于单测）。 */
object LedgerSearchEngine {
    private val DATE_TIME_FORMAT = DateTimeFormatter.ofPattern("M/d HH:mm", Locale.CHINA)

    fun search(
        transactions: List<Transaction>,
        categories: List<LedgerSearchCategoryOption>,
        accounts: List<LedgerSearchAccountOption>,
        filter: LedgerSearchFilter,
        nowMillis: Long,
        zone: ZoneId = LedgerZone.current,
        aaStatusById: Map<Long, AaStatus> = emptyMap(),
    ): LedgerSearchResult {
        val categoryNames = categories.associate { it.id to it.name }
        val accountNames = accounts.associate { it.id to it.name }
        val (fromMillis, toMillis) = filter.effectiveBounds(nowMillis, zone)

        val inRangeNonIgnored = transactions.filter { tx ->
            tx.reviewStatus != ReviewStatus.IGNORED && tx.occurredAt in fromMillis..toMillis
        }

        val categorySummaries = buildCategorySummaries(RefundFolding.visible(inRangeNonIgnored), categories)
        if (!filter.isResultMode) {
            return LedgerSearchResult(
                groups = emptyList(),
                summary = LedgerSearchSummary(),
                categorySummaries = categorySummaries,
            )
        }

        val queryLower = filter.normalizedQuery.lowercase(Locale.ROOT)
        val matched = inRangeNonIgnored
            .filter { tx ->
                matchesFilter(
                    tx = tx,
                    queryLower = queryLower,
                    categoryId = filter.categoryId,
                    accountId = filter.accountId,
                    categoryNames = categoryNames,
                    accountNames = accountNames,
                )
            }
            .sortedByDescending { it.occurredAt }

        val netExpenseCents = StatsRules.netExpenseCents(matched)
        val netIncomeCents = StatsRules.netIncomeCents(matched, zone)

        val refundedByOrigin = RefundFolding.refundedByOrigin(transactions)
        val visibleMatched = RefundFolding.visible(matched)
        val grouped = visibleMatched.groupBy { tx ->
            YearMonth.from(Instant.ofEpochMilli(tx.occurredAt).atZone(zone))
        }
            .entries
            .sortedByDescending { it.key }
            .map { (month, monthTxs) ->
                val monthExpense = StatsRules.netExpenseCents(monthTxs)
                val rows = monthTxs.map { tx ->
                    val title = tx.merchantRaw.ifBlank {
                        tx.itemTitle.ifBlank {
                            categoryNames[tx.categoryId] ?: "未命名流水"
                        }
                    }
                    val catName = categoryNames[tx.categoryId] ?: "待分类"
                    val acctName = if (tx.type == TxType.TRANSFER && tx.targetAccountId != null) {
                        val src = accountNames[tx.accountId] ?: "账户"
                        val dst = accountNames[tx.targetAccountId] ?: "账户"
                        "$src → $dst"
                    } else {
                        accountNames[tx.accountId] ?: "账户"
                    }
                    val dateText = Instant.ofEpochMilli(tx.occurredAt).atZone(zone).format(DATE_TIME_FORMAT)
                    val badges = LedgerPresenter.rowBadgesOf(tx, aaStatusById, refundedByOrigin)
                    LedgerSearchResultItem(
                        txId = tx.id,
                        title = title,
                        categoryId = tx.categoryId,
                        categoryName = catName,
                        accountName = acctName,
                        dateTimeText = dateText,
                        amountCents = tx.amountCents,
                        effectiveAmountCents = tx.effectiveAmountCents,
                        type = tx.type,
                        occurredAt = tx.occurredAt,
                        isIgnored = badges.isIgnored,
                        aaBadgeText = badges.aaBadgeText,
                        aaSettled = badges.aaSettled,
                        excludeFromBudget = badges.excludeFromBudget,
                        monthlySpread = badges.monthlySpread,
                        excludeFromStats = badges.excludeFromStats,
                        fullyRefunded = badges.fullyRefunded,
                        partialRefundText = badges.partialRefundText,
                    )
                }
                LedgerSearchMonthGroup(
                    monthKey = month.toString(),
                    monthLabel = "${month.year}年${month.monthValue}月",
                    txCount = rows.size,
                    netExpenseCents = monthExpense,
                    items = rows,
                )
            }

        return LedgerSearchResult(
            groups = grouped,
            summary = LedgerSearchSummary(
                count = visibleMatched.size,
                netExpenseCents = netExpenseCents,
                netIncomeCents = netIncomeCents,
            ),
            categorySummaries = categorySummaries,
        )
    }

    internal fun matchesFilter(
        tx: Transaction,
        queryLower: String,
        categoryId: String?,
        accountId: Long?,
        categoryNames: Map<String, String>,
        accountNames: Map<Long, String>,
    ): Boolean {
        if (categoryId != null && tx.categoryId != categoryId) return false
        if (accountId != null && tx.accountId != accountId && tx.targetAccountId != accountId) return false
        if (queryLower.isEmpty()) return true

        val catName = categoryNames[tx.categoryId].orEmpty()
        val srcAccount = accountNames[tx.accountId].orEmpty()
        val dstAccount = tx.targetAccountId?.let { accountNames[it].orEmpty() }.orEmpty()
        val textFields = listOf(
            tx.merchantRaw,
            tx.merchantNormalized,
            tx.itemTitle,
            catName,
            srcAccount,
            dstAccount,
        )
        if (textFields.any { it.lowercase(Locale.ROOT).contains(queryLower) }) return true

        return amountTokens(tx.amountCents).any { it.lowercase(Locale.ROOT).contains(queryLower) } ||
            amountTokens(tx.effectiveAmountCents).any { it.lowercase(Locale.ROOT).contains(queryLower) }
    }

    private fun amountTokens(cents: Long): List<String> {
        val absCents = kotlin.math.abs(cents)
        val whole = absCents / 100L
        val frac = absCents % 100L
        val fixed2 = "$whole.${"%02d".format(Locale.ROOT, frac)}"
        val trimmed = fixed2.trimEnd('0').trimEnd('.')
        val formatted = Money.formatYuan(absCents).removePrefix("¥").removePrefix("￥")
        return listOf(fixed2, trimmed, formatted, "¥$fixed2", "¥$formatted")
    }

    private fun buildCategorySummaries(
        inRange: List<Transaction>,
        categories: List<LedgerSearchCategoryOption>,
    ): List<LedgerSearchCategorySummary> {
        val byCat = inRange.groupBy { it.categoryId }
        return categories.sortedBy { it.sortOrder }.map { cat ->
            val rows = byCat[cat.id].orEmpty()
            val spend = StatsRules.netExpenseCents(rows)
            val fallbackTotal = if (spend > 0L) spend else rows.sumOf {
                if (it.type == TxType.INCOME) 0L else kotlin.math.abs(it.amountCents)
            }
            LedgerSearchCategorySummary(
                categoryId = cat.id,
                categoryName = cat.name,
                txCount = rows.size,
                expenseCents = fallbackTotal,
            )
        }
    }
}

/** 最近搜索历史持久化：最多保留 8 条，去重且最新优先。 */
object LedgerSearchHistoryStore {
    private const val PREFS_NAME = "ledger_search_history"
    private const val KEY_ITEMS = "recent_queries"
    private const val SEP = "\u001F"
    const val MAX_ITEMS = 8

    fun load(context: Context): List<String> = runCatching {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, "")
            .orEmpty()
        if (raw.isBlank()) emptyList() else raw.split(SEP).map(String::trim).filter(String::isNotEmpty)
    }.getOrDefault(emptyList())

    fun record(context: Context, query: String): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return load(context)
        val updated = (listOf(trimmed) + load(context).filterNot { it.equals(trimmed, ignoreCase = true) })
            .take(MAX_ITEMS)
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                putString(KEY_ITEMS, updated.joinToString(SEP))
            }
        }
        return updated
    }

    fun clear(context: Context) {
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                remove(KEY_ITEMS)
            }
        }
    }
}

private data class LedgerSearchDbSnapshot(
    val transactions: List<Transaction> = emptyList(),
    val categories: List<LedgerSearchCategoryOption> = emptyList(),
    val accounts: List<LedgerSearchAccountOption> = emptyList(),
    val aaStatusById: Map<Long, AaStatus> = emptyMap(),
)

private val DARK_ON_GREEN = Color(0xFF0D100F)

private fun TransactionEntity.toSearchDomain(): Transaction {
    val safeType = if (type == TxType.TRANSFER && targetAccountId == null) TxType.EXPENSE else type
    return Transaction(
        id = id,
        type = safeType,
        amountCents = amountCents,
        effectiveAmountCents = effectiveAmountCents,
        accountId = accountId,
        targetAccountId = if (safeType == TxType.TRANSFER) targetAccountId else null,
        orderId = orderId,
        merchantRaw = merchantRaw,
        merchantNormalized = merchantNormalized,
        itemTitle = itemTitle,
        categoryId = categoryId,
        classifyTier = classifyTier,
        isFirstSeen = isFirstSeen,
        reviewStatus = reviewStatus,
        enrichmentState = enrichmentState,
        refundOfTxId = refundOfTxId,
        aaReceivableId = aaReceivableId,
        dedupHash = dedupHash,
        occurredAt = occurredAt,
        createdAt = createdAt,
        excludeFromBudget = excludeFromBudget,
        excludeFromStats = excludeFromStats,
        monthlySpread = monthlySpread,
        balanceApplied = balanceApplied,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LedgerSearchScreen(
    db: AppDatabase,
    onDismiss: () -> Unit,
    onOpenTx: (Long) -> Unit,
    modifier: Modifier = Modifier,
    zone: ZoneId = LedgerZone.current,
) {
    val context = LocalContext.current
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val focusManager = LocalFocusManager.current

    var query by rememberSaveable { mutableStateOf("") }
    var timeRangeName by rememberSaveable { mutableStateOf(SearchTimeRange.THIS_MONTH.name) }
    val timeRange = remember(timeRangeName) {
        runCatching { SearchTimeRange.valueOf(timeRangeName) }.getOrDefault(SearchTimeRange.THIS_MONTH)
    }
    var customMonthKey by rememberSaveable { mutableStateOf<String?>(null) }
    val customMonth = remember(customMonthKey) {
        customMonthKey?.let { runCatching { YearMonth.parse(it) }.getOrNull() }
    }
    var selectedCategoryId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedAccountId by rememberSaveable { mutableStateOf<Long?>(null) }
    var showAccountSheet by remember { mutableStateOf(false) }
    var showMonthSheet by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(LedgerSearchHistoryStore.load(context)) }
    val nowMillis = remember { System.currentTimeMillis() }
    val currentMonth = remember(nowMillis, zone) {
        YearMonth.from(Instant.ofEpochMilli(nowMillis).atZone(zone))
    }

    val filter = remember(query, timeRange, customMonth, selectedCategoryId, selectedAccountId) {
        LedgerSearchFilter(
            query = query,
            timeRange = timeRange,
            customMonth = customMonth,
            categoryId = selectedCategoryId,
            accountId = selectedAccountId,
        )
    }

    BackHandler(enabled = true) {
        when {
            showMonthSheet -> showMonthSheet = false
            showAccountSheet -> showAccountSheet = false
            else -> {
                focusManager.clearFocus()
                onDismiss()
            }
        }
    }

    val snapshotFlow = remember(db, timeRange, customMonth, zone) {
        val (fromMillis, toMillis) = filter.effectiveBounds(nowMillis, zone)
        combine(
            db.transactionDao().observeNonIgnoredBetween(fromMillis, toMillis),
            db.accountDao().observeCategories(),
            db.accountDao().observeEnabled(),
            db.ledgerExtrasDao().observeAllAaReceivables(),
        ) { txs: List<TransactionEntity>, cats: List<CategoryEntity>, accts: List<AccountEntity>, aaList: List<AaReceivableEntity> ->
            LedgerSearchDbSnapshot(
                transactions = txs.map { it.toSearchDomain() },
                categories = cats.map { LedgerSearchCategoryOption(it.id, it.name, it.sortOrder) },
                accounts = accts.map { LedgerSearchAccountOption(it.id, it.name, it.type.name) },
                aaStatusById = aaList.associate { it.id to it.status },
            )
        }.flowOn(Dispatchers.Default)
    }
    val snapshot by snapshotFlow.collectAsState(initial = LedgerSearchDbSnapshot())
    val occurredAtFlow = remember(db) {
        db.transactionDao().observeNonIgnoredOccurredAt().flowOn(Dispatchers.Default)
    }
    val occurredAtList by occurredAtFlow.collectAsState(initial = emptyList())
    val monthsWithData = remember(occurredAtList, zone) {
        occurredAtList.mapTo(HashSet()) { ts ->
            YearMonth.from(Instant.ofEpochMilli(ts).atZone(zone))
        }
    }

    val result by produceState(initialValue = LedgerSearchResult(), snapshot, filter) {
        value = withContext(Dispatchers.Default) {
            LedgerSearchEngine.search(
                transactions = snapshot.transactions,
                categories = snapshot.categories,
                accounts = snapshot.accounts,
                filter = filter,
                nowMillis = nowMillis,
                zone = zone,
                aaStatusById = snapshot.aaStatusById,
            )
        }
    }

    val submitQuery: (String) -> Unit = { raw ->
        val trimmed = raw.trim()
        if (trimmed.isNotEmpty()) {
            history = LedgerSearchHistoryStore.record(context, trimmed)
        }
        focusManager.clearFocus()
    }
    val resetFilters: () -> Unit = {
        query = ""
        selectedCategoryId = null
        selectedAccountId = null
    }
    val selectedAccountName = snapshot.accounts.firstOrNull { it.id == selectedAccountId }?.name
    val selectedCategoryName = snapshot.categories.firstOrNull { it.id == selectedCategoryId }?.name

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bgGrouped)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Bottom)),
    ) {
        SearchTopBar(
            query = query,
            onQueryChange = { query = it },
            onSubmit = { submitQuery(query) },
            onClear = { query = "" },
            onBack = {
                focusManager.clearFocus()
                onDismiss()
            },
        )
        Spacer(Modifier.height(10.dp))
        SearchTimeAndAccountRow(
            timeRange = timeRange,
            customMonth = customMonth,
            compactMonthLabel = filter.compactMonthLabel,
            onSelectTimeRange = { nextRange ->
                customMonthKey = null
                timeRangeName = nextRange.name
            },
            onOpenMonthPicker = {
                focusManager.clearFocus()
                showMonthSheet = true
            },
            selectedAccountName = selectedAccountName,
            onOpenAccountPicker = { showAccountSheet = true },
        )
        Spacer(Modifier.height(10.dp))
        SearchCategoryChipStrip(
            categories = snapshot.categories,
            selectedCategoryId = selectedCategoryId,
            onToggleCategory = { catId ->
                selectedCategoryId = if (selectedCategoryId == catId) null else catId
            },
        )
        Spacer(Modifier.height(6.dp))

        AnimatedContent(
            targetState = Triple(filter.isResultMode, timeRange, customMonth),
            transitionSpec = {
                (fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 20 }) togetherWith
                    fadeOut(tween(120))
            },
            label = "ledger_search_mode",
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { (inResultMode, _, _) ->
            if (!inResultMode) {
                SearchGuideContent(
                    history = history,
                    categorySummaries = result.categorySummaries,
                    timeRangeLabel = filter.activeTimeLabel,
                    onClickHistory = { word ->
                        query = word
                        history = LedgerSearchHistoryStore.record(context, word)
                        focusManager.clearFocus()
                    },
                    onClearHistory = {
                        LedgerSearchHistoryStore.clear(context)
                        history = emptyList()
                    },
                    onPickCategory = { catId ->
                        selectedCategoryId = catId
                        focusManager.clearFocus()
                    },
                )
            } else {
                SearchResultsContent(
                    filter = filter,
                    selectedCategoryName = selectedCategoryName,
                    selectedAccountName = selectedAccountName,
                    result = result,
                    onReset = resetFilters,
                    onOpenTx = { txId ->
                        if (filter.normalizedQuery.isNotEmpty()) {
                            history = LedgerSearchHistoryStore.record(context, filter.normalizedQuery)
                        }
                        onOpenTx(txId)
                    },
                )
            }
        }
    }

    if (showMonthSheet) {
        val activeMonth = customMonth ?: when (timeRange) {
            SearchTimeRange.LAST_MONTH -> currentMonth.minusMonths(1)
            else -> currentMonth
        }
        SearchMonthPickerSheet(
            currentMonth = currentMonth,
            selectedMonth = if (customMonth != null || timeRange != SearchTimeRange.ALL) activeMonth else null,
            monthsWithData = monthsWithData,
            onSelectMonth = { picked ->
                val resolved = filter.resolveMonthPick(picked, nowMillis, zone)
                timeRangeName = resolved.timeRange.name
                customMonthKey = resolved.customMonth?.toString()
                showMonthSheet = false
            },
            onBackToThisMonth = {
                timeRangeName = SearchTimeRange.THIS_MONTH.name
                customMonthKey = null
                showMonthSheet = false
            },
            onDismiss = { showMonthSheet = false },
        )
    }

    if (showAccountSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showAccountSheet = false },
            sheetState = sheetState,
            containerColor = colors.bgSecondary,
            shape = Dimens.sheetShape,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Dimens.sheetPaddingX)
                    .padding(bottom = Dimens.sheetPaddingBottom),
            ) {
                QuietLedgerText(
                    "选择筛选账户",
                    token = TypeTokens.sheetTitle,
                    color = colors.label,
                    tabular = false,
                )
                Spacer(Modifier.height(12.dp))
                AccountPickerRow(
                    label = "全部账户",
                    selected = selectedAccountId == null,
                    isDark = isDark,
                    onClick = {
                        selectedAccountId = null
                        showAccountSheet = false
                    },
                )
                snapshot.accounts.forEach { account ->
                    Spacer(Modifier.height(6.dp))
                    AccountPickerRow(
                        label = account.name,
                        selected = selectedAccountId == account.id,
                        isDark = isDark,
                        typeName = account.typeName,
                        onClick = {
                            selectedAccountId = account.id
                            showAccountSheet = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchTopBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    var focused by remember { mutableStateOf(false) }
    val borderColor by animateColorAsState(
        targetValue = when {
            focused -> colors.green
            isDark -> Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK)
            else -> Color(ColorTokens.CARD_BORDER_LIGHT)
        },
        animationSpec = tween(180),
        label = "search_input_border",
    )
    val shape = RoundedCornerShape(13.dp)
    val backInteraction = remember { MutableInteractionSource() }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = Dimens.screenPaddingX, top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
                .semantics { contentDescription = "返回账单" }
                .clickable(
                    interactionSource = backInteraction,
                    indication = null,
                    role = Role.Button,
                    onClick = onBack,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = null,
                tint = colors.label,
                modifier = Modifier.size(22.dp).pressScale(backInteraction),
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .height(44.dp)
                .then(
                    if (focused) {
                        Modifier.shadow(
                            elevation = 4.dp,
                            shape = shape,
                            ambientColor = colors.green.copy(alpha = 0.25f),
                            spotColor = colors.green.copy(alpha = 0.28f),
                        )
                    } else Modifier,
                )
                .clip(shape)
                .background(colors.bgSecondary)
                .border(if (focused) 1.2.dp else Dimens.cardBorderWidth, borderColor, shape)
                .padding(start = 12.dp, end = 6.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    tint = if (focused) colors.green else colors.labelTertiary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        QuietLedgerText(
                            "搜商户、分类、金额",
                            token = TypeTokens.subheadline.copy(weight = 400),
                            color = colors.labelTertiary,
                            tabular = false,
                            maxLines = 1,
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        singleLine = true,
                        textStyle = TextStyle(
                            color = colors.label,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Normal,
                            fontFeatureSettings = TABULAR_NUMBERS_FEATURE,
                        ),
                        cursorBrush = SolidColor(colors.green),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { focused = it.isFocused },
                    )
                }
                if (query.isNotEmpty()) {
                    val clearInteraction = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .semantics { contentDescription = "清空搜索" }
                            .clickable(
                                interactionSource = clearInteraction,
                                indication = null,
                                role = Role.Button,
                                onClick = onClear,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .pressScale(clearInteraction)
                                .clip(CircleShape)
                                .background(colors.fillStrong),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = null,
                                tint = colors.labelSecondary,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchTimeAndAccountRow(
    timeRange: SearchTimeRange,
    customMonth: YearMonth?,
    compactMonthLabel: String,
    onSelectTimeRange: (SearchTimeRange) -> Unit,
    onOpenMonthPicker: () -> Unit,
    selectedAccountName: String?,
    onOpenAccountPicker: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val borderColor = if (isDark) Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK) else Color(ColorTokens.CARD_BORDER_LIGHT)
    val monthActive = customMonth != null
    val monthInteraction = remember { MutableInteractionSource() }
    val monthBorder by animateColorAsState(
        targetValue = if (monthActive) colors.green else borderColor,
        animationSpec = tween(180),
        label = "search_month_border",
    )
    val monthBg by animateColorAsState(
        targetValue = if (monthActive) colors.green.copy(alpha = 0.10f) else colors.bgSecondary,
        animationSpec = tween(180),
        label = "search_month_bg",
    )

    val acctActive = selectedAccountName != null
    val acctInteraction = remember { MutableInteractionSource() }
    val acctBorder by animateColorAsState(
        targetValue = if (acctActive) colors.green else borderColor,
        animationSpec = tween(180),
        label = "search_acct_border",
    )
    val acctBg by animateColorAsState(
        targetValue = if (acctActive) colors.green.copy(alpha = if (isDark) 0.16f else 0.08f) else colors.bgSecondary,
        animationSpec = tween(180),
        label = "search_acct_bg",
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.screenPaddingX),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SearchTimeSlider(
            timeRange = timeRange,
            hasCustomMonth = monthActive,
            onSelectTimeRange = onSelectTimeRange,
            modifier = Modifier.weight(1f).widthIn(min = 138.dp),
        )

        Box(
            modifier = Modifier
                .heightIn(min = Dimens.touchTargetMin)
                .clickable(
                    interactionSource = monthInteraction,
                    indication = null,
                    role = Role.Button,
                    onClick = onOpenMonthPicker,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .pressScale(monthInteraction)
                    .height(33.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(monthBg)
                    .border(Dimens.cardBorderWidth, monthBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                QuietLedgerText(
                    compactMonthLabel,
                    token = TypeTokens.footnote.copy(sizeSp = 12, weight = if (monthActive) 650 else 550),
                    color = if (monthActive) colors.green else colors.label,
                    tabular = false,
                    maxLines = 1,
                )
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = if (monthActive) colors.green else colors.labelSecondary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }

        Box(
            modifier = Modifier
                .heightIn(min = Dimens.touchTargetMin)
                .clickable(
                    interactionSource = acctInteraction,
                    indication = null,
                    role = Role.Button,
                    onClick = onOpenAccountPicker,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .pressScale(acctInteraction)
                    .height(33.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(acctBg)
                    .border(Dimens.cardBorderWidth, acctBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                QuietLedgerText(
                    selectedAccountName ?: "全部账户",
                    token = TypeTokens.footnote.copy(sizeSp = 12, weight = if (acctActive) 650 else 550),
                    color = if (acctActive) colors.green else colors.label,
                    tabular = false,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 80.dp),
                )
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = if (acctActive) colors.green else colors.labelSecondary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
private fun SearchTimeSlider(
    timeRange: SearchTimeRange,
    hasCustomMonth: Boolean,
    onSelectTimeRange: (SearchTimeRange) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val density = LocalDensity.current
    val borderColor = if (isDark) Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK) else Color(ColorTokens.CARD_BORDER_LIGHT)
    val selectedIndex = timeRange.ordinal
    val sliderAlpha by animateFloatAsState(
        targetValue = if (hasCustomMonth) 0f else 1f,
        animationSpec = tween(180),
        label = "slider_alpha",
    )
    val sliderScale by animateFloatAsState(
        targetValue = if (hasCustomMonth) 0.90f else 1f,
        animationSpec = tween(180),
        label = "slider_scale",
    )
    var isDragging by remember { mutableStateOf(false) }
    var dragOffsetPx by remember { mutableFloatStateOf(0f) }

    BoxWithConstraints(
        modifier = modifier
            .height(33.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(colors.fill)
            .border(Dimens.cardBorderWidth, borderColor, RoundedCornerShape(11.dp))
            .padding(3.dp),
    ) {
        val slotWidth = maxWidth / SearchTimeRange.entries.size
        val slotWidthPx = with(density) { slotWidth.toPx() }.coerceAtLeast(1f)
        val springOffsetDp by animateDpAsState(
            targetValue = slotWidth * selectedIndex,
            animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
            label = "slider_spring_offset",
        )
        val trackDragModifier = Modifier.pointerInput(slotWidthPx, selectedIndex) {
            detectHorizontalDragGestures(
                onDragStart = {
                    dragOffsetPx = (slotWidthPx * selectedIndex).coerceIn(0f, slotWidthPx * 2f)
                    isDragging = true
                },
                onHorizontalDrag = { change, dragAmount ->
                    change.consume()
                    dragOffsetPx = (dragOffsetPx + dragAmount).coerceIn(0f, slotWidthPx * 2f)
                },
                onDragEnd = {
                    val targetIdx = (dragOffsetPx / slotWidthPx).roundToInt().coerceIn(0, SearchTimeRange.entries.lastIndex)
                    isDragging = false
                    onSelectTimeRange(SearchTimeRange.entries[targetIdx])
                },
                onDragCancel = {
                    isDragging = false
                },
            )
        }

        Box(Modifier.fillMaxSize().then(trackDragModifier)) {
            val offsetModifier = if (isDragging) {
                Modifier.offset { IntOffset(dragOffsetPx.roundToInt(), 0) }
            } else {
                Modifier.offset(x = springOffsetDp)
            }
            Box(
                modifier = Modifier
                    .then(offsetModifier)
                    .width(slotWidth)
                    .fillMaxHeight()
                    .graphicsLayer {
                        alpha = sliderAlpha
                        scaleX = sliderScale
                        scaleY = sliderScale
                    }
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.green),
            )
            Row(modifier = Modifier.fillMaxSize()) {
                SearchTimeRange.entries.forEachIndexed { idx, range ->
                    val isSelected = !hasCustomMonth && idx == selectedIndex
                    val fg by animateColorAsState(
                        targetValue = when {
                            isSelected && isDark -> DARK_ON_GREEN
                            isSelected -> colors.white
                            else -> colors.labelSecondary
                        },
                        animationSpec = tween(200),
                        label = "slider_label_fg_$idx",
                    )
                    val interaction = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                role = Role.RadioButton,
                                onClick = { onSelectTimeRange(range) },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText(
                            range.label,
                            token = TypeTokens.footnote.copy(sizeSp = 12, weight = if (isSelected) 650 else 500),
                            color = fg,
                            tabular = false,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchMonthPickerSheet(
    currentMonth: YearMonth,
    selectedMonth: YearMonth?,
    monthsWithData: Set<YearMonth>,
    onSelectMonth: (YearMonth) -> Unit,
    onBackToThisMonth: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var displayYear by remember(selectedMonth, currentMonth) {
        mutableIntStateOf((selectedMonth ?: currentMonth).year)
    }
    val borderColor = if (isDark) Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK) else Color(ColorTokens.CARD_BORDER_LIGHT)
    val canGoNextYear = displayYear < currentMonth.year

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.bgSecondary,
        shape = Dimens.sheetShape,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.sheetPaddingX)
                .padding(bottom = Dimens.sheetPaddingBottom),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val prevInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
                        .clickable(
                            interactionSource = prevInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = { displayYear -= 1 },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .pressScale(prevInteraction)
                            .clip(CircleShape)
                            .background(colors.fill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                            contentDescription = "上一年",
                            tint = colors.label,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                QuietLedgerText(
                    "${displayYear}年",
                    token = TypeTokens.sheetTitle,
                    color = colors.label,
                )
                val nextInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
                        .clickable(
                            enabled = canGoNextYear,
                            interactionSource = nextInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = { if (canGoNextYear) displayYear += 1 },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .pressScale(nextInteraction)
                            .clip(CircleShape)
                            .background(colors.fill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = "下一年",
                            tint = if (canGoNextYear) colors.label else colors.labelTertiary.copy(alpha = 0.4f),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            (1..12).chunked(4).forEach { rowMonths ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowMonths.forEach { month ->
                        val ym = YearMonth.of(displayYear, month)
                        val isFuture = ym.isAfter(currentMonth)
                        val isSelected = selectedMonth == ym
                        val hasData = ym in monthsWithData
                        val interaction = remember { MutableInteractionSource() }
                        val cellBg = when {
                            isSelected -> colors.green
                            isFuture -> colors.fill.copy(alpha = 0.55f)
                            else -> colors.fill
                        }
                        val cellFg = when {
                            isSelected && isDark -> DARK_ON_GREEN
                            isSelected -> colors.white
                            isFuture -> colors.labelTertiary.copy(alpha = 0.45f)
                            else -> colors.label
                        }
                        val dotColor = when {
                            isSelected && isDark -> DARK_ON_GREEN
                            isSelected -> colors.white
                            else -> colors.green
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp)
                                .pressScale(interaction)
                                .clip(RoundedCornerShape(12.dp))
                                .background(cellBg)
                                .then(
                                    if (!isSelected && !isFuture) {
                                        Modifier.border(Dimens.cardBorderWidth, borderColor, RoundedCornerShape(12.dp))
                                    } else Modifier,
                                )
                                .clickable(
                                    enabled = !isFuture,
                                    interactionSource = interaction,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = { onSelectMonth(ym) },
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            QuietLedgerText(
                                "${month}月",
                                token = TypeTokens.footnote.copy(weight = if (isSelected) 650 else 550),
                                color = cellFg,
                            )
                            Spacer(Modifier.height(3.dp))
                            Box(
                                modifier = Modifier
                                    .size(4.dp)
                                    .clip(CircleShape)
                                    .background(if (hasData && !isFuture) dotColor else Color.Transparent),
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(2.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val cancelInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .pressScale(cancelInteraction)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.fill)
                        .clickable(
                            interactionSource = cancelInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = onDismiss,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText(
                        "取消",
                        token = TypeTokens.subheadline.copy(sizeSp = 14, weight = 600),
                        color = colors.labelSecondary,
                        tabular = false,
                    )
                }
                val todayInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .pressScale(todayInteraction)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.green)
                        .clickable(
                            interactionSource = todayInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = onBackToThisMonth,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText(
                        "回到本月",
                        token = TypeTokens.subheadline.copy(sizeSp = 14, weight = 650),
                        color = if (isDark) DARK_ON_GREEN else colors.white,
                        tabular = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchCategoryChipStrip(
    categories: List<LedgerSearchCategoryOption>,
    selectedCategoryId: String?,
    onToggleCategory: (String?) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = Dimens.screenPaddingX),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SearchCategoryChip(
            label = "全部类型",
            dotColor = null,
            selected = selectedCategoryId == null,
            onClick = { onToggleCategory(null) },
        )
        categories.forEach { cat ->
            val style = LedgerVisuals.ofCategory(cat.id)
            SearchCategoryChip(
                label = cat.name,
                dotColor = LedgerVisuals.foreground(style.tint),
                selected = selectedCategoryId == cat.id,
                onClick = { onToggleCategory(cat.id) },
            )
        }
    }
}

@Composable
private fun SearchCategoryChip(
    label: String,
    dotColor: Color?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = tween(90),
        label = "cat_chip_scale",
    )
    val baseBorder = if (isDark) Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK) else Color(ColorTokens.CARD_BORDER_LIGHT)
    val bg by animateColorAsState(
        targetValue = if (selected) colors.green else colors.bgSecondary,
        animationSpec = tween(180),
        label = "cat_chip_bg",
    )
    val fg by animateColorAsState(
        targetValue = when {
            selected && isDark -> DARK_ON_GREEN
            selected -> colors.white
            else -> colors.label
        },
        animationSpec = tween(180),
        label = "cat_chip_fg",
    )
    val border by animateColorAsState(
        targetValue = if (selected) colors.green else baseBorder,
        animationSpec = tween(180),
        label = "cat_chip_border",
    )
    val activeDotColor = when {
        selected && isDark -> DARK_ON_GREEN
        selected -> colors.white
        else -> dotColor ?: colors.labelSecondary
    }

    Box(
        modifier = Modifier
            .heightIn(min = 40.dp)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .height(32.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(bg)
                .border(Dimens.cardBorderWidth, border, RoundedCornerShape(999.dp))
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (dotColor != null) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(activeDotColor))
            }
            QuietLedgerText(
                label,
                token = TypeTokens.footnote.copy(weight = if (selected) 650 else 550),
                color = fg,
                tabular = false,
                maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchGuideContent(
    history: List<String>,
    categorySummaries: List<LedgerSearchCategorySummary>,
    timeRangeLabel: String,
    onClickHistory: (String) -> Unit,
    onClearHistory: () -> Unit,
    onPickCategory: (String) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val borderColor = if (isDark) Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK) else Color(ColorTokens.CARD_BORDER_LIGHT)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Dimens.screenPaddingX,
            end = Dimens.screenPaddingX,
            top = 8.dp,
            bottom = Dimens.screenPaddingBottom,
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (history.isNotEmpty()) {
            item(key = "search_history") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QuietLedgerText(
                            "最近搜索",
                            token = TypeTokens.labelSmall.copy(weight = 650),
                            color = colors.labelSecondary,
                            tabular = false,
                        )
                        val clearInteraction = remember { MutableInteractionSource() }
                        QuietLedgerText(
                            "清空",
                            token = TypeTokens.footnote.copy(weight = 550),
                            color = colors.labelTertiary,
                            tabular = false,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(
                                    interactionSource = clearInteraction,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onClearHistory,
                                )
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        history.forEach { word ->
                            val interaction = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .pressScale(interaction)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.bgSecondary)
                                    .border(Dimens.cardBorderWidth, borderColor, RoundedCornerShape(999.dp))
                                    .clickable(
                                        interactionSource = interaction,
                                        indication = null,
                                        role = Role.Button,
                                        onClick = { onClickHistory(word) },
                                    )
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                            ) {
                                QuietLedgerText(
                                    word,
                                    token = TypeTokens.footnote,
                                    color = colors.label,
                                    tabular = false,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        item(key = "search_cat_grid") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    QuietLedgerText(
                        "按商户类型直达",
                        token = TypeTokens.labelSmall.copy(weight = 650),
                        color = colors.labelSecondary,
                        tabular = false,
                    )
                    QuietLedgerText(
                        timeRangeLabel,
                        token = TypeTokens.caption2.copy(weight = 600),
                        color = colors.labelTertiary,
                        tabular = false,
                    )
                }
                categorySummaries.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        pair.forEach { cat ->
                            SearchCategoryQuickCard(
                                summary = cat,
                                onClick = { onPickCategory(cat.categoryId) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchCategoryQuickCard(
    summary: LedgerSearchCategorySummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val style = LedgerVisuals.ofCategory(summary.categoryId)
    val interaction = remember { MutableInteractionSource() }
    val borderColor = if (isDark) Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK) else Color(ColorTokens.CARD_BORDER_LIGHT)
    val subtitle = if (summary.txCount == 0) {
        "0 笔 · ¥0.00"
    } else {
        "${summary.txCount} 笔 · ${Money.formatYuan(summary.expenseCents)}"
    }

    Row(
        modifier = modifier
            .pressScale(interaction)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.bgSecondary)
            .border(Dimens.cardBorderWidth, borderColor, RoundedCornerShape(16.dp))
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(LedgerVisuals.container(style)),
            contentAlignment = Alignment.Center,
        ) {
            LedgerGlyph(style.kind, LedgerVisuals.foreground(style.tint), Modifier.size(17.dp))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            QuietLedgerText(
                summary.categoryName,
                token = TypeTokens.subheadline.copy(sizeSp = 14, weight = 600),
                color = colors.label,
                tabular = false,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            QuietLedgerText(
                subtitle,
                token = TypeTokens.caption2,
                color = if (summary.txCount == 0) colors.labelTertiary else colors.labelSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchResultsContent(
    filter: LedgerSearchFilter,
    selectedCategoryName: String?,
    selectedAccountName: String?,
    result: LedgerSearchResult,
    onReset: () -> Unit,
    onOpenTx: (Long) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Dimens.screenPaddingX,
            end = Dimens.screenPaddingX,
            top = 6.dp,
            bottom = Dimens.screenPaddingBottom,
        ),
    ) {
        item(key = "search_summary_card") {
            AnimatedVisibility(
                visible = filter.isResultMode,
                enter = expandVertically(tween(200)) + fadeIn(tween(180)),
                exit = shrinkVertically(tween(160)) + fadeOut(tween(130)),
            ) {
                SearchCard(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f).padding(end = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                QuietLedgerText(
                                    "共 ${result.summary.count} 笔",
                                    token = TypeTokens.subheadline.copy(weight = 650),
                                    color = colors.label,
                                )
                                val resetInteraction = remember { MutableInteractionSource() }
                                QuietLedgerText(
                                    "重置筛选",
                                    token = TypeTokens.caption2.copy(weight = 600),
                                    color = colors.green,
                                    tabular = false,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable(
                                            interactionSource = resetInteraction,
                                            indication = null,
                                            role = Role.Button,
                                            onClick = onReset,
                                        )
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (filter.customMonth != null) {
                                    ActiveConditionChip(filter.activeTimeLabel)
                                }
                                if (filter.normalizedQuery.isNotEmpty()) {
                                    ActiveConditionChip("“${filter.normalizedQuery}”")
                                }
                                if (selectedCategoryName != null) {
                                    ActiveConditionChip(selectedCategoryName)
                                }
                                if (selectedAccountName != null) {
                                    ActiveConditionChip(selectedAccountName)
                                }
                            }
                        }
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            QuietLedgerText(
                                "支出合计",
                                token = TypeTokens.caption2,
                                color = colors.labelTertiary,
                                tabular = false,
                            )
                            QuietLedgerText(
                                Money.formatYuan(result.summary.netExpenseCents),
                                token = TypeTokens.netWorth.copy(sizeSp = 18, weight = 700, lineHeightSp = 22),
                                color = colors.label,
                            )
                            if (result.summary.netIncomeCents > 0L) {
                                QuietLedgerText(
                                    "收入 +${Money.formatYuan(result.summary.netIncomeCents)}",
                                    token = TypeTokens.caption2.copy(weight = 600),
                                    color = colors.green,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (result.groups.isEmpty()) {
            item(key = "search_empty") {
                SearchCard(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 28.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            tint = colors.labelTertiary,
                            modifier = Modifier.size(32.dp),
                        )
                        QuietLedgerText(
                            "没有找到匹配的账单",
                            token = TypeTokens.subheadline.copy(weight = 600),
                            color = colors.label,
                            tabular = false,
                        )
                        QuietLedgerText(
                            "可以尝试切换时间范围、清空关键词或重置筛选",
                            token = TypeTokens.footnote,
                            color = colors.labelSecondary,
                            tabular = false,
                        )
                        Spacer(Modifier.height(4.dp))
                        val btnInteraction = remember { MutableInteractionSource() }
                        Box(
                            modifier = Modifier
                                .pressScale(btnInteraction)
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.green)
                                .clickable(
                                    interactionSource = btnInteraction,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onReset,
                                )
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            QuietLedgerText(
                                "重置筛选",
                                token = TypeTokens.footnote.copy(weight = 650),
                                color = if (isDark) DARK_ON_GREEN else colors.white,
                                tabular = false,
                            )
                        }
                    }
                }
            }
        } else {
            result.groups.forEach { group ->
                item(key = "search_month_${group.monthKey}") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 3.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QuietLedgerText(
                            "${group.monthLabel} · ${group.txCount} 笔",
                            token = TypeTokens.labelSmall.copy(weight = 650),
                            color = colors.labelSecondary,
                        )
                        QuietLedgerText(
                            "支出 ${Money.formatYuan(group.netExpenseCents)}",
                            token = TypeTokens.caption2.copy(weight = 600),
                            color = colors.labelTertiary,
                        )
                    }
                }
                itemsIndexed(
                    items = group.items,
                    key = { _, item -> "sr_${item.txId}" },
                ) { idx, item ->
                    SearchResultRow(
                        item = item,
                        query = filter.normalizedQuery,
                        isFirst = idx == 0,
                        isLast = idx == group.items.lastIndex,
                        onClick = { onOpenTx(item.txId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchCard(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val borderColor = if (QuietLedgerTheme.isDark) {
        Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK)
    } else {
        Color(ColorTokens.CARD_BORDER_LIGHT)
    }
    Box(
        modifier = modifier
            .clip(Dimens.cardShape)
            .background(colors.bgSecondary)
            .border(Dimens.cardBorderWidth, borderColor, Dimens.cardShape)
            .padding(contentPadding),
    ) {
        content()
    }
}

@Composable
private fun ActiveConditionChip(text: String) {
    val colors = QuietLedgerTheme.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(colors.fill)
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        QuietLedgerText(
            text,
            token = TypeTokens.caption2.copy(weight = 550),
            color = colors.labelSecondary,
            tabular = false,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SearchResultRow(
    item: LedgerSearchResultItem,
    query: String,
    isFirst: Boolean,
    isLast: Boolean,
    onClick: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val shape = when {
        isFirst && isLast -> RoundedCornerShape(Dimens.radiusCard)
        isFirst -> RoundedCornerShape(topStart = Dimens.radiusCard, topEnd = Dimens.radiusCard)
        isLast -> RoundedCornerShape(bottomStart = Dimens.radiusCard, bottomEnd = Dimens.radiusCard)
        else -> RoundedCornerShape(0.dp)
    }
    val highlightBg = colors.green.copy(alpha = if (isDark) 0.28f else 0.16f)
    val highlightFg = if (isDark) Color(0xFF6EE7B7) else colors.green
    val highlightedTitle = remember(item.title, query, highlightBg, highlightFg) {
        if (query.isBlank()) null else buildHighlightedText(item.title, query, highlightBg, highlightFg)
    }

    TransactionRow(
        title = item.title,
        subtitle = "${item.categoryName} · ${item.accountName}",
        amountCents = item.amountCents,
        type = item.type,
        categoryId = item.categoryId,
        isIgnored = item.isIgnored,
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.bgSecondary),
        horizontalPadding = Dimens.listCardPaddingX,
        showSeparator = !isFirst,
        onClick = onClick,
        aaBadgeText = item.aaBadgeText,
        aaSettled = item.aaSettled,
        excludeFromBudget = item.excludeFromBudget,
        monthlySpread = item.monthlySpread,
        excludeFromStats = item.excludeFromStats,
        fullyRefunded = item.fullyRefunded,
        partialRefundText = item.partialRefundText,
        trailingSubtext = item.dateTimeText,
        highlightedTitle = highlightedTitle,
    )
}

@Composable
private fun AccountPickerRow(
    label: String,
    selected: Boolean,
    isDark: Boolean,
    typeName: String? = null,
    onClick: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val bg = if (selected) colors.green.copy(alpha = if (isDark) 0.18f else 0.10f) else colors.fill
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pressScale(interaction)
            .clip(RoundedCornerShape(13.dp))
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (typeName != null) {
                val style = LedgerVisuals.ofAccountType(typeName)
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(LedgerVisuals.container(style)),
                    contentAlignment = Alignment.Center,
                ) {
                    LedgerGlyph(style.kind, LedgerVisuals.foreground(style.tint), Modifier.size(15.dp))
                }
            }
            QuietLedgerText(
                label,
                token = TypeTokens.subheadline.copy(weight = if (selected) 650 else 500),
                color = if (selected) colors.green else colors.label,
                tabular = false,
            )
        }
        if (selected) {
            LedgerGlyph(GlyphKind.CHECK, colors.green, Modifier.size(16.dp))
        }
    }
}

internal fun buildHighlightedText(
    text: String,
    query: String,
    highlightBg: Color,
    highlightFg: Color,
): AnnotatedString {
    val needle = query.trim()
    if (needle.isEmpty()) return AnnotatedString(text)
    val lowerText = text.lowercase(Locale.ROOT)
    val lowerNeedle = needle.lowercase(Locale.ROOT)
    return buildAnnotatedString {
        var cursor = 0
        while (cursor < text.length) {
            val idx = lowerText.indexOf(lowerNeedle, startIndex = cursor)
            if (idx < 0) {
                append(text.substring(cursor))
                break
            }
            if (idx > cursor) append(text.substring(cursor, idx))
            pushStyle(SpanStyle(background = highlightBg, color = highlightFg, fontWeight = FontWeight.SemiBold))
            append(text.substring(idx, idx + needle.length))
            pop()
            cursor = idx + needle.length
        }
    }
}
