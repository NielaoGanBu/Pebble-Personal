package com.quietledger.app.feature.ledger.ledger

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.core.ui.theme.tabularNumbers
import com.quietledger.app.feature.ledger.common.*

/** 弹层规格：保留核心令牌常量供视觉单测校验。 */
object SheetSpec {
    val GRABBER_WIDTH = 36.dp; val GRABBER_HEIGHT = 5.dp; val GRABBER_RADIUS = 3.dp
    val GRABBER_TOP = 5.dp; val GRABBER_BOTTOM = 12.dp; val PADDING_TOP = 8.dp; val TITLE_GAP = 3.dp
    val CLOSE_SIZE = Dimens.touchTargetMin; val CLOSE_FRAME = 29.dp
    val DETAIL_AMOUNT_TOP = 10.dp; val DETAIL_AMOUNT_BOTTOM = 8.dp; val ROW_PADDING_V = 12.dp
    val ROW_GAP = 16.dp; val SPLIT_TOP_GAP = 14.dp; val SPLIT_RADIUS = 11.dp
    val SPLIT_PADDING_X = 12.dp; val SPLIT_PADDING_Y = 11.dp; val SPLIT_GAP = 10.dp; val SPLIT_LABEL_GAP = 3.dp
    val HINT_RADIUS = 8.dp; val HINT_PADDING_X = 10.dp; val HINT_PADDING_Y = 9.dp; val HINT_TOP_GAP = 10.dp
    val RECENT_TITLE_TOP = 16.dp; val RECENT_TITLE_BOTTOM = 4.dp
    val DETAIL_AMOUNT = TypeToken("sheetDetailAmount", 34, 700, 40, -1.4f)
    val SPLIT_VALUE = TypeToken("sheetSplitValue", 19, 700, 24, -0.5f)
    val ROW_LABEL = TypeTokens.footnote; val ROW_VALUE = TypeTokens.subheadline
}

private enum class DetailSubPage { MAIN, EDIT_CATEGORY, SPLIT_AA, LINK_REFUND, CONVERT_TO_TRANSFER }

private object SheetPalette {
    val pineInk = Color(0xFF194336)
    val pineSoft = Color(0xFFE9F2EE)
    val cardEmbed = Color(0xFFF3F1EA)
    val dangerInk = Color(0xFFB9473B)
    val dangerSoft = Color(0xFFFCF3F2)
    val amberInk = Color(0xFFA55D14)
    val amberSoft = Color(0xFFFCF3E6)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LedgerSheet(kicker: String, title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val colors = QuietLedgerTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary, scrimColor = colors.scrim, tonalElevation = 0.dp, dragHandle = null,
    ) {
        Column(Modifier.fillMaxWidth().padding(start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX,
            top = SheetSpec.PADDING_TOP, bottom = Dimens.sheetPaddingBottom)) {
            Box(Modifier.padding(top = SheetSpec.GRABBER_TOP, bottom = SheetSpec.GRABBER_BOTTOM)
                .width(SheetSpec.GRABBER_WIDTH).height(SheetSpec.GRABBER_HEIGHT)
                .clip(RoundedCornerShape(SheetSpec.GRABBER_RADIUS)).background(colors.separator)
                .align(Alignment.CenterHorizontally))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    QuietLedgerText(kicker, token = TypeTokens.labelSmall, color = colors.labelSecondary,
                        modifier = Modifier.padding(bottom = SheetSpec.TITLE_GAP))
                    QuietLedgerText(title, token = TypeTokens.sheetTitle, color = colors.label, maxLines = 2)
                }
                SheetClose(onDismiss)
            }
            content()
        }
    }
}

@Composable private fun SheetClose(onClose: () -> Unit) =
    QuietCloseHitArea(onClose = onClose, innerSize = SheetSpec.CLOSE_FRAME)

