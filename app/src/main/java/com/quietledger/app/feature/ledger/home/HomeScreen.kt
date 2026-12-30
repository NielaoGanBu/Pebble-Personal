package com.quietledger.app.feature.ledger.home
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background; import androidx.compose.foundation.border; import androidx.compose.foundation.clickable; import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*; import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState; import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape; import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person; import androidx.compose.material.icons.filled.Refresh; import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api; import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet; import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable; import androidx.compose.runtime.LaunchedEffect; import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf; import androidx.compose.runtime.remember; import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment; import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip; import androidx.compose.ui.draw.drawBehind; import androidx.compose.ui.geometry.CornerRadius; import androidx.compose.ui.graphics.Brush; import androidx.compose.ui.graphics.Color; import androidx.compose.ui.graphics.PathEffect; import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap; import androidx.compose.ui.graphics.drawscope.Stroke; import androidx.compose.ui.graphics.graphicsLayer; import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource; import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription; import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow; import androidx.compose.ui.unit.dp; import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.R; import com.quietledger.app.core.engine.budget.BudgetCalculator
import com.quietledger.app.core.model.Money; import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.core.ui.theme.tabularNumbers
import com.quietledger.app.feature.ledger.common.*
/** 首页：整页只有一个滚动容器；钱包是一张分组列表卡，用 `Column` 逐行排布，不嵌套滚动列表。 */
@Composable
fun HomeContent(
    state: HomeUiState, onOpenInbox: () -> Unit, onOpenLedger: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    /** 账户开关：默认回落到首页 VM 单例，未接线的调用点（`AppRoot.kt`）也能真正生效。 */
    onToggleAccount: ((Long, Boolean) -> Unit)? = null,
    /**
     * 当前外观档位与切换回调：由 `AppRoot` 从 Activity 层传下来，首页只负责打开弹层。
     * 判定「是否深色」在 [ThemePreference.isDark] 里，这里不做任何换算。
     */
    themeMode: ThemeMode = ThemePreference.DEFAULT,
    onSelectThemeMode: ((ThemeMode) -> Unit)? = null,
    /** 打开「采集与权限」二级页：首页横幅与「去开启自动采集」都走这里。 */
    onOpenCapturePermissions: (() -> Unit)? = null,
    /** 采集权限缺失/总开关关闭提示；非空时展示在首页顶部。 */
    captureWarning: String? = null,
    /** 点击单张银行卡按账户跳转账单筛选（首页多卡汇总弹层用）。 */
    onOpenLedgerAccount: ((Long) -> Unit)? = null,
    /** 单钱包卡片右上角「同步」点击回调；默认走首页 VM。 */
    onSyncWallet: ((com.quietledger.app.feature.capture.accessibility.WalletSyncTarget) -> Unit)? = null,
    /** 钱包区块「管理账户」左侧的一键顺序「同步」；按已启用的钱包依次同步。 */
    onSyncAll: (() -> Unit)? = null,
    /** 从首页「存款基金」弹层直接跳转到「账单 · 存款」子窗口。 */
    onOpenSavingsInLedger: (() -> Unit)? = null,
) {
    var managing by remember { mutableStateOf(false) }
    var bankCardsSheet by remember { mutableStateOf(false) }
    var addBankCardSheet by remember { mutableStateOf(false) }
    var editingWallet by remember { mutableStateOf<WalletCardModel?>(null) }
    var savingsFundSheet by remember { mutableStateOf(false) }
    // 右上角齿轮弹层：含「外观」与「修改预算和存款」两张嵌套小卡片。
    var settingsSheet by remember { mutableStateOf(false) }
    // 预算弹层：首页总览卡「一键配置」直接打开月预算与固定存款设置。
    var budgetSheet by remember { mutableStateOf(false) }
    var manualSheet by manualEntrySession().visible
    val context = LocalContext.current
    val homeVm: HomeViewModel = viewModel(factory = QuietLedgerApp.containerOf(context).homeViewModelFactory)
    var savedBudget by remember { mutableStateOf<BudgetConfigEntity?>(null) }
    val monthKey = homeVm.currentMonthKey()
    LaunchedEffect(budgetSheet, settingsSheet, monthKey) {
        if (budgetSheet || settingsSheet) savedBudget = homeVm.budgetOf(monthKey)
    }
    val openBudget: () -> Unit = { budgetSheet = true }
    val toggle = onToggleAccount ?: { id: Long, enabled: Boolean -> homeVm.setAccountEnabled(id, enabled) }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Dimens.screenPaddingX,
            end = Dimens.screenPaddingX,
            top = Dimens.pageHeadTop,
            bottom = Dimens.screenPaddingBottom,
        ),
    ) {
        item(key = "home_head") {
            HomePageHead(state.dateLabel, onOpenManual = { manualSheet = true }, onOpenTheme = { settingsSheet = true })
        }
        item(key = "home_overview") {
            OverviewCard(state.quota, state.netWorthCents, state.connectedWallets, openBudget)
            if (state.pendingCount > 0) {
                Spacer(Modifier.height(Dimens.cardGap))
                PendingBanner(state.pendingCount, onOpenInbox)
            }
        }
        item(key = "home_wallets") {
            SectionHead(stringResource(R.string.section_wallets)) {
                SyncAllEntry { (onSyncAll ?: { homeVm.syncAll(context) })() }
                AccountManageEntry { managing = true }
            }
            WalletGrid(
                wallets = state.wallets + listOfNotNull(state.liability),
                onWalletClick = { wallet ->
                    when {
                        wallet.isSavingsFund -> if (state.savingsProblem != null) onOpenSavingsInLedger?.invoke() else savingsFundSheet = true
                        (wallet.isBankSummary || wallet.typeName == "BANK_CARD") && state.bankCards.isNotEmpty() -> bankCardsSheet = true
                        else -> editingWallet = wallet
                    }
                },
                onSyncWallet = { wallet ->
                    val target = wallet.syncTarget
                    if (target != null) {
                        (onSyncWallet ?: { t -> homeVm.syncWallet(context, t, deepSync = false) })(target)
                    }
                },
                onSyncWalletDeep = { wallet ->
                    // WalletGrid 已经限定支持长按的账户，避免在回调里再次过滤掉支付宝。
                    wallet.syncTarget?.let { target ->
                        homeVm.syncWallet(context, target, deepSync = true)
                    }
                },
                onAddBankCard = { addBankCardSheet = true },
            )
        }
        // 权限提示属于次级信息：放在钱包之后，不与净资产争首屏。
        if (captureWarning != null && onOpenCapturePermissions != null) {
            item(key = "home_capture_warning") {
                Spacer(Modifier.height(Dimens.cardGap))
                CaptureWarningBanner(captureWarning, onOpenCapturePermissions)
            }
        }
    }
    if (settingsSheet) {
        HomeSettingsSheet(
            currentTheme = themeMode,
            monthKey = monthKey,
            currentBudget = savedBudget,
            onDismiss = { settingsSheet = false },
            onSelectTheme = { mode -> onSelectThemeMode?.invoke(mode) },
            onSaveBudget = { entity ->
                homeVm.saveBudget(entity.monthKey, entity.monthlyLimitCents, entity.fixedReserveCents)
                settingsSheet = false
            },
            budgetPoolSpentCents = state.budgetPoolSpentCents,
        )
    }
    if (manualSheet) {
        ManualEntryFlow(
            accounts = state.accounts,
            categories = state.categoryOptions,
            onRecord = homeVm::recordManual,
            onDismiss = { manualSheet = false },
        )
    }
    if (managing) {
        AccountManageSheet(
            accounts = state.accounts,
            onDismiss = { managing = false },
            onToggle = { id, enabled -> toggle(id, enabled) },
            onAddBankCard = {
                managing = false
                addBankCardSheet = true
            },
        )
    }
    if (bankCardsSheet && state.bankCards.isNotEmpty()) {
        BankCardsSheet(
            cards = state.bankCards,
            onDismiss = { bankCardsSheet = false },
            onSelectCard = { card ->
                bankCardsSheet = false
                editingWallet = card
            },
            onAddCard = { addBankCardSheet = true },
            onDeleteCard = { card -> homeVm.deleteBankCard(card.accountId) },
            onReorderCards = homeVm::reorderBankCards,
        )
    }
    if (addBankCardSheet) {
        AddBankCardSheet(
            onDismiss = { addBankCardSheet = false },
            onConfirm = { name, bankName, cardLast4, onError ->
                homeVm.addManualBankCard(name, bankName, cardLast4) { msg ->
                    if (msg.startsWith("已添加")) {
                        addBankCardSheet = false
                    } else {
                        onError(msg)
                    }
                }
            },
        )
    }
    editingWallet?.let { targetWallet ->
        val latestWallet = state.bankCards.firstOrNull { it.accountId == targetWallet.accountId }
            ?: state.wallets.firstOrNull { it.accountId == targetWallet.accountId }
            ?: state.accounts.firstOrNull { it.accountId == targetWallet.accountId }
            ?: targetWallet
        WalletBalanceEditSheet(
            wallet = latestWallet,
            onDismiss = { editingWallet = null },
            onSave = { cents ->
                homeVm.updateWalletBalance(latestWallet.accountId, cents)
                editingWallet = null
            },
            onRename = { newName ->
                homeVm.renameAccount(latestWallet.accountId, newName)
            },
        )
    }
    if (savingsFundSheet && state.savingsProblem == null) {
        val fundWallet = state.wallets.firstOrNull { it.isSavingsFund }
        SavingsFundSheet(
            totalCents = fundWallet?.balanceCents ?: state.savingsAdjustmentCents,
            records = state.savingsFundRecords,
            onDismiss = { savingsFundSheet = false },
            onApplyDelta = { delta, note ->
                homeVm.adjustSavingsFundByDelta(context, delta, note)
            },
            onSetTargetTotal = { target ->
                homeVm.setSavingsFundTotal(context, target)
            },
            onOpenLedgerSavings = onOpenSavingsInLedger,
        )
    }
    if (budgetSheet) {
        BudgetSetupSheet(
            monthKey = monthKey,
            current = savedBudget,
            onDismiss = { budgetSheet = false },
            onSave = { entity ->
                // 弹层不会自动关闭：保存成功后由这里收起，并立刻触发首页重算（总览卡切换成「今日可花」）。
                homeVm.saveBudget(entity.monthKey, entity.monthlyLimitCents, entity.fixedReserveCents)
                budgetSheet = false
            },
            spentCents = state.budgetPoolSpentCents,
        )
    }
}
/** 页头图标按钮：48×48 热区、圆角 14dp、图标 21dp。 */
object HeadSpec {
    val ICON_RADIUS = 14.dp; val GLYPH = 21.dp; val GAP = 2.dp
}
/** 页头：日期 + 大标题「今天」；右侧设置为次级图标，「记一笔」固定在最右。 */
@Composable private fun HomePageHead(
    dateLabel: String, onOpenManual: () -> Unit, onOpenTheme: () -> Unit,
) {
    QuietPageHead(
        eyebrow = dateLabel,
        title = stringResource(R.string.home_title),
        trailing = {
            HeadIconButton(Icons.Filled.Settings, stringResource(R.string.head_theme), onOpenTheme)
            Spacer(Modifier.width(HeadSpec.GAP))
            ManualEntryButton(onOpenManual)
        },
    )
}
/** 首页主操作：蓝色「＋ 记一笔」，直接打开手记表单。 */
@Composable private fun ManualEntryButton(onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val label = stringResource(R.string.home_manual_entry)
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier.heightIn(min = Dimens.touchTargetMin)
            .semantics { contentDescription = label }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.heightIn(min = 38.dp).pressScale(interaction).clip(Dimens.pillShape)
                .background(QuietLedgerTheme.accentFill).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            LedgerGlyph(GlyphKind.PLUS, colors.white, Modifier.size(16.dp))
            QuietLedgerText(label, token = TypeTokens.button, color = colors.white, tabular = false, maxLines = 1)
        }
    }
}
@Composable private fun HeadIconButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier.size(Dimens.touchTargetMin)
            .pressScale(interaction)
            .semantics { contentDescription = label }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(38.dp)
                .clip(RoundedCornerShape(HeadSpec.ICON_RADIUS))
                .background(colors.bgSecondary),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = colors.labelSecondary, modifier = Modifier.size(HeadSpec.GLYPH))
        }
    }
}
@Composable private fun SectionHead(title: String, actions: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        QuietLedgerText(title, token = TypeTokens.sheetTitle, color = QuietLedgerTheme.colors.label,
            tabular = false, modifier = Modifier.weight(1f))
        actions()
    }
}
@Composable
private fun TextLinkHitArea(
    text: String,
    contentDesc: String? = null,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier.sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
            .let { base -> if (contentDesc != null) base.semantics { contentDescription = contentDesc } else base }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.pressScale(interaction).clip(RoundedCornerShape(8.dp))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            QuietLedgerText(text, token = TypeTokens.footnote.copy(weight = 600), color = QuietLedgerTheme.colors.blue)
        }
    }
}

