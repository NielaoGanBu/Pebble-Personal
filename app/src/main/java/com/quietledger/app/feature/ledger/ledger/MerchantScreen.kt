package com.quietledger.app.feature.ledger.ledger

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.feature.ledger.common.*
import java.time.Instant
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import com.quietledger.app.core.model.LedgerZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MerchantPages(
    book: ShopBook?, store: MerchantGroups?, onOpen: (Long) -> Unit, modifier: Modifier,
    header: @Composable (() -> Unit) -> Unit,
) {
    var period by rememberSaveable { mutableStateOf(ShopPeriod.MONTH) }
    var mode by rememberSaveable { mutableStateOf(CategoryExpenseMode.NET) }
    var sort by rememberSaveable { mutableStateOf(ShopSort.COUNT) }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var shopId by rememberSaveable { mutableStateOf<String?>(null) }
    var merge by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberLazyListState()
    val toggleSearch = { searching = !searching; query = "" }
    if (book == null) {
        Column(modifier.fillMaxSize().padding(horizontal = Dimens.screenPaddingX).padding(top = Dimens.pageHeadTop)) {
            header(toggleSearch)
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                QuietLedgerText("正在统计商家…", token = TypeTokens.footnote)
            }
        }
        return
    }
    val shop = remember(shopId, book) { book.rows.firstOrNull { it.shop.id == shopId }?.shop }
    val leaveDetail = { shopId = null }
    BackHandler(merge || shop != null || searching) {
        when {
            merge -> merge = false
            shop != null -> leaveDetail()
            else -> { searching = false; query = "" }
        }
    }
    if (merge) {
        MergePage(book, store, shop, modifier, { merge = false }) { key ->
            merge = false
            shopId = key
            period = ShopPeriod.ALL
            mode = CategoryExpenseMode.NET
            query = ""
            searching = false
        }
        return
    }
    if (shop != null) {
        ShopDetail(book, shop, period, mode, { period = it }, { mode = it }, leaveDetail,
            { merge = true }, onOpen, modifier)
        return
    }
    val ranking by produceState<List<ShopSummary>?>(null, book, Triple(period, mode, sort)) {
        val filter = period
        val metric = mode
        val order = sort
        value = withContext(Dispatchers.Default) { book.rank(filter, metric, order) }
    }
    val ranks = ranking.orEmpty()
    val total = remember(ranks) { ShopStats(ranks.sumOf { it.stats.count }, ranks.sumOf { it.stats.total }) }
    val found = remember(query, ranks) { ranks.filter { it.search.contains(merchantKey(query)) } }
    val c = QuietLedgerTheme.colors
    LazyColumn(modifier.fillMaxSize(), state = scroll,
        contentPadding = PaddingValues(Dimens.screenPaddingX, Dimens.pageHeadTop, Dimens.screenPaddingX, Dimens.screenPaddingBottom),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item("shopHeader") {
            header(toggleSearch)
            ShopTabs(ShopPeriod.entries.map { it.label }, period.ordinal, Modifier.fillMaxWidth().padding(top = 10.dp)) {
                period = ShopPeriod.entries[it]
            }
        }
        if (searching) item("shopSearch") { ShopInput(query, "搜索商家、别名或原始名称", Modifier.fillMaxWidth()) { query = it } }
        item("shopTotal") {
            MerchantSummary(period, mode, total, ranks.size) { mode = it }
        }
        item("shopOrder") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                QuietLedgerText("常用商家", Modifier.weight(1f), TypeTokens.netWorth)
                SmallAction("归并商家", compact = true) { merge = true }
            }
            ShopTabs(ShopSort.entries.map { it.label }, sort.ordinal, Modifier.fillMaxWidth()) {
                sort = ShopSort.entries[it]
            }
        }
        if (found.isEmpty()) item {
            Caption(when { ranking == null -> "正在统计…"; query.isNotBlank() -> "没有找到匹配的商家"
                else -> "这段时间没有有效消费，可切换时间范围。" })
        }
        itemsIndexed(found, key = { _, row -> "shop:${row.name.id}" }) { index, row ->
            val value = row.stats.order(sort)
            val max = found.first().stats.order(sort).coerceAtLeast(1)
            QuietLedgerCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().clip(Dimens.cardShape).clickable(role = Role.Button) { shopId = row.name.id }
                    .padding(horizontal = 12.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    QuietLedgerText((index + 1).toString(), token = TypeTokens.labelSmall, color = if (index < 3) c.orange else c.labelSecondary)
                    ShopIcon(row.category)
                    Column(Modifier.weight(1f)) {
                        Name(row.name.label)
                        Caption(row.category + if (row.name.group != null) " · 已归并" else "")
                        Box(Modifier.padding(top = 5.dp).fillMaxWidth().height(4.dp).clip(RoundedCornerShape(4.dp)).background(c.fill)) {
                            Box(Modifier.fillMaxHeight().fillMaxWidth((value.toFloat()/max).coerceIn(0f, 1f)).background(c.green))
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        QuietLedgerText(if (sort == ShopSort.COUNT) "$value 次" else Money.formatYuan(value), token = TypeTokens.subheadline)
                        Caption(when (sort) {
                            ShopSort.AMOUNT -> "${row.stats.count} 次"
                            ShopSort.AVERAGE -> "${row.stats.count} 次 · ${Money.formatYuan(row.stats.total)}"
                            ShopSort.COUNT -> Money.formatYuan(row.stats.total)
                        })
                    }
                    LedgerGlyph(GlyphKind.CHEVRON, c.labelSecondary, Modifier.size(13.dp))
                }
            }
        }
        item { Caption("按付款日统计。全退不计次数，部分退款扣除已退金额，净支出只计本人承担的部分。") }
    }
}

