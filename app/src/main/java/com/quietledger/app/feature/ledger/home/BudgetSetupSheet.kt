package com.quietledger.app.feature.ledger.home
import androidx.compose.foundation.background; import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*; import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape; import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions; import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api; import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*; import androidx.compose.ui.Alignment; import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip; import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role; import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics; import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.engine.budget.BudgetCalculator
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money; import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.core.ui.theme.tabularNumbers
import com.quietledger.app.feature.ledger.common.*; import com.quietledger.app.feature.ledger.ledger.SheetSpec
import java.time.LocalDate; import java.time.YearMonth
/**
 * 「日预算设置」的写入口：此前全 App 没有任何地方能写 `budget_configs`，首页总览卡的
 * 「一键配置」与「未设置预算」点了没有任何反应，`BudgetCalculator` 永远只可能返回 `NotConfigured`。
 *
 * 本文件只做两件事：一是 [BudgetSetup] 这组可单测的纯函数（校验 / 换算 / 组装实体），
 * 二是 [BudgetSetupSheet] 这一个弹层。**这里没有 ViewModel、也不碰数据库**，
 * 落库由接线方在 `HomeViewModel.saveBudget(...)` 里完成（`LedgerExtrasDao.upsertBudgetConfig` 是 Upsert，
 * 同月重复保存即覆盖，不产生重复行）。
 */
