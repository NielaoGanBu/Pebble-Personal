package com.quietledger.app.feature.ledger.ledger

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.feature.ledger.common.*

internal val pineButton: Color @Composable get() =
    if (QuietLedgerTheme.isDark) Color(0xFF26674F) else Color(0xFF194336)

@Composable
internal fun SmallAction(text: String, modifier: Modifier = Modifier, primary: Boolean = false,
                         enabled: Boolean = true, compact: Boolean = false, onClick: () -> Unit) {
    val c = QuietLedgerTheme.colors
    val pill = compact && !primary
    val height = when { pill -> 30.dp; compact -> 38.dp; else -> 44.dp }
    val hitArea = if (compact) Modifier.minimumInteractiveComponentSize() else Modifier
    Box(modifier.then(hitArea).heightIn(min = height).widthIn(min = if (pill) 64.dp else 0.dp)
        .clip(if (pill) Dimens.pillShape else RoundedCornerShape(13.dp))
        .background(if (primary && enabled) pineButton else c.fill)
        .clickable(enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 12.dp, vertical = if (pill) 4.dp else 8.dp), contentAlignment = Alignment.Center) {
        QuietLedgerText(text, token = TypeTokens.button,
            color = if (!enabled) c.labelSecondary else if (primary) Color.White else c.green)
    }
}

@Composable
internal fun ShopInput(value: String, hint: String, modifier: Modifier = Modifier,
                       decimal: Boolean = false, onChange: (String) -> Unit) {
    val c = QuietLedgerTheme.colors
    BasicTextField(value, { onChange(it.replace("\n", "").take(80)) }, modifier
        .semantics { contentDescription = hint }.clip(RoundedCornerShape(13.dp)).background(c.fill)
        .heightIn(min = 44.dp).padding(horizontal = 12.dp, vertical = 9.dp),
        textStyle = TypeTokens.subheadline.style.copy(color = c.label), singleLine = true,
        cursorBrush = SolidColor(c.green), keyboardOptions = KeyboardOptions(
            keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Text
        ), decorationBox = { inner ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) QuietLedgerText(hint, token = TypeTokens.footnote, color = c.labelSecondary, maxLines = 1)
                inner()
            }
        })
}

@Composable
internal fun ShopTabs(labels: List<String>, active: Int, modifier: Modifier = Modifier,
                      onSummary: Boolean = false, onSelect: (Int) -> Unit) {
    val c = QuietLedgerTheme.colors
    val shape = if (onSummary) Dimens.pillShape else RoundedCornerShape(12.dp)
    val dark = QuietLedgerTheme.isDark
    val track = when {
        !onSummary -> c.fill
        dark -> Color(0xFF293B37)
        else -> Color(0xFFCFDCD5)
    }
    val indicator = when {
        !onSummary -> c.bgSecondary
        dark -> Color(0xFF4B635C)
        else -> Color(0xFFF9FBF8)
    }
    BoxWithConstraints(modifier.clip(shape).background(track).padding(if (onSummary) 2.dp else 3.dp)) {
        val width = maxWidth / labels.size
        val offset by animateDpAsState(width * active.coerceAtLeast(0), spring(.78f, 1500f), label = "shopFilter")
        if (active >= 0) Box(Modifier.matchParentSize()) {
            Box(Modifier.offset(x = offset).fillMaxHeight().width(width)
                .clip(if (onSummary) Dimens.pillShape else RoundedCornerShape(10.dp)).background(indicator))
        }
        Row(Modifier.fillMaxWidth()) {
            labels.forEachIndexed { index, label ->
                val chosen = active == index
                Box(Modifier.weight(1f).heightIn(min = if (onSummary) 24.dp else 36.dp)
                    .selectable(selected = chosen, role = Role.Tab, indication = null,
                        interactionSource = remember { MutableInteractionSource() }) { onSelect(index) }
                    .padding(vertical = if (onSummary) 3.dp else 7.dp),
                    contentAlignment = Alignment.Center) {
                    QuietLedgerText(label, token = TypeTokens.labelSmall.copy(weight = if (chosen) 650 else 550),
                        color = when {
                            onSummary && chosen -> if (dark) c.label else Color(0xFF28483E)
                            onSummary -> if (dark) Color(0xFFCDDBD6) else Color(0xFF465D54)
                            chosen -> c.green
                            else -> c.labelSecondary
                        })
                }
            }
        }
    }
}

