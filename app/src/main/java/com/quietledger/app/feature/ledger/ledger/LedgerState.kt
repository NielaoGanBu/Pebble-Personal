package com.quietledger.app.feature.ledger.ledger
import com.quietledger.app.feature.ledger.common.RefundFolding
import androidx.lifecycle.ViewModel; import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.feature.capture.review.SyncTrace
import com.quietledger.app.core.database.entity.AccountEntity; import com.quietledger.app.core.database.entity.MerchantMemoryEntity; import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MemoryWriter; import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.ledger.TxRemoval
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.Account; import com.quietledger.app.core.model.AccountKeys; import com.quietledger.app.core.model.AccountKind; import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ClassifyTier; import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.ReviewStatus; import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.engine.ledger.AaRules
import com.quietledger.app.feature.inbox.OpenAaOption
import com.quietledger.app.feature.ledger.home.SavingsFundRecord
import com.quietledger.app.feature.ledger.home.SavingsFundStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant; import java.time.LocalDate; import java.time.YearMonth; import java.time.ZoneId
import java.time.format.DateTimeFormatter; import java.time.temporal.ChronoUnit; import java.util.Locale
import kotlin.math.abs
/** 账单筛选：全部 / 待核对 / AA / 单个钱包；转账在转出与转入两侧都命中（原型 `t.acct === id || t.target === id`）。 */
data class LedgerFilter(val id: String = FILTER_ALL) {
    val isAll: Boolean get() = id == FILTER_ALL
    val isPending: Boolean get() = id == FILTER_PENDING
    val isAa: Boolean get() = id == FILTER_AA
    val accountId: Long? get() = if (id.startsWith(ACCOUNT_PREFIX)) id.removePrefix(ACCOUNT_PREFIX).toLongOrNull() else null
    companion object {
        const val FILTER_ALL = "all"; const val FILTER_PENDING = "pending"; const val FILTER_AA = "aa"; const val ACCOUNT_PREFIX = "account:"
        fun account(accountId: Long) = LedgerFilter("$ACCOUNT_PREFIX$accountId")
    }
}
/** 账单行：与首页 [com.quietledger.app.feature.ledger.common.TransactionRow] 入参同构，符号由行组件统一决定。 */
data class LedgerRowModel(
    val txId: Long, val title: String, val subtitle: String, val amountCents: Long,
    val type: TxType, val categoryId: String, val isIgnored: Boolean,
    val aaBadgeText: String? = null, val aaSettled: Boolean = false,
    val excludeFromBudget: Boolean = false,
    val excludeFromStats: Boolean = false,
    /** 原支出已全额退款（划线 + 「退款」胶囊）。 */
    val fullyRefunded: Boolean = false,
    /** 部分退款胶囊文字，如「已退 ¥5.00」。 */
    val partialRefundText: String? = null,
    val monthlySpread: Boolean = false,
)
data class DayGroupModel(val dateKey: String, val dateLabel: String, val spendCents: Long, val rows: List<LedgerRowModel>)
data class MonthSummaryModel(
    val netExpenseCents: Long = 0L, val netIncomeCents: Long = 0L, val dailyAverageCents: Long = 0L,
    val effectiveCount: Int = 0, val pendingCount: Int = 0,
    val excludedBudgetExpenseCents: Long = 0L,
    val totalExpenseCents: Long = 0L,
    val totalIncomeCents: Long = 0L,
)
data class FilterChipModel(val id: String, val label: String, val count: Int, val selected: Boolean)
data class CategorySpendModel(
    val categoryId: String,
    val categoryName: String,
    val amountCents: Long,
    val percent: Float,
    val txCount: Int,
    val topMerchant: String,
)
enum class CategoryExpenseMode(val label: String) {
    NET("净支出"),
    TOTAL("总支出"),
}

enum class LedgerSubTab(val label: String) {
    DETAILS("明细"),
    SAVINGS("存款"),
    STATS("统计"),
    MERCHANTS("商家"),
}

data class MonthRange(
    val start: YearMonth,
    val end: YearMonth,
) {
    fun months(): List<YearMonth> {
        val count = ChronoUnit.MONTHS.between(start, end).toInt() + 1
        if (count <= 0) return emptyList()
        return (0 until count).map { start.plusMonths(it.toLong()) }
    }

    fun formatShort(): String =
        "${start.year}.${"%02d".format(start.monthValue)}–${end.year}.${"%02d".format(end.monthValue)}"
}

sealed interface MonthRangeValidation {
    data class Valid(val range: MonthRange, val months: List<YearMonth>) : MonthRangeValidation
    data class TooLong(
        val range: MonthRange,
        val monthCount: Int,
        val error: String = "最多只能选择连续 6 个月",
    ) : MonthRangeValidation
    data class Invalid(val error: String) : MonthRangeValidation
}

object MonthRangeSpec {
    const val MAX_MONTHS = 6

    fun defaultSixMonths(anchor: YearMonth = YearMonth.now(LedgerZone.current)): MonthRange =
        MonthRange(anchor.minusMonths(5), anchor)

    fun normalizeAndValidate(
        rawStart: YearMonth,
        rawEnd: YearMonth,
        maxAllowedMonth: YearMonth = YearMonth.now(LedgerZone.current),
    ): MonthRangeValidation {
        if (rawStart > maxAllowedMonth || rawEnd > maxAllowedMonth) {
            return MonthRangeValidation.Invalid("不可选择未来月份")
        }
        val (s, e) = if (rawEnd < rawStart) rawEnd to rawStart else rawStart to rawEnd
        val count = ChronoUnit.MONTHS.between(s, e).toInt() + 1
        val ordered = MonthRange(s, e)
        return if (count > MAX_MONTHS) {
            MonthRangeValidation.TooLong(ordered, count)
        } else {
            MonthRangeValidation.Valid(ordered, ordered.months())
        }
    }
}

data class MonthlyExpenseBarModel(
    val monthKey: String,
    val label: String,
    val netExpenseCents: Long,
    val momChangePercent: Float?,
    val isCurrent: Boolean,
)

data class MonthlySavingsBarModel(
    val monthKey: String,
    val label: String,
    val netDeltaCents: Long,
    val isCurrent: Boolean,
)

/** Monthly cashflow uses the same statistics rules as the selected-month summary.
 * Transfers stay out of both series, while linked refunds follow the existing
 * same-month and cross-month refund semantics.
 */
data class MonthlyCashflowModel(
    val monthKey: String,
    val label: String,
    val incomeCents: Long,
    val expenseCents: Long,
    val netCents: Long,
    val isCurrent: Boolean,
)

sealed interface DayJumpResolution {
    data class Exact(val groupIndex: Int, val targetDate: LocalDate, val message: String) : DayJumpResolution
    data class Nearest(val groupIndex: Int, val targetDate: LocalDate, val nearestDate: LocalDate, val message: String) : DayJumpResolution
    data class Invalid(val message: String) : DayJumpResolution
    data class EmptyMonth(val message: String) : DayJumpResolution
}

/** 纯按日跳转规划器：校验 1..当月天数，优先精确命中，无账单则定位至同月最近有账单日期，并计算扁平 LazyColumn 目标索引。 */
object LedgerDayJumpPlanner {
    fun resolve(
        dayText: String,
        monthKey: String,
        groups: List<DayGroupModel>,
    ): DayJumpResolution {
        val month = runCatching { YearMonth.parse(monthKey) }.getOrNull()
            ?: return DayJumpResolution.Invalid("请输入 1–31 的有效日期")
        val day = dayText.trim().toIntOrNull()
        if (day == null || day !in 1..31) {
            return DayJumpResolution.Invalid("请输入 1–31 的有效日期")
        }
        val maxDays = month.lengthOfMonth()
        if (day > maxDays) {
            return DayJumpResolution.Invalid("该月仅有 ${maxDays} 天")
        }
        if (groups.isEmpty()) {
            return DayJumpResolution.EmptyMonth("本月暂无账单")
        }
        val targetDate = month.atDay(day)
        val targetKey = targetDate.toString()
        val exactIndex = groups.indexOfFirst { it.dateKey == targetKey }
        if (exactIndex >= 0) {
            return DayJumpResolution.Exact(
                groupIndex = exactIndex,
                targetDate = targetDate,
                message = "已跳转至 ${targetDate.monthValue}月${targetDate.dayOfMonth}日",
            )
        }
        var bestIndex = -1
        var bestDate: LocalDate? = null
        var bestDistance = Long.MAX_VALUE
        groups.forEachIndexed { index, group ->
            val parsed = runCatching { LocalDate.parse(group.dateKey) }.getOrNull() ?: return@forEachIndexed
            val dist = abs(ChronoUnit.DAYS.between(parsed, targetDate))
            if (dist < bestDistance) {
                bestDistance = dist
                bestIndex = index
                bestDate = parsed
            }
        }
        val nearest = bestDate
        if (bestIndex < 0 || nearest == null) {
            return DayJumpResolution.EmptyMonth("本月暂无账单")
        }
        return DayJumpResolution.Nearest(
            groupIndex = bestIndex,
            targetDate = targetDate,
            nearestDate = nearest,
            message = "${targetDate.monthValue}月${targetDate.dayOfMonth}日暂无账单，已定位至最近的 ${nearest.monthValue}月${nearest.dayOfMonth}日",
        )
    }

    /** 计算扁平化后 `DETAILS` 视图中第 `targetGroupIndex` 个日期头在 `LazyColumn` 的条目索引。 */
    fun lazyItemIndexForDayGroup(
        groups: List<DayGroupModel>,
        targetGroupIndex: Int,
        hasSelectionBar: Boolean,
    ): Int {
        val baseOffset = 1 + if (hasSelectionBar) 1 else 0
        var itemsBefore = 0
        for (i in 0 until targetGroupIndex.coerceAtMost(groups.size)) {
            itemsBefore += 1 + groups[i].rows.size
        }
        return baseOffset + itemsBefore
    }
}