/** 一键顺序同步四端入口：48×48 无水波纹热区 + 内层圆角缩放。 */
@Composable private fun SyncAllEntry(onSyncAll: () -> Unit) =
    TextLinkHitArea(text = "全部同步", contentDesc = "全部同步", onClick = onSyncAll)

/** 「管理账户」入口：48×48 无水波纹热区 + 内层圆角缩放。 */
@Composable private fun AccountManageEntry(onOpen: () -> Unit) =
    TextLinkHitArea(text = "管理账户", contentDesc = "管理账户", onClick = onOpen)
/**
 * 管理账户弹层：`components.walletCard.states.disabledAccount` 要求关闭账户收进「管理账户」，
 * 这里列出全部账户（含默认关闭的花呗），逐行 48dp 开关，切换即写库并刷新首页。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountManageSheet(
    accounts: List<WalletCardModel>,
    onDismiss: () -> Unit,
    onToggle: (Long, Boolean) -> Unit,
    onAddBankCard: (() -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary, scrimColor = colors.scrim, tonalElevation = 0.dp, dragHandle = null) {
        AccountManageList(accounts, onDismiss, onToggle, onAddBankCard)
    }
}
/** 弹层内容独立成 Composable：不依赖 Dialog 窗口即可被单测直接测量与点击。 */
@Composable
fun AccountManageList(
    accounts: List<WalletCardModel>,
    onDismiss: () -> Unit,
    onToggle: (Long, Boolean) -> Unit,
    onAddBankCard: (() -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    val accent = colors.blue
    val accentSoft = colors.blue.copy(alpha = 0.12f)
    // 原型 `.sheet{overflow-y:auto}`：账户变多时弹层自身滚动，不裁剪「完成」按钮。
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
        .padding(start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX,
            top = 8.dp, bottom = Dimens.sheetPaddingBottom)) {
        Box(Modifier.padding(top = 5.dp, bottom = 12.dp).width(36.dp).height(5.dp)
            .clip(RoundedCornerShape(3.dp)).background(colors.separator).align(Alignment.CenterHorizontally))
        QuietLedgerText("管理账户", token = TypeTokens.sheetTitle, color = colors.label, tabular = false)
        QuietLedgerText("可按需开启支付宝余额或花呗，也可随时添加个人银行卡。",
            token = TypeTokens.footnote, color = colors.labelSecondary, tabular = false, maxLines = 2,
            modifier = Modifier.padding(top = 6.dp, bottom = 10.dp))
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            accounts.forEach { card ->
                AccountToggleRow(card, onToggle = { onToggle(card.accountId, !card.isEnabled) })
            }
        }
        if (onAddBankCard != null) {
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                    .clip(RoundedCornerShape(Dimens.radiusCard))
                    .background(accentSoft)
                    .border(1.dp, accent.copy(alpha = 0.25f), RoundedCornerShape(Dimens.radiusCard))
                    .semantics { contentDescription = "添加银行卡" }
                    .clickable(role = Role.Button, onClick = onAddBankCard)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                LedgerGlyph(GlyphKind.PLUS, accent, Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                QuietLedgerText("添加银行卡", token = TypeTokens.button, color = accent, tabular = false)
            }
        }
        // 原型 `.btn.btn-text.btn-lg`：透明底、label2 字、min-height 52px、16sp。
        Box(Modifier.fillMaxWidth().padding(top = 14.dp).heightIn(min = 52.dp)
            .clip(RoundedCornerShape(Dimens.radiusCard))
            .clickable(role = Role.Button, onClick = onDismiss), contentAlignment = Alignment.Center) {
            QuietLedgerText("完成", token = TypeTokens.buttonLarge, color = colors.labelSecondary, tabular = false)
        }
    }
}
/** 单账户开关行：整行 48dp 可点，右侧状态胶囊说明当前是「已启用」还是「未启用」。 */
@Composable private fun AccountToggleRow(card: WalletCardModel, onToggle: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    Row(Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
        .clip(RoundedCornerShape(Dimens.radiusCard)).background(colors.fill)
        .semantics { contentDescription = "${card.name} ${if (card.isEnabled) "已启用" else "未启用"}" }
        .clickable(role = Role.Switch, onClick = onToggle)
        .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            QuietLedgerText(card.name, token = TypeTokens.footnote.copy(weight = 550), color = colors.label,
                tabular = false, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (card.isLiability) {
                QuietLedgerText(LiabilityWallet.MANUAL_HINT, token = WalletGridSpec.SUBTITLE,
                    color = colors.labelSecondary, tabular = false, maxLines = 1)
            }
        }
        QuietLedgerText(if (card.isEnabled) "已启用" else "未启用", token = TypeTokens.caption2.copy(weight = 600),
            color = if (card.isEnabled) colors.blue else colors.labelTertiary, tabular = false, maxLines = 1)
    }
}
/** 令牌 `pendingBanner`：8dp 圆点 + 4dp 同色光晕；标题 15/650、副标题 11/500。 */
object PendingSpec {
    val DOT = 8.dp; val GLOW = 16.dp; val GLOW_ALPHA = 0.14f
    val TITLE = TypeTokens.subheadline.copy(weight = 650); val SUB = TypeTokens.caption2.copy(weight = 500)
}
@Composable
private fun CaptureWarningBanner(message: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = QuietLedgerTheme.colors
    // 单行入口：右侧已有「去设置」，正文去掉「，点击前往…」尾句。
    Row(modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin).clip(RoundedCornerShape(Dimens.radiusCard))
        .clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(PendingSpec.DOT).clip(CircleShape).background(colors.orange))
        QuietLedgerText(message.substringBefore("，点击"), token = TypeTokens.footnote, color = colors.labelSecondary,
            tabular = false, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        QuietLedgerText("去设置", token = TypeTokens.footnote.copy(weight = 600), color = colors.blue,
            tabular = false, maxLines = 1)
        LedgerGlyph(GlyphKind.CHEVRON, colors.blue, Modifier.size(14.dp))
    }
}
@Composable
fun PendingBanner(count: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    if (count <= 0) return
    val colors = QuietLedgerTheme.colors
    Row(modifier.fillMaxWidth().heightIn(min = 54.dp).clip(RoundedCornerShape(Dimens.radiusCard))
        .background(colors.orange.copy(alpha = 0.14f)).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 13.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(PendingSpec.GLOW).clip(CircleShape).background(colors.orange.copy(alpha = PendingSpec.GLOW_ALPHA)),
            contentAlignment = Alignment.Center) {
            Box(Modifier.size(PendingSpec.DOT).clip(CircleShape).background(colors.orange))
        }
        Column(Modifier.weight(1f)) {
            QuietLedgerText(stringResource(R.string.pending_title, count), token = PendingSpec.TITLE, color = colors.label)
            QuietLedgerText(stringResource(R.string.pending_sub), token = PendingSpec.SUB,
                color = colors.labelSecondary)
        }
        // 原型 `#pending-slot` 右侧是 `ic-chevron` 右箭头。
        LedgerGlyph(GlyphKind.CHEVRON, colors.orange.copy(alpha = 0.8f), Modifier.size(16.dp))
    }
}
/** 钱包分组列表的间距、行高及图标尺寸。 */
object WalletGridSpec {
    val PADDING_X = 15.dp
    val SUBTITLE = TypeTokens.caption2.copy(weight = 550)
    val SYNC_VISUAL_HEIGHT = 30.dp
    val ROW_MIN_HEIGHT = 64.dp; val ROW_ICON = 34.dp; val ROW_ICON_RADIUS = 9.dp; val ROW_ICON_GLYPH = 19.dp
    val ROW_GAP = 12.dp
    /** 系统字号超过此倍率时，余额换到名称下方，避免与名称互相挤压。 */
    const val STACK_FONT_SCALE = 1.25f
}
/** 钱包分组列表：一张卡内逐行展示资产、负债与存款基金，未绑定银行卡时末行给出低优先级添加入口。 */
@Composable
fun WalletGrid(
    wallets: List<WalletCardModel>,
    onWalletClick: (WalletCardModel) -> Unit,
    modifier: Modifier = Modifier,
    onSyncWallet: (WalletCardModel) -> Unit,
    onSyncWalletDeep: ((WalletCardModel) -> Unit)? = null,
    onAddBankCard: (() -> Unit)? = null,
) {
    // 存款基金不计入净资产，固定排在其他账户之后。
    val rows = wallets.filter { !it.isSavingsFund } + wallets.filter { it.isSavingsFund }
    val showAddBankCard = onAddBankCard != null && wallets.none { it.typeName == "BANK_CARD" }
    var syncingId by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(syncingId) {
        if (syncingId != null) {
            kotlinx.coroutines.delay(2_200L)
            syncingId = null
        }
    }
    QuietLedgerCard(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            rows.forEachIndexed { index, wallet ->
                if (index > 0) WalletRowDivider()
                val allowDeepSync = wallet.syncTarget == com.quietledger.app.feature.capture.accessibility.WalletSyncTarget.BANK_CARD ||
                    wallet.syncTarget == com.quietledger.app.feature.capture.accessibility.WalletSyncTarget.WECHAT ||
                    wallet.syncTarget == com.quietledger.app.feature.capture.accessibility.WalletSyncTarget.ALIPAY
                WalletCard(
                    wallet = wallet,
                    isSyncing = syncingId == wallet.accountId,
                    onClick = { onWalletClick(wallet) },
                    onSync = {
                        syncingId = wallet.accountId
                        onSyncWallet(wallet)
                    },
                    onLongSync = if (allowDeepSync && onSyncWalletDeep != null) {
                        {
                            syncingId = wallet.accountId
                            onSyncWalletDeep(wallet)
                        }
                    } else null,
                )
            }
            if (showAddBankCard) {
                if (rows.isNotEmpty()) WalletRowDivider()
                AddBankCardGridTile(onClick = { onAddBankCard?.invoke() })
            }
        }
    }
}
/** 行间细线从文字列起画，图标列留白。 */
@Composable private fun WalletRowDivider() {
    Box(Modifier.padding(start = WalletGridSpec.PADDING_X + WalletGridSpec.ROW_ICON + WalletGridSpec.ROW_GAP)
        .fillMaxWidth().height(Dimens.tabBarTopLine).background(QuietLedgerTheme.colors.separator))
}
/** 列表末行「添加银行卡」：纯文字操作，不占用卡片级视觉。 */
@Composable
private fun AddBankCardGridTile(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val accent = QuietLedgerTheme.colors.blue
    Row(
        modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = WalletGridSpec.PADDING_X, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WalletGridSpec.ROW_GAP),
    ) {
        Box(Modifier.width(WalletGridSpec.ROW_ICON), contentAlignment = Alignment.Center) {
            LedgerGlyph(GlyphKind.PLUS, accent, Modifier.size(16.dp))
        }
        QuietLedgerText("添加银行卡", token = TypeTokens.footnote.copy(weight = 550), color = accent,
            tabular = false, modifier = Modifier.weight(1f))
    }
}
/** 钱包行：图标与名称在左，余额在右；行尾 48dp 固定为同步按钮，不支持同步的账户显示箭头。 */
@Composable
private fun WalletCard(
    wallet: WalletCardModel,
    isSyncing: Boolean,
    onClick: () -> Unit,
    onSync: () -> Unit,
    modifier: Modifier = Modifier,
    onLongSync: (() -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    val style = LedgerVisuals.ofAccountType(wallet.typeName)
    val fundUnavailable = wallet.isSavingsFund && wallet.balanceCents == null
    // 未校准余额按 ¥0.00 展示，支持负值；存款记录异常时不给出金额。
    val displayCents = wallet.balanceCents ?: 0L
    val negPrefix = if (!wallet.isLiability && displayCents < 0L) "-" else ""
    val balanceText = if (fundUnavailable) "暂不可用" else {
        LiabilityWallet.amountPrefix(wallet.isLiability) + negPrefix + "¥" + Money.format(displayCents).removePrefix("-")
    }
    val stacked = LocalDensity.current.fontScale > WalletGridSpec.STACK_FONT_SCALE ||
        balanceText.length > 12 || wallet.name.length > 8
    val balanceColor = when {
        fundUnavailable -> colors.labelSecondary
        wallet.isLiability -> colors.red
        displayCents < 0L -> colors.red
        else -> colors.label
    }
    val subtitleText = when {
        fundUnavailable -> wallet.subtitle
        wallet.isSavingsFund -> "不计入总净资产"
        !wallet.isLiability && displayCents < 0L -> "${wallet.subtitle} · 待校准"
        else -> wallet.subtitle
    }
    val balance: @Composable () -> Unit = {
        FitAmountText(balanceText,
            token = TypeTokens.walletBalance.copy(sizeSp = 17, weight = 650, lineHeightSp = 22, letterSpacingSp = -0.3f),
            color = balanceColor,
            modifier = Modifier.tabularNumbers())
    }
    Row(
        modifier.fillMaxWidth().heightIn(min = WalletGridSpec.ROW_MIN_HEIGHT)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = WalletGridSpec.PADDING_X, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(WalletGridSpec.ROW_ICON).clip(RoundedCornerShape(WalletGridSpec.ROW_ICON_RADIUS))
            .background(LedgerVisuals.container(style)), contentAlignment = Alignment.Center) {
            LedgerGlyph(style.kind, LedgerVisuals.foreground(style.tint), Modifier.size(WalletGridSpec.ROW_ICON_GLYPH))
        }
        Spacer(Modifier.width(WalletGridSpec.ROW_GAP))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            QuietLedgerText(wallet.name, token = TypeTokens.subheadline, color = colors.label,
                maxLines = if (stacked) 2 else 1, overflow = TextOverflow.Ellipsis)
            if (subtitleText.isNotBlank()) {
                QuietLedgerText(subtitleText, token = WalletGridSpec.SUBTITLE, color = colors.labelSecondary,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (stacked) balance()
        }
        if (!stacked) {
            Spacer(Modifier.width(8.dp))
            balance()
        }
        if (wallet.syncTarget != null) {
            SyncHitArea(isSyncing, onSync, onLongSync)
        } else {
            Box(Modifier.size(Dimens.touchTargetMin), contentAlignment = Alignment.Center) {
                LedgerGlyph(GlyphKind.CHEVRON, colors.labelTertiary, Modifier.size(15.dp))
            }
        }
    }
}
@Composable private fun SyncPill(isSyncing: Boolean, modifier: Modifier = Modifier) {
    val colors = QuietLedgerTheme.colors
    val rotation = if (isSyncing) {
        val transition = rememberInfiniteTransition(label = "wallet_sync_spin")
        val angle by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
            label = "wallet_sync_angle",
        )
        angle
    } else 0f
    Box(
        modifier.size(WalletGridSpec.SYNC_VISUAL_HEIGHT).clip(CircleShape).background(colors.blue.copy(alpha = 0.10f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Filled.Refresh,
            contentDescription = null,
            tint = colors.blue,
            modifier = Modifier.size(17.dp).graphicsLayer { rotationZ = rotation },
        )
    }
}
/** 行内同步：48×48 独立热区；点击常规同步，长按深度同步。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable private fun SyncHitArea(
    isSyncing: Boolean,
    onSync: () -> Unit,
    onLongSync: (() -> Unit)?,
) {
    val label = stringResource(R.string.wallet_sync)
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier.size(Dimens.touchTargetMin)
            .semantics { contentDescription = label }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onSync,
                onLongClick = if (onLongSync != null) {
                    {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongSync()
                    }
                } else null,
            ),
        contentAlignment = Alignment.Center,
    ) {
        SyncPill(isSyncing, Modifier.pressScale(interaction))
    }
}
object OverviewSpec {
    val PADDING_TOP = 15.dp; val PADDING_X = 16.dp; val PADDING_BOTTOM = 14.dp
    val BAR_HEIGHT = 4.dp; val BAR_RADIUS = 2.dp; val BAR_TOP_GAP = 13.dp
    val FOOTNOTE_TOP_GAP = 6.dp; val COLUMN_GAP = 12.dp; val LABEL_GAP = 3.dp
    /** 首屏主数字：总净资产。 */
    val NET_WORTH = TypeTokens.largeTitle.copy(sizeSp = 40, lineHeightSp = 48, letterSpacingSp = -1.2f)
}
/**
 * 首页总览白卡：
 * - 主信息是「总净资产」大号数字，放不下时自动缩小字号；
 * - 细分割线下为次级的「今日可花」：已设预算显示额度、环形进度与预算构成，未设预算整行可点进入设置。
 */