object BudgetSetup {
    /** 月键口径与 `BudgetConfig.init` 完全一致：定长 `YYYY-MM`，月份必须 01..12。 */
    private val MONTH_KEY = Regex("^\\d{4}-(0[1-9]|1[0-2])$")
    /**
     * 解析用户输入的「月预算」，返回整数分（允许正、负、0）；非法格式返回 null。
     */
    fun parseMonthlyLimit(text: String): Long? = Money.fromYuan(text)
    /**
     * 解析「固定存款」，空串视为 0；允许正、负、0；非法格式返回 null。
     */
    fun parseFixedReserve(text: String): Long? {
        if (text.isBlank()) return 0L
        return Money.fromYuan(text)
    }
    /** 组装可落库的实体；月预算与固定存款均可为负数，仅校验合法月键。 */
    fun toEntity(monthKey: String, limitCents: Long, reserveCents: Long, nowMillis: Long): BudgetConfigEntity? {
        if (!MONTH_KEY.matches(monthKey)) return null
        return BudgetConfigEntity(
            monthKey = monthKey, monthlyLimitCents = limitCents,
            fixedReserveCents = reserveCents, updatedAt = nowMillis,
        )
    }
    /** 校验通过才能点「保存」：两个字段都能合法解析为金额即可（均允许负数）。 */
    fun canSave(limitText: String, reserveText: String): Boolean =
        parseMonthlyLimit(limitText) != null && parseFixedReserve(reserveText) != null
    /**
     * 当月剩余天数（含今天），与 `BudgetPeriod.remainingDays` 同一口径。
     *
     * 未来月份整月都还没过（按 1 号算），已过去的月份视为已花完（月末，剩余恒为 1）；
     * 月键非法时返回 1，保证展示层不会除零。
     */
    fun remainingDaysOf(monthKey: String, today: LocalDate = LocalDate.now(LedgerZone.current)): Int {
        val month = runCatching { YearMonth.parse(monthKey) }.getOrNull() ?: return 1
        val currentMonth = YearMonth.from(today)
        val dayOfMonth = when {
            month.isAfter(currentMonth) -> 1
            month == currentMonth -> today.dayOfMonth
            else -> month.lengthOfMonth()
        }
        return BudgetCalculator.remainingDays(month.lengthOfMonth(), dayOfMonth)
    }
    /** 日均可用 = (月预算 − 固定存款 − 本月已扣预算池支出) / 剩余天数，整数分（向零截断，允许正负）；任一金额为 null 返回 null。 */
    fun dailyQuotaCents(
        limitCents: Long?,
        reserveCents: Long?,
        remainingDays: Int,
        spentCents: Long = 0L,
    ): Long? {
        if (limitCents == null || reserveCents == null) return null
        return (limitCents - reserveCents - spentCents) / remainingDays.coerceAtLeast(1).toLong()
    }
    /** 已保存的金额 → 输入框初值：保留负号，整元去掉 `.00`，千分位保留（[Money.fromYuan] 可反向解析）。 */
    fun toInput(cents: Long): String = Money.format(cents).removeSuffix(".00")
    /** `2026-11` → `2026年11月`；月键非法时原样返回，不抛异常。 */
    fun monthLabel(monthKey: String): String {
        val month = runCatching { YearMonth.parse(monthKey) }.getOrNull() ?: return monthKey
        return "${month.year}年${month.monthValue}月"
    }
    /**
     * 是否为「正在输入负号或小数」的中间态（如 `-` / `3000.` / `-3000.`）：
     * 按 [Money.fromYuan] 暂未完整，但UI应只置灰保存、不弹红字错误。
     */
    fun isTypingDecimal(text: String): Boolean = TYPING_DECIMAL.matches(text.trim())
    private val TYPING_DECIMAL = Regex("^[+-]|[+-]?[¥￥]?(?:\\d{1,3}(?:,\\d{3})+|\\d+)\\.$")
}
/** 弹层内部间距：全部取自 `SheetSpec` / `Dimens` 的既有档位，不新造数值。 */
private object BudgetSheetSpec {
    /** 标题到下划线区分组的间隔：取 `Dimens.inboxActionGap`（6dp），不自创数值。 */
    val TITLE_BOTTOM = Dimens.inboxActionGap
    /** 两个输入框之间：= `Dimens.cardGap`。 */
    val FIELD_GAP = Dimens.cardGap
    /** 字段名与输入框之间：同取 `Dimens.inboxActionGap`（6dp）。 */
    val LABEL_GAP = Dimens.inboxActionGap
    /** 输入框左右内边距：沿用 `SheetSpec.SPLIT_PADDING_X`（12dp）。 */
    val FIELD_PADDING_X = SheetSpec.SPLIT_PADDING_X
    /** 日均可用卡片：顶部间隔 / 圆角 / 内边距全部沿用弹层内既有分组盒（`SplitBox`）的档位。 */
    val SUMMARY_TOP = SheetSpec.SPLIT_TOP_GAP
    val SUMMARY_RADIUS = SheetSpec.SPLIT_RADIUS
    val SUMMARY_PADDING_X = SheetSpec.SPLIT_PADDING_X
    val SUMMARY_PADDING_Y = SheetSpec.SPLIT_PADDING_Y
    val SUMMARY_LABEL_GAP = SheetSpec.SPLIT_LABEL_GAP
    /** 提示文案与上方元素的间隔：= `SheetSpec.ROW_GAP`。 */
    val NOTE_TOP = SheetSpec.ROW_GAP
    /** 保存按钮与提示文案的间隔：同一档 16dp。 */
    val ACTION_TOP = SheetSpec.ROW_GAP
    /** 保存按钮禁用态透明度，与 `LedgerSheet` 的 `ActionPill` 完全一致。 */
    const val DISABLED_ALPHA = 0.4f
}
/**
 * 日预算设置弹层：首次设置与编辑共用，`current == null` 即首次设置。
 *
 * 保存后是否关闭弹层由接线方决定（在 `onSave` 里调 `onDismiss` 或切换 `showSheet` 状态），
 * 本组件不在落库回调里自动关闭，避免和接线方的状态管理互相打架。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BudgetSetupSheet(
    monthKey: String,
    current: BudgetConfigEntity?,
    onDismiss: () -> Unit,
    onSave: (BudgetConfigEntity) -> Unit,
    spentCents: Long = 0L,
) {
    val colors = QuietLedgerTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary, scrimColor = colors.scrim, tonalElevation = 0.dp, dragHandle = null,
    ) {
        BudgetSheetContentFrame(monthKey, current, onDismiss, onSave, spentCents)
    }
}
@Composable
private fun BudgetSheetContentFrame(
    monthKey: String,
    current: BudgetConfigEntity?,
    onDismiss: () -> Unit,
    onSave: (BudgetConfigEntity) -> Unit,
    spentCents: Long = 0L,
) = BudgetSetupContent(monthKey, current, onDismiss, onSave, spentCents)
/** 弹层内容独立成 Composable：与 `AccountManageList` 一样不依赖 Dialog 窗口，可被单测直接测量与点击。 */
@Composable
fun BudgetSetupContent(
    monthKey: String,
    current: BudgetConfigEntity?,
    onDismiss: () -> Unit,
    onSave: (BudgetConfigEntity) -> Unit,
    spentCents: Long = 0L,
) {
    val colors = QuietLedgerTheme.colors
    // 编辑态用已存值预填；`remember` 的 key 带上月键与当前配置，换月或换配置时重新初始化草稿。
    var limitDraft by remember(monthKey, current) {
        mutableStateOf(current?.let { BudgetSetup.toInput(it.monthlyLimitCents) } ?: "")
    }
    var reserveDraft by remember(monthKey, current) {
        mutableStateOf(current?.let { BudgetSetup.toInput(it.fixedReserveCents) } ?: "")
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
        .padding(start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX,
            top = SheetSpec.PADDING_TOP, bottom = Dimens.sheetPaddingBottom)) {
        // 外壳照 `LedgerSheet`：36×5dp grabber、左右 16dp、底部 26dp，不另起一套尺寸。
        Box(Modifier.padding(top = SheetSpec.GRABBER_TOP, bottom = SheetSpec.GRABBER_BOTTOM)
            .width(SheetSpec.GRABBER_WIDTH).height(SheetSpec.GRABBER_HEIGHT)
            .clip(RoundedCornerShape(SheetSpec.GRABBER_RADIUS)).background(colors.separator)
            .align(Alignment.CenterHorizontally))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                QuietLedgerText(BudgetSetup.monthLabel(monthKey), token = TypeTokens.labelSmall,
                    color = colors.labelSecondary, modifier = Modifier.padding(bottom = SheetSpec.TITLE_GAP))
                QuietLedgerText(if (current == null) "设置月预算与固定存款" else "修改预算与固定存款",
                    token = TypeTokens.sheetTitle, color = colors.label, tabular = false, maxLines = 2)
            }
            BudgetSheetClose(onDismiss)
        }
        BudgetConfigFormFields(
            limitDraft = limitDraft,
            onLimitChange = { limitDraft = it },
            reserveDraft = reserveDraft,
            onReserveChange = { reserveDraft = it },
            monthKey = monthKey,
            onSave = onSave,
            spentCents = spentCents,
        )
    }
}