internal fun searchRefunds(all: List<RefundOption>, extended: Boolean, search: String, date: String, paid: String): List<RefundOption> {
    val key = merchantKey(search)
    val amount = Money.fromYuan(paid.trim())
    val d = date.trim().replace(Regex("[./月]"), "-").removeSuffix("日")
    return all.filter { option ->
        val day = option.day.takeLast(5)
        val short = day.split("-").joinToString("-") { it.trimStart('0') }
        (extended || option.withinMonth) && (paid.isBlank() || amount == option.paidCents) &&
            (d.isBlank() || day == d || short == d || option.day == d) &&
            (key.isEmpty() || merchantKey(option.search).contains(key))
    }
}

@Composable
internal fun ColumnScope.RefundPicker(
    title: String, account: String, cents: Long, options: List<RefundOption>,
    onBack: () -> Unit, onClose: () -> Unit, onLink: (RefundOption) -> Unit,
    onOrdinary: (() -> Unit)? = null, held: Boolean = false,
) {
    val c = QuietLedgerTheme.colors
    var searching by remember { mutableStateOf(false) }
    var extended by remember { mutableStateOf(false) }
    var keyword by remember { mutableStateOf("") }
    var date by remember { mutableStateOf("") }
    var paid by remember { mutableStateOf("") }
    var selected by remember(options) { mutableStateOf<RefundOption?>(null) }
    var ordinary by remember { mutableStateOf(false) }
    val choice = selected
    val back = {
        when { choice != null -> selected = null; ordinary -> ordinary = false
            searching -> searching = false; else -> onBack() }
    }
    BackHandler(onBack = back)
    val shown = remember(options, searching, extended, keyword, date, paid) {
        if (searching) searchRefunds(options, extended, keyword, date, paid)
        else ReceivedRefund.recommended(options)
    }
    SubPageNavBar(when {
        ordinary -> "按普通收入入账"
        choice != null -> "确认退款关联"
        searching -> "查找其他支出"
        else -> "关联原支出"
    }, back, onClose)
    val state = rememberLazyListState()
    LaunchedEffect(choice, searching, keyword, date, paid, extended, ordinary) { state.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = state,
        verticalArrangement = Arrangement.spacedBy(7.dp)) {
        item {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.green.copy(.09f))
                .padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    QuietLedgerText(title.ifBlank { "退款到账" }, token = TypeTokens.subheadline,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    QuietLedgerText(account, token = TypeTokens.labelSmall, color = c.labelSecondary)
                }
                QuietLedgerText("+${Money.formatYuan(cents)}", token = TypeTokens.netWorth, color = c.green)
            }
        }
        when {
            ordinary -> item {
                QuietLedgerText("将这笔到账计入净收入，不抵扣任何消费，不再增加账户余额。", token = TypeTokens.footnote)
            }
            choice != null -> item {
                RefundRow(choice, true, back)
                val after = (choice.paidCents - choice.refunded - cents).coerceAtLeast(0L)
                Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AmountRow("原始消费", choice.paidCents)
                    AmountRow("此前已退", choice.refunded)
                    AmountRow("本次退款", -cents)
                    AmountRow("退款后实际支出", after, true)
                    if (choice.incomeCents > 0L)
                        AmountRow(if (choice.crossMonth) "跨月退款计入净收入" else "差额计入净收入", choice.incomeCents)
                    QuietLedgerText(if (held) "确认后按原支出的余额记录处理，请勿重复记账。" else "已到账，关联不会再次增加余额。",
                        token = TypeTokens.footnote, color = c.labelSecondary)
                }
            }
            else -> {
                if (searching) {
                    item {
                        ShopTabs(listOf("近 30 天", "近 90 天"), if (extended) 1 else 0, Modifier.fillMaxWidth()) { extended = it == 1 }
                        Spacer(Modifier.height(7.dp))
                        ShopInput(keyword, "搜索商家、别名或归并名称", Modifier.fillMaxWidth()) { keyword = it }
                        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ShopInput(date, "日期  如 12-03", Modifier.weight(1f)) { date = it }
                            ShopInput(paid, "原订单金额", Modifier.weight(1f), decimal = true) { paid = it }
                        }
                    }
                    item {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            QuietLedgerText("同账户 · ${shown.size} 笔可关联", Modifier.weight(1f), TypeTokens.footnote, c.labelSecondary)
                            SmallAction("清空筛选") { keyword = ""; date = ""; paid = "" }
                        }
                    }
                } else {
                    item { QuietLedgerText("智能推荐  ·  近 30 天", token = TypeTokens.captionStrong, color = c.labelSecondary) }
                }
                if (shown.isEmpty()) item {
                    QuietLedgerText(if (searching) "未找到符合筛选条件的支出，请核对账户、日期和可退金额。"
                        else "没有合适的推荐，可按商家、日期或金额手动查找。", token = TypeTokens.footnote, color = c.labelSecondary)
                }
                items(shown, key = { it.originId }) { option -> RefundRow(option, false) { selected = option } }
                if (!searching) item { SmallAction("查找其他支出  ›", Modifier.fillMaxWidth()) { searching = true } }
                if (!searching && onOrdinary != null) item {
                    SmallAction("无对应原支出，按普通收入入账", Modifier.fillMaxWidth()) { ordinary = true }
                }
            }
        }
    }
    if (choice != null || ordinary) Row(Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        SmallAction(if (ordinary) "返回" else "更换订单", Modifier.weight(1f), onClick = back)
        SmallAction(if (ordinary) "确认计入净收入" else "确认关联退款", Modifier.weight(1.5f), primary = true) {
            if (choice != null) onLink(choice) else onOrdinary?.invoke()
        }
    }
}