@Composable
private fun Name(text: String) = QuietLedgerText(text, token = TypeTokens.subheadline, maxLines = 2, overflow = TextOverflow.Ellipsis)

@Composable
private fun Caption(text: String) = QuietLedgerText(text, token = TypeTokens.footnote, color = QuietLedgerTheme.colors.labelSecondary)

@Composable
private fun ShopIcon(category: String) {
    val kind = when (category) {
        "餐饮" -> "dining"
        "网购" -> "shopping"
        "日用" -> "daily"
        "交通" -> "transport"
        else -> "uncategorized"
    }
    val style = LedgerVisuals.ofCategory(kind)
    Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(LedgerVisuals.container(style)),
        contentAlignment = Alignment.Center) {
        LedgerGlyph(style.kind, LedgerVisuals.foreground(style.tint), Modifier.size(20.dp))
    }
}

@Composable
private fun MerchantSummary(
    period: ShopPeriod, mode: CategoryExpenseMode, total: ShopStats, shops: Int,
    onMode: (CategoryExpenseMode) -> Unit,
) {
    val dark = QuietLedgerTheme.isDark
    val c = QuietLedgerTheme.colors
    val paper = if (dark) Color(0xFF202D29) else Color(0xFFE7EEE9)
    val text = if (dark) c.label else Color(0xFF203B33)
    val switchWidth = (110 * LocalDensity.current.fontScale.coerceIn(1f, 1.45f)).dp
    Column(Modifier.fillMaxWidth().clip(Dimens.cardShape).background(paper)
        .border(Dimens.cardBorderWidth, c.separatorSoft, Dimens.cardShape)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 6.dp)) {
            Row(Modifier.heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
                QuietLedgerText(period.label + "消费", Modifier.weight(1f), TypeTokens.subheadline, text)
                ShopTabs(CategoryExpenseMode.entries.map { it.label }, mode.ordinal,
                    Modifier.width(switchWidth), onSummary = true) { onMode(CategoryExpenseMode.entries[it]) }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                QuietLedgerText(Money.formatYuan(total.total), token = TypeTokens.overviewValue, color = text)
                MerchantLandscape(Modifier.weight(1f).padding(start = 8.dp))
            }
        }
        Box(Modifier.padding(horizontal = 16.dp).padding(bottom = 13.dp)) {
            ShopMetrics(listOf("消费商家" to "$shops 家", "消费次数" to "${total.count} 次",
                "平均每笔" to Money.formatYuan(total.average)))
        }
    }
}

@Composable
private fun ShopMetrics(values: List<Pair<String,String>>) {
    val c = QuietLedgerTheme.colors
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        values.forEach { (name, value) ->
            Column(Modifier.weight(1f)) {
                QuietLedgerText(name, token = TypeTokens.labelSmall, color = c.labelSecondary)
                QuietLedgerText(value, token = TypeTokens.subheadline, color = c.label)
            }
        }
    }
}