@Composable
fun OverviewCard(
    quota: BudgetCalculator.Outcome, netWorthCents: Long, connectedWallets: Int,
    onSetupBudget: () -> Unit, modifier: Modifier = Modifier,
) {
    val colors = QuietLedgerTheme.colors
    QuietLedgerCard(modifier.fillMaxWidth(), shape = Dimens.heroCardShape) {
        Column(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(OverviewSpec.PADDING_X, OverviewSpec.PADDING_TOP,
                OverviewSpec.PADDING_X, OverviewSpec.PADDING_BOTTOM)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(OverviewSpec.COLUMN_GAP)) {
                    QuietLedgerText(stringResource(R.string.overview_net_worth), token = TypeTokens.subheadline,
                        color = colors.labelSecondary, tabular = false, modifier = Modifier.weight(1f))
                    QuietLedgerText(stringResource(R.string.overview_wallets_connected, connectedWallets),
                        token = TypeTokens.footnote, color = colors.labelSecondary)
                }
                AnimatedContent(
                    targetState = netWorthCents,
                    transitionSpec = {
                        (slideInVertically { it / 4 } + fadeIn(tween(220))) togetherWith
                            (slideOutVertically { -it / 4 } + fadeOut(tween(180)))
                    },
                    label = "hero_net_worth",
                ) { cents ->
                    FitAmountText(Money.formatYuan(cents), token = OverviewSpec.NET_WORTH,
                        color = if (cents < 0L) colors.red else colors.label,
                        modifier = Modifier.fillMaxWidth().padding(top = OverviewSpec.LABEL_GAP).tabularNumbers())
                }
            }
            Box(Modifier.padding(horizontal = OverviewSpec.PADDING_X).fillMaxWidth()
                .height(Dimens.tabBarTopLine).background(colors.separator))
            when (quota) {
                is BudgetCalculator.Outcome.Ready -> ReadyQuota(quota)
                BudgetCalculator.Outcome.NotConfigured -> BudgetSetupRow(onSetupBudget)
            }
        }
    }
}
/** 已设预算：「今日可花」额度 + 环形进度，下方一行说明预算构成；超支时额度与说明转红。 */
@Composable private fun ReadyQuota(quota: BudgetCalculator.Outcome.Ready) {
    val colors = QuietLedgerTheme.colors
    val overspent = quota.overspentCents > 0L
    val pool = (quota.config.monthlyLimitCents - quota.config.fixedReserveCents).coerceAtLeast(1L)
    val ratio = ((quota.spentBeforeTodayCents + quota.spentTodayCents).toFloat() / pool).coerceIn(0f, 1f)
    Column(Modifier.fillMaxWidth().padding(horizontal = OverviewSpec.PADDING_X, vertical = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(OverviewSpec.COLUMN_GAP)) {
            Column(Modifier.weight(1f)) {
                QuietLedgerText(stringResource(R.string.overview_today_quota), token = TypeTokens.footnote,
                    color = colors.labelSecondary, tabular = false)
                AnimatedContent(
                    targetState = quota.displayQuotaCents.coerceAtLeast(0L),
                    transitionSpec = {
                        (slideInVertically { it / 4 } + fadeIn(tween(240))) togetherWith
                            (slideOutVertically { -it / 4 } + fadeOut(tween(180)))
                    },
                    label = "hero_quota",
                ) { cents ->
                    FitAmountText("¥" + Money.format(cents), token = TypeTokens.sheetTitle,
                        color = if (overspent) colors.red else colors.label,
                        modifier = Modifier.padding(top = 2.dp).tabularNumbers())
                }
                if (overspent) {
                    QuietLedgerText(stringResource(R.string.overview_overspent, "¥" + Money.format(quota.overspentCents)),
                        token = TypeTokens.footnote.copy(weight = 600), color = colors.red,
                        modifier = Modifier.padding(top = 2.dp))
                }
            }
            BudgetRing(ratio = ratio, ringColor = if (overspent) colors.red else colors.blue, textColor = colors.label)
        }
        QuietLedgerText(
            stringResource(R.string.overview_budget_footnote, Money.formatYuan(quota.config.monthlyLimitCents),
                Money.formatYuan(quota.config.fixedReserveCents), quota.remainingDays),
            token = TypeTokens.labelSmall.copy(weight = 550), color = colors.labelSecondary,
            modifier = Modifier.padding(top = OverviewSpec.FOOTNOTE_TOP_GAP))
    }
}
/** 未设预算：整行都是设置入口，右侧胶囊标明动作。 */
@Composable private fun BudgetSetupRow(onSetupBudget: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = onSetupBudget)
            .padding(horizontal = OverviewSpec.PADDING_X, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OverviewSpec.COLUMN_GAP),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            QuietLedgerText(stringResource(R.string.overview_today_quota), token = TypeTokens.footnote,
                color = colors.labelSecondary, tabular = false)
            QuietLedgerText(stringResource(R.string.overview_no_budget), token = TypeTokens.subheadline,
                color = colors.label, tabular = false)
        }
        Box(Modifier.heightIn(min = 34.dp).clip(Dimens.pillShape)
            .background(colors.blue.copy(alpha = 0.10f)).padding(horizontal = 14.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center) {
            QuietLedgerText(stringResource(R.string.overview_budget_setup), token = TypeTokens.button,
                color = colors.blue, tabular = false)
        }
    }
}
@Composable private fun BudgetRing(ratio: Float, ringColor: Color, textColor: Color) {
    val animatedRatio by animateFloatAsState(
        targetValue = ratio,
        animationSpec = tween(durationMillis = 750, easing = FastOutSlowInEasing),
        label = "budget_ring_progress",
    )
    val trackColor = QuietLedgerTheme.colors.fillStrong
    val pct = (animatedRatio * 100f).toInt().coerceIn(0, 100)
    // 环随系统字号放大，百分比文字不会压到描边。
    val ringSize = 54.dp * LocalDensity.current.fontScale.coerceIn(1f, 2f)
    Box(Modifier.size(ringSize), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val sw = 5.5.dp.toPx()
            val stroke = Stroke(width = sw, cap = StrokeCap.Round)
            drawArc(
                color = trackColor,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                style = stroke,
            )
            drawArc(
                color = ringColor,
                startAngle = -90f,
                sweepAngle = 360f * animatedRatio,
                useCenter = false,
                style = stroke,
            )
        }
        QuietLedgerText("$pct%", token = TypeTokens.caption2.copy(weight = 700), color = textColor)
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BankCardsSheet(
    cards: List<WalletCardModel>,
    onDismiss: () -> Unit,
    onSelectCard: (WalletCardModel) -> Unit,
    onAddCard: () -> Unit,
    onDeleteCard: (WalletCardModel) -> Unit,
    onReorderCards: (List<Long>) -> Unit = {},
) {
    val colors = QuietLedgerTheme.colors
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val sheetBg = colors.bgSecondary
    val inkPrimary = colors.label
    val inkMuted = colors.labelSecondary
    val grabberColor = colors.separator
    val accent = colors.blue
    val accentSoft = colors.blue.copy(alpha = 0.12f)
    val addCardBg = colors.fill
    val dashColor = colors.blue.copy(alpha = 0.38f)
    val redAccent = colors.red
    val closeColor = colors.labelSecondary

    var openedCardId by remember { mutableStateOf<Long?>(null) }
    var confirmingDelete by remember { mutableStateOf<WalletCardModel?>(null) }

    var orderedCards by remember { mutableStateOf(cards) }
    val listState = rememberLazyListState()
    var draggingCardId by remember { mutableStateOf<Long?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var fingerYInList by remember { mutableFloatStateOf(-1f) }
    val currentOrderedCards by rememberUpdatedState(orderedCards)

    LaunchedEffect(cards, draggingCardId) {
        if (draggingCardId == null) {
            orderedCards = cards
        }
    }
    LaunchedEffect(draggingCardId) {
        if (draggingCardId != null) {
            openedCardId = null
        }
    }

    fun performSwapIfNeeded(dragId: Long) {
        val visible = listState.layoutInfo.visibleItemsInfo
        val draggedInfo = visible.firstOrNull { it.key == dragId } ?: return
        val list = orderedCards
        val curIdx = list.indexOfFirst { it.accountId == dragId }
        if (curIdx < 0) return

        val draggedCenter = draggedInfo.offset + dragOffsetY + draggedInfo.size / 2f
        if (curIdx < list.lastIndex) {
            val nextCard = list[curIdx + 1]
            val nextInfo = visible.firstOrNull { it.key == nextCard.accountId }
            if (nextInfo != null && draggedCenter > nextInfo.offset + nextInfo.size / 2f) {
                val delta = nextInfo.offset - draggedInfo.offset
                orderedCards = list.toMutableList().apply {
                    removeAt(curIdx)
                    add(curIdx + 1, list[curIdx])
                }
                dragOffsetY -= delta.toFloat()
                return
            }
        }
        if (curIdx > 0) {
            val prevCard = list[curIdx - 1]
            val prevInfo = visible.firstOrNull { it.key == prevCard.accountId }
            if (prevInfo != null && draggedCenter < prevInfo.offset + prevInfo.size / 2f) {
                val delta = draggedInfo.offset - prevInfo.offset
                orderedCards = list.toMutableList().apply {
                    removeAt(curIdx)
                    add(curIdx - 1, list[curIdx])
                }
                dragOffsetY += delta.toFloat()
            }
        }
    }

    // 拖到 3 张视窗上下边缘时平滑自动滚动列表
    LaunchedEffect(draggingCardId) {
        val dragId = draggingCardId ?: return@LaunchedEffect
        val edgeThresholdPx = with(density) { 44.dp.toPx() }
        val maxStepPx = with(density) { 6.dp.toPx() }
        while (draggingCardId == dragId) {
            val viewportH = listState.layoutInfo.viewportSize.height.toFloat()
            val fy = fingerYInList
            if (viewportH > 0f && fy >= 0f) {
                val scrollDelta = when {
                    fy < edgeThresholdPx && listState.canScrollBackward -> {
                        val ratio = ((edgeThresholdPx - fy) / edgeThresholdPx).coerceIn(0f, 1f)
                        -(maxStepPx * (0.35f + 0.65f * ratio))
                    }
                    fy > viewportH - edgeThresholdPx && listState.canScrollForward -> {
                        val ratio = ((fy - (viewportH - edgeThresholdPx)) / edgeThresholdPx).coerceIn(0f, 1f)
                        maxStepPx * (0.35f + 0.65f * ratio)
                    }
                    else -> 0f
                }
                if (scrollDelta != 0f) {
                    val consumed = listState.scrollBy(scrollDelta)
                    if (consumed != 0f) {
                        dragOffsetY += consumed
                        performSwapIfNeeded(dragId)
                    }
                }
            }
            delay(16L)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
        containerColor = sheetBg, scrimColor = colors.scrim, tonalElevation = 0.dp, dragHandle = null,
    ) {
        Column(
            Modifier.fillMaxWidth()
                .padding(start = 18.dp, end = 18.dp, bottom = Dimens.sheetPaddingBottom),
        ) {
            Box(
                Modifier.padding(top = 10.dp, bottom = 14.dp)
                    .width(36.dp).height(4.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(grabberColor)
                    .align(Alignment.CenterHorizontally),
            )
            BasicText(
                text = "银行卡明细",
                style = TypeTokens.sheetTitle.style.copy(
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = inkPrimary,
                ),
            )
            Spacer(Modifier.height(4.dp))
            BasicText(
                text = "点击改名或校余额 · 长按拖动排序 · 左滑移除",
                style = TypeTokens.footnote.style.copy(
                    fontSize = 12.sp,
                    color = inkMuted,
                ),
                maxLines = 2,
            )
            Spacer(Modifier.height(14.dp))

            // 固定最大 3 张卡片视窗高度（约 252.dp），超 3 张内部滚动，顶部标题与底部操作区保持固定
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 252.dp),
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val hitItem = listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                                    val top = item.offset.toFloat()
                                    val bottom = top + item.size.toFloat()
                                    down.position.y in top..bottom
                                } ?: return@awaitEachGesture
                                val targetCardId = hitItem.key as? Long ?: return@awaitEachGesture

                                val touchSlop = viewConfiguration.touchSlop
                                var longPressed = false
                                var activeChange = down
                                val deadline = SystemClock.uptimeMillis() + 260L

                                while (true) {
                                    val remaining = deadline - SystemClock.uptimeMillis()
                                    if (remaining <= 0L) {
                                        longPressed = true
                                        break
                                    }
                                    val event = withTimeoutOrNull(remaining) { awaitPointerEvent() }
                                    if (event == null) {
                                        longPressed = true
                                        break
                                    }
                                    val ch = event.changes.firstOrNull { it.id == down.id } ?: break
                                    activeChange = ch
                                    if (!ch.pressed) {
                                        longPressed = false
                                        break
                                    }
                                    if ((ch.position - down.position).getDistance() > touchSlop) {
                                        longPressed = false
                                        break
                                    }
                                }
                                if (!longPressed) return@awaitEachGesture

                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                openedCardId = null
                                draggingCardId = targetCardId
                                dragOffsetY = 0f
                                fingerYInList = activeChange.position.y

                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val dragChange = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!dragChange.pressed) break
                                        val dy = dragChange.positionChange().y
                                        dragChange.consume()
                                        dragOffsetY += dy
                                        fingerYInList = dragChange.position.y
                                        performSwapIfNeeded(targetCardId)
                                    }
                                } finally {
                                    draggingCardId = null
                                    dragOffsetY = 0f
                                    fingerYInList = -1f
                                    onReorderCards(currentOrderedCards.map { it.accountId })
                                }
                            }
                        },
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(orderedCards, key = { it.accountId }) { card ->
                        val isDraggingThis = draggingCardId == card.accountId
                        val itemMod = if (isDraggingThis) Modifier else Modifier.animateItem()
                        SwipeableBankCardRow(
                            card = card,
                            isOpened = openedCardId == card.accountId,
                            isDragging = isDraggingThis,
                            isAnyDragging = draggingCardId != null,
                            dragTranslationY = if (isDraggingThis) dragOffsetY else 0f,
                            accent = accent,
                            modifier = itemMod,
                            onDraggingOpen = { openedCardId = card.accountId },
                            onOpenChanged = { open ->
                                openedCardId = if (open) card.accountId else if (openedCardId == card.accountId) null else openedCardId
                            },
                            onClickCard = {
                                if (openedCardId == card.accountId) {
                                    openedCardId = null
                                } else {
                                    openedCardId = null
                                    onSelectCard(card)
                                }
                            },
                            onRequestDelete = { confirmingDelete = card },
                        )
                    }
                }

                if (orderedCards.size > 3 && listState.canScrollForward && draggingCardId == null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(26.dp)
                            .background(Brush.verticalGradient(listOf(Color.Transparent, sheetBg))),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            // 底部添加银行卡卡片：高 66.dp、圆角 18.dp、1.5dp 虚线松墨描边（固定不随卡片列表滚动）
            Row(
                Modifier.fillMaxWidth().height(66.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(addCardBg)
                    .drawBehind {
                        val strokePx = 1.5.dp.toPx()
                        val r = 18.dp.toPx()
                        drawRoundRect(
                            color = dashColor,
                            cornerRadius = CornerRadius(r, r),
                            style = Stroke(
                                width = strokePx,
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f),
                            ),
                        )
                    }
                    .semantics { contentDescription = "手动添加银行卡" }
                    .clickable(role = Role.Button) {
                        openedCardId = null
                        onAddCard()
                    }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    BasicText(
                        text = "手动添加银行卡",
                        style = TypeTokens.footnote.style.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = accent,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    BasicText(
                        text = "输入名称、所属银行与尾号",
                        style = TypeTokens.caption2.style.copy(
                            fontSize = 11.5.sp,
                            color = inkMuted,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    Modifier.size(34.dp).clip(CircleShape).background(accentSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    LedgerGlyph(GlyphKind.PLUS, accent, Modifier.size(16.dp))
                }
            }
            Spacer(Modifier.height(14.dp))
            Box(
                Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                    .clip(RoundedCornerShape(Dimens.radiusCard))
                    .clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = "关闭",
                    style = TypeTokens.buttonLarge.style.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = closeColor,
                    ),
                )
            }
        }
    }

    confirmingDelete?.let { card ->
        AlertDialog(
            onDismissRequest = { confirmingDelete = null },
            containerColor = colors.bgSecondary,
            title = { QuietLedgerText("确认移除「${card.name}」", token = TypeTokens.sheetTitle, color = colors.label, tabular = false) },
            text = {
                QuietLedgerText(
                    "无历史流水的银行卡将直接删除；已关联历史流水的银行卡会保留流水并仅移出卡包与净资产。",
                    token = TypeTokens.footnote,
                    color = colors.labelSecondary,
                    tabular = false,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = card
                    confirmingDelete = null
                    openedCardId = null
                    onDeleteCard(target)
                }) { QuietLedgerText("删除", token = TypeTokens.button, color = redAccent) }
            },
            dismissButton = {
                TextButton(onClick = { confirmingDelete = null }) {
                    QuietLedgerText("取消", token = TypeTokens.button, color = colors.labelSecondary)
                }
            },
        )
    }
}