data class LedgerUiState(
    val loading: Boolean = true, val monthKey: String = "", val monthLabel: String = "", val canGoNext: Boolean = false,
    val summary: MonthSummaryModel = MonthSummaryModel(), val filters: List<FilterChipModel> = emptyList(),
    val groups: List<DayGroupModel> = emptyList(), val rowCount: Int = 0,
    val categoryBreakdown: List<CategorySpendModel> = emptyList(),
    val totalCategoryBreakdown: List<CategorySpendModel> = emptyList(),
    val dailyTotalTrendPoints: List<Pair<String, Long>> = emptyList(),
    val sixMonthBars: List<MonthlyExpenseBarModel> = emptyList(),
    val monthlyCashflow: List<MonthlyCashflowModel> = emptyList(),
    val savingsBalanceCents: Long = 0L,
    val savingsProblem: String? = null,
    val savingsRecords: List<SavingsFundRecord> = emptyList(),
    val expenseChartRange: MonthRange = MonthRangeSpec.defaultSixMonths(),
    val isDefaultExpenseChartRange: Boolean = true,
    val savingsChartRange: MonthRange = MonthRangeSpec.defaultSixMonths(),
    val isDefaultSavingsChartRange: Boolean = true,
    val savingsBars: List<MonthlySavingsBarModel> = emptyList(),
)
data class TxAaDetail(
    val aaId: Long,
    val headcount: Int,
    val totalPaidCents: Long,
    val selfShareCents: Long,
    val repaidCents: Long,
    val remainingCents: Long,
    val settled: Boolean,
)
data class RelatedRefundItem(
    val txId: Long,
    val amountCents: Long,
    val occurredLabel: String,
    val balanceApplied: Boolean,
    val isIgnored: Boolean = false,
    val differenceCents: Long = 0L,
)
/** 流水详情：字段全部来自纯映射，不在 UI 层重算口径。 */
enum class BudgetMode(val label: String) {
    NORMAL("正常计入"), SPREAD("本月均摊"), EXCLUDED("非本月预算")
}

data class TransferTargetOption(
    val accountId: Long,
    val label: String,
)