@Composable
internal fun AmountRow(label: String, cents: Long, prominent: Boolean = false) {
    val c = QuietLedgerTheme.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        QuietLedgerText(label, Modifier.weight(1f), TypeTokens.footnote, c.labelSecondary)
        QuietLedgerText(Money.formatYuan(cents), token = if (prominent) TypeTokens.amount else TypeTokens.subheadline,
            color = if (prominent) c.green else c.label)
    }
}

@Composable
private fun RefundRow(option: RefundOption, chosen: Boolean, click: () -> Unit) {
    val c = QuietLedgerTheme.colors
    val shape = RoundedCornerShape(14.dp)
    Row(Modifier.fillMaxWidth().clip(shape)
        .background(if (chosen) c.green.copy(.08f) else c.bgSecondary)
        .border(1.dp, if (chosen) c.green else c.separatorSoft, shape)
        .clickable(role = Role.RadioButton, onClick = click).padding(horizontal = 11.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 5.dp)) {
            QuietLedgerText(option.merchant.ifBlank { "未识别商家" }, token = TypeTokens.subheadline,
                maxLines = if (chosen) 3 else 1, overflow = TextOverflow.Ellipsis)
            QuietLedgerText(option.date, token = TypeTokens.labelSmall, color = c.labelSecondary)
            if (option.reason.isNotEmpty()) QuietLedgerText(option.reason, token = TypeTokens.labelSmall, color = c.green)
        }
        Column(horizontalAlignment = Alignment.End) {
            QuietLedgerText("−${Money.formatYuan(option.paidCents)}", token = TypeTokens.subheadline)
            if (option.refunded > 0) QuietLedgerText("已退 ${Money.formatYuan(option.refunded)}", token = TypeTokens.labelSmall, color = c.labelSecondary)
            QuietLedgerText("可退 ${Money.formatYuan(option.available)}", token = TypeTokens.labelSmall, color = c.green)
        }
    }
}