@Composable
private fun SwipeableBankCardRow(
    card: WalletCardModel,
    isOpened: Boolean,
    isDragging: Boolean,
    isAnyDragging: Boolean,
    dragTranslationY: Float,
    accent: Color,
    modifier: Modifier = Modifier,
    onDraggingOpen: () -> Unit,
    onOpenChanged: (Boolean) -> Unit,
    onClickCard: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }
    val snapSpring = remember { spring<Float>(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium) }
    val animatedScale by animateFloatAsState(
        targetValue = if (isDragging) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
        label = "bank_card_drag_scale",
    )

    val maxDragPx = with(density) { 96.dp.toPx() }
    val balanceShiftPx = with(density) { 12.dp.toPx() }
    val pillSlidePx = with(density) { 96.dp.toPx() }
    val dragShadowPx = with(density) { 12.dp.toPx() }

    LaunchedEffect(isOpened, isAnyDragging) {
        if ((!isOpened || isAnyDragging) && progress.value > 0f) {
            progress.animateTo(0f, snapSpring)
        }
    }

    val p = progress.value
    val expandedState = p > 0.55f
    val targetBg = when {
        expandedState && !isDark -> colors.fillStrong
        else -> colors.fill
    }
    val targetBorder = when {
        isDragging -> accent
        expandedState -> colors.red.copy(alpha = 0.18f)
        isDark -> Color.White.copy(alpha = 0.08f)
        else -> colors.separatorSoft
    }
    val animatedBg by animateColorAsState(targetValue = targetBg, label = "card_bg")
    val animatedBorder by animateColorAsState(targetValue = targetBorder, label = "card_border")

    val inkPrimary = colors.label
    val inkMuted = colors.labelTertiary
    val handleColor = colors.separator
    val gripDotColor = if (isDragging) accent else colors.labelTertiary
    val pillBg = colors.red.copy(alpha = if (isDark) 0.16f else 0.09f)
    val pillBorder = colors.red.copy(alpha = 0.28f)
    val pillFg = colors.red

    Box(
        modifier
            .zIndex(if (isDragging || animatedScale < 0.995f) 10f else 0f)
            .graphicsLayer {
                scaleX = animatedScale
                scaleY = animatedScale
                translationY = if (isDragging) dragTranslationY else 0f
                shadowElevation = if (isDragging) dragShadowPx else 0f
                shape = RoundedCornerShape(18.dp)
                clip = false
            }
            .fillMaxWidth()
            .height(72.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(animatedBg)
            .border(if (isDragging) 1.5.dp else 1.dp, animatedBorder, RoundedCornerShape(18.dp))
            .pointerInput(card.accountId, isAnyDragging) {
                if (isAnyDragging) return@pointerInput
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
            .clickable(enabled = !isAnyDragging, role = Role.Button) {
                if (progress.value > 0.08f) {
                    onOpenChanged(false)
                    scope.launch { progress.animateTo(0f, snapSpring) }
                } else {
                    onClickCard()
                }
            },
    ) {
        // 内部主行：左侧 6 点抓手 + 卡名与尾号，右侧余额 + 3dp×18dp 极简拉手平滑淡出左移
        Row(
            Modifier.fillMaxSize().padding(start = 12.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Canvas(modifier = Modifier.width(10.dp).height(18.dp)) {
                val dotRadius = 1.3.dp.toPx()
                val colX = listOf(size.width * 0.28f, size.width * 0.72f)
                val rowY = listOf(size.height * 0.20f, size.height * 0.50f, size.height * 0.80f)
                for (y in rowY) {
                    for (x in colX) {
                        drawCircle(color = gripDotColor, radius = dotRadius, center = Offset(x, y))
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                BasicText(
                    text = card.name,
                    style = TypeTokens.footnote.style.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = inkPrimary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                BasicText(
                    text = card.subtitle,
                    style = TypeTokens.caption2.style.copy(
                        fontSize = 11.5.sp,
                        color = inkMuted,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.graphicsLayer {
                    alpha = (1f - p * 1.45f).coerceIn(0f, 1f)
                    translationX = -p * balanceShiftPx
                },
            ) {
                BasicText(
                    text = card.balanceCents?.let { Money.formatYuan(it) } ?: "¥0.00",
                    style = TypeTokens.footnote.style.tabularNumbers().copy(
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (card.balanceCents != null && card.balanceCents < 0L) colors.red else inkPrimary,
                    ),
                    maxLines = 1,
                )
                Box(
                    Modifier.width(3.dp).height(18.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(handleColor),
                )
            }
        }

        // 右侧悬浮柔雾绯红删除胶囊
        if (p >= 0.08f) {
            val delInteraction = remember { MutableInteractionSource() }
            Box(
                Modifier.align(Alignment.CenterEnd)
                    .padding(end = 12.dp)
                    .sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
                    .graphicsLayer {
                        alpha = ((p - 0.08f) / 0.6f).coerceIn(0f, 1f)
                        translationX = (1f - p) * pillSlidePx
                        val scale = 0.88f + 0.12f * p
                        scaleX = scale
                        scaleY = scale
                    }
                    .semantics { contentDescription = "删除 ${card.name}" }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddBankCardSheet(
    onDismiss: () -> Unit,
    onConfirm: (name: String, bankName: String, cardLast4: String, onError: (String) -> Unit) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val accent = colors.blue
    val accentSoft = colors.blue.copy(alpha = 0.12f)
    val embedBg = colors.fill

    var nameDraft by remember { mutableStateOf("") }
    var bankDraft by remember { mutableStateOf("招商银行") }
    var last4Draft by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val quickBanks = listOf("招商银行", "中国银行", "平安银行", "工商银行", "建设银行", "农业银行", "交通银行")
    val canSubmit = bankDraft.trim().isNotEmpty() && last4Draft.length == 4

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary, scrimColor = colors.scrim, tonalElevation = 0.dp, dragHandle = null,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX, top = 8.dp, bottom = Dimens.sheetPaddingBottom),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.padding(top = 5.dp, bottom = 4.dp).width(36.dp).height(5.dp)
                .clip(RoundedCornerShape(3.dp)).background(colors.separator).align(Alignment.CenterHorizontally))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    QuietLedgerText("银行卡管理", token = TypeTokens.labelSmall, color = colors.labelSecondary, tabular = false)
                    QuietLedgerText("手动添加银行卡", token = TypeTokens.sheetTitle, color = colors.label, tabular = false)
                }
                QuietCloseHitArea(onClose = onDismiss, innerSize = 32.dp)
            }

            // 1. 卡片名称（选填）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                QuietLedgerText("卡片名称（选填）", token = TypeTokens.caption2.copy(weight = 650), color = colors.labelSecondary)
                Box(
                    Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(12.dp)).background(embedBg)
                        .border(1.dp, colors.separatorSoft, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (nameDraft.isEmpty()) {
                        QuietLedgerText("留空默认按「银行[尾号]」命名", token = TypeTokens.subheadline, color = colors.labelTertiary, tabular = false)
                    }
                    BasicTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it; errorMsg = null },
                        singleLine = true,
                        textStyle = TypeTokens.subheadline.style.copy(color = colors.label),
                        cursorBrush = SolidColor(accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // 2. 所属银行 + 7 个常用银行快捷点选胶囊
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                QuietLedgerText("所属银行", token = TypeTokens.caption2.copy(weight = 650), color = colors.labelSecondary)
                Box(
                    Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(12.dp)).background(embedBg)
                        .border(1.dp, colors.separatorSoft, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (bankDraft.isEmpty()) {
                        QuietLedgerText("例如 招商银行", token = TypeTokens.subheadline, color = colors.labelTertiary, tabular = false)
                    }
                    BasicTextField(
                        value = bankDraft,
                        onValueChange = { bankDraft = it; errorMsg = null },
                        singleLine = true,
                        textStyle = TypeTokens.subheadline.style.copy(color = colors.label),
                        cursorBrush = SolidColor(accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                val bankRows = listOf(quickBanks.take(4), quickBanks.drop(4))
                bankRows.forEach { rowBanks ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        rowBanks.forEach { bank ->
                            val selected = bankDraft.trim() == bank
                            Box(
                                Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) accentSoft else embedBg)
                                    .border(1.dp, if (selected) accent else colors.separatorSoft, RoundedCornerShape(10.dp))
                                    .clickable(role = Role.RadioButton) { bankDraft = bank; errorMsg = null },
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText(
                                    bank,
                                    token = TypeTokens.caption2.copy(weight = if (selected) 650 else 500),
                                    color = if (selected) accent else colors.labelSecondary,
                                    tabular = false,
                                    maxLines = 1,
                                )
                            }
                        }
                        repeat(4 - rowBanks.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }

            // 3. 卡号后四位
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                QuietLedgerText("卡号后四位（尾号）", token = TypeTokens.caption2.copy(weight = 650), color = colors.labelSecondary)
                Box(
                    Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(12.dp)).background(embedBg)
                        .border(1.dp, colors.separatorSoft, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (last4Draft.isEmpty()) {
                        QuietLedgerText("例如 0000", token = TypeTokens.subheadline, color = colors.labelTertiary, tabular = false)
                    }
                    BasicTextField(
                        value = last4Draft,
                        onValueChange = { s ->
                            last4Draft = s.filter { it.isDigit() }.take(4)
                            errorMsg = null
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = TypeTokens.subheadline.style.copy(color = colors.label).tabularNumbers(),
                        cursorBrush = SolidColor(accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            errorMsg?.let { err ->
                QuietLedgerText(err, token = TypeTokens.caption2, color = colors.red, tabular = false)
            }

            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(Dimens.radiusCard)).background(embedBg)
                        .clickable(role = Role.Button, onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText("取消", token = TypeTokens.buttonLarge, color = colors.labelSecondary, tabular = false)
                }
                Box(
                    Modifier.weight(1.4f).heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(Dimens.radiusCard))
                        .background(QuietLedgerTheme.accentFill.copy(alpha = if (canSubmit) 1f else 0.4f))
                        .clickable(enabled = canSubmit, role = Role.Button) {
                            onConfirm(nameDraft, bankDraft, last4Draft) { err -> errorMsg = err }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText("确认添加", token = TypeTokens.buttonLarge, color = Color.White, tabular = false)
                }
            }
        }
    }
}