/** 可复用的「月预算 + 固定存款」编辑表单：供初次设置弹层与齿轮设置内嵌小卡片共用，避免重复。 */
@Composable
fun BudgetConfigFormFields(
    limitDraft: String,
    onLimitChange: (String) -> Unit,
    reserveDraft: String,
    onReserveChange: (String) -> Unit,
    monthKey: String,
    onSave: (BudgetConfigEntity) -> Unit,
    modifier: Modifier = Modifier,
    spentCents: Long = 0L,
) {
    val colors = QuietLedgerTheme.colors
    val limitCents = BudgetSetup.parseMonthlyLimit(limitDraft)
    val reserveCents = BudgetSetup.parseFixedReserve(reserveDraft)
    val remainingDays = remember(monthKey) { BudgetSetup.remainingDaysOf(monthKey) }
    val dailyCents = BudgetSetup.dailyQuotaCents(limitCents, reserveCents, remainingDays, spentCents)
    val limitInvalid = limitDraft.isNotEmpty() && !BudgetSetup.isTypingDecimal(limitDraft) && limitCents == null
    val reserveInvalid = reserveDraft.isNotEmpty() && !BudgetSetup.isTypingDecimal(reserveDraft) && reserveCents == null
    val errorText = when {
        limitInvalid -> "月预算格式不正确（支持负数，最多两位小数）"
        reserveInvalid -> "固定存款格式不正确（支持负数，最多两位小数）"
        else -> null
    }
    val saveEnabled = BudgetSetup.canSave(limitDraft, reserveDraft)
    Column(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(top = BudgetSheetSpec.TITLE_BOTTOM)) {
            SignedAmountField("月预算", "本月计划预算（可为负），例如 3000", limitDraft, onLimitChange,
                invalid = limitInvalid)
            Spacer(Modifier.height(BudgetSheetSpec.FIELD_GAP))
            SignedAmountField("固定存款", "本月留存金额（可为负），例如 800", reserveDraft, onReserveChange,
                invalid = reserveInvalid)
        }
        DailyQuotaBox(remainingDays, dailyCents, spentCents)
        QuietLedgerText(errorText ?: "月预算与固定存款均支持输入负数，日均按扣除本月已花后的剩余天数（含今天）均摊。",
            token = TypeTokens.caption2, color = if (errorText != null) colors.red else colors.labelTertiary,
            tabular = false, maxLines = 2, modifier = Modifier.padding(top = BudgetSheetSpec.NOTE_TOP))
        // 保存：热区恒 ≥ 48dp；金额格式非法时置灰不可点（令牌 `buttons.states.disabled`）。
        Box(Modifier.fillMaxWidth().padding(top = BudgetSheetSpec.ACTION_TOP)
            .heightIn(min = Dimens.touchTargetMin).clip(RoundedCornerShape(Dimens.radiusCard))
            .background(colors.green.copy(alpha = if (saveEnabled) 1f else BudgetSheetSpec.DISABLED_ALPHA))
            .semantics { contentDescription = "保存预算" }
            .clickable(enabled = saveEnabled, role = Role.Button, onClick = {
                val limit = BudgetSetup.parseMonthlyLimit(limitDraft) ?: return@clickable
                val reserve = BudgetSetup.parseFixedReserve(reserveDraft) ?: return@clickable
                BudgetSetup.toEntity(monthKey, limit, reserve, System.currentTimeMillis())?.let(onSave)
            }), contentAlignment = Alignment.Center) {
            QuietLedgerText(
                "保存",
                token = TypeTokens.buttonLarge,
                color = if (QuietLedgerTheme.isDark) colors.bgGrouped else colors.white,
                tabular = false,
            )
        }
    }
}
/** 关闭按钮：尺寸与 `LedgerSheet` 的 `SheetClose` 同一套令牌（48dp 热区 + 29dp 圆底 + 15dp 图标）。 */
@Composable
private fun BudgetSheetClose(onClose: () -> Unit) = QuietCloseHitArea(onClose = onClose, innerSize = SheetSpec.CLOSE_FRAME)
/**
 * 带负号的金额输入框：`fill` 底 + 12dp 内边距，热区 ≥ 48dp；使用全字符键盘确保小米等系统可输入 `-`。
 *
 * 注意 `decorationBox` 里的 `inner()` **必须无条件调用**：放进 `if (isEmpty)` 分支里，
 * 一旦有输入就换了一次装饰内容，Compose 会丢掉编辑会话，输入法直接挂掉（已知坑）。
 */