@Composable
private fun ShopTop(title: String, back: () -> Unit, action: String, run: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        SmallAction("‹ 返回", compact = true, onClick = back)
        QuietLedgerText(title, token = TypeTokens.netWorth)
        SmallAction(action, compact = true, onClick = run)
    }
}

private val dayLabel = DateTimeFormatter.ofPattern("M月d日")
private val orderLabel = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")

@Composable
private fun ShopDetail(
    book: ShopBook, shop: ShopName, period: ShopPeriod, mode: CategoryExpenseMode,
    onPeriod: (ShopPeriod) -> Unit, onMode: (CategoryExpenseMode) -> Unit,
    back: () -> Unit, merge: () -> Unit, open: (Long) -> Unit, modifier: Modifier,
) {
    var month by rememberSaveable(shop.id) { mutableStateOf<String?>(null) }
    val c = QuietLedgerTheme.colors
    val all = remember(shop.id, book) { book.rows.filter { it.shop.id == shop.id } }
    val rows = remember(all, period, month) {
        all.filter { if (month != null) YearMonth.from(it.day).toString() == month else it.day >= period.from(book.today) }
    }
    val stats = remember(rows, mode) { rows.stats(mode) }
    val counted = remember(rows, mode) { rows.filter { it.amount(mode) > 0 } }
    val bars = remember(all, mode) {
        (5 downTo 0).map { n ->
            val ym = YearMonth.from(book.today).minusMonths(n.toLong())
            ym to all.filter { YearMonth.from(it.day) == ym }.stats(mode).total
        }
    }
    val label = month ?: period.label
    Column(modifier.fillMaxSize().padding(horizontal = Dimens.screenPaddingX)) {
        ShopTop("商家详情", back, "归并", merge)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 28.dp)) {
            item {
                QuietLedgerCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            ShopIcon(all.first().category)
                            Column(Modifier.weight(1f)) {
                                Name(shop.label)
                                Caption(shop.group?.let { "已归并 ${book.groups[it]?.size} 个名称" } ?: all.first().category)
                            }
                            SmallAction(mode.label + " ›", compact = true) {
                                onMode(if (mode == CategoryExpenseMode.NET) CategoryExpenseMode.TOTAL else CategoryExpenseMode.NET)
                            }
                        }
                        ShopTabs(ShopPeriod.entries.map { it.label }, if (month == null) period.ordinal else -1, Modifier.fillMaxWidth()) {
                            month = null
                            onPeriod(ShopPeriod.entries[it])
                        }
                        Caption("$label · ${mode.label}")
                        QuietLedgerText(Money.formatYuan(stats.total), token = TypeTokens.walletBalance)
                        ShopMetrics(listOf("消费次数" to "${stats.count} 次", "平均每笔" to Money.formatYuan(stats.average),
                            "最近消费" to (counted.firstOrNull()?.day?.format(dayLabel) ?: "—")))
                        Caption("首次消费 ${counted.lastOrNull()?.day?.format(dayLabel) ?: "—"}    已退款 ${Money.formatYuan(rows.sumOf { it.refunded })}")
                    }
                }
            }
            item {
                QuietLedgerCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        Name("近六个月趋势")
                        Caption(if (month != null) "再次点击选中的月份可取消筛选" else "点选月份查看消费明细")
                        val peak = bars.maxOf { it.second }.coerceAtLeast(1)
                        Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.Bottom) {
                            bars.forEach { (ym, amount) ->
                                val active = (month ?: if (period == ShopPeriod.MONTH) YearMonth.from(book.today).toString() else "") == ym.toString()
                                Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                                    .semantics { selected = active }.clickable { month = if (month == ym.toString()) null else ym.toString() },
                                    horizontalAlignment = Alignment.CenterHorizontally) {
                                    QuietLedgerText(if (amount == 0L) "—" else Money.format(amount), token = TypeTokens.caption2,
                                        color = c.labelSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Box(Modifier.padding(vertical = 5.dp).width(22.dp)
                                        .height((amount.toFloat() / peak * 70f).coerceAtLeast(3f).dp)
                                        .clip(RoundedCornerShape(5.dp)).background(if (active) c.green else c.green.copy(.27f)))
                                    QuietLedgerText("${ym.monthValue}月", token = TypeTokens.labelSmall, color = if (active) c.green else c.labelSecondary)
                                }
                            }
                        }
                    }
                }
            }
            item { Name("$label 消费明细 · ${rows.size} 笔流水") }
            if (rows.isEmpty()) item { Caption("这段时间没有消费") }
            items(rows, key = { it.id }) { row ->
                QuietLedgerCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().clip(Dimens.cardShape).clickable { open(row.id) }.padding(13.dp),
                        horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Name(row.shop.raw.ifBlank { row.shop.title })
                            Caption("${orderLabel.format(Instant.ofEpochMilli(row.stamp).atZone(LedgerZone.current))} · ${row.account}")
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Name("−${Money.formatYuan(row.paid)}")
                            if (row.refunded > 0) Caption("已退 ${Money.formatYuan(row.refunded)}")
                            if (row.net != row.gross) Caption("净支出 ${Money.formatYuan(row.net)}")
                        }
                    }
                }
            }
            item { Caption("消费金额按原订单抵扣退款。已全退的订单保留明细，跨月退款不改历史月报。") }
        }
    }
}

