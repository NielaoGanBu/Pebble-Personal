package com.quietledger.app.feature.ledger.ledger

import android.content.Context
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal typealias MerchantGroupMap = Map<String, Set<String>>

/** 仅存用户选择的归并关系，不随备份导出。 */
class MerchantGroups(private val context: Context?) {
    private val prefs by lazy { context?.getSharedPreferences("merchant_groups_v1", Context.MODE_PRIVATE) }
    private val lock = Mutex()
    private val revision = MutableStateFlow(0L)
    val changes = revision.map { read() }

    private fun snapshot(): Map<String, Set<String>> = prefs?.all.orEmpty().mapValues { (_, value) ->
        (value as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty()
    }

    suspend fun read() = withContext(Dispatchers.IO) { lock.withLock { snapshot() } }

    /** 先锁定归并，再开启 Room 事务。事务最后同步写入偏好，提交失败时恢复原快照。 */
    internal suspend fun <T> withLedgerChange(
        block: suspend (MerchantGroupMap, replace: (MerchantGroupMap) -> Unit) -> T,
    ): T = withContext(Dispatchers.IO) {
        lock.withLock {
            val before = snapshot()
            var changed = false
            fun write(groups: MerchantGroupMap) {
                val editor = checkNotNull(prefs).edit().clear()
                groups.forEach { (label, members) -> editor.putStringSet(label, members) }
                check(editor.commit()) { "商家归并设置保存失败" }
            }
            // 防止提交完成后因协程取消而只回滚偏好。
            withContext(NonCancellable) {
                try {
                    val result = block(before) { after ->
                        if (before != after) {
                            changed = true // 即使 commit 返回 false，内存也可能已变更。
                            write(after)
                        }
                    }
                    if (changed) revision.value++
                    result
                } catch (failure: Throwable) {
                    if (changed) runCatching { write(before) }.exceptionOrNull()?.let(failure::addSuppressed)
                    throw failure
                }
            }
        }
    }

    suspend fun change(label: String, members: Set<String>, remove: Boolean): String? = withContext(Dispatchers.IO) {
        lock.withLock {
            val name = label.trim()
            val selected = members.toSet()
            val store = prefs ?: return@withLock "无法读取商家设置"
            val old = snapshot()
            if (remove) {
                if (old[name] != selected) return@withLock "归并关系已变化，请重新选择"
            } else {
                if (name.length !in 1..30 || merchantKey(name).isBlank()) return@withLock "请填写有效的商家名称"
                if (selected.size < 2 || "" in selected) return@withLock "请至少选择两个商家"
                if (old.any { (n, keys) -> merchantKey(n) == merchantKey(name) || keys.any(selected::contains) })
                    return@withLock "名称或商家已被归并，请先解除原归并"
            }
            val editor = store.edit()
            if (remove) editor.remove(name) else editor.putStringSet(name, selected)
            if (!editor.commit()) {
                // commit 失败时内存仍会变更，恢复原值，避免下一次保存时带入失败操作。
                store.edit().apply { if (remove) putStringSet(name, selected) else remove(name) }.apply()
                return@withLock "商家设置保存失败，请重试"
            }
            revision.value++
            null
        }
    }
}

internal fun merchantKey(text: String) = MerchantNormalizer.normalize(text.trim()).replace(" ", "")
private val generic = setOf("待分类", "未知", "未知商户", "消费", "支出", "付款", "退款", "转账", "商户", "收款", "扫码支付", "微信支付", "支付宝", "招行", "未识别商家")

internal data class ShopName(val key: String, val title: String, val group: String?, val raw: String) {
    val label get() = group ?: title
    val id get() = group?.let { "group:$it" } ?: key
}

internal class MerchantNames(memories: List<MerchantMemoryEntity>, groups: Map<String, Set<String>>) {
    private val aliases = memories.associate { it.scopeKey() to it.displayAlias.trim() }
    private val byMember = groups.flatMap { (name, keys) -> keys.map { it to name } }.toMap()

    fun of(row: TransactionEntity, title: String = row.merchantRaw): ShopName {
        val raw = title.trim().ifBlank { row.itemTitle.trim() }
        val norm = if (title == row.merchantRaw) row.merchantNormalized.ifBlank { MerchantNormalizer.normalize(raw) }
            else MerchantNormalizer.normalize(raw)
        val alias = aliases["$norm|${row.accountId}|${row.type.name}"]
            ?: (if (row.type == TxType.INCOME) aliases["$norm|${row.accountId}|EXPENSE"] else null)
            ?: aliases["$norm|0|"]
        val clean = raw.removePrefix("微信支付").removePrefix("支付宝支付").removePrefix("财付通")
            .removePrefix("银联").trim(' ', '-', '·', '：').removeSuffix("商户收款").removeSuffix("收款方").removeSuffix("平台商户")
        val manualTitle = row.itemTitle.trim().takeIf {
            row.type == TxType.EXPENSE && row.classifyTier == ClassifyTier.TIER1_MEMORY &&
                row.reviewStatus == ReviewStatus.USER_CONFIRMED && it != raw
        }
        val display = manualTitle.orEmpty().ifBlank { alias.orEmpty() }.ifBlank { clean }.ifBlank { row.itemTitle }
        val key = merchantKey(display).takeUnless { it in generic }.orEmpty()
        return ShopName(key, if (key.isBlank()) "未识别商家" else display, byMember[key], raw)
    }
}

internal enum class ShopPeriod(val label: String) {
    MONTH("本月"), D30("近30天"), D90("近90天"), YEAR("今年"), ALL("全部");