@Composable
fun SignedAmountField(
    label: String,
    hint: String,
    value: String,
    onValueChange: (String) -> Unit,
    invalid: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = QuietLedgerTheme.colors
    Column(modifier.fillMaxWidth()) {
        QuietLedgerText(label, token = TypeTokens.footnote,
            color = if (invalid) colors.red else colors.labelSecondary, tabular = false,
            modifier = Modifier.padding(bottom = BudgetSheetSpec.LABEL_GAP))
        Row(Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
            .clip(RoundedCornerShape(Dimens.radiusCard)).background(colors.fill)
            .padding(horizontal = BudgetSheetSpec.FIELD_PADDING_X), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BudgetSheetSpec.LABEL_GAP)) {
            QuietLedgerText("¥", token = TypeTokens.amount, color = colors.labelTertiary, tabular = false)
            BasicTextField(
                value = value, onValueChange = onValueChange, singleLine = true,
                // 字号取令牌 `amount` 17sp，并强行打开 tnum，保证两位小数与千分位对齐。
                textStyle = TypeTokens.amount.style.tabularNumbers().copy(color = colors.label),
                cursorBrush = SolidColor(if (invalid) colors.red else colors.green),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            QuietLedgerText(hint, token = TypeTokens.amount, color = colors.labelTertiary,
                                tabular = false, maxLines = 1)
                        }
                        // 无条件调用，不能挪进上面的 if 分支（见上方注释）。
                        inner()
                    }
                },
            )
        }
    }
}
/** 日均可用：`(月预算 − 固定存款 − 本月已扣预算池支出) / 剩余天数`，金额用令牌字号且开 tnum；未填齐时显示占位而不是编一个 0 元。 */
@Composable
private fun DailyQuotaBox(remainingDays: Int, dailyCents: Long?, spentCents: Long = 0L) {
    val colors = QuietLedgerTheme.colors
    val detailText = if (spentCents != 0L) {
        "已扣本月支出 ${Money.formatYuan(spentCents)} · 按剩余 $remainingDays 天（含今天）均摊"
    } else {
        "按剩余 $remainingDays 天（含今天）均摊"
    }
    Column(Modifier.fillMaxWidth().padding(top = BudgetSheetSpec.SUMMARY_TOP)
        .clip(RoundedCornerShape(BudgetSheetSpec.SUMMARY_RADIUS)).background(colors.fill)
        .padding(horizontal = BudgetSheetSpec.SUMMARY_PADDING_X, vertical = BudgetSheetSpec.SUMMARY_PADDING_Y)) {
        QuietLedgerText("日均可用", token = TypeTokens.labelSmall, color = colors.labelSecondary, tabular = false)
        QuietLedgerText(if (dailyCents != null) Money.formatYuan(dailyCents) else "¥--",
            token = TypeTokens.netWorth, color = if (dailyCents != null) colors.green else colors.labelTertiary,
            maxLines = 1, modifier = Modifier.padding(top = BudgetSheetSpec.SUMMARY_LABEL_GAP).tabularNumbers())
        QuietLedgerText(detailText, token = TypeTokens.caption2,
            color = colors.labelTertiary, tabular = false, maxLines = 1,
            modifier = Modifier.padding(top = BudgetSheetSpec.SUMMARY_LABEL_GAP))
    }
}