// 汇总、明细标题、每行商家和金额共用两条对齐线。
private val mergeInset = 16.dp

@Composable
private fun MergeLines(keys: Set<String>, members: List<ShopSummary>, modifier: Modifier) {
    val c = QuietLedgerTheme.colors
    val byKey = remember(members) { members.associateBy { it.name.key } }
    Box(modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        LazyColumn(Modifier.fillMaxWidth().quietLedgerCard(QuietLedgerTheme.isDark),
            contentPadding = PaddingValues(horizontal = mergeInset, vertical = 4.dp)) {
            item {
                Row(Modifier.fillMaxWidth().padding(vertical = 9.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Caption("商家明细 · ${keys.size} 家")
                    Caption("净支出")
                }
            }
            items(keys.toList(), key = { it }) { key ->
                val shop = byKey[key]
                Box(Modifier.fillMaxWidth().height(.5.dp).background(c.separator))
                Row(Modifier.fillMaxWidth().heightIn(min = 42.dp).padding(vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    QuietLedgerText(shop?.name?.title ?: key, Modifier.weight(1f), TypeTokens.subheadline)
                    QuietLedgerText(Money.formatYuan(shop?.stats?.total ?: 0L), token = TypeTokens.subheadline)
                }
            }
        }
    }
}

@Composable
private fun MergePage(
    book: ShopBook, store: MerchantGroups?, initial: ShopName?, modifier: Modifier,
    back: () -> Unit, onSaved: (String?) -> Unit,
) {
    val c = QuietLedgerTheme.colors
    val scope = rememberCoroutineScope()
    val seed = initial?.takeIf { it.key.isNotBlank() && it.group == null }
    var picked by rememberSaveable { mutableStateOf(listOfNotNull(seed?.key)) }
    var label by rememberSaveable { mutableStateOf(seed?.title.orEmpty()) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val pendingName = removing ?: label.trim()
    val chosen = removing?.let { book.groups[it] }.orEmpty().ifEmpty { picked.toSet() }
    val members = book.originals.filter { it.name.key in chosen }
    val summary = ShopStats(members.sumOf { it.stats.count }, members.sumOf { it.stats.total })
    fun clear() { picked = emptyList(); query = ""; label = "" }
    fun toggle(row: ShopSummary) {
        val key = row.name.key
        val prev = book.originals.firstOrNull { it.name.key == picked.firstOrNull() }?.name?.title
        picked = if (key in picked) picked - key else picked + key
        if (label.isBlank() || label == prev || picked.isEmpty())
            label = book.originals.firstOrNull { it.name.key == picked.firstOrNull() }?.name?.title.orEmpty()
    }
    fun save() {
        val name = pendingName
        val keys = chosen.toSet()
        val remove = removing != null
        if (busy || store == null) return
        busy = true
        scope.launch {
            val error = store.change(name, keys, remove)
            busy = false
            if (error == null) {
                QuietToastController.show(if (remove) "已解除归并" else "已归并，原账单名称保留")
                onSaved(if (remove) null else "group:$name")
            } else QuietToastController.show(error)
        }
    }
    val sources = rememberLazyListState()
    val preview = confirm || removing != null
    val cancel = { confirm = false; removing = null }
    BackHandler(preview || busy) { if (!busy) cancel() }
    Column(modifier.fillMaxSize().padding(horizontal = Dimens.screenPaddingX).imePadding()) {
        ShopTop(when { removing != null -> "解除归并"; confirm -> "确认归并"; else -> "商家归并" },
            { if (!busy) { if (preview) cancel() else back() } },
            if (preview) "取消" else "清空", { if (!busy) { if (preview) cancel() else clear() } })
        if (preview) {
            QuietLedgerCard(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 10.dp)) {
                Column(Modifier.padding(horizontal = mergeInset, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    QuietLedgerText(pendingName, token = TypeTokens.amount)
                    AmountRow("合计净支出 · ${summary.count} 次", summary.total, true)
                    Caption(if (removing == null) "下列商家将统一显示在排行和退款推荐中。" else "以下名称将恢复独立统计。已关联退款不变。")
                }
            }
            MergeLines(chosen, members, Modifier.weight(1f))
        } else {
            LazyColumn(Modifier.weight(1f), state = sources,
                verticalArrangement = Arrangement.spacedBy(7.dp), contentPadding = PaddingValues(bottom = 12.dp)) {
                if (book.groups.isNotEmpty()) item { Name("已归并") }
                items(book.groups.keys.toList(), key = { "group:$it" }) { name ->
                    QuietLedgerCard(Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(11.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Name(name)
                                Caption(book.groups.getValue(name).joinToString("、") { key ->
                                    book.originals.firstOrNull { it.name.key == key }?.name?.title ?: key
                                })
                            }
                            SmallAction("解除", compact = true) { removing = name }
                        }
                    }
                }
                item {
                    QuietLedgerCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                            Name("归并后的名称 · 已选 ${picked.size} 个")
                            ShopInput(label, "输入商家名称", Modifier.fillMaxWidth()) { label = it.take(30) }
                            if (members.isNotEmpty()) Caption(members.joinToString("、") { it.name.title })
                            AmountRow("全部净支出 · ${summary.count} 次", summary.total, true)
                        }
                    }
                }
                item {
                    // 只提供勾选捷径，用户仍可取消单项并在归并前逐一核对。
                    val prefix = (picked.firstOrNull() ?: merchantKey(query)).take(2)
                    val related = book.originals.filter { it.name.group == null && it.name.key !in picked &&
                        prefix.length == 2 && it.name.key.startsWith(prefix) }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Name("选择原商家")
                        if (related.isNotEmpty()) SmallAction("选择「$prefix」相关名称", compact = true) {
                            related.forEach { toggle(it) }
                            query = ""
                        }
                    }
                    ShopInput(query, "搜索商家、别名或原始名称", Modifier.fillMaxWidth().padding(top = 7.dp)) { query = it }
                }
                val filtered = book.originals.filter { it.name.group == null && merchantKey(query) in it.search }
                if (filtered.isEmpty()) item { Caption("没有可选的独立商家") }
                items(filtered, key = { "source:${it.name.key}" }) { row ->
                    val active = row.name.key in picked
                    val shape = RoundedCornerShape(15.dp)
                    Row(Modifier.fillMaxWidth().clip(shape)
                        .background(if (active) c.green.copy(.09f) else c.bgSecondary)
                        .border(1.dp, if (active) c.green else c.separatorSoft, shape)
                        .semantics { selected = active }.clickable(role = Role.Checkbox) { toggle(row) }
                        .padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(21.dp).clip(RoundedCornerShape(6.dp))
                            .border(1.dp, if (active) c.green else c.labelSecondary, RoundedCornerShape(6.dp)),
                            contentAlignment = Alignment.Center) {
                            if (active) LedgerGlyph(GlyphKind.CHECK, c.green, Modifier.size(16.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Name(row.name.title)
                            Caption("${row.stats.count} 次 · ${row.category}")
                        }
                        Name(Money.formatYuan(row.stats.total))
                    }
                }
            }
        }
        Caption("只影响商家统计和退款推荐，保留原账单名称和分类。")
        SmallAction(when { busy -> "正在保存…"; removing != null -> "确认解除"; confirm -> "确认归并"
            else -> "预览归并结果" }, Modifier.fillMaxWidth().padding(vertical = 6.dp), primary = true, compact = true,
            enabled = !busy && (removing != null || members.size >= 2 && label.isNotBlank())) {
            if (preview) save()
            else if (book.originals.any { it.name.key !in picked && merchantKey(label) == merchantKey(it.name.title) })
                QuietToastController.show("已有同名商家，请把它一起选中或换个名称")
            else confirm = true
        }
    }
}