    fun from(today: LocalDate): LocalDate = when (this) {
        MONTH -> today.withDayOfMonth(1)
        D30 -> today.minusDays(29)
        D90 -> today.minusDays(89)
        YEAR -> today.withDayOfYear(1)
        ALL -> LocalDate.MIN
    }
}
internal enum class ShopSort(val label: String) { COUNT("消费次数"), AMOUNT("消费金额"), AVERAGE("客单价") }

internal data class ShopPayment(
    val id: Long, val shop: ShopName, val category: String, val account: String,
    val day: LocalDate, val stamp: Long, val paid: Long, val refunded: Long, val net: Long, val gross: Long,
) {
    fun amount(mode: CategoryExpenseMode) = if (mode == CategoryExpenseMode.NET) net else gross
}

internal data class ShopStats(val count: Int, val total: Long) {
    val average get() = if (count == 0) 0L else (total + count / 2) / count
    fun order(sort: ShopSort) = when (sort) {
        ShopSort.COUNT -> count.toLong()
        ShopSort.AMOUNT -> total
        ShopSort.AVERAGE -> average
    }
}
internal fun List<ShopPayment>.stats(mode: CategoryExpenseMode): ShopStats =
    ShopStats(count { it.amount(mode) > 0L }, sumOf { it.amount(mode) })

internal data class ShopSummary(val name: ShopName, val category: String, val stats: ShopStats, val search: String)
internal data class ShopBook(
    val rows: List<ShopPayment>, val groups: Map<String, Set<String>>, val today: LocalDate,
) {
    val originals = rows.filter { it.shop.key.isNotEmpty() }.groupBy { it.shop.key }.values.map { list ->
        summary(list, CategoryExpenseMode.NET)
    }.sortedByDescending { it.stats.count }

    private fun summary(items: List<ShopPayment>, mode: CategoryExpenseMode): ShopSummary {
        val title = items.first().shop
        val search = items.flatMap { listOf(it.shop.raw, it.shop.title, it.shop.label) }
            .distinct().joinToString("|") { merchantKey(it) }
        return ShopSummary(title, items.groupingBy { it.category }.eachCount().maxByOrNull { it.value }?.key.orEmpty(),
            items.stats(mode), search)
    }

    fun period(period: ShopPeriod, month: YearMonth? = null): List<ShopPayment> {
        val start = month?.atDay(1) ?: period.from(today)
        val end = month?.atEndOfMonth() ?: today
        return rows.filter { it.day in start..end }
    }

    fun rank(period: ShopPeriod, mode: CategoryExpenseMode, sort: ShopSort): List<ShopSummary> =
        period(period).groupBy { it.shop.id }.values.map { summary(it, mode) }
            .filter { it.stats.count > 0 }
            .sortedWith(compareByDescending<ShopSummary> { it.stats.order(sort) }.thenByDescending { it.stats.total }.thenBy { it.name.label })

    companion object {
        fun build(
            rows: List<TransactionEntity>, memories: List<MerchantMemoryEntity>, groups: Map<String, Set<String>>,
            accounts: Map<Long, String>, categories: Map<String, String>, zone: ZoneId, today: LocalDate,
        ): ShopBook {
            val names = MerchantNames(memories, groups)
            val refunds = rows.filter { it.type == TxType.INCOME && it.refundOfTxId != null &&
                it.reviewStatus != ReviewStatus.IGNORED && it.syncKind != "AA_REFUND" }.groupBy { it.refundOfTxId }
            val payments = rows.filter { it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED }
                .map { tx ->
                    val day = LedgerZone.localDateOf(tx.occurredAt, zone)
                    val linked = refunds[tx.id].orEmpty()
                    val refunded = linked.sumOf { it.amountCents }
                    val gross = (tx.amountCents - refunded).coerceAtLeast(0)
                    // 同月已冲减 effectiveAmount。仅商家视图再抵扣跨月退款，不回写历史月报。
                    val later = linked.filter { LedgerZone.yearMonthOf(it.occurredAt, zone) > YearMonth.from(day) }.sumOf { it.amountCents }
                    val net = if (tx.excludeFromStats) 0L else (tx.effectiveAmountCents - later).coerceIn(0L, gross)
                    ShopPayment(tx.id, names.of(tx), categories[tx.categoryId] ?: "待分类",
                        accounts[tx.accountId].orEmpty(), day, tx.occurredAt, tx.amountCents, refunded, net, gross)
                }.filter { it.day <= today }.sortedByDescending { it.stamp }
            return ShopBook(payments, groups, today)
        }
    }
}

internal fun shopBooks(db: AppDatabase, groups: MerchantGroups, zone: ZoneId): Flow<ShopBook> =
    combine(db.transactionDao().observeNonIgnoredBetween(0L, Long.MAX_VALUE),
        db.ledgerExtrasDao().observeAllMerchantMemories(), groups.changes,
        db.accountDao().observeAccounts(), db.accountDao().observeCategories()
    ) { txs, aliases, saved, accounts, categories ->
        ShopBook.build(txs, aliases, saved, accounts.associate { it.id to it.name }, categories.associate { it.id to it.name },
            zone, LocalDate.now(zone))
    }.flowOn(Dispatchers.Default)