/** 账单详情主弹窗（Level 1）与二级子页（Level 2A 拆 AA / Level 2B 改分类商户）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransactionDetailSheet(
    detail: TxDetailModel,
    onDismiss: () -> Unit,
    onDelete: (() -> Unit)? = null,
    onDeleteWithRefunds: (() -> Unit)? = null,
    onDeleteRelatedRefund: ((refundTxId: Long) -> Unit)? = null,
    onUpdate: ((categoryId: String, merchant: String, applyToFuture: Boolean) -> Unit)? = null,
    onConvertToExpense: (() -> Unit)? = null,
    onConvertToTransfer: ((targetAccountId: Long) -> Unit)? = null,
    onSplitAa: ((headcount: Int) -> Unit)? = null,
    onMarkAaSettled: (() -> Unit)? = null,
    onLinkAaRepayment: ((aaId: Long) -> Unit)? = null,
    onBudgetMode: ((BudgetMode, Boolean) -> Unit)? = null,
    onToggleExcludeFromStats: (() -> Unit)? = null,
    onLinkRefund: ((RefundOption) -> Unit)? = null,
    onConfirmRefundAsOrdinaryIncome: (() -> Unit)? = null,
    initialLinkRefund: Boolean = false,
) {
    var subPage by remember(detail.row.txId, initialLinkRefund) {
        mutableStateOf(
            if (initialLinkRefund && detail.refundOptions != null && onLinkRefund != null) {
                DetailSubPage.LINK_REFUND
            } else {
                DetailSubPage.MAIN
            },
        )
    }
    var confirming by remember(detail.row.txId) { mutableStateOf(false) }
    var confirmingRefundId by remember(detail.row.txId, detail.relatedRefunds.size) { mutableStateOf<Long?>(null) }
    var showAaPoolPicker by remember(detail.row.txId) { mutableStateOf(false) }
    val excludedBudget = detail.row.excludeFromBudget
    var editingBudget by remember(detail.row.txId) { mutableStateOf(false) }
    val currentBudget = when {
        excludedBudget -> BudgetMode.EXCLUDED
        detail.row.monthlySpread -> BudgetMode.SPREAD
        else -> BudgetMode.NORMAL
    }
    if (editingBudget && onBudgetMode != null) {
        BudgetPicker(detail, currentBudget, { editingBudget = false }) { mode, saveDefault ->
            editingBudget = false
            onBudgetMode(mode, saveDefault)
        }
    }
    var excludedStats by remember(detail.row.txId, detail.row.excludeFromStats) {
        mutableStateOf(detail.row.excludeFromStats)
    }
    var headcountDraft by remember(detail.row.txId, detail.aaDetail?.headcount) {
        mutableStateOf(detail.aaDetail?.headcount ?: 2)
    }
    var merchantDraft by remember(detail.row.txId, detail.row.title) { mutableStateOf(detail.row.title) }
    var categoryDraft by remember(detail.row.txId, detail.row.categoryId) { mutableStateOf(detail.row.categoryId) }
    var applyToFutureDraft by remember(detail.row.txId) { mutableStateOf(true) }

    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val embedBg = if (isDark) colors.fill else SheetPalette.cardEmbed
    val pinePrimary = if (isDark) colors.green else SheetPalette.pineInk
    val pineBg = if (isDark) colors.green.copy(alpha = 0.14f) else SheetPalette.pineSoft
    val dangerFg = if (isDark) colors.red else SheetPalette.dangerInk
    val dangerBg = if (isDark) colors.red.copy(alpha = 0.12f) else SheetPalette.dangerSoft
    val excludeExpenseBorder = Color(0xFFC8524B)
    val excludeExpenseBg = if (isDark) Color(0xFF3A1E1C) else Color(0xFFFDEFEA)
    val excludeExpenseFg = if (isDark) Color(0xFFE5736D) else Color(0xFFB43E38)
    val excludeBudgetFg = if (isDark) Color(0xFFF0A64A) else Color(0xFFA6600B)
    val excludeIncomeBorder = Color(0xFF1E7E5E)
    val excludeIncomeBg = if (isDark) Color(0xFF162D24) else Color(0xFFEAF6F1)
    val excludeIncomeFg = if (isDark) Color(0xFF4CC398) else Color(0xFF16684C)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary,
        scrimColor = colors.scrim,
        tonalElevation = 0.dp,
        dragHandle = null,
    ) {
        val compact = subPage == DetailSubPage.MAIN || subPage == DetailSubPage.LINK_REFUND
        val available = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp
        Column(
            Modifier.fillMaxWidth().heightIn(max = available * if (compact) .59f else .92f).padding(
                start = Dimens.sheetPaddingX,
                end = Dimens.sheetPaddingX,
                top = if (compact) 2.dp else SheetSpec.PADDING_TOP,
                bottom = if (compact) 10.dp else Dimens.sheetPaddingBottom,
            ),
        ) {
            Box(
                Modifier.padding(top = SheetSpec.GRABBER_TOP, bottom = SheetSpec.GRABBER_BOTTOM)
                    .width(SheetSpec.GRABBER_WIDTH).height(SheetSpec.GRABBER_HEIGHT)
                    .clip(RoundedCornerShape(SheetSpec.GRABBER_RADIUS)).background(colors.separator)
                    .align(Alignment.CenterHorizontally),
            )

            when (subPage) {
                DetailSubPage.MAIN -> {
                    val catStyle = LedgerVisuals.ofCategory(detail.row.categoryId)
                    // 顶部：左侧类别圆形徽章 + 支出·账户名 + 商户名，右侧圆形浅灰 ×
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(38.dp).clip(CircleShape).background(LedgerVisuals.container(catStyle)),
                            contentAlignment = Alignment.Center,
                        ) {
                            LedgerGlyph(catStyle.kind, LedgerVisuals.foreground(catStyle.tint), Modifier.size(19.dp))
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            QuietLedgerText(detail.kicker, token = TypeTokens.labelSmall, color = colors.labelSecondary,
                                modifier = Modifier.padding(bottom = 2.dp))
                            QuietLedgerText(
                                detail.row.title,
                                token = TypeTokens.subheadline.copy(sizeSp = 15, weight = 700),
                                color = colors.label,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SheetClose(onDismiss)
                    }

                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        // 统计排除与预算方式互相独立。
                        Row(
                            Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            QuietLedgerText(
                                Money.formatSigned(detail.row.amountCents, detail.row.type),
                                token = SheetSpec.DETAIL_AMOUNT.copy(sizeSp = 26, lineHeightSp = 32),
                                modifier = Modifier.weight(1f, fill = false).tabularNumbers(),
                                color = amountColor(detail.row.type, detail.row.isIgnored),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (detail.canToggleExcludeFromStats && onToggleExcludeFromStats != null) {
                                    val isIncome = detail.row.type == TxType.INCOME
                                    DetailExcludeCheckbox(
                                        label = if (isIncome) "非本月收入" else "非本月支出",
                                        checked = excludedStats,
                                        activeFg = if (isIncome) excludeIncomeFg else excludeExpenseFg,
                                        activeBg = if (isIncome) excludeIncomeBg else excludeExpenseBg,
                                        activeBorder = if (isIncome) excludeIncomeBorder else excludeExpenseBorder,
                                        inactiveBg = embedBg,
                                        borderOff = colors.separatorSoft,
                                        textOff = colors.labelSecondary,
                                    ) {
                                        excludedStats = !excludedStats
                                        onToggleExcludeFromStats()
                                    }
                                }
                            }
                        }

                        if (detail.canToggleExcludeFromBudget && onBudgetMode != null) {
                            Row(Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(15.dp))
                                .background(embedBg).clickable { editingBudget = true }.padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween) {
                                QuietLedgerText("预算方式", token = TypeTokens.footnote, color = colors.labelSecondary)
                                QuietLedgerText("${currentBudget.label}  ›", token = TypeTokens.button, color = colors.green)
                            }
                        }

                        // 信息分组卡（#F3F1EA 内嵌圆角卡）
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(15.dp))
                                .background(embedBg)
                                .padding(horizontal = 14.dp, vertical = 4.dp),
                        ) {
                            DetailRow("发生时间", detail.occurredLabel, first = true)
                            DetailRow("账户", detail.accountLabel)
                            DetailRow("分类", detail.categoryLabel + " · " + detail.tierLabel)
                            val statsAnnotated = buildAnnotatedString {
                                when {
                                    detail.row.type == TxType.INCOME && excludedStats -> {
                                        withStyle(SpanStyle(color = excludeIncomeFg, fontWeight = FontWeight.SemiBold)) {
                                            append("非本月收入（不计入本月净收入）")
                                        }
                                    }
                                    excludedStats && excludedBudget -> {
                                        withStyle(SpanStyle(color = excludeExpenseFg, fontWeight = FontWeight.SemiBold)) {
                                            append("非本月支出")
                                        }
                                        withStyle(SpanStyle(color = colors.labelSecondary)) { append(" · ") }
                                        withStyle(SpanStyle(color = excludeBudgetFg, fontWeight = FontWeight.SemiBold)) {
                                            append("非本月预算")
                                        }
                                        withStyle(SpanStyle(color = colors.labelSecondary)) { append("（仍计入总支出）") }
                                    }
                                    excludedBudget -> {
                                        withStyle(SpanStyle(color = excludeBudgetFg, fontWeight = FontWeight.SemiBold)) {
                                            append("非本月预算（仍计入真实支出）")
                                        }
                                    }
                                    excludedStats -> {
                                        withStyle(SpanStyle(color = excludeExpenseFg, fontWeight = FontWeight.SemiBold)) {
                                            append("非本月支出（不计入本月净支出）")
                                        }
                                    }
                                    detail.row.monthlySpread -> append("本月均摊 · " + effectiveLabel(detail))
                                    else -> append(effectiveLabel(detail))
                                }
                            }
                            DetailRow(
                                label = "统计与预算",
                                value = statsAnnotated,
                            )
                            DetailRow("原始摘要", detail.rawMerchant.ifBlank { detail.itemTitle })
                            DetailRow("去重指纹", detail.dedupHash + "…", mono = true)
                        }

                        // AA 垫付明细卡：横向 4 列紧凑指标格
                        detail.aaDetail?.let { aa ->
                            Spacer(Modifier.height(10.dp))
                            val aaCardBg = if (aa.settled) pineBg else colors.purple.copy(alpha = 0.08f)
                            val aaAccent = if (aa.settled) pinePrimary else colors.purple
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(aaCardBg)
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    QuietLedgerText(
                                        "AA 垫付明细 · ${aa.headcount} 人",
                                        token = TypeTokens.caption2.copy(weight = 700),
                                        color = aaAccent,
                                    )
                                    Box(
                                        Modifier.clip(Dimens.pillShape)
                                            .background(aaAccent.copy(alpha = 0.14f))
                                            .padding(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        QuietLedgerText(
                                            if (aa.settled) "已结清" else "未结清",
                                            token = TypeTokens.caption2.copy(weight = 650),
                                            color = aaAccent,
                                        )
                                    }
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    AaMetricCell("支付", "¥${Money.format(aa.totalPaidCents)}", colors.label, Modifier.weight(1f))
                                    AaMetricCell("已收", "¥${Money.format(aa.repaidCents)}", pinePrimary, Modifier.weight(1f))
                                    AaMetricCell("自付", "¥${Money.format(aa.selfShareCents)}", colors.label, Modifier.weight(1f))
                                    AaMetricCell("待收", if (aa.settled) "¥0.00" else "¥${Money.format(aa.remainingCents)}", aaAccent, Modifier.weight(1f))
                                }
                                if (!aa.settled && onMarkAaSettled != null) {
                                    Box(
                                        Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(pinePrimary)
                                            .clickable(role = Role.Button, onClick = onMarkAaSettled),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        QuietLedgerText("标记已结清（按实收定自付额）", token = TypeTokens.button, color = Color.White)
                                    }
                                }
                            }
                        }

                        // 关联退款列表（打破退款折叠导致的删除死锁：可直接删除单条退款或连同原支出一起删）
                        if (detail.relatedRefunds.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(embedBg)
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    QuietLedgerText(
                                        "关联退款 · 共 ${detail.relatedRefunds.size} 笔",
                                        token = TypeTokens.caption2.copy(weight = 700),
                                        color = pinePrimary,
                                    )
                                    QuietLedgerText(
                                        "共 +¥" + Money.format(detail.relatedRefunds.filter { !it.isIgnored }.sumOf { it.amountCents }),
                                        token = TypeTokens.caption2.copy(weight = 650),
                                        color = pinePrimary,
                                    )
                                }
                                detail.relatedRefunds.forEachIndexed { idx, refund ->
                                    if (idx > 0) {
                                        Box(Modifier.fillMaxWidth().height(Dimens.tabBarTopLine).background(colors.separatorSoft))
                                    }
                                    val isConfirmingThis = confirmingRefundId == refund.txId
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                QuietLedgerText(
                                                    "+¥${Money.format(refund.amountCents)}",
                                                    token = TypeTokens.subheadline.copy(weight = 650),
                                                    color = if (refund.isIgnored) colors.labelTertiary else pinePrimary,
                                                )
                                                if (!refund.balanceApplied || refund.isIgnored) {
                                                    Box(
                                                        Modifier.clip(Dimens.pillShape)
                                                            .background(colors.bgSecondary)
                                                            .padding(horizontal = 6.dp, vertical = 1.dp),
                                                    ) {
                                                        QuietLedgerText(
                                                            if (refund.isIgnored) "已忽略" else "未计余额",
                                                            token = TypeTokens.caption2,
                                                            color = colors.labelSecondary,
                                                        )
                                                    }
                                                }
                                            }
                                            QuietLedgerText(
                                                refund.occurredLabel,
                                                token = TypeTokens.caption2,
                                                color = colors.labelSecondary,
                                                tabular = false,
                                            )
                                            if (refund.differenceCents > 0L) {
                                                QuietLedgerText("差额计入净收入 +¥${Money.format(refund.differenceCents)}",
                                                    token = TypeTokens.footnote, color = pinePrimary)
                                            }
                                        }
                                        if (onDeleteRelatedRefund != null) {
                                            if (isConfirmingThis) {
                                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    Box(
                                                        Modifier.heightIn(min = Dimens.touchTargetMin)
                                                            .clip(RoundedCornerShape(10.dp))
                                                            .background(colors.bgSecondary)
                                                            .clickable(role = Role.Button) { confirmingRefundId = null }
                                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        QuietLedgerText("取消", token = TypeTokens.caption2.copy(weight = 600), color = colors.labelSecondary)
                                                    }
                                                    Box(
                                                        Modifier.heightIn(min = Dimens.touchTargetMin)
                                                            .clip(RoundedCornerShape(10.dp))
                                                            .background(dangerFg)
                                                            .clickable(role = Role.Button) {
                                                                confirmingRefundId = null
                                                                onDeleteRelatedRefund(refund.txId)
                                                            }
                                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        QuietLedgerText("确认删", token = TypeTokens.caption2.copy(weight = 650), color = Color.White)
                                                    }
                                                }
                                            } else {
                                                Box(
                                                    Modifier.heightIn(min = Dimens.touchTargetMin)
                                                        .clip(RoundedCornerShape(10.dp))
                                                        .background(dangerBg)
                                                        .border(1.dp, dangerFg.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
                                                        .clickable(role = Role.Button) { confirmingRefundId = refund.txId }
                                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    QuietLedgerText("删除", token = TypeTokens.caption2.copy(weight = 650), color = dangerFg)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(14.dp))

                        // 二级子页入口菜单卡片
                        if (!confirming) {
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(colors.bgSecondary)
                                    .border(1.dp, colors.separatorSoft, RoundedCornerShape(16.dp)),
                            ) {
                                var hasPrevious = false
                                if (detail.refundOptions != null && onLinkRefund != null) {
                                    SheetMenuRow("关联原支出", GlyphKind.SPLIT, pineBg, pinePrimary, false) {
                                        subPage = DetailSubPage.LINK_REFUND
                                    }
                                    hasPrevious = true
                                }
                                if (onUpdate != null) {
                                    SheetMenuRow(
                                        title = "修改分类 / 商户",
                                        glyph = GlyphKind.TAG,
                                        iconBg = pineBg,
                                        iconTint = pinePrimary,
                                        showSeparator = hasPrevious,
                                        onClick = { subPage = DetailSubPage.EDIT_CATEGORY },
                                    )
                                    hasPrevious = true
                                }
                                if (detail.canSplitAa && onSplitAa != null) {
                                    SheetMenuRow(
                                        title = if (detail.aaDetail != null) "修改 AA 人数" else "拆 AA",
                                        glyph = GlyphKind.SPLIT,
                                        iconBg = colors.purple.copy(alpha = 0.11f),
                                        iconTint = colors.purple,
                                        showSeparator = hasPrevious,
                                        onClick = { subPage = DetailSubPage.SPLIT_AA },
                                    )
                                    hasPrevious = true
                                }
                                if (detail.canConvertExpenseToTransfer && detail.transferTargets.isNotEmpty() && onConvertToTransfer != null) {
                                    SheetMenuRow(
                                        title = "改为内部转账",
                                        glyph = GlyphKind.GIFT,
                                        iconBg = pineBg,
                                        iconTint = pinePrimary,
                                        showSeparator = hasPrevious,
                                        onClick = { subPage = DetailSubPage.CONVERT_TO_TRANSFER },
                                    )
                                    hasPrevious = true
                                }
                                if (detail.canConvertTransferToExpense && onConvertToExpense != null) {
                                    SheetMenuRow(
                                        title = "改为普通支出",
                                        glyph = GlyphKind.GIFT,
                                        iconBg = embedBg,
                                        iconTint = colors.labelSecondary,
                                        showSeparator = hasPrevious,
                                        onClick = onConvertToExpense,
                                    )
                                    hasPrevious = true
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                        }

                        // 克制浅红描边删除按钮
                        if (onDelete != null && !confirming) {
                            Box(
                                Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(dangerBg)
                                    .border(1.dp, dangerFg.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
                                    .clickable(role = Role.Button) { confirming = true },
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText("删除这一笔", token = TypeTokens.buttonLarge, color = dangerFg)
                            }
                        }
                        if ((onDelete != null || onDeleteWithRefunds != null) && confirming) {
                            val hasRefunds = detail.relatedRefunds.isNotEmpty()
                            val confirmDesc = if (hasRefunds) {
                                "这一笔存在 ${detail.relatedRefunds.size} 笔关联退款，将连同关联退款一并从账本移除" +
                                    cascadeBalanceHint(detail) + "。删除后无法撤销。"
                            } else {
                                "这一笔会从账本移除" + balanceHint(detail) + "。删除后无法撤销。"
                            }
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                    .background(dangerBg)
                                    .border(1.dp, dangerFg.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
                                    .padding(horizontal = 13.dp, vertical = 12.dp),
                            ) {
                                QuietLedgerText(
                                    if (hasRefunds) "连同关联退款一并删除？" else "确定删除？",
                                    token = TypeTokens.subheadline.copy(weight = 650),
                                    color = dangerFg,
                                )
                                QuietLedgerText(
                                    confirmDesc,
                                    token = TypeTokens.caption2, color = dangerFg.copy(alpha = 0.85f),
                                    tabular = false, modifier = Modifier.padding(top = 3.dp),
                                )
                                Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(
                                        Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                                            .clip(RoundedCornerShape(12.dp)).background(colors.bgSecondary)
                                            .clickable(role = Role.Button) { confirming = false },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        QuietLedgerText("取消", token = TypeTokens.buttonLarge, color = colors.labelSecondary)
                                    }
                                    Box(
                                        Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                                            .clip(RoundedCornerShape(12.dp)).background(dangerFg)
                                            .clickable(role = Role.Button) {
                                                confirming = false
                                                if (hasRefunds && onDeleteWithRefunds != null) {
                                                    onDeleteWithRefunds()
                                                } else {
                                                    onDelete?.invoke()
                                                }
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        QuietLedgerText(
                                            if (hasRefunds) "连同关联退款一并删除" else "确认删除",
                                            token = TypeTokens.buttonLarge,
                                            color = Color.White,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                DetailSubPage.LINK_REFUND -> {
                    RefundPicker(
                        title = detail.rawMerchant.ifBlank { detail.row.title },
                        account = detail.accountLabel, cents = detail.row.amountCents,
                        options = detail.refundOptions.orEmpty(),
                        onBack = { subPage = DetailSubPage.MAIN }, onClose = onDismiss,
                        onLink = { option ->
                            subPage = DetailSubPage.MAIN
                            onLinkRefund?.invoke(option)
                        },
                        onOrdinary = onConfirmRefundAsOrdinaryIncome?.let { confirm ->
                            { subPage = DetailSubPage.MAIN; confirm() }
                        },
                    )
                }
                DetailSubPage.CONVERT_TO_TRANSFER -> {
                    SubPageNavBar("改为内部转账", onBack = { subPage = DetailSubPage.MAIN }, onClose = onDismiss)
                    CompactSummaryStrip(
                        merchant = detail.row.title,
                        amountText = Money.formatSigned(detail.row.amountCents, detail.row.type),
                        embedBg = embedBg,
                    )
                    Spacer(Modifier.height(12.dp))
                    val targets = detail.transferTargets
                    var selectedTargetId by remember(detail.row.txId, targets) {
                        mutableStateOf(if (targets.size == 1) targets.first().accountId else null)
                    }
                    val selectedTarget = targets.firstOrNull { it.accountId == selectedTargetId }
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        QuietLedgerText(
                            "选择转入的目标钱包 · ${detail.accountLabel}",
                            token = TypeTokens.footnote,
                            color = colors.labelSecondary,
                        )
                        targets.forEach { target ->
                            val active = selectedTargetId == target.accountId
                            val shape = RoundedCornerShape(14.dp)
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                                    .clip(shape).background(if (active) pineBg else embedBg)
                                    .border(1.dp, if (active) pinePrimary else colors.separatorSoft, shape)
                                    .clickable(role = Role.RadioButton) { selectedTargetId = target.accountId }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                LedgerGlyph(
                                    GlyphKind.BANK,
                                    if (active) pinePrimary else colors.labelSecondary,
                                    Modifier.size(18.dp),
                                )
                                QuietLedgerText(
                                    target.label,
                                    token = TypeTokens.subheadline.copy(weight = 650),
                                    color = if (active) pinePrimary else colors.label,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (active) {
                                    LedgerGlyph(GlyphKind.CHECK, pinePrimary, Modifier.size(16.dp))
                                }
                            }
                        }
                        selectedTarget?.let { target ->
                            val infoText = if (detail.balanceApplied) {
                                "转为「${target.label}」的内部转账：不再计入本月净支出，并将同步为其余额 +¥${Money.format(detail.row.amountCents)}。"
                            } else {
                                "转为「${target.label}」的内部转账：不再计入本月净支出（该笔原流水未计入钱包余额，不会额外增减余额）。"
                            }
                            QuietLedgerText(
                                infoText,
                                token = TypeTokens.footnote,
                                color = pinePrimary,
                                modifier = Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(pineBg)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                tabular = false,
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                                    .clip(RoundedCornerShape(14.dp)).background(embedBg)
                                    .clickable(role = Role.Button) { subPage = DetailSubPage.MAIN },
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText("返回", token = TypeTokens.buttonLarge, color = colors.labelSecondary)
                            }
                            Box(
                                Modifier.weight(1.5f).heightIn(min = Dimens.touchTargetMin)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (selectedTarget != null) pinePrimary else colors.fill)
                                    .clickable(enabled = selectedTarget != null, role = Role.Button) {
                                        selectedTarget?.let { target ->
                                            subPage = DetailSubPage.MAIN
                                            onConvertToTransfer?.invoke(target.accountId)
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText(
                                    "确认转为内部转账",
                                    token = TypeTokens.buttonLarge,
                                    color = if (selectedTarget != null) Color.White else colors.labelTertiary,
                                )
                            }
                        }
                    }
                }
                DetailSubPage.SPLIT_AA -> {
                    val canCancelAa = detail.aaDetail != null
                    val minHeadcount = if (canCancelAa) 1 else 2
                    val title = if (canCancelAa) "修改 AA 人数" else "拆 AA"
                    SubPageNavBar(title, onBack = { subPage = DetailSubPage.MAIN }, onClose = onDismiss)
                    CompactSummaryStrip(
                        merchant = detail.row.title,
                        amountText = Money.formatSigned(detail.row.amountCents, detail.row.type),
                        embedBg = embedBg,
                    )
                    Spacer(Modifier.height(14.dp))
                    // 人数步进卡 + 4 个快捷胶囊
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(embedBg).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        QuietLedgerText(
                            if (headcountDraft == 1) "取消 AA，还原为普通账单" else "AA 总人数（至少 $minHeadcount 人）",
                            token = TypeTokens.caption2.copy(weight = 650),
                            color = if (headcountDraft == 1) dangerFg else colors.labelSecondary,
                        )
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box(
                                Modifier.size(Dimens.touchTargetMin).clip(RoundedCornerShape(12.dp))
                                    .background(colors.bgSecondary)
                                    .clickable(enabled = headcountDraft > minHeadcount, role = Role.Button) {
                                        headcountDraft = (headcountDraft - 1).coerceAtLeast(minHeadcount)
                                    },
                                contentAlignment = Alignment.Center,
                            ) { QuietLedgerText("−", token = TypeTokens.sheetTitle, color = colors.label) }
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                QuietLedgerText(
                                    "$headcountDraft 人",
                                    token = TypeTokens.overviewValue.copy(sizeSp = 24),
                                    color = colors.label,
                                )
                            }
                            Box(
                                Modifier.size(Dimens.touchTargetMin).clip(RoundedCornerShape(12.dp))
                                    .background(colors.bgSecondary)
                                    .clickable(enabled = headcountDraft < 20, role = Role.Button) { headcountDraft = (headcountDraft + 1).coerceAtMost(20) },
                                contentAlignment = Alignment.Center,
                            ) { QuietLedgerText("+", token = TypeTokens.sheetTitle, color = colors.label) }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(2, 3, 4, 5).forEach { n ->
                                val active = headcountDraft == n
                                Box(
                                    Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin).clip(RoundedCornerShape(10.dp))
                                        .background(if (active) pineBg else colors.bgSecondary)
                                        .border(1.dp, if (active) pinePrimary else colors.separatorSoft, RoundedCornerShape(10.dp))
                                        .clickable(role = Role.RadioButton) { headcountDraft = n },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    QuietLedgerText("${n} 人", token = TypeTokens.footnote.copy(weight = 650),
                                        color = if (active) pinePrimary else colors.labelSecondary)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    // 实时均摊双联预览卡
                    val selfPreview = detail.row.amountCents / headcountDraft
                    val othersPreview = detail.row.amountCents - selfPreview
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(
                            Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(pineBg).padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            QuietLedgerText(
                                if (headcountDraft == 1) "我的实付（全额）" else "我的实付",
                                token = TypeTokens.caption2.copy(weight = 650),
                                color = pinePrimary,
                            )
                            QuietLedgerText("¥${Money.format(selfPreview)}", token = SheetSpec.SPLIT_VALUE, color = pinePrimary,
                                modifier = Modifier.tabularNumbers())
                        }
                        Column(
                            Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(embedBg).padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            QuietLedgerText("他人应付", token = TypeTokens.caption2.copy(weight = 650), color = colors.labelSecondary)
                            QuietLedgerText("¥${Money.format(othersPreview)}", token = SheetSpec.SPLIT_VALUE, color = colors.label,
                                modifier = Modifier.tabularNumbers())
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                                .clip(RoundedCornerShape(14.dp)).background(embedBg)
                                .clickable(role = Role.Button) { subPage = DetailSubPage.MAIN },
                            contentAlignment = Alignment.Center,
                        ) {
                            QuietLedgerText("返回", token = TypeTokens.buttonLarge, color = colors.labelSecondary)
                        }
                        Box(
                            Modifier.weight(1.4f).heightIn(min = Dimens.touchTargetMin)
                                .clip(RoundedCornerShape(14.dp)).background(pinePrimary)
                                .clickable(role = Role.Button) {
                                    subPage = DetailSubPage.MAIN
                                    onSplitAa?.invoke(headcountDraft)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            QuietLedgerText(if (headcountDraft == 1) "确认取消 AA" else "确认拆分", token = TypeTokens.buttonLarge, color = Color.White)
                        }
                    }
                }

                DetailSubPage.EDIT_CATEGORY -> {
                    SubPageNavBar("修改分类 / 商户", onBack = { subPage = DetailSubPage.MAIN }, onClose = onDismiss)
                    CompactSummaryStrip(
                        merchant = detail.row.title,
                        amountText = Money.formatSigned(detail.row.amountCents, detail.row.type),
                        embedBg = embedBg,
                    )
                    Spacer(Modifier.height(12.dp))
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            QuietLedgerText("商户 / 说明", token = TypeTokens.caption2.copy(weight = 650), color = colors.labelSecondary)
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                                    .clip(RoundedCornerShape(12.dp)).background(embedBg)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BasicTextField(
                                    value = merchantDraft,
                                    onValueChange = { merchantDraft = it },
                                    singleLine = true,
                                    textStyle = TextStyle(color = colors.label, fontSize = 15.sp),
                                    cursorBrush = SolidColor(pinePrimary),
                                    modifier = Modifier.weight(1f),
                                )
                                if (merchantDraft.isNotEmpty()) {
                                    val clearInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                                    Box(
                                        Modifier.size(Dimens.touchTargetMin)
                                            .clickable(interactionSource = clearInteraction, indication = null, role = Role.Button) { merchantDraft = "" },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Box(
                                            Modifier.size(24.dp).pressScale(clearInteraction).clip(CircleShape).background(colors.separatorSoft),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            LedgerGlyph(GlyphKind.CLOSE, colors.labelSecondary, Modifier.size(12.dp))
                                        }
                                    }
                                }
                            }
                        }
                        if (detail.canLinkAaRepayment && onLinkAaRepayment != null) {
                            Box(
                                Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.purple.copy(alpha = 0.11f))
                                    .clickable(role = Role.Button) { showAaPoolPicker = true },
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText("AA回款（核销未结清 AA 账单）", token = TypeTokens.button, color = colors.purple)
                            }
                        }
                        if (detail.categories.isNotEmpty()) {
                            val mainCategories = detail.categories.filter { it.first != "uncategorized" }
                            val uncategorized = detail.categories.firstOrNull { it.first == "uncategorized" }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                QuietLedgerText("选择分类", token = TypeTokens.caption2.copy(weight = 650), color = colors.labelSecondary)
                                QuietLedgerText("原摘要：${detail.rawMerchant.ifBlank { detail.itemTitle }}",
                                    token = TypeTokens.caption2, color = colors.labelTertiary,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(start = 8.dp))
                            }
                            CategoryGrid3x3(
                                categories = mainCategories,
                                selectedId = categoryDraft,
                                onSelect = { categoryDraft = it },
                            )
                            if (uncategorized != null) {
                                val selected = categoryDraft == uncategorized.first
                                Box(
                                    Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (selected) pineBg else embedBg)
                                        .border(1.dp, if (selected) pinePrimary else colors.separatorSoft, RoundedCornerShape(12.dp))
                                        .clickable(role = Role.RadioButton) { categoryDraft = uncategorized.first },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    QuietLedgerText(
                                        "暂归「待分类」",
                                        token = TypeTokens.footnote.copy(weight = 600),
                                        color = if (selected) pinePrimary else colors.labelSecondary,
                                    )
                                }
                            }
                        }
                        val origRaw = detail.rawMerchant.trim()
                        val origTitle = detail.row.title.trim()
                        val placeholders = setOf("支付", "付款", "微信支付", "付款成功", "支付成功", "消费", "商户", "支付宝", "—")
                        val canApplyFuture = !detail.isTransfer &&
                            origRaw.isNotEmpty() &&
                            origRaw !in placeholders &&
                            origTitle !in placeholders
                        if (canApplyFuture) {
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                    .background(embedBg)
                                    .heightIn(min = Dimens.touchTargetMin)
                                    .toggleable(
                                        value = applyToFutureDraft,
                                        role = Role.Checkbox,
                                        onValueChange = { applyToFutureDraft = it },
                                    )
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    Modifier.size(18.dp).clip(RoundedCornerShape(5.dp))
                                        .background(if (applyToFutureDraft) pinePrimary else Color.Transparent)
                                        .border(1.5.dp, if (applyToFutureDraft) pinePrimary else colors.labelTertiary, RoundedCornerShape(5.dp)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (applyToFutureDraft) {
                                        LedgerGlyph(GlyphKind.CHECK, Color.White, Modifier.size(12.dp))
                                    }
                                }
                                QuietLedgerText(
                                    "记住并同步以后同名新账单",
                                    token = TypeTokens.footnote.copy(weight = 600),
                                    color = colors.label,
                                    tabular = false,
                                )
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                                    .clip(RoundedCornerShape(14.dp)).background(embedBg)
                                    .clickable(role = Role.Button) { subPage = DetailSubPage.MAIN },
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText("返回", token = TypeTokens.buttonLarge, color = colors.labelSecondary)
                            }
                            Box(
                                Modifier.weight(1.4f).heightIn(min = Dimens.touchTargetMin)
                                    .clip(RoundedCornerShape(14.dp)).background(pinePrimary)
                                    .clickable(role = Role.Button) {
                                        subPage = DetailSubPage.MAIN
                                        onUpdate?.invoke(categoryDraft, merchantDraft, canApplyFuture && applyToFutureDraft)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText("保存修改", token = TypeTokens.buttonLarge, color = Color.White)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAaPoolPicker && onLinkAaRepayment != null) {
        com.quietledger.app.feature.inbox.AaPoolPickerSheet(
            txTitle = detail.row.title,
            amountCents = detail.row.amountCents,
            pools = detail.openAaPools,
            onDismiss = { showAaPoolPicker = false },
            onPickPool = { aaId ->
                showAaPoolPicker = false
                subPage = DetailSubPage.MAIN
                onLinkAaRepayment(aaId)
            },
        )
    }
}

@Composable
internal fun SubPageNavBar(title: String, onBack: () -> Unit, onClose: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val backInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
        Box(
            Modifier.size(Dimens.touchTargetMin)
                .clickable(interactionSource = backInteraction, indication = null, role = Role.Button, onClick = onBack),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                Modifier.size(32.dp).pressScale(backInteraction).clip(CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                QuietLedgerText("←", token = TypeTokens.sheetTitle, color = colors.label)
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            QuietLedgerText(
                title,
                token = TypeTokens.sheetTitle,
                color = colors.label,
            )
        }
        SheetClose(onClose)
    }
}

@Composable
private fun CompactSummaryStrip(merchant: String, amountText: String, embedBg: Color) {
    val colors = QuietLedgerTheme.colors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(embedBg)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        QuietLedgerText(
            merchant,
            token = TypeTokens.footnote.copy(weight = 600),
            color = colors.label,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        QuietLedgerText(
            amountText,
            token = TypeTokens.subheadline.copy(weight = 700),
            color = colors.label,
            modifier = Modifier.tabularNumbers(),
        )
    }
}

@Composable
private fun AaMetricCell(label: String, value: String, valueColor: Color, modifier: Modifier = Modifier) {
    val colors = QuietLedgerTheme.colors
    Column(
        modifier.clip(RoundedCornerShape(10.dp)).background(colors.bgSecondary.copy(alpha = 0.72f))
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        QuietLedgerText(label, token = TypeTokens.caption2, color = colors.labelTertiary, maxLines = 1)
        QuietLedgerText(value, token = TypeTokens.caption2.copy(weight = 700), color = valueColor, maxLines = 1,
            modifier = Modifier.tabularNumbers())
    }
}

@Composable
private fun SheetMenuRow(
    title: String,
    glyph: GlyphKind,
    iconBg: Color,
    iconTint: Color,
    showSeparator: Boolean,
    onClick: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    Column(Modifier.fillMaxWidth()) {
        if (showSeparator) Box(Modifier.fillMaxWidth().height(Dimens.tabBarTopLine).background(colors.separatorSoft))
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(iconBg),
                contentAlignment = Alignment.Center,
            ) {
                LedgerGlyph(glyph, iconTint, Modifier.size(16.dp))
            }
            QuietLedgerText(title, token = TypeTokens.subheadline.copy(weight = 600), color = colors.label,
                modifier = Modifier.weight(1f), tabular = false)
            LedgerGlyph(GlyphKind.CHEVRON, colors.labelTertiary, Modifier.size(15.dp))
        }
    }
}

internal fun balanceHint(detail: TxDetailModel): String {
    if (!detail.balanceApplied || detail.row.isIgnored) {
        return "，不会变动钱包余额"
    }
    return when (detail.row.type) {
        TxType.TRANSFER -> "，两个账户的余额都会相应还原"
        TxType.EXPENSE -> "，已校准账户的余额会退回 ${Money.formatSigned(detail.row.amountCents, TxType.INCOME)}"
        TxType.INCOME -> "，已校准账户的余额会扣回 ${Money.formatSigned(detail.row.amountCents, TxType.EXPENSE)}"
    }
}

internal fun cascadeBalanceHint(detail: TxDetailModel): String {
    val originDelta = if (detail.balanceApplied && !detail.row.isIgnored) detail.row.amountCents else 0L
    val refundDelta = detail.relatedRefunds.sumOf { r ->
        if (r.balanceApplied && !r.isIgnored) -r.amountCents else 0L
    }
    val hasAnyApplied = (detail.balanceApplied && !detail.row.isIgnored) ||
        detail.relatedRefunds.any { it.balanceApplied && !it.isIgnored }
    if (!hasAnyApplied) return "，不会变动钱包余额"
    val net = originDelta + refundDelta
    return when {
        net == 0L -> "，已校准账户收支抵消后余额净变动 ¥0.00"
        net > 0L -> "，已校准账户的余额将净退回 +¥${Money.format(net)}"
        else -> "，已校准账户的余额将净扣回 -¥${Money.format(-net)}"
    }
}

private fun effectiveLabel(detail: TxDetailModel): String =
    if (detail.row.type == TxType.TRANSFER) "不计收支" else "¥" + Money.format(detail.effectiveAmountCents)

@Composable
private fun DetailRow(
    label: String,
    value: String,
    first: Boolean = false,
    mono: Boolean = false,
    valueColor: Color? = null,
) = DetailRow(
    label = label,
    value = AnnotatedString(value),
    first = first,
    mono = mono,
    valueColor = valueColor,
)

@Composable
private fun DetailRow(
    label: String,
    value: AnnotatedString,
    first: Boolean = false,
    mono: Boolean = false,
    valueColor: Color? = null,
) {
    val colors = QuietLedgerTheme.colors
    Column {
        if (!first) Box(Modifier.fillMaxWidth().height(Dimens.tabBarTopLine).background(colors.separatorSoft))
        Row(
            Modifier.fillMaxWidth().padding(vertical = SheetSpec.ROW_PADDING_V),
            horizontalArrangement = Arrangement.spacedBy(SheetSpec.ROW_GAP),
            verticalAlignment = Alignment.Top,
        ) {
            QuietLedgerText(label, token = SheetSpec.ROW_LABEL, color = colors.labelSecondary, tabular = false)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                QuietLedgerText(
                    value,
                    token = if (mono) TypeTokens.mono.copy(sizeSp = 11) else SheetSpec.ROW_VALUE,
                    color = valueColor ?: if (mono) colors.labelTertiary else colors.label,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun WalletDetailSheet(
    detail: WalletDetailModel, onOpenTx: (Long) -> Unit, onCalibrate: (Long) -> Unit, onDismiss: () -> Unit,
) {
    var editing by remember(detail.accountId) { mutableStateOf(false) }
    var draft by remember(detail.accountId) { mutableStateOf("") }
    LedgerSheet("钱包详情", detail.name, onDismiss) {
        val colors = QuietLedgerTheme.colors
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            QuietLedgerText(detail.balanceCents?.let { "¥" + Money.format(it) } ?: "未校准",
                token = SheetSpec.DETAIL_AMOUNT, color = colors.label, maxLines = 1,
                modifier = Modifier.padding(top = SheetSpec.DETAIL_AMOUNT_TOP,
                    bottom = SheetSpec.DETAIL_AMOUNT_BOTTOM).tabularNumbers())
            QuietLedgerText(detail.subtitle, token = TypeTokens.labelSmall, color = colors.labelSecondary)
            Row(Modifier.fillMaxWidth().padding(top = SheetSpec.SPLIT_TOP_GAP),
                horizontalArrangement = Arrangement.spacedBy(SheetSpec.SPLIT_GAP)) {
                SplitBox("本月支出", "¥" + Money.format(detail.monthExpenseCents), colors.label, Modifier.weight(1f))
                SplitBox("本月收入", "+¥" + Money.format(detail.monthIncomeCents), colors.green, Modifier.weight(1f))
            }
            QuietLedgerText("最近流水", token = TypeTokens.captionStrong, color = colors.labelSecondary,
                modifier = Modifier.padding(top = SheetSpec.RECENT_TITLE_TOP, bottom = SheetSpec.RECENT_TITLE_BOTTOM))
            if (detail.recent.isEmpty()) {
                QuietLedgerText("本月还没有该钱包的流水。", token = TypeTokens.labelSmall, color = colors.labelSecondary,
                    modifier = Modifier.padding(vertical = SheetSpec.HINT_PADDING_Y))
            } else {
                detail.recent.forEachIndexed { index, row ->
                    TransactionRow(row.title, row.subtitle, row.amountCents, row.type, row.categoryId, row.isIgnored,
                        Modifier.fillMaxWidth(), showSeparator = index > 0, onClick = { onOpenTx(row.txId) },
                        fullyRefunded = row.fullyRefunded, partialRefundText = row.partialRefundText)
                }
            }
            CalibrationEntry(editing, draft, detail.canCalibrate, { draft = it }, {
                editing = !editing; if (!editing) draft = ""
            }, { WalletCalibration.parse(draft)?.let { onCalibrate(it); editing = false; draft = "" } })
            QuietLedgerText("账户月份汇总按钱包独立核算，内部转账只增减余额，不计入净支出。",
                token = TypeTokens.labelSmall, color = colors.labelSecondary, maxLines = 3,
                modifier = Modifier.padding(top = SheetSpec.HINT_TOP_GAP).fillMaxWidth()
                    .clip(RoundedCornerShape(SheetSpec.HINT_RADIUS)).background(colors.fill)
                    .padding(horizontal = SheetSpec.HINT_PADDING_X, vertical = SheetSpec.HINT_PADDING_Y))
        }
    }
}

@Composable private fun SplitBox(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    val colors = QuietLedgerTheme.colors
    Column(modifier.clip(RoundedCornerShape(SheetSpec.SPLIT_RADIUS)).background(colors.fill)
        .padding(horizontal = SheetSpec.SPLIT_PADDING_X, vertical = SheetSpec.SPLIT_PADDING_Y)) {
        QuietLedgerText(label, token = TypeTokens.caption2.copy(weight = 650), color = colors.labelTertiary)
        QuietLedgerText(value, token = SheetSpec.SPLIT_VALUE, color = color, maxLines = 1,
            modifier = Modifier.padding(top = SheetSpec.SPLIT_LABEL_GAP).tabularNumbers())
    }
}

@Composable
private fun CalibrationEntry(
    editing: Boolean, draft: String, canCalibrate: Boolean, onDraft: (String) -> Unit,
    onToggle: () -> Unit, onConfirm: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val parsed = WalletCalibration.parse(draft)
    val invalid = parsed == null && draft.isNotEmpty()
    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QuietLedgerText(if (editing) "校准余额（元）" else "校准余额", token = TypeTokens.subheadline,
                color = colors.label, tabular = false, modifier = Modifier.weight(1f))
            ActionPill(if (editing) "取消" else "去校准", TypeTokens.button, colors.fill, colors.green, canCalibrate, onToggle)
        }
        if (!editing) return@Column
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin).clip(RoundedCornerShape(Dimens.radiusCard))
                .background(colors.fill).padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
                BasicTextField(value = draft, onValueChange = onDraft, singleLine = true,
                    textStyle = TextStyle(color = colors.label, fontSize = 17.sp).tabularNumbers(),
                    cursorBrush = SolidColor(colors.green))
                if (draft.isEmpty()) {
                    QuietLedgerText("余额为 0.00", token = TypeTokens.subheadline, color = colors.labelTertiary)
                }
            }
            ActionPill("保存", TypeTokens.buttonLarge, colors.green.copy(alpha = if (parsed == null) 0.4f else 1f),
                Color.White, parsed != null, onConfirm, horizontal = 14.dp)
        }
        QuietLedgerText(if (invalid) "余额必须是非负金额，最多两位小数" else "余额恒非负；负债账户请填待还金额",
            token = TypeTokens.caption2, color = if (invalid) colors.red else colors.labelTertiary,
            modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable private fun ActionPill(
    text: String, token: TypeToken, background: Color, foreground: Color, enabled: Boolean, onClick: () -> Unit,
    horizontal: androidx.compose.ui.unit.Dp = 12.dp,
) {
    Box(Modifier.heightIn(min = Dimens.touchTargetMin).clip(RoundedCornerShape(Dimens.radiusCard))
        .background(background).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = horizontal), contentAlignment = Alignment.Center) {
        QuietLedgerText(text, token = token, color = foreground)
    }
}

@Composable
private fun DetailExcludeCheckbox(
    label: String,
    checked: Boolean,
    activeFg: Color,
    activeBg: Color,
    activeBorder: Color,
    inactiveBg: Color,
    borderOff: Color,
    textOff: Color,
    onToggle: () -> Unit,
) {
    Row(
        Modifier.clip(RoundedCornerShape(10.dp))
            .background(if (checked) activeBg else inactiveBg)
            .border(
                if (checked) 1.5.dp else 1.dp,
                if (checked) activeBorder else borderOff,
                RoundedCornerShape(10.dp),
            )
            .heightIn(min = Dimens.touchTargetMin)
            .clickable(role = Role.Checkbox, onClick = onToggle)
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            Modifier.size(15.dp).clip(RoundedCornerShape(4.dp))
                .background(if (checked) activeFg else Color.Transparent)
                .border(1.5.dp, if (checked) activeFg else textOff, RoundedCornerShape(4.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                LedgerGlyph(GlyphKind.CHECK, Color.White, Modifier.size(10.dp))
            }
        }
        QuietLedgerText(
            label,
            token = TypeTokens.caption2.copy(weight = 650),
            color = if (checked) activeFg else textOff,
            tabular = false,
            maxLines = 1,
        )
    }
}

@Composable
fun LedgerDetailHost(
    detail: LedgerDetail?,
    onOpenTx: (Long) -> Unit,
    onCalibrate: (Long) -> Unit,
    onDismiss: () -> Unit,
    onDeleteTx: ((Long) -> Unit)? = null,
    onDeleteTxWithRefunds: ((Long) -> Unit)? = null,
    onDeleteRelatedRefund: ((originTxId: Long, refundTxId: Long) -> Unit)? = null,
    onUpdateTx: ((Long, String, String, Boolean) -> Unit)? = null,
    onConvertTransferToExpense: ((Long) -> Unit)? = null,
    onConvertExpenseToTransfer: ((Long, Long) -> Unit)? = null,
    onSplitAa: ((Long, Int) -> Unit)? = null,
    onMarkAaSettled: ((Long) -> Unit)? = null,
    onLinkAaRepayment: ((Long, Long) -> Unit)? = null,
    onBudgetMode: ((Long, BudgetMode, Boolean) -> Unit)? = null,
    onToggleExcludeFromStats: ((Long) -> Unit)? = null,
    onLinkRefund: ((Long, RefundOption) -> Unit)? = null,
    onConfirmRefundAsOrdinaryIncome: ((Long) -> Unit)? = null,
) {
    when (detail) {
        is LedgerDetail.Tx -> TransactionDetailSheet(
            detail.model, onDismiss,
            onDelete = onDeleteTx?.let { delete -> { delete(detail.model.row.txId) } },
            onDeleteWithRefunds = onDeleteTxWithRefunds?.let { delete -> { delete(detail.model.row.txId) } },
            onDeleteRelatedRefund = onDeleteRelatedRefund?.let { deleteRefund ->
                { refundTxId -> deleteRefund(detail.model.row.txId, refundTxId) }
            },
            onUpdate = onUpdateTx?.let { update ->
                { catId, merchant, applyToFuture -> update(detail.model.row.txId, catId, merchant, applyToFuture) }
            },
            onConvertToExpense = onConvertTransferToExpense?.let { convert -> { convert(detail.model.row.txId) } },
            onConvertToTransfer = onConvertExpenseToTransfer?.let { convert ->
                { targetId -> convert(detail.model.row.txId, targetId) }
            },
            onSplitAa = onSplitAa?.let { split -> { headcount -> split(detail.model.row.txId, headcount) } },
            onMarkAaSettled = onMarkAaSettled?.let { settle -> { settle(detail.model.row.txId) } },
            onLinkAaRepayment = onLinkAaRepayment?.let { link -> { aaId -> link(detail.model.row.txId, aaId) } },
            onBudgetMode = onBudgetMode?.let { save -> { mode, remember -> save(detail.model.row.txId, mode, remember) } },
            onToggleExcludeFromStats = onToggleExcludeFromStats?.let { toggle -> { toggle(detail.model.row.txId) } },
            onLinkRefund = onLinkRefund?.let { link -> { option -> link(detail.model.row.txId, option) } },
            onConfirmRefundAsOrdinaryIncome = onConfirmRefundAsOrdinaryIncome?.takeIf {
                com.quietledger.app.core.engine.ledger.AccountRefundRules.isExplicitRefund(detail.model.rawMerchant)
            }?.let { confirm ->
                { confirm(detail.model.row.txId) }
            },
            initialLinkRefund = detail.startInLinkRefund,
        )
        is LedgerDetail.Wallet -> WalletDetailSheet(detail.model, onOpenTx, onCalibrate, onDismiss)
        null -> Unit
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BudgetPicker(
    detail: TxDetailModel, current: BudgetMode, close: () -> Unit, save: (BudgetMode, Boolean) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val coroutineScope = rememberCoroutineScope()
    var choice by remember(detail.row.txId) { mutableStateOf(current) }
    var applyDefault by remember(detail.row.txId) { mutableStateOf(detail.defaultBudget != null) }
    var dismissing by remember(detail.row.txId) { mutableStateOf(false) }
    var entered by remember(detail.row.txId) { mutableStateOf(false) }
    LaunchedEffect(detail.row.txId) { entered = true }

    val days = detail.budgetDays.coerceAtLeast(1)
    val net = detail.effectiveAmountCents
    val perDay = net / days + if ((net % days) * 2 >= days) 1L else 0L
    val onGreenFg = if (isDark) Color(0xFF0D100F) else colors.white
    val unselectedIconBorder = if (isDark) Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK) else Color(ColorTokens.CARD_BORDER_LIGHT)

    fun dismissThen(action: () -> Unit) {
        if (dismissing) return
        dismissing = true
        coroutineScope.launch { sheetState.hide() }.invokeOnCompletion { cause ->
            if (cause == null) action()
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!dismissing) { dismissing = true; close() } },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = colors.bgSecondary,
        scrimColor = colors.scrim,
        tonalElevation = 0.dp,
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 18.dp),
        ) {
            Box(
                Modifier
                    .padding(top = 8.dp, bottom = 8.dp)
                    .width(32.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(colors.label.copy(alpha = 0.16f))
                    .align(Alignment.CenterHorizontally),
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BudgetText("预算方式", 16f, 700, colors.label, 21f, tabular = false)
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(colors.fill)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        BudgetText("-${Money.formatYuan(net)}", 12f, 600, colors.labelSecondary, 16f, tabular = true)
                    }
                }
                val closeInteraction = remember { MutableInteractionSource() }
                val closeScale = rememberBudgetPressScale(closeInteraction)
                Box(
                    Modifier.size(Dimens.touchTargetMin)
                        .semantics { contentDescription = "关闭" }
                        .clickable(interactionSource = closeInteraction, indication = null, role = Role.Button) { dismissThen(close) },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(26.dp)
                            .graphicsLayer { scaleX = closeScale; scaleY = closeScale }
                            .clip(CircleShape)
                            .background(colors.fill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = null,
                            tint = colors.labelSecondary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
            BudgetText(
                text = "仅影响预算统计，实际流水与余额不变",
                sizeSp = 11.5f,
                weight = 400,
                color = colors.labelTertiary,
                lineHeightSp = 16f,
                tabular = false,
                maxLines = 2,
                modifier = Modifier.padding(top = 3.dp, bottom = 11.dp),
            )

            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                BudgetMode.entries.forEachIndexed { index, option ->
                    val subtitle = when (option) {
                        BudgetMode.NORMAL -> "按当日净支出 ${Money.formatYuan(net)} 计入本月预算"
                        BudgetMode.SPREAD -> "按剩余 ${days} 天分摊，每天 ${Money.formatYuan(perDay)}"
                        BudgetMode.EXCLUDED -> "不计入本月预算与今日可用额度"
                    }
                    BudgetModeOptionCard(
                        option = option,
                        subtitle = subtitle,
                        selected = choice == option,
                        entered = entered,
                        enterIndex = index,
                        onGreenFg = onGreenFg,
                        unselectedIconBorder = unselectedIconBorder,
                        onSelect = { choice = option },
                    )
                }
            }

            if (detail.canRememberBudget) {
                Spacer(Modifier.height(9.dp))
                BudgetRememberSwitchCard(
                    checked = applyDefault,
                    entered = entered,
                    enterIndex = 3,
                    onToggle = { applyDefault = !applyDefault },
                )
                AnimatedVisibility(
                    visible = !applyDefault && detail.defaultBudget != null,
                    enter = fadeIn(tween(180)),
                    exit = fadeOut(tween(150)),
                ) {
                    BudgetText(
                        text = "保存后将取消该商户默认设置",
                        sizeSp = 11.5f,
                        weight = 400,
                        color = colors.labelSecondary,
                        lineHeightSp = 16f,
                        tabular = false,
                        maxLines = 2,
                        modifier = Modifier.padding(top = 6.dp, start = 2.dp),
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .budgetStaggeredEnter(entered, if (detail.canRememberBudget) 4 else 3),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BudgetActionButton(
                    text = "取消",
                    background = colors.fill,
                    foreground = colors.label,
                    modifier = Modifier.weight(1f),
                    onClick = { dismissThen(close) },
                )
                BudgetActionButton(
                    text = "保存",
                    background = colors.green,
                    foreground = onGreenFg,
                    modifier = Modifier.weight(1.45f),
                    onClick = { dismissThen { save(choice, applyDefault) } },
                )
            }
        }
    }
}

@Composable
private fun BudgetModeOptionCard(
    option: BudgetMode,
    subtitle: String,
    selected: Boolean,
    entered: Boolean,
    enterIndex: Int,
    onGreenFg: Color,
    unselectedIconBorder: Color,
    onSelect: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val pressScale = rememberBudgetPressScale(interaction)
    val shape = RoundedCornerShape(13.dp)
    val cardBg by animateColorAsState(
        targetValue = if (selected) colors.green.copy(alpha = 0.09f) else colors.bgGrouped,
        animationSpec = tween(200),
        label = "budget_card_bg",
    )
    val cardBorder by animateColorAsState(
        targetValue = if (selected) colors.green.copy(alpha = 0.55f) else Color.Transparent,
        animationSpec = tween(200),
        label = "budget_card_border",
    )
    val iconBoxBg by animateColorAsState(
        targetValue = if (selected) colors.green else colors.bgSecondary,
        animationSpec = tween(200),
        label = "budget_icon_bg",
    )
    val iconBoxBorder by animateColorAsState(
        targetValue = if (selected) Color.Transparent else unselectedIconBorder,
        animationSpec = tween(200),
        label = "budget_icon_border",
    )
    val iconFg by animateColorAsState(
        targetValue = if (selected) onGreenFg else colors.labelSecondary,
        animationSpec = tween(200),
        label = "budget_icon_fg",
    )
    val badgeScale by animateFloatAsState(
        targetValue = if (selected) 1.05f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMedium),
        label = "budget_badge_scale",
    )
    val checkBg by animateColorAsState(
        targetValue = if (selected) colors.green else Color.Transparent,
        animationSpec = tween(200),
        label = "budget_check_bg",
    )
    val checkBorder by animateColorAsState(
        targetValue = if (selected) Color.Transparent else colors.labelTertiary,
        animationSpec = tween(200),
        label = "budget_check_border",
    )

    Row(
        Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
            .budgetStaggeredEnter(entered, enterIndex, extraScale = pressScale)
            .clip(shape).background(cardBg).border(1.5.dp, cardBorder, shape)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, role = Role.RadioButton) { onSelect() }
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .graphicsLayer { scaleX = badgeScale; scaleY = badgeScale }
                .clip(RoundedCornerShape(9.dp))
                .background(iconBoxBg)
                .border(1.dp, iconBoxBorder, RoundedCornerShape(9.dp)),
            contentAlignment = Alignment.Center,
        ) {
            BudgetModeGlyph(option = option, color = iconFg, modifier = Modifier.size(16.dp))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BudgetText(option.label, 13.5f, 600, colors.label, 18f, tabular = false)
            BudgetText(subtitle, 11.5f, 400, colors.labelSecondary, 16f, tabular = true)
        }
        Box(
            modifier = Modifier
                .size(19.dp)
                .graphicsLayer { scaleX = badgeScale; scaleY = badgeScale }
                .clip(CircleShape)
                .background(checkBg)
                .border(1.5.dp, checkBorder, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.animation.AnimatedVisibility(
                visible = selected,
                enter = scaleIn(spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMedium)) + fadeIn(tween(150)),
                exit = scaleOut(tween(120)) + fadeOut(tween(120)),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = onGreenFg,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
    }
}

@Composable
private fun BudgetRememberSwitchCard(
    checked: Boolean,
    entered: Boolean,
    enterIndex: Int,
    onToggle: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val interaction = remember { MutableInteractionSource() }
    val pressScale = rememberBudgetPressScale(interaction)
    val shape = RoundedCornerShape(12.dp)
    val trackColor by animateColorAsState(
        targetValue = if (checked) colors.green else if (isDark) colors.fillStrong else Color(0xFFD5D2C8),
        animationSpec = tween(200),
        label = "budget_switch_track",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 16.dp else 0.dp,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMediumLow),
        label = "budget_switch_thumb",
    )

    Row(
        Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
            .budgetStaggeredEnter(entered, enterIndex, extraScale = pressScale)
            .clip(shape).background(colors.fill)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, role = Role.Switch) { onToggle() }
            .padding(horizontal = 11.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            BudgetText("记住该商户的预算方式", 12.5f, 600, colors.label, 17f, tabular = false)
            BudgetText("以后该账户的这家商户也按此计算", 11f, 400, colors.labelSecondary, 15f, tabular = false, maxLines = 2)
        }
        Box(
            modifier = Modifier
                .width(38.dp)
                .height(22.dp)
                .clip(CircleShape)
                .background(trackColor)
                .padding(2.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .offset(x = thumbOffset)
                    .size(18.dp)
                    .shadow(2.dp, CircleShape, clip = false)
                    .clip(CircleShape)
                    .background(colors.white),
            )
        }
    }
}

@Composable
private fun BudgetActionButton(
    text: String,
    background: Color,
    foreground: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberBudgetPressScale(interaction)
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier.heightIn(min = Dimens.touchTargetMin)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(41.dp)
                .clip(shape)
                .background(background),
            contentAlignment = Alignment.Center,
        ) {
            BudgetText(text, 14f, 650, foreground, 18f, tabular = false)
        }
    }
}

@Composable
private fun Modifier.budgetStaggeredEnter(
    entered: Boolean,
    index: Int,
    extraScale: Float = 1f,
): Modifier {
    val delayMs = index * 28
    val alpha by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(durationMillis = 220, delayMillis = delayMs, easing = FastOutSlowInEasing),
        label = "budget_enter_alpha_$index",
    )
    val offsetY by animateDpAsState(
        targetValue = if (entered) 0.dp else 10.dp,
        animationSpec = tween(durationMillis = 220, delayMillis = delayMs, easing = FastOutSlowInEasing),
        label = "budget_enter_offset_$index",
    )
    val offsetPx = with(LocalDensity.current) { offsetY.toPx() }
    return graphicsLayer {
        this.alpha = alpha
        this.translationY = offsetPx
        this.scaleX = extraScale
        this.scaleY = extraScale
    }
}

@Composable
private fun rememberBudgetPressScale(interactionSource: InteractionSource): Float {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.98f else 1f,
        animationSpec = tween(durationMillis = 90),
        label = "budget_press_scale",
    )
    return scale
}

@Composable
private fun BudgetModeGlyph(option: BudgetMode, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = (minOf(w, h) * 0.11f).coerceIn(1.3.dp.toPx(), 1.9.dp.toPx())
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (option) {
            BudgetMode.NORMAL -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.14f, h * 0.22f),
                    size = Size(w * 0.72f, h * 0.64f),
                    cornerRadius = CornerRadius(w * 0.14f),
                    style = stroke,
                )
                drawLine(color, Offset(w * 0.16f, h * 0.42f), Offset(w * 0.84f, h * 0.42f), sw)
                drawLine(color, Offset(w * 0.34f, h * 0.13f), Offset(w * 0.34f, h * 0.27f), sw, StrokeCap.Round)
                drawLine(color, Offset(w * 0.66f, h * 0.13f), Offset(w * 0.66f, h * 0.27f), sw, StrokeCap.Round)
                drawCircle(color, radius = sw * 0.85f, center = Offset(w * 0.50f, h * 0.63f))
            }
            BudgetMode.SPREAD -> {
                drawLine(color, Offset(w * 0.14f, h * 0.82f), Offset(w * 0.86f, h * 0.82f), sw, StrokeCap.Round)
                drawRoundRect(color, Offset(w * 0.19f, h * 0.46f), Size(w * 0.14f, h * 0.36f), CornerRadius(w * 0.05f), style = stroke)
                drawRoundRect(color, Offset(w * 0.43f, h * 0.30f), Size(w * 0.14f, h * 0.52f), CornerRadius(w * 0.05f), style = stroke)
                drawRoundRect(color, Offset(w * 0.67f, h * 0.18f), Size(w * 0.14f, h * 0.64f), CornerRadius(w * 0.05f), style = stroke)
            }
            BudgetMode.EXCLUDED -> {
                drawCircle(color, radius = w * 0.36f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawLine(color, Offset(w * 0.25f, h * 0.75f), Offset(w * 0.75f, h * 0.25f), sw, StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun BudgetText(
    text: String,
    sizeSp: Float,
    weight: Int,
    color: Color,
    lineHeightSp: Float,
    tabular: Boolean,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
) {
    val base = TextStyle(
        fontSize = sizeSp.sp,
        fontWeight = FontWeight(weight),
        lineHeight = lineHeightSp.sp,
        color = color,
    )
    BasicText(
        text = text,
        modifier = modifier,
        style = if (tabular) base.tabularNumbers() else base,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}