data class TxDetailModel(
    val row: LedgerRowModel, val kicker: String, val occurredLabel: String, val accountLabel: String,
    val categoryLabel: String, val tierLabel: String, val itemTitle: String, val effectiveAmountCents: Long,
    val dedupHash: String, val isTransfer: Boolean,
    val categories: List<Pair<String, String>> = emptyList(),
    val canConvertTransferToExpense: Boolean = false,
    val canConvertExpenseToTransfer: Boolean = false,
    val transferTargets: List<TransferTargetOption> = emptyList(),
    val canSplitAa: Boolean = false,
    val canToggleExcludeFromBudget: Boolean = false,
    val canToggleExcludeFromStats: Boolean = false,
    val rawMerchant: String = "",
    val aaDetail: TxAaDetail? = null,
    val openAaPools: List<OpenAaOption> = emptyList(),
    val balanceApplied: Boolean = true,
    val relatedRefunds: List<RelatedRefundItem> = emptyList(),
    val refundOptions: List<RefundOption>? = null,
    val budgetDays: Int = 1,
    val canRememberBudget: Boolean = false,
    val defaultBudget: String? = null,
    val canLinkAaRepayment: Boolean = false,
)
data class WalletDetailModel(
    val accountId: Long, val name: String, val subtitle: String, val balanceCents: Long?,
    val monthExpenseCents: Long, val monthIncomeCents: Long, val recent: List<LedgerRowModel>, val canCalibrate: Boolean,
)
sealed interface LedgerDetail {
    data class Tx(val model: TxDetailModel, val startInLinkRefund: Boolean = false) : LedgerDetail
    data class Wallet(val model: WalletDetailModel) : LedgerDetail
}
/** 余额校准：支持正负余额与 0 元（可为负），仅拒绝非法数字格式。 */
object WalletCalibration {
    fun accepts(cents: Long?): Boolean = cents != null
    fun parse(text: String): Long? = Money.fromYuan(text.trim())
}
/** 账单纯映射：月度汇总复用阶段 6 的 [StatsRules]，严禁「支出 − 收入」。 */
object LedgerPresenter {
    const val RECENT_LIMIT = 3
    private val MONTH = DateTimeFormatter.ofPattern("yyyy年M月", Locale.SIMPLIFIED_CHINESE)
    private val DAY = DateTimeFormatter.ofPattern("M月d日 EEE", Locale.SIMPLIFIED_CHINESE)
    private val TIME = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE)
    private val TIERS = mapOf(
        ClassifyTier.TIER1_MEMORY to "记忆命中", ClassifyTier.TIER2_RULE to "规则命中",
        ClassifyTier.TIER3_HEURISTIC to "时段先验", ClassifyTier.UNCLASSIFIED to "自动",
    )
    fun present(
        accounts: List<Account>, categories: Map<String, String>, transactions: List<Transaction>,
        month: YearMonth, filter: LedgerFilter, nowMillis: Long, zone: ZoneId = LedgerZone.current,
        originOccurredAtById: Map<Long, Long> = emptyMap(),
        aaStatusById: Map<Long, AaStatus> = emptyMap(),
        sixMonthNetExpenseByKey: Map<String, Long> = emptyMap(),
        savingsSnapshot: SavingsFundStore.Snapshot = SavingsFundStore.Snapshot(0L, emptyList()),
        expenseChartRange: MonthRange = MonthRangeSpec.defaultSixMonths(month),
        savingsChartRange: MonthRange = MonthRangeSpec.defaultSixMonths(YearMonth.from(Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate())),
        cashflowTransactions: List<Transaction> = transactions,
    ): LedgerUiState {
        val start = month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val inMonth = transactions.filter { it.occurredAt in start until end }
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val currentRealMonth = YearMonth.from(today)
        val elapsed = if (currentRealMonth == month) today.dayOfMonth else month.lengthOfMonth()
        val byId = accounts.associateBy { it.id }
        val refundedByOrigin = RefundFolding.refundedByOrigin(transactions)
        val visibleInMonth = RefundFolding.visible(inMonth)
        val groups = visibleInMonth.filter { matches(it, filter) }
            .groupBy { Instant.ofEpochMilli(it.occurredAt).atZone(zone).toLocalDate() }
            .toSortedMap(compareByDescending { it }).map { (date, txs) ->
                DayGroupModel(
                    date.toString(), (if (date == today) "今天 · " else "") + DAY.format(date),
                    txs.sumOf { if (it.countsInNetExpense) it.effectiveAmountCents else 0L },
                    txs.sortedByDescending { it.occurredAt }
                        .map { rowOf(it, byId, categories, originOccurredAtById, zone, aaStatusById, refundedByOrigin) },
                )
            }
        val totalExpense = StatsRules.totalExpenseCents(inMonth, refundedByOrigin)
        val netExpense = StatsRules.netExpenseCents(inMonth)
        val totalIncome = StatsRules.totalIncomeCents(inMonth)
        val netIncome = StatsRules.netIncomeCents(inMonth, zone, originOccurredAtById)
        val excludedBudgetExpense = inMonth.sumOf {
            if (it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED && it.excludeFromBudget) {
                it.effectiveAmountCents
            } else {
                0L
            }
        }
        val effectiveSixMonthMap = if (sixMonthNetExpenseByKey.isNotEmpty()) {
            sixMonthNetExpenseByKey
        } else {
            mapOf(month.toString() to netExpense)
        }
        val defaultRange = MonthRangeSpec.defaultSixMonths(currentRealMonth)
        return LedgerUiState(
            loading = false, monthKey = month.toString(), monthLabel = MONTH.format(month),
            canGoNext = month < currentRealMonth,
            summary = MonthSummaryModel(
                netExpense, netIncome, netExpense / maxOf(1, elapsed),
                inMonth.count { it.reviewStatus != ReviewStatus.IGNORED },
                inMonth.count { it.reviewStatus == ReviewStatus.PENDING },
                excludedBudgetExpense,
                totalExpense,
                totalIncome,
            ),
            filters = chips(accounts, visibleInMonth, filter), groups = groups,
            rowCount = groups.sumOf { it.rows.size },
            categoryBreakdown = categoryBreakdown(inMonth, categories, CategoryExpenseMode.NET),
            totalCategoryBreakdown = categoryBreakdown(inMonth, categories, CategoryExpenseMode.TOTAL, refundedByOrigin),
            dailyTotalTrendPoints = inMonth
                .filter { it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED }
                .groupBy { Instant.ofEpochMilli(it.occurredAt).atZone(zone).toLocalDate().toString() }
                .toSortedMap()
                .map { (dateKey, txs) -> dateKey to txs.sumOf { StatsRules.expenseExclRefundCents(it, refundedByOrigin) } },
            sixMonthBars = expenseMonthBars(expenseChartRange, effectiveSixMonthMap, month),
            monthlyCashflow = monthlyCashflow(
                range = expenseChartRange,
                transactions = cashflowTransactions,
                originOccurredAtById = originOccurredAtById,
                currentMonth = currentRealMonth,
                zone = zone,
            ),
            savingsBalanceCents = savingsSnapshot.balanceCents,
            savingsProblem = savingsSnapshot.problem,
            savingsRecords = savingsSnapshot.records,
            expenseChartRange = expenseChartRange,
            isDefaultExpenseChartRange = expenseChartRange == defaultRange || expenseChartRange == MonthRangeSpec.defaultSixMonths(month),
            savingsChartRange = savingsChartRange,
            isDefaultSavingsChartRange = savingsChartRange == defaultRange,
            savingsBars = savingsMonthBars(savingsChartRange, savingsSnapshot.records, currentRealMonth, zone),
        )
    }

    /** 本月分类支出占比（全部有支出的分类，不截断 Top 6）：默认按净支出口径计算，可选总支出。 */
    fun categoryBreakdown(
        inMonth: List<Transaction>,
        categories: Map<String, String>,
        mode: CategoryExpenseMode = CategoryExpenseMode.NET,
        refundedByOrigin: Map<Long, Long> = StatsRules.refundedByOrigin(inMonth),
    ): List<CategorySpendModel> {
        val amountOf: (Transaction) -> Long = when (mode) {
            CategoryExpenseMode.NET -> { tx -> tx.effectiveAmountCents }
            CategoryExpenseMode.TOTAL -> { tx -> StatsRules.expenseExclRefundCents(tx, refundedByOrigin) }
        }
        val expenseTxs = when (mode) {
            CategoryExpenseMode.NET -> inMonth.filter { it.countsInNetExpense && it.effectiveAmountCents > 0L }
            CategoryExpenseMode.TOTAL -> inMonth.filter {
                it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED && amountOf(it) > 0L
            }
        }
        val total = expenseTxs.sumOf(amountOf)
        if (total <= 0L) return emptyList()
        return expenseTxs.groupBy { it.categoryId }
            .map { (catId, list) ->
                val sum = list.sumOf(amountOf)
                val topMerchant = list.mapNotNull { tx ->
                    tx.merchantRaw.ifBlank { tx.itemTitle }.ifBlank { tx.merchantNormalized }.takeIf { it.isNotBlank() }
                }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: "—"
                CategorySpendModel(
                    categoryId = catId,
                    categoryName = categories[catId] ?: categories["uncategorized"] ?: "待分类",
                    amountCents = sum,
                    percent = (sum.toFloat() / total.toFloat()) * 100f,
                    txCount = list.size,
                    topMerchant = topMerchant,
                )
            }
            .sortedByDescending { it.amountCents }
    }

    /** 近 6 个月净支出柱状图数据：含环比变化（上月 > 0 时计算百分比）。 */
    fun sixMonthBars(
        currentMonth: YearMonth,
        netExpenseByKey: Map<String, Long>,
    ): List<MonthlyExpenseBarModel> =
        expenseMonthBars(MonthRangeSpec.defaultSixMonths(currentMonth), netExpenseByKey, currentMonth)

    /** 任意连续 1～6 个月净支出柱状图数据。 */
    fun expenseMonthBars(
        range: MonthRange,
        netExpenseByKey: Map<String, Long>,
        highlightMonth: YearMonth,
    ): List<MonthlyExpenseBarModel> {
        val months = range.months()
        val crossYear = range.start.year != range.end.year
        return months.map { ym ->
            val key = ym.toString()
            val curr = netExpenseByKey[key] ?: 0L
            val prevKey = ym.minusMonths(1).toString()
            val prev = netExpenseByKey[prevKey]
            val mom = if (prev != null && prev > 0L) ((curr - prev).toFloat() / prev.toFloat()) * 100f else null
            val label = if (crossYear) "${ym.year % 100}/${ym.monthValue}月" else "${ym.monthValue}月"
            MonthlyExpenseBarModel(
                monthKey = key,
                label = label,
                netExpenseCents = curr,
                momChangePercent = mom,
                isCurrent = ym == highlightMonth,
            )
        }
    }

    /** 按账本时区汇总净收支，空月份补零。退款通过原单所属月区分当月和跨月。 */
    fun monthlyCashflow(
        range: MonthRange,
        transactions: List<Transaction>,
        originOccurredAtById: Map<Long, Long> = emptyMap(),
        currentMonth: YearMonth,
        zone: ZoneId = LedgerZone.current,
    ): List<MonthlyCashflowModel> {
        val crossYear = range.start.year != range.end.year
        val originIds = transactions.mapNotNullTo(mutableSetOf()) { it.refundOfTxId }
        val originTimes = HashMap(originOccurredAtById)
        transactions.filter { it.id in originIds }.associateTo(originTimes) { it.id to it.occurredAt }
        val months = transactions.groupBy { YearMonth.from(Instant.ofEpochMilli(it.occurredAt).atZone(zone)) }
        return range.months().map { ym ->
            val inMonth = months[ym].orEmpty()
            val expense = StatsRules.netExpenseCents(inMonth)
            val income = StatsRules.netIncomeCents(inMonth, zone, originTimes)
            MonthlyCashflowModel(
                monthKey = ym.toString(),
                label = if (crossYear) "${ym.year % 100}/${ym.monthValue}月" else "${ym.monthValue}月",
                incomeCents = income,
                expenseCents = expense,
                netCents = income - expense,
                isCurrent = ym == currentMonth,
            )
        }
    }

    /** 月度存款双向净变动柱状图数据（转入为正、转出为负、无记录月份补 0L）。 */
    fun savingsMonthBars(
        range: MonthRange,
        records: Iterable<SavingsFundRecord>,
        currentMonth: YearMonth = YearMonth.now(LedgerZone.current),
        zone: ZoneId = LedgerZone.current,
    ): List<MonthlySavingsBarModel> {
        val deltaByMonth = HashMap<YearMonth, Long>()
        for (rec in records) {
            val ym = YearMonth.from(Instant.ofEpochMilli(rec.occurredAt).atZone(zone).toLocalDate())
            deltaByMonth[ym] = (deltaByMonth[ym] ?: 0L) + rec.deltaCents
        }
        val months = range.months()
        val crossYear = range.start.year != range.end.year
        return months.map { ym ->
            val label = if (crossYear) "${ym.year % 100}/${ym.monthValue}月" else "${ym.monthValue}月"
            MonthlySavingsBarModel(
                monthKey = ym.toString(),
                label = label,
                netDeltaCents = deltaByMonth[ym] ?: 0L,
                isCurrent = ym == currentMonth,
            )
        }
    }
    /** 原型 `filterChips()`：全部 / 待核对 / AA + 每个启用钱包，计数按当月全量（未筛选前）。 */
    fun chips(accounts: List<Account>, inMonth: List<Transaction>, filter: LedgerFilter): List<FilterChipModel> {
        val base = listOf(
            FilterChipModel(LedgerFilter.FILTER_ALL, "全部", inMonth.size, filter.isAll),
            FilterChipModel(LedgerFilter.FILTER_PENDING, "待核对",
                inMonth.count { it.reviewStatus == ReviewStatus.PENDING }, filter.isPending),
            FilterChipModel(LedgerFilter.FILTER_AA, "AA",
                inMonth.count { matches(it, LedgerFilter(LedgerFilter.FILTER_AA)) }, filter.isAa),
        )
        return base + accounts.filter { it.isEnabled }.map { account ->
            val id = LedgerFilter.account(account.id).id
            FilterChipModel(id, account.name, inMonth.count { matches(it, LedgerFilter(id)) }, filter.id == id)
        }
    }
    fun matches(tx: Transaction, filter: LedgerFilter): Boolean = when {
        filter.isAll -> true
        filter.isPending -> tx.reviewStatus == ReviewStatus.PENDING
        filter.isAa -> tx.type == TxType.EXPENSE && tx.aaReceivableId != null
        else -> filter.accountId.let { tx.accountId == it || tx.targetAccountId == it }
    }
    internal fun accountWithLast4(account: Account?): String {
        if (account == null) return "未知账户"
        val last4 = account.cardLast4?.trim()?.takeIf { it.isNotEmpty() }
        return if (last4 != null && !account.name.contains(last4)) {
            "${account.name} · 尾号$last4"
        } else {
            account.name
        }
    }

    /** 账单行状态标签集合：主账单页与搜索页共用，确保同一笔流水的 AA/退款/预算/跨月标签 100% 一致。 */
    data class RowBadges(
        val isIgnored: Boolean,
        val aaBadgeText: String?,
        val aaSettled: Boolean,
        val excludeFromBudget: Boolean,
        val monthlySpread: Boolean,
        val excludeFromStats: Boolean,
        val fullyRefunded: Boolean,
        val partialRefundText: String?,
    )

    fun rowBadgesOf(
        tx: Transaction,
        aaStatusById: Map<Long, AaStatus> = emptyMap(),
        refundedByOrigin: Map<Long, Long> = emptyMap(),
    ): RowBadges {
        val refundMark = RefundFolding.markOf(tx, refundedByOrigin)
        val isAa = tx.type == TxType.EXPENSE && tx.aaReceivableId != null
        val aaSettled = isAa && aaStatusById[tx.aaReceivableId] == AaStatus.SETTLED
        val aaBadge = if (isAa) if (aaSettled) "AA制 · 已结清" else "AA制 · 未结清" else null
        return RowBadges(
            isIgnored = tx.reviewStatus == ReviewStatus.IGNORED,
            aaBadgeText = aaBadge,
            aaSettled = aaSettled,
            excludeFromBudget = tx.excludeFromBudget,
            monthlySpread = tx.monthlySpread,
            excludeFromStats = tx.excludeFromStats,
            fullyRefunded = refundMark?.fullyRefunded == true,
            partialRefundText = refundMark?.partialText,
        )
    }

    fun rowOf(
        tx: Transaction,
        byId: Map<Long, Account>,
        categories: Map<String, String>,
        originOccurredAtById: Map<Long, Long> = emptyMap(),
        zone: ZoneId = LedgerZone.current,
        aaStatusById: Map<Long, AaStatus> = emptyMap(),
        refundedByOrigin: Map<Long, Long> = emptyMap(),
    ): LedgerRowModel {
        val badges = rowBadgesOf(tx, aaStatusById, refundedByOrigin)
        val category = categories[tx.categoryId] ?: categories["uncategorized"] ?: "待分类"
        val target = tx.targetAccountId?.let { accountWithLast4(byId[it]) }
        val refundPrefix = when {
            tx.isCrossMonthRefund(originOccurredAtById[tx.refundOfTxId], zone) -> "跨月退款 · "
            tx.isRefund -> "退款 · "
            else -> ""
        }
        val aaTag = if (badges.aaBadgeText != null) " · ${badges.aaBadgeText}" else ""
        return LedgerRowModel(
            txId = tx.id,
            title = tx.itemTitle.ifBlank { tx.merchantRaw }.ifBlank { tx.merchantNormalized }.ifBlank { category },
            subtitle = refundPrefix + category + " · " + accountWithLast4(byId[tx.accountId]) + aaTag + (target?.let { " → $it" } ?: ""),
            amountCents = tx.amountCents, type = tx.type, categoryId = tx.categoryId,
            isIgnored = badges.isIgnored,
            aaBadgeText = badges.aaBadgeText, aaSettled = badges.aaSettled,
            excludeFromBudget = badges.excludeFromBudget, monthlySpread = badges.monthlySpread,
            excludeFromStats = badges.excludeFromStats,
            fullyRefunded = badges.fullyRefunded,
            partialRefundText = badges.partialRefundText,
        )
    }
    fun detail(
        tx: Transaction,
        accounts: List<Account>,
        categories: Map<String, String>,
        zone: ZoneId = LedgerZone.current,
        originOccurredAtById: Map<Long, Long> = emptyMap(),
        aaDetail: TxAaDetail? = null,
        openAaPools: List<OpenAaOption> = emptyList(),
        relatedRefunds: List<Transaction> = emptyList(),
    ): TxDetailModel {
        val byId = accounts.associateBy { it.id }
        val account = byId[tx.accountId]?.name ?: "未知账户"
        val targetAccount = tx.targetAccountId?.let { byId[it] }
        val target = targetAccount?.name
        val aaStatusMap = if (tx.aaReceivableId != null && aaDetail != null) {
            mapOf(tx.aaReceivableId to if (aaDetail.settled) AaStatus.SETTLED else AaStatus.OPEN)
        } else emptyMap()
        val refundItems = relatedRefunds
            .sortedByDescending { it.occurredAt }
            .map { refund ->
                RelatedRefundItem(
                    txId = refund.id,
                    amountCents = refund.amountCents,
                    occurredLabel = TIME.format(Instant.ofEpochMilli(refund.occurredAt).atZone(zone)),
                    balanceApplied = refund.balanceApplied,
                    isIgnored = refund.reviewStatus == ReviewStatus.IGNORED,
                    differenceCents = refund.effectiveAmountCents.takeIf {
                        it in 1L until refund.amountCents && refund.reviewStatus == ReviewStatus.USER_CONFIRMED &&
                            !refund.excludeFromStats
                    } ?: 0L,
                )
            }
        val transferTargets = if (
            tx.type == TxType.EXPENSE &&
            tx.reviewStatus != ReviewStatus.IGNORED &&
            tx.aaReceivableId == null &&
            relatedRefunds.isEmpty()
        ) {
            accounts
                .filter {
                    it.isEnabled &&
                        it.kind == AccountKind.ASSET &&
                        it.id != tx.accountId &&
                        it.accountKey != AccountKeys.EXTERNAL_TRANSFER
                }
                .map { TransferTargetOption(accountId = it.id, label = accountWithLast4(it)) }
        } else {
            emptyList()
        }
        return TxDetailModel(
            row = rowOf(tx, byId, categories, originOccurredAtById, zone, aaStatusMap),
            kicker = when (tx.type) {
                TxType.EXPENSE -> "支出 · $account"; TxType.INCOME -> "收入 · $account"; TxType.TRANSFER -> "内部转账"
            },
            occurredLabel = TIME.format(Instant.ofEpochMilli(tx.occurredAt).atZone(zone)),
            accountLabel = listOfNotNull(account, target?.let { "→ $it" }).joinToString(" "),
            categoryLabel = categories[tx.categoryId] ?: categories["uncategorized"] ?: "待分类",
            tierLabel = TIERS[tx.classifyTier] ?: "自动", itemTitle = tx.itemTitle.ifBlank { "—" },
            effectiveAmountCents = tx.effectiveAmountCents, dedupHash = tx.resolvedDedupHash().take(12),
            isTransfer = tx.type == TxType.TRANSFER,
            categories = categories.entries.map { it.key to it.value },
            canConvertTransferToExpense = tx.type == TxType.TRANSFER &&
                tx.reviewStatus != ReviewStatus.IGNORED &&
                targetAccount?.kind == AccountKind.ASSET,
            canConvertExpenseToTransfer = transferTargets.isNotEmpty(),
            transferTargets = transferTargets,
            canSplitAa = tx.type == TxType.EXPENSE && tx.reviewStatus != ReviewStatus.IGNORED,
            canToggleExcludeFromBudget = tx.type == TxType.EXPENSE && tx.reviewStatus != ReviewStatus.IGNORED,
            canToggleExcludeFromStats = tx.reviewStatus != ReviewStatus.IGNORED && (
                tx.type == TxType.EXPENSE ||
                    (tx.type == TxType.INCOME && tx.aaReceivableId == null && tx.refundOfTxId == null)
                ),
            rawMerchant = tx.merchantRaw.ifBlank { tx.itemTitle }.ifBlank { "—" },
            canLinkAaRepayment = tx.type == TxType.INCOME && tx.reviewStatus != ReviewStatus.IGNORED &&
                tx.aaReceivableId == null && tx.refundOfTxId == null &&
                !com.quietledger.app.core.engine.ledger.AccountRefundRules.isExplicitRefund(tx.merchantRaw),
            aaDetail = aaDetail,
            openAaPools = openAaPools,
            balanceApplied = tx.balanceApplied,
            relatedRefunds = refundItems,
        )
    }
    /** 钱包月度汇总：只按该钱包自身口径核算，内部转账不计净支出；跨月退款标记使用全量 [transactions]。 */
    fun wallet(
        account: Account, accounts: List<Account>, categories: Map<String, String>,
        transactions: List<Transaction>, month: YearMonth, zone: ZoneId = LedgerZone.current,
        originOccurredAtById: Map<Long, Long> = emptyMap(),
    ): WalletDetailModel {
        val start = month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val mine = transactions.filter {
            it.occurredAt in start until end && it.reviewStatus != ReviewStatus.IGNORED &&
                (it.accountId == account.id || it.targetAccountId == account.id)
        }
        // 最近流水用完整账户表解析对手方：转入行要显示来源、转出行要显示目标，单账户映射会让两侧都掉字。
        val byId = accounts.associateBy { it.id }
        val refundedByOrigin = RefundFolding.refundedByOrigin(transactions)
        return WalletDetailModel(
            accountId = account.id, name = account.name, subtitle = subtitleOf(account),
            balanceCents = account.balanceCents,
            monthExpenseCents = mine.filter { it.accountId == account.id && it.countsInNetExpense }
                .sumOf { it.effectiveAmountCents },
            monthIncomeCents = StatsRules.netIncomeCents(
                mine.filter { it.accountId == account.id },
                zone = zone,
                originOccurredAtById = originOccurredAtById,
            ),
            recent = RefundFolding.visible(mine).sortedByDescending { it.occurredAt }.take(RECENT_LIMIT)
                .map { rowOf(it, byId, categories, originOccurredAtById, zone, refundedByOrigin = refundedByOrigin) },
            canCalibrate = WalletCalibration.accepts(account.balanceCents ?: 0L),
        )
    }
    /** 副标题示例取自冻结令牌：储蓄卡 · 尾号 4601 / 含零钱通 / 含余额宝。 */
    fun subtitleOf(account: Account): String = when (account.type) {
        // 原型 `sub="储蓄卡 · 尾号 4601"`：卡种固定「储蓄卡」，DB 的 `bankName`（如「招商银行」）只用于账户名，不进副标题。
        AccountType.BANK_CARD -> "储蓄卡" + (account.cardLast4?.let { " · 尾号 $it" } ?: "")
        AccountType.WECHAT_BALANCE -> "含零钱通"; AccountType.ALIPAY_BALANCE -> "含余额宝"
        AccountType.CAMPUS_CARD -> "历史账户 · 手动维护"
        AccountType.ALIPAY_HUABEI -> "待还"
    }
}
/** 账单数据装配：按月时间窗 Room Flow + flatMapLatest 切月，UI 不碰 SQL、无需手动 refresh。 */
class LedgerViewModel(
    private val db: AppDatabase,
    private val zone: ZoneId = LedgerZone.current,
    private val appContext: android.content.Context? = null,
    val merchantGroups: MerchantGroups = MerchantGroups(appContext),
) : ViewModel() {
    internal val shopBook = shopBooks(db, merchantGroups, zone)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, 0), null)

    private val selectedMonth = MutableStateFlow(YearMonth.now(zone))
    private val selectedFilter = MutableStateFlow(LedgerFilter())
    private val expenseChartRangeFlow = MutableStateFlow(MonthRangeSpec.defaultSixMonths(YearMonth.now(zone)))
    private val savingsChartRangeFlow = MutableStateFlow(MonthRangeSpec.defaultSixMonths(YearMonth.now(zone)))

    private val savingsSnapshotFlow: StateFlow<SavingsFundStore.Snapshot> =
        if (appContext != null) {
            kotlinx.coroutines.flow.flow {
                emit(SavingsFundStore.snapshot(appContext))
                SavingsFundStore.revision.collect {
                    emit(SavingsFundStore.snapshot(appContext))
                }
            }.flowOn(Dispatchers.IO)
                .stateIn(
                    scope = viewModelScope,
                    started = SharingStarted.WhileSubscribed(5_000),
                    initialValue = SavingsFundStore.Snapshot(0L, emptyList()),
                )
        } else {
            MutableStateFlow(SavingsFundStore.Snapshot(0L, emptyList()))
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val monthTransactionsWithAaFlow: Flow<Triple<List<Transaction>, Map<Long, AaStatus>, Map<String, Long>>> = combine(
        combine(selectedMonth, expenseChartRangeFlow) { target, expRange -> target to expRange }
            .flatMapLatest { (target, expRange) ->
                val minMonth = minOf(target.minusMonths(6), expRange.start.minusMonths(1))
                val maxMonth = maxOf(target, expRange.end)
                val start = minMonth.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
                val end = maxMonth.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
                db.transactionDao().observeBetween(start, end - 1).map { list ->
                    val domain = list.map { it.toDomain() }
                    val byMonth = domain.asSequence().filter { it.countsInNetExpense }
                        .groupingBy { YearMonth.from(Instant.ofEpochMilli(it.occurredAt).atZone(zone)).toString() }
                        .fold(0L) { sum, tx -> sum + tx.effectiveAmountCents }
                    // 保留整个区间的流水，月度收支图需要历史月份的收入、退款和转账信息。
                    domain to byMonth
                }
            },
        db.ledgerExtrasDao().observeAllAaReceivables(),
    ) { (txs, netByMonth), aaList ->
        Triple(txs, aaList.associate { it.id to it.status }, netByMonth)
    }.flowOn(Dispatchers.Default)

    val state: StateFlow<LedgerUiState> = combine(
        combine(
            db.accountDao().observeAccounts(),
            db.accountDao().observeCategories(),
            monthTransactionsWithAaFlow,
            selectedMonth,
            selectedFilter,
        ) { accountEntities, categoryEntities, txBundle, target, currentFilter ->
            LedgerBaseInputs(accountEntities, categoryEntities, txBundle, target, currentFilter)
        },
        combine(
            savingsSnapshotFlow,
            expenseChartRangeFlow,
            savingsChartRangeFlow,
        ) { snap, expRange, savRange ->
            Triple(snap, expRange, savRange)
        },
    ) { base, (savingsSnap, expRange, savRange) ->
        val (txs, aaStatusById, netByMonth) = base.txBundle
        val start = base.target.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = base.target.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val originIds = txs.mapNotNullTo(mutableSetOf()) { it.refundOfTxId }
        val originOccurredAtById = txs.filter { it.id in originIds }.associateTo(mutableMapOf()) { it.id to it.occurredAt }
        (originIds - originOccurredAtById.keys).chunked(800).forEach { ids ->
            db.transactionDao().findByIds(ids).associateTo(originOccurredAtById) { it.id to it.occurredAt }
        }
        LedgerPresenter.present(
            accounts = base.accounts.map { it.toDomain() },
            categories = base.categories.associate { it.id to it.name },
            // 月份列表、分类与总支出仍按原来的选中月切片统计。
            transactions = StatsRules.within(txs, start, end),
            cashflowTransactions = txs,
            month = base.target,
            filter = base.filter,
            nowMillis = System.currentTimeMillis(),
            zone = zone,
            originOccurredAtById = originOccurredAtById,
            aaStatusById = aaStatusById,
            sixMonthNetExpenseByKey = netByMonth,
            savingsSnapshot = savingsSnap,
            expenseChartRange = expRange,
            savingsChartRange = savRange,
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = LedgerUiState(),
        )

    private data class LedgerBaseInputs(
        val accounts: List<AccountEntity>,
        val categories: List<com.quietledger.app.core.database.entity.CategoryEntity>,
        val txBundle: Triple<List<Transaction>, Map<Long, AaStatus>, Map<String, Long>>,
        val target: YearMonth,
        val filter: LedgerFilter,
    )

    private val _detail = MutableStateFlow<LedgerDetail?>(null)
    val detail: StateFlow<LedgerDetail?> = _detail.asStateFlow()
    private var detailLoad: Job? = null
    private var requestedTx: Long? = null
    private var requestedWallet: Long? = null

    fun setExpenseChartRange(range: MonthRange) {
        val maxMonth = YearMonth.now(zone)
        if (MonthRangeSpec.normalizeAndValidate(range.start, range.end, maxMonth) is MonthRangeValidation.Valid) {
            expenseChartRangeFlow.value = range
        }
    }

    fun resetExpenseChartRange() {
        expenseChartRangeFlow.value = MonthRangeSpec.defaultSixMonths(YearMonth.now(zone))
    }

    fun setSavingsChartRange(range: MonthRange) {
        val maxMonth = YearMonth.now(zone)
        if (MonthRangeSpec.normalizeAndValidate(range.start, range.end, maxMonth) is MonthRangeValidation.Valid) {
            savingsChartRangeFlow.value = range
        }
    }

    fun resetSavingsChartRange() {
        savingsChartRangeFlow.value = MonthRangeSpec.defaultSixMonths(YearMonth.now(zone))
    }

    fun applySavingsTransfer(
        context: android.content.Context,
        deltaCents: Long,
        note: String = "",
        nowMillis: Long = System.currentTimeMillis(),
        onDone: (String) -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                SavingsFundStore.applyTransfer(context, deltaCents, note, nowMillis)
            }
            result.problem?.let { onDone(it); return@launch }
            val action = if (deltaCents >= 0L) "已转入" else "已转出"
            onDone("存款基金$action ${Money.formatYuan(deltaCents)}")
        }
    }

    fun calibrateSavingsBalance(
        context: android.content.Context,
        targetTotalCents: Long,
        note: String = "",
        nowMillis: Long = System.currentTimeMillis(),
        onDone: (String) -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                SavingsFundStore.calibrateBalance(context, targetTotalCents, note, nowMillis)
            }
            result.problem?.let { onDone(it); return@launch }
            onDone("存款基金已修改为 ${Money.formatYuan(targetTotalCents)}")
        }
    }

    fun deleteSavingsRecord(
        context: android.content.Context,
        recordId: String,
        onDone: (String) -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                SavingsFundStore.deleteRecord(context, recordId)
            }
            result.problem?.let { onDone(it); return@launch }
            onDone("已删除该笔记录，余额已重算")
        }
    }

    fun shiftMonth(delta: Int) {
        val next = selectedMonth.value.plusMonths(delta.toLong())
        if (next <= YearMonth.now(zone)) {
            selectedMonth.value = next
        }
    }
    /** 直达指定年月；拒绝未来月份，确保不会切换到本月之后。 */
    fun selectMonth(target: YearMonth) {
        if (target <= YearMonth.now(zone)) {
            selectedMonth.value = target
        }
    }
    /** 界面侧两个月切换按钮；[shiftMonth] 仍是唯一实现入口，避免两处预算 `canGoNext` 判定。 */
    fun shiftMonthPrev() = shiftMonth(-1)
    fun shiftMonthNext() { if (state.value.canGoNext) shiftMonth(1) }
    /**
     * 余额校准：只接受非负整数分（[WalletCalibration.accepts]），落库后由 Room Flow 自动刷新账单页。
     * 账户取自当前打开的 [LedgerDetail.Wallet]——校准入口只存在于钱包弹层内，调用方无需再传 id。
     * 负债账户填的是「待还」正数，同样走这里，不加负号（`Account.balanceCents` 契约）。
     */
    fun calibrateBalance(cents: Long) {
        val accountId = (_detail.value as? LedgerDetail.Wallet)?.model?.accountId ?: return
        if (!WalletCalibration.accepts(cents)) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                db.accountDao().updateBalance(accountId, cents, System.currentTimeMillis())
            }
            QuietLedgerApp.notifyLedgerChanged()
            if (requestedWallet == accountId) openWallet(accountId)
        }
    }
    fun selectFilter(id: String) { selectedFilter.value = LedgerFilter(id) }
    fun closeDetail() {
        detailLoad?.cancel()
        requestedTx = null
        requestedWallet = null
        _detail.value = null
    }

    /**
     * 删除一笔流水（账单详情页的「删除」）。
     *
     * 删除 = 流水删掉 **+ 余额回滚**（已校准账户才动）。理由见 [TxRemoval] 的类注释：
     * 只删行不退钱，账本与钱包就永久对不上。
     *
     * @param onDone 无论成功失败都会调用一次，参数是要给用户看的提示文案。
     */
    fun removeTx(txId: Long, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { TxRemovalLedger.remove(db, txId) }
            if (result !is TxRemovalLedger.Result.Rejected) {
                if (requestedTx == txId) closeDetail()
            }
            onDone(formatRemoveMessage(result, cascadeRefunds = false))
        }
    }

    /** 删除原支出下被折叠的某条关联退款，并立即刷新原支出详情页。 */
    fun removeRelatedRefund(originTxId: Long, refundTxId: Long, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { TxRemovalLedger.remove(db, refundTxId) }
            if (result !is TxRemovalLedger.Result.Rejected) {
                if (requestedTx == originTxId) openTx(originTxId)
            }
            onDone(formatRemoveMessage(result, cascadeRefunds = false))
        }
    }

    /** 连同关联退款一并删除原支出，彻底打通折叠退款下的删除闭环。 */
    fun removeTxWithRefunds(originTxId: Long, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { TxRemovalLedger.removeWithRefunds(db, originTxId) }
            if (result !is TxRemovalLedger.Result.Rejected) {
                if (requestedTx == originTxId) closeDetail()
            }
            onDone(formatRemoveMessage(result, cascadeRefunds = true))
        }
    }

    private fun formatRemoveMessage(
        result: TxRemovalLedger.Result,
        cascadeRefunds: Boolean,
    ): String = when (result) {
        is TxRemovalLedger.Result.Rejected -> TxRemoval.rejectionText(result.reason)
        is TxRemovalLedger.Result.Removed -> {
            val prefix = if (cascadeRefunds) "已连同关联退款一并删除" else "已删除"
            when (result.reason) {
                TxRemovalLedger.NoBalanceReason.NOT_APPLIED -> "$prefix，该笔入账未计入余额，钱包余额未变动"
                TxRemovalLedger.NoBalanceReason.WALLET_UNCALIBRATED -> "$prefix，余额未变动（该钱包未校准）"
            }
        }
        is TxRemovalLedger.Result.RemovedWithBalance -> {
            val total = result.rolledBack.values.sum()
            val prefix = if (cascadeRefunds) "已连同关联退款一并删除" else "已删除"
            if (total == 0L) {
                "$prefix，收支抵消后钱包余额净变动 ¥0.00"
            } else {
                val money = (if (total >= 0) "+¥" else "-¥") +
                    com.quietledger.app.core.model.Money.format(kotlin.math.abs(total))
                val action = if (cascadeRefunds) "余额已重算" else "余额已退回"
                "$prefix，$action $money"
            }
        }
    }

    data class BatchRemoveResult(
        val removedCount: Int,
        val skippedCount: Int,
        val rolledBackTotalCents: Long,
    )

    /** 批量删除流水：先子后父排序（退款/AA 回款优先于原支出），逐条走 [TxRemovalLedger.remove] 保障余额与重算守恒。 */
    fun removeTxs(txIds: Set<Long>, onDone: (String) -> Unit) {
        if (txIds.isEmpty()) return
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) { removeTxsInTx(txIds) }
            val msg = if (res.skippedCount > 0) {
                "已删除 ${res.removedCount} 笔，跳过 ${res.skippedCount} 笔（含未结清 AA 或关联退款）"
            } else {
                "已删除 ${res.removedCount} 笔流水"
            }
            onDone(msg)
        }
    }

    suspend fun removeTxsInTx(
        txIds: Set<Long>,
        nowMillis: Long = System.currentTimeMillis(),
    ): BatchRemoveResult {
        if (txIds.isEmpty()) return BatchRemoveResult(0, 0, 0L)
        val rows = db.transactionDao().findByIds(txIds.toList())
        val sorted = rows.sortedBy { row ->
            val isChild = row.refundOfTxId != null || (row.type == TxType.INCOME && row.aaReceivableId != null)
            if (isChild) 0 else 1
        }
        var removed = 0
        var skipped = 0
        var rolledBack = 0L
        for (row in sorted) {
            when (val r = TxRemovalLedger.remove(db, row.id, nowMillis)) {
                is TxRemovalLedger.Result.Removed -> removed++
                is TxRemovalLedger.Result.RemovedWithBalance -> {
                    removed++
                    rolledBack += r.rolledBack.values.sum()
                }
                is TxRemovalLedger.Result.Rejected -> skipped++
            }
        }
        return BatchRemoveResult(removed, skipped, rolledBack)
    }

    /** 修改已入账流水的分类与商户名称，并同步写入商户记忆。 */
    fun updateTx(
        txId: Long,
        categoryId: String,
        merchant: String,
        applyToFuture: Boolean = true,
        nowMillis: Long = System.currentTimeMillis(),
        onDone: (String) -> Unit,
    ) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                updateTxWithFutureInTx(txId, categoryId, merchant, applyToFuture, nowMillis)
            }
            SyncTrace("manual").event("edit", "tx" to txId, "saved" to (result != null), "memoryUpdated" to (result?.memoryUpdated == true))
            if (result != null) {
                if (requestedTx == txId) openTx(txId)
                onDone(
                    if (result.memoryUpdated) {
                        "已归为「${result.categoryName}」，后续同名新账单将自动同步"
                    } else {
                        "已归为「${result.categoryName}」（仅修改当前账单）"
                    },
                )
            } else {
                onDone("未找到该笔流水")
            }
        }
    }

    data class UpdateTxOutcome(
        val categoryName: String,
        val memoryUpdated: Boolean,
        val historyUpdatedCount: Int = 0,
    )

    /** 持久化修改单笔流水的分类与商户名，并按默认规则同步写入商户记忆（仅作用于后续同名新账单）。 */
    suspend fun updateTxInTx(
        txId: Long,
        categoryId: String,
        merchant: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = updateTxWithFutureInTx(txId, categoryId, merchant, applyToFuture = true, nowMillis) != null

    /**
     * 单事务更新当前流水的展示别名与分类，严禁篡改原 `merchantRaw`/`merchantNormalized`，
     * 也不批量改动历史已入账账单；仅当 [applyToFuture] 为 `true` 时写入商户记忆以同步后续同名新账单。
     */
    suspend fun updateTxWithFutureInTx(
        txId: Long,
        categoryId: String,
        merchant: String,
        applyToFuture: Boolean = true,
        nowMillis: Long = System.currentTimeMillis(),
    ): UpdateTxOutcome? = db.withTransaction {
        val existing = db.transactionDao().findById(txId) ?: return@withTransaction null
        val origRaw = existing.merchantRaw.ifBlank { existing.itemTitle }
        val origNorm = existing.merchantNormalized.ifBlank { MerchantNormalizer.normalize(origRaw) }
        val trimmedInput = merchant.trim()
        val displayAlias = if (trimmedInput.isBlank() || trimmedInput == origRaw) "" else trimmedInput
        val newItemTitle = if (displayAlias.isNotBlank()) displayAlias else origRaw
        val finalCategory = categoryId.ifBlank { existing.categoryId }

        db.transactionDao().updateAliasAndCategory(
            id = txId,
            itemTitle = newItemTitle,
            categoryId = finalCategory,
            tier = ClassifyTier.TIER1_MEMORY,
            status = ReviewStatus.USER_CONFIRMED,
        )

        var memoryUpdated = false
        if (applyToFuture && origNorm.isNotBlank() && origRaw.trim() !in PLACEHOLDER_MERCHANTS) {
            val allowMemoryWrite = existing.type != TxType.TRANSFER &&
                (finalCategory != "social_transfer" || displayAlias.isNotBlank()) &&
                (finalCategory != "uncategorized" || displayAlias.isNotBlank())
            if (allowMemoryWrite) {
                runCatching {
                    com.quietledger.app.feature.capture.LedgerCaptureBridge.upsertMemoryWithAlias(
                        db = db,
                        rawMerchant = origRaw,
                        categoryId = finalCategory,
                        nowMillis = nowMillis,
                        displayAlias = displayAlias,
                        normalizedKey = origNorm,
                        accountId = existing.accountId,
                        txType = existing.type.name,
                    )
                    memoryUpdated = true
                }
            }
        }
        val categoryName = db.accountDao().observeCategories().first().firstOrNull { it.id == finalCategory }?.name ?: finalCategory
        UpdateTxOutcome(categoryName = categoryName, memoryUpdated = memoryUpdated, historyUpdatedCount = 0)
    }

    private suspend fun upsertMerchantMemory(rawMerchant: String, categoryId: String, nowMillis: Long) {
        val norm = MerchantNormalizer.normalize(rawMerchant)
        if (norm.isBlank()) return
        val hits = runCatching { db.ledgerExtrasDao().findMerchantMemory(norm) }.getOrNull()?.hitCount ?: 0
        runCatching {
            val mem = MemoryWriter.recordCorrection(rawMerchant, categoryId, nowMillis, hits)
            db.ledgerExtrasDao().upsertMerchantMemory(
                MerchantMemoryEntity(mem.merchantNormalized, mem.categoryId, mem.hitCount, mem.lastUsedAt),
            )
        }
    }

    private companion object {
        val PLACEHOLDER_MERCHANTS = setOf("支付", "付款", "微信支付", "付款成功", "支付成功", "消费", "商户", "支付宝")
    }

    /** 将资产账户间的内部转账改回普通支出，并在单事务内原子回滚原目标账户入账余额。 */
    fun convertTransferToExpense(
        txId: Long,
        nowMillis: Long = System.currentTimeMillis(),
        onDone: (String) -> Unit,
    ) {
        viewModelScope.launch {
            val converted = withContext(Dispatchers.IO) {
                convertTransferToExpenseInTx(txId, nowMillis)
            }
            if (converted) {
                if (requestedTx == txId) openTx(txId)
                onDone("已改为普通支出并回滚转入账户余额")
            } else {
                onDone("该笔流水不支持改为普通支出")
            }
        }
    }

    suspend fun convertTransferToExpenseInTx(
        txId: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = db.withTransaction {
        val existing = db.transactionDao().findById(txId) ?: return@withTransaction false
        if (existing.reviewStatus == ReviewStatus.IGNORED) return@withTransaction false
        val targetId = existing.targetAccountId ?: return@withTransaction false
        if (existing.type != TxType.TRANSFER) return@withTransaction false
        val targetAccount = db.accountDao().getAll().firstOrNull { it.id == targetId }
            ?: return@withTransaction false
        if (targetAccount.kind != AccountKind.ASSET) return@withTransaction false

        // 入库时没动过余额的行（CSV 未同步余额 / 云闪付账单页等），目标账户当初也没加钱，不能再扣回。
        if (existing.balanceApplied) {
            db.accountDao().applyBalanceDelta(targetId, -existing.amountCents, nowMillis)
        }
        db.transactionDao().updateCrossSourceMerge(
            id = existing.id,
            type = TxType.EXPENSE,
            effectiveAmountCents = existing.amountCents,
            accountId = existing.accountId,
            targetAccountId = null,
            merchantRaw = existing.merchantRaw,
            merchantNormalized = existing.merchantNormalized,
            itemTitle = existing.itemTitle,
            orderId = existing.orderId,
            enrichmentState = existing.enrichmentState,
            mergedRolesMask = existing.mergedRolesMask,
        )
        val verdict = if (existing.categoryId == "social_transfer" || existing.categoryId == "uncategorized") {
            runCatching {
                com.quietledger.app.feature.capture.LedgerCaptureBridge.classify(
                    db,
                    com.quietledger.app.feature.capture.LedgerCaptureBridge.rulesJson,
                    existing.merchantRaw,
                    existing.amountCents,
                    existing.occurredAt,
                    accountId = existing.accountId,
                    txType = TxType.EXPENSE,
                )
            }.getOrNull()
        } else {
            null
        }
        val finalCategory = verdict?.categoryId ?: existing.categoryId.takeIf { it != "social_transfer" } ?: "uncategorized"
        db.transactionDao().updateClassification(
            id = existing.id,
            categoryId = finalCategory,
            tier = verdict?.tier ?: existing.classifyTier,
            status = ReviewStatus.USER_CONFIRMED,
            isFirstSeen = verdict?.isFirstSeen ?: existing.isFirstSeen,
        )
        if (existing.merchantRaw.isNotBlank() && finalCategory != "uncategorized" && finalCategory != "social_transfer") {
            runCatching {
                com.quietledger.app.feature.capture.LedgerCaptureBridge.upsertMemoryWithAlias(
                    db = db,
                    rawMerchant = existing.merchantRaw,
                    categoryId = finalCategory,
                    nowMillis = nowMillis,
                    accountId = existing.accountId,
                    txType = TxType.EXPENSE.name,
                )
            }
        }
        true
    }

    sealed interface ConvertToTransferResult {
        data class Converted(val targetAccountLabel: String, val balanceUpdated: Boolean) : ConvertToTransferResult
        data class Rejected(val reason: String) : ConvertToTransferResult
    }

    /** 将普通支出转为流向指定资产钱包的内部转账，并在单事务内按原 balanceApplied 为目标钱包入账。 */
    fun convertExpenseToTransfer(
        txId: Long,
        targetAccountId: Long,
        nowMillis: Long = System.currentTimeMillis(),
        onDone: (String) -> Unit,
    ) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                convertExpenseToTransferInTx(txId, targetAccountId, nowMillis)
            }
            SyncTrace("manual").event(
                "convert_to_transfer",
                "tx" to txId,
                "target" to targetAccountId,
                "ok" to (result is ConvertToTransferResult.Converted),
            )
            when (result) {
                is ConvertToTransferResult.Converted -> {
                    if (requestedTx == txId) openTx(txId)
                    onDone(
                        if (result.balanceUpdated) {
                            "已转为内部转账（→ ${result.targetAccountLabel}）并同步入账"
                        } else {
                            "已转为内部转账（→ ${result.targetAccountLabel}）"
                        },
                    )
                }
                is ConvertToTransferResult.Rejected -> onDone(result.reason)
            }
        }
    }

    suspend fun convertExpenseToTransferInTx(
        txId: Long,
        targetAccountId: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): ConvertToTransferResult = db.withTransaction {
        val existing = db.transactionDao().findById(txId)
            ?: return@withTransaction ConvertToTransferResult.Rejected("未找到该笔流水")
        if (existing.reviewStatus == ReviewStatus.IGNORED) {
            return@withTransaction ConvertToTransferResult.Rejected("已忽略的流水不支持转为内部转账")
        }
        if (existing.type != TxType.EXPENSE) {
            return@withTransaction ConvertToTransferResult.Rejected("仅支出流水支持转为内部转账")
        }
        if (existing.aaReceivableId != null) {
            return@withTransaction ConvertToTransferResult.Rejected("已拆 AA 的账单请先取消 AA 再转为内部转账")
        }
        if (db.transactionDao().findRefundIds(txId).isNotEmpty()) {
            return@withTransaction ConvertToTransferResult.Rejected("存在关联退款的支出不支持转为内部转账")
        }
        val targetAccount = db.accountDao().findById(targetAccountId)?.toDomain()
            ?: return@withTransaction ConvertToTransferResult.Rejected("目标钱包不存在")
        if (!targetAccount.isEnabled ||
            targetAccount.kind != AccountKind.ASSET ||
            targetAccount.id == existing.accountId ||
            targetAccount.accountKey == AccountKeys.EXTERNAL_TRANSFER
        ) {
            return@withTransaction ConvertToTransferResult.Rejected("请选择有效的转入资产钱包")
        }

        // 转出账户当初入库时已按 balanceApplied 扣减过余额，故只需与 convertTransferToExpenseInTx 严格互逆地加回目标账户。
        var balanceUpdated = false
        if (existing.balanceApplied) {
            balanceUpdated = db.accountDao().applyBalanceDelta(targetAccount.id, existing.amountCents, nowMillis) > 0
        }
        db.transactionDao().updateCrossSourceMerge(
            id = existing.id,
            type = TxType.TRANSFER,
            effectiveAmountCents = 0L,
            accountId = existing.accountId,
            targetAccountId = targetAccount.id,
            merchantRaw = existing.merchantRaw,
            merchantNormalized = existing.merchantNormalized,
            itemTitle = existing.itemTitle,
            orderId = existing.orderId,
            enrichmentState = existing.enrichmentState,
            mergedRolesMask = existing.mergedRolesMask,
        )
        db.transactionDao().updateClassification(
            id = existing.id,
            categoryId = "social_transfer",
            tier = existing.classifyTier,
            status = ReviewStatus.USER_CONFIRMED,
            isFirstSeen = false,
        )
        db.transactionDao().updateExcludeFromBudget(existing.id, false)
        db.transactionDao().updateExcludeFromStats(existing.id, false)
        ConvertToTransferResult.Converted(
            targetAccountLabel = LedgerPresenter.accountWithLast4(targetAccount),
            balanceUpdated = balanceUpdated,
        )
    }

    /** 按总人数拆 AA（可在详情页初次拆分、修改人数或调至 1 人取消 AA）。 */
    fun splitAaByHeadcount(
        txId: Long,
        headcount: Int,
        nowMillis: Long = System.currentTimeMillis(),
        onDone: (String) -> Unit,
    ) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { splitAaByHeadcountInTx(txId, headcount, nowMillis) }
            SyncTrace("manual").event("split_aa", "tx" to txId, "saved" to ok, "people" to headcount)
            if (ok) {
                if (requestedTx == txId) openTx(txId)
                onDone(if (headcount == 1) "已取消 AA，还原为普通账单" else "已按 $headcount 人拆分 AA")
            } else if (headcount == 1) {
                val hasRepaid = withContext(Dispatchers.IO) {
                    val aaId = db.transactionDao().findById(txId)?.aaReceivableId ?: return@withContext false
                    db.transactionDao().sumAaRepaid(aaId) > 0L
                }
                onDone(
                    if (hasRepaid) "已有核销回款，请先删除对应回款后再取消 AA"
                    else "当前账单未处于 AA 状态，无法取消",
                )
            } else {
                onDone("无法按 $headcount 人拆分（已收款大于新待收或流水类型不支持）")
            }
        }
    }

    suspend fun splitAaByHeadcountInTx(
        txId: Long,
        headcount: Int,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = db.withTransaction {
        val row = db.transactionDao().findById(txId) ?: return@withTransaction false
        val existingAaId = row.aaReceivableId
        val alreadyRepaid = if (existingAaId != null) db.transactionDao().sumAaRepaid(existingAaId) else 0L
        if (headcount == 1) {
            if (existingAaId == null || alreadyRepaid > 0L) return@withTransaction false
            db.transactionDao().clearAaReceivable(txId)
            db.ledgerExtrasDao().deleteAaReceivable(existingAaId)
            LedgerReconciler.recalculateOriginEffectiveInTx(db, txId)
            return@withTransaction true
        }
        val domain = row.toDomain()
        val outcome = AaRules.splitByHeadcount(domain, headcount, alreadyRepaidCents = alreadyRepaid)
        if (outcome !is AaRules.SplitOutcome.Split) return@withTransaction false
        val aaId = if (existingAaId != null) {
            db.ledgerExtrasDao().updateAaReceivable(
                id = existingAaId,
                totalPaidCents = outcome.receivable.totalPaidCents,
                selfShareCents = outcome.receivable.selfShareCents,
                remainingCents = outcome.receivable.remainingCents,
                headcount = headcount,
                status = outcome.receivable.status,
            )
            existingAaId
        } else {
            db.ledgerExtrasDao().insertAaReceivable(
                com.quietledger.app.core.database.entity.AaReceivableEntity(
                    originTxId = txId,
                    totalPaidCents = outcome.receivable.totalPaidCents,
                    selfShareCents = outcome.receivable.selfShareCents,
                    remainingCents = outcome.receivable.remainingCents,
                    headcount = headcount,
                    status = outcome.receivable.status,
                    createdAt = nowMillis,
                ),
            )
        }
        db.transactionDao().applyAaSplit(txId, outcome.tx.effectiveAmountCents, aaId, ReviewStatus.USER_CONFIRMED)
        LedgerReconciler.recalculateOriginEffectiveInTx(db, txId)
        LedgerReconciler.recalculateAaPoolInTx(db, aaId)
        LedgerReconciler.revisitAaTransfersInTx(db, outcome.receivable, row.occurredAt, nowMillis)
        true
    }

    /** 标记 AA 已结清：严禁改动钱包余额，按实收重定最终自付额并重算原支出净额。 */
    fun markAaSettled(txId: Long, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { markAaSettledInTx(txId) }
            SyncTrace("manual").event("settle_aa", "tx" to txId, "saved" to ok)
            if (ok) {
                if (requestedTx == txId) openTx(txId)
                onDone("已标记 AA 结清，净支出已按实收重算")
            } else {
                onDone("未找到对应 AA 记录")
            }
        }
    }

    suspend fun markAaSettledInTx(txId: Long): Boolean = db.withTransaction {
        val row = db.transactionDao().findById(txId) ?: return@withTransaction false
        val aaId = row.aaReceivableId ?: return@withTransaction false
        val pool = db.ledgerExtrasDao().findAaReceivable(aaId) ?: return@withTransaction false
        val repaid = db.transactionDao().sumAaRepaid(aaId)
        val finalSelfShare = (pool.totalPaidCents - repaid).coerceAtLeast(0L)
        db.ledgerExtrasDao().settleAaPool(aaId, finalSelfShare, 0L, AaStatus.SETTLED)
        LedgerReconciler.recalculateOriginEffectiveInTx(db, txId)
        true
    }

    /** 切换「非本月预算」标记：仅影响月预算/今日可花，不影响账户余额、总净资产与月度真实支出。 */
    fun setBudgetMode(txId: Long, mode: BudgetMode, remember: Boolean, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { setBudgetModeInTx(txId, mode, remember) }
            SyncTrace("manual").event("budget", "tx" to txId, "saved" to ok, "mode" to mode.name, "remember" to remember)
            if (ok) {
                if (requestedTx == txId) openTx(txId)
                com.quietledger.app.QuietLedgerApp.notifyLedgerChanged()
            }
            onDone(if (ok) "已保存预算方式 · ${mode.label}" else "账单已变化，请重新打开")
        }
    }

    private fun canRememberBudget(row: TransactionEntity) = row.merchantNormalized.isNotBlank() &&
        !com.quietledger.app.feature.capture.AlipayCmbCrossMerger.isPlaceholderMerchant(row.merchantRaw)

    suspend fun setBudgetModeInTx(txId: Long, mode: BudgetMode, remember: Boolean): Boolean = db.withTransaction {
        val dao = db.transactionDao()
        val row = dao.findById(txId) ?: return@withTransaction false
        if (row.type != TxType.EXPENSE || row.reviewStatus == ReviewStatus.IGNORED ||
            (remember && !canRememberBudget(row))) return@withTransaction false
        dao.setBudget(txId, mode == BudgetMode.SPREAD, mode == BudgetMode.EXCLUDED, locked = true)
        if (remember) {
            dao.saveMerchantBudget(com.quietledger.app.core.database.entity.MerchantBudgetEntity(
                row.accountId, row.merchantNormalized, mode.name))
        } else if (canRememberBudget(row)) {
            dao.clearMerchantBudget(row.accountId, row.merchantNormalized)
        }
        true
    }

    fun setExcludeFromBudget(txId: Long, excluded: Boolean, onDone: (String) -> Unit = {}) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { setExcludeFromBudgetInTx(txId, excluded) }
            if (ok) {
                if (requestedTx == txId) openTx(txId)
                com.quietledger.app.QuietLedgerApp.notifyLedgerChanged()
                onDone(if (excluded) "已标记为非本月预算" else "已恢复计入本月预算")
            }
        }
    }

    suspend fun setExcludeFromBudgetInTx(txId: Long, excluded: Boolean): Boolean = db.withTransaction {
        val row = db.transactionDao().findById(txId) ?: return@withTransaction false
        if (row.type != TxType.EXPENSE || row.reviewStatus == ReviewStatus.IGNORED) return@withTransaction false
        db.transactionDao().setBudget(txId, spread = false, excluded = excluded, locked = true)
        true
    }

    /** 切换「非本月支出 / 非本月收入」统计排除标记：仅影响月净支出/净收入统计，总支出/总收入、预算及账户余额不变。 */
    fun toggleExcludeFromStats(txId: Long, onDone: (String) -> Unit = {}) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { toggleExcludeFromStatsInTx(txId) }
            SyncTrace("manual").event("statistics", "tx" to txId, "excluded" to result?.first)
            if (result != null) {
                if (requestedTx == txId) openTx(txId)
                com.quietledger.app.QuietLedgerApp.notifyLedgerChanged()
                val label = when {
                    result.second == TxType.EXPENSE && result.first -> "已标记为非本月支出"
                    result.second == TxType.EXPENSE -> "已恢复计入本月净支出"
                    result.first -> "已标记为非本月收入"
                    else -> "已恢复计入本月净收入"
                }
                onDone(label)
            }
        }
    }

    suspend fun toggleExcludeFromStatsInTx(txId: Long): Pair<Boolean, TxType>? = db.withTransaction {
        val row = db.transactionDao().findById(txId) ?: return@withTransaction null
        if (row.reviewStatus == ReviewStatus.IGNORED) return@withTransaction null
        val eligible = row.type == TxType.EXPENSE ||
            (row.type == TxType.INCOME && row.aaReceivableId == null && row.refundOfTxId == null)
        if (!eligible) return@withTransaction null
        val next = !row.excludeFromStats
        db.transactionDao().updateExcludeFromStats(txId, next)
        next to row.type
    }

    /** 账单详情中为收入流水手动关联「AA回款」。 */
    fun linkAaRepayment(txId: Long, aaId: Long, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val result = db.withTransaction { LedgerReconciler.linkAaInTx(db, txId, aaId) }
            val ok = result == LedgerReconciler.AaLink.SAVED
            SyncTrace("manual").event("link_aa", "tx" to txId, "saved" to ok, "aa" to aaId)
            if (requestedTx == txId) openTx(txId)
            if (ok) QuietLedgerApp.notifyLedgerChanged()
            onDone(result.message)
        }
    }

    suspend fun linkAaRepaymentInTx(txId: Long, aaId: Long): Boolean = db.withTransaction {
        LedgerReconciler.linkAaInTx(db, txId, aaId) == LedgerReconciler.AaLink.SAVED
    }

    fun linkRefund(refundId: Long, option: RefundOption, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val linked = withContext(Dispatchers.IO) {
                ReceivedRefund.link(db, refundId, option, merchantGroups.read())
            }
            SyncTrace("manual").event("refund_link", "tx" to refundId, "saved" to linked, "origin" to option.originId)
            if (linked) {
                QuietLedgerApp.notifyLedgerChanged()
                if (requestedTx == refundId) openTx(option.originId)
                onDone("已关联退款，账户余额未变")
            } else {
                if (requestedTx == refundId) openTx(refundId)
                onDone("账单已变更，请重新选择原支出")
            }
        }
    }

    fun confirmRefundAsOrdinaryIncome(refundId: Long, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val confirmed = withContext(Dispatchers.IO) { ReceivedRefund.confirmAsOrdinaryIncome(db, refundId) }
            SyncTrace("manual").event("refund_income", "tx" to refundId, "saved" to confirmed)
            if (confirmed) {
                QuietLedgerApp.notifyLedgerChanged()
                if (requestedTx == refundId) openTx(refundId)
                onDone("已按普通收入入账")
            } else {
                if (requestedTx == refundId) openTx(refundId)
                onDone("账单已变更，无法按普通收入入账")
            }
        }
    }

    fun openTx(txId: Long, startInLinkRefund: Boolean = false) {
        detailLoad?.cancel()
        requestedTx = txId
        requestedWallet = null
        detailLoad = viewModelScope.launch {
            val accounts = db.accountDao().getAll().map { it.toDomain() }
            val categories = db.accountDao().getCategories().associate { it.id to it.name }
            db.transactionDao().findById(txId)?.let { entity ->
                val domain = entity.toDomain()
                val originOccurredAtById = entity.refundOfTxId?.let { originId ->
                    db.transactionDao().findById(originId)?.let { mapOf(it.id to it.occurredAt) }
                }.orEmpty()
                val aaDetail = if (entity.type == TxType.EXPENSE && entity.aaReceivableId != null) {
                    db.ledgerExtrasDao().findAaReceivable(entity.aaReceivableId)?.let { pool ->
                        val repaid = db.transactionDao().sumAaRepaid(pool.id)
                        TxAaDetail(
                            aaId = pool.id,
                            headcount = pool.headcount,
                            totalPaidCents = pool.totalPaidCents,
                            selfShareCents = pool.selfShareCents,
                            repaidCents = repaid,
                            remainingCents = pool.remainingCents,
                            settled = pool.status == AaStatus.SETTLED,
                        )
                    }
                } else null
                val openPools = if (entity.type == TxType.INCOME && entity.reviewStatus != ReviewStatus.IGNORED) {
                    val dateFmt = DateTimeFormatter.ofPattern("M月d日", Locale.SIMPLIFIED_CHINESE)
                    db.ledgerExtrasDao().findAaByStatus(AaStatus.OPEN).map { pool ->
                        val orig = db.transactionDao().findById(pool.originTxId)
                        val whenLabel = orig?.let { dateFmt.format(Instant.ofEpochMilli(it.occurredAt).atZone(zone)) }.orEmpty()
                        val title = orig?.let { it.merchantRaw.ifBlank { it.itemTitle }.ifBlank { it.merchantNormalized } }.orEmpty().ifBlank { "AA 垫付" }
                        val repaid = db.transactionDao().sumAaRepaid(pool.id)
                        OpenAaOption(pool.id, pool.originTxId, whenLabel, title, pool.totalPaidCents, repaid, pool.remainingCents, pool.headcount)
                    }
                } else emptyList()
                val relatedRefunds = if (entity.type == TxType.EXPENSE) {
                    val refundIds = db.transactionDao().findRefundIds(txId)
                    if (refundIds.isEmpty()) emptyList() else db.transactionDao().findByIds(refundIds).map { it.toDomain() }
                } else emptyList()
                val options = if (ReceivedRefund.canLinkManually(entity)) withContext(Dispatchers.IO) {
                    ReceivedRefund.options(db, entity, allowWithoutRefundWord = true, manualSearch = true,
                        groups = merchantGroups.read())
                } else null
                _detail.value = LedgerDetail.Tx(
                    model = LedgerPresenter.detail(
                        domain, accounts, categories, zone, originOccurredAtById, aaDetail, openPools, relatedRefunds,
                    ).copy(
                    refundOptions = options,
                    budgetDays = Instant.ofEpochMilli(entity.occurredAt).atZone(zone).toLocalDate().let {
                        it.lengthOfMonth() - it.dayOfMonth + 1
                    },
                    canRememberBudget = canRememberBudget(entity),
                    defaultBudget = db.transactionDao().merchantBudget(entity.accountId, entity.merchantNormalized),
                ),
                    startInLinkRefund = startInLinkRefund && options != null,
                )
            }
        }
    }
    fun openWallet(accountId: Long) {
        detailLoad?.cancel()
        requestedTx = null
        requestedWallet = accountId
        detailLoad = viewModelScope.launch {
            val target = selectedMonth.value
            val accounts = db.accountDao().getAll().map { it.toDomain() }
            val account = accounts.firstOrNull { it.id == accountId && it.isEnabled } ?: return@launch
            val categories = db.accountDao().getCategories().associate { it.id to it.name }
            val txs = walletTxWithCrossMonthRefunds(target)
            val refundOriginIds = txs.mapNotNull { it.refundOfTxId }.distinct()
            val originOccurredAtById = if (refundOriginIds.isEmpty()) {
                emptyMap()
            } else {
                db.transactionDao().findByIds(refundOriginIds).associate { it.id to it.occurredAt }
            }
            _detail.value = LedgerDetail.Wallet(
                LedgerPresenter.wallet(account, accounts, categories, txs, target, zone, originOccurredAtById),
            )
        }
    }
    private suspend fun walletTxWithCrossMonthRefunds(target: YearMonth): List<Transaction> {
        val start = target.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val monthEnd = target.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        val end = maxOf(monthEnd, System.currentTimeMillis() + 86_400_000L)
        return db.transactionDao().findBetween(start, end).map { it.toDomain() }
    }
}
private fun AccountEntity.toDomain(): Account = Account(
    id, name, type, kind, accountKey, bankName, cardLast4, balanceCents, isIncludedInNetWorth, isEnabled, updatedAt,
)
private fun TransactionEntity.toDomain(): Transaction {
    // 脏数据防御：TRANSFER 但无 targetAccountId 时降级 EXPENSE，防 Transaction init 校验崩溃。
    val safeType = if (type == TxType.TRANSFER && targetAccountId == null) TxType.EXPENSE else type
    return Transaction(
        id = id, type = safeType, amountCents = amountCents, effectiveAmountCents = effectiveAmountCents,
        accountId = accountId,
        targetAccountId = if (safeType == TxType.TRANSFER) targetAccountId else null,
        orderId = orderId, merchantRaw = merchantRaw,
        merchantNormalized = merchantNormalized, itemTitle = itemTitle, categoryId = categoryId,
        classifyTier = classifyTier, isFirstSeen = isFirstSeen, reviewStatus = reviewStatus,
        enrichmentState = enrichmentState, refundOfTxId = refundOfTxId, aaReceivableId = aaReceivableId,
        dedupHash = dedupHash, occurredAt = occurredAt, createdAt = createdAt,
        excludeFromBudget = excludeFromBudget, excludeFromStats = excludeFromStats, monthlySpread = monthlySpread,
        balanceApplied = balanceApplied,
    )
}
