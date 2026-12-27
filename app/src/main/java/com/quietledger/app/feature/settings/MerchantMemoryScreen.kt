package com.quietledger.app.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.CategoryEntity
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.ui.theme.ColorTokens
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerCard
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.ledger.common.CategoryGrid3x3
import com.quietledger.app.feature.ledger.common.GlyphKind
import com.quietledger.app.feature.ledger.common.LedgerGlyph
import com.quietledger.app.feature.ledger.common.LedgerVisuals
import com.quietledger.app.feature.ledger.common.QuietPageHead
import com.quietledger.app.feature.ledger.common.pressScale
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val PineInkLight = Color(0xFF194336)
private val WarmAlabasterEmbed = Color(0xFFF6F4EE)
private val ScopeChipLight = Color(0xFFF4F2EB)

internal fun formatAccountLabel(account: AccountEntity): String {
    val last4 = account.cardLast4?.trim()?.takeIf { it.isNotEmpty() }
    return if (last4 != null && !account.name.contains(last4)) {
        "${account.name}($last4)"
    } else {
        account.name
    }
}

internal fun txTypeDisplayName(txType: String): String = when (txType) {
    "EXPENSE" -> "支出"
    "INCOME" -> "收入"
    "TRANSFER" -> "转账"
    else -> txType
}

internal fun scopeBadgeLabel(
    memory: MerchantMemoryEntity,
    accountLabels: Map<Long, String>,
): String {
    if (memory.accountId == 0L || memory.txType.isBlank()) return "通用"
    val accLabel = accountLabels[memory.accountId] ?: "账户#${memory.accountId}"
    val typeLabel = txTypeDisplayName(memory.txType)
    return "$accLabel · $typeLabel"
}

/** 纯筛选工具：自动忽略转账记忆，同时匹配原商户名、别名、分类名、付款账户名与交易类型。 */
internal fun filterMerchantMemories(
    memories: List<MerchantMemoryEntity>,
    query: String,
    categoryNames: Map<String, String>,
    accountLabels: Map<Long, String> = emptyMap(),
): List<MerchantMemoryEntity> {
    val nonTransfer = memories.filter {
        it.txType != com.quietledger.app.core.model.TxType.TRANSFER.name &&
            it.categoryId != "social_transfer"
    }
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return nonTransfer
    return nonTransfer.filter { mem ->
        val catName = categoryNames[mem.categoryId].orEmpty()
        val accLabel = if (mem.accountId == 0L || mem.txType.isBlank()) {
            "通用"
        } else {
            accountLabels[mem.accountId].orEmpty()
        }
        val typeLabel = txTypeDisplayName(mem.txType)
        mem.rawSample.contains(trimmed, ignoreCase = true) ||
            mem.merchantNormalized.contains(trimmed, ignoreCase = true) ||
            mem.displayAlias.contains(trimmed, ignoreCase = true) ||
            catName.contains(trimmed, ignoreCase = true) ||
            accLabel.contains(trimmed, ignoreCase = true) ||
            typeLabel.contains(trimmed, ignoreCase = true) ||
            mem.txType.contains(trimmed, ignoreCase = true)
    }
}

/**
 * 「商户记忆」管理页（方案 C：紧凑单行 + 平滑手风琴单开折叠展开）：
 * - 按 `(merchantNormalized, accountId, txType)` 展示与管理独立记忆；
 * - 收起态仅单行呈现主标题、别名徽标、渠道/类型微胶囊、命中次数、分类胶囊与展开箭头；
 * - 展开态平铺完整原始商户摘要（绝不截断）与底部「修改别名 / 删除记忆」操作区，同时保留左滑删与批量多选。
 */
@Composable
fun MerchantMemoryScreen(
    memories: List<MerchantMemoryEntity>,
    categories: List<CategoryEntity>,
    onUpdateCategory: (MerchantMemoryEntity, String) -> Unit,
    onUpdateAlias: (MerchantMemoryEntity, String) -> Unit,
    onDelete: (MerchantMemoryEntity) -> Unit,
    onDeleteBatch: (List<MerchantMemoryEntity>) -> Unit = { list -> list.forEach(onDelete) },
    onBack: () -> Unit,
    accounts: List<AccountEntity> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val colors = QuietLedgerTheme.colors
    var query by remember { mutableStateOf("") }
    var expandedKey by remember { mutableStateOf<String?>(null) }
    var editingCategoryTarget by remember { mutableStateOf<MerchantMemoryEntity?>(null) }
    var editingAliasTarget by remember { mutableStateOf<MerchantMemoryEntity?>(null) }
    var deletingTarget by remember { mutableStateOf<MerchantMemoryEntity?>(null) }
    var openedSwipeKey by remember { mutableStateOf<String?>(null) }

    var selectionMode by remember { mutableStateOf(false) }
    var selectedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmingBatchDelete by remember { mutableStateOf(false) }

    val scopedMemories = remember(memories) {
        memories.filter {
            it.txType != com.quietledger.app.core.model.TxType.TRANSFER.name &&
                it.categoryId != "social_transfer"
        }
    }
    val categoryNames = remember(categories) { categories.associate { it.id to it.name } }
    val accountLabels = remember(accounts) { accounts.associate { it.id to formatAccountLabel(it) } }
    val filtered = remember(scopedMemories, query, categoryNames, accountLabels) {
        filterMerchantMemories(scopedMemories, query, categoryNames, accountLabels)
    }
    val visibleKeys = remember(filtered) { filtered.map { it.scopeKey() }.toSet() }

    LaunchedEffect(scopedMemories) {
        val alive = scopedMemories.mapTo(HashSet()) { it.scopeKey() }
        selectedKeys = selectedKeys intersect alive
        if (expandedKey != null && expandedKey !in alive) {
            expandedKey = null
        }
        if (scopedMemories.isEmpty()) selectionMode = false
    }

    BackHandler(enabled = selectionMode) {
        selectionMode = false
        selectedKeys = emptySet()
    }

    Column(
        modifier.fillMaxSize().padding(
            start = Dimens.screenPaddingX,
            end = Dimens.screenPaddingX,
            top = Dimens.pageHeadTop,
            bottom = Dimens.screenPaddingBottom,
        ),
    ) {
        QuietPageHead(
            eyebrow = "已学习 ${scopedMemories.size} 条",
            title = "商户记忆",
            trailing = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (scopedMemories.isNotEmpty()) {
                        val batchInteraction = remember { MutableInteractionSource() }
                        val batchBorderColor = when {
                            selectionMode -> colors.red.copy(alpha = 0.3f)
                            QuietLedgerTheme.isDark -> Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK)
                            else -> Color(ColorTokens.CARD_BORDER_LIGHT)
                        }
                        Box(
                            Modifier.heightIn(min = Dimens.touchTargetMin)
                                .clickable(
                                    interactionSource = batchInteraction,
                                    indication = null,
                                    role = Role.Button,
                                ) {
                                    if (selectionMode) {
                                        selectionMode = false
                                        selectedKeys = emptySet()
                                    } else {
                                        openedSwipeKey = null
                                        expandedKey = null
                                        selectionMode = true
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier.height(34.dp)
                                    .pressScale(batchInteraction)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selectionMode) colors.red.copy(alpha = 0.11f) else colors.bgSecondary)
                                    .border(Dimens.cardBorderWidth, batchBorderColor, RoundedCornerShape(10.dp))
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText(
                                    if (selectionMode) "退出多选" else "批量删除",
                                    token = TypeTokens.footnote.copy(weight = 600),
                                    color = if (selectionMode) colors.red else colors.labelSecondary,
                                    tabular = false,
                                )
                            }
                        }
                    }
                    val backInteraction = remember { MutableInteractionSource() }
                    Box(
                        Modifier.heightIn(min = Dimens.touchTargetMin)
                            .semantics { contentDescription = "返回" }
                            .clickable(
                                interactionSource = backInteraction,
                                indication = null,
                                role = Role.Button,
                                onClick = onBack,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.height(34.dp)
                                .pressScale(backInteraction)
                                .clip(RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            QuietLedgerText(
                                "返回",
                                token = TypeTokens.footnote.copy(weight = 600),
                                color = colors.blue,
                                tabular = false,
                            )
                        }
                    }
                }
            },
        )

        // 搜索框：支持原名 / 别名 / 分类 / 付款账户 / 交易类型实时检索
        QuietLedgerCard(Modifier.fillMaxWidth().padding(bottom = Dimens.cardGap)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        QuietLedgerText(
                            "搜索原商户名、别名、分类或账户…",
                            token = TypeTokens.subheadline,
                            color = colors.labelTertiary,
                            tabular = false,
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = TypeTokens.subheadline.style.copy(color = colors.label),
                        cursorBrush = SolidColor(colors.green),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (query.isNotEmpty()) {
                    Box(
                        Modifier.heightIn(min = 32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button) { query = "" }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        QuietLedgerText("清空", token = TypeTokens.footnote, color = colors.blue, tabular = false)
                    }
                }
            }
        }

        if (filtered.isEmpty()) {
            QuietLedgerCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    QuietLedgerText(
                        if (scopedMemories.isEmpty()) "暂无商户记忆" else "未找到匹配的商户",
                        token = TypeTokens.buttonLarge,
                        color = colors.label,
                        tabular = false,
                    )
                    Spacer(Modifier.height(6.dp))
                    QuietLedgerText(
                        if (scopedMemories.isEmpty()) "消费入账或修改账单后会自动记住真实商户" else "试试更换原商户名、别名、分类或账户关键词",
                        token = TypeTokens.footnote,
                        color = colors.labelSecondary,
                        tabular = false,
                    )
                }
            }
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                items(filtered, key = { it.scopeKey() }, contentType = { "memory_card" }) { mem ->
                    val key = mem.scopeKey()
                    val scopeLabel = scopeBadgeLabel(mem, accountLabels)
                    MerchantMemoryAccordionCard(
                        memory = mem,
                        scopeLabel = scopeLabel,
                        categoryName = categoryNames[mem.categoryId] ?: "未分类",
                        selectionMode = selectionMode,
                        selected = key in selectedKeys,
                        isExpanded = !selectionMode && expandedKey == key,
                        isSwipeOpened = !selectionMode && expandedKey != key && openedSwipeKey == key,
                        onToggleExpand = {
                            openedSwipeKey = null
                            expandedKey = if (expandedKey == key) null else key
                        },
                        onToggleSelect = {
                            selectedKeys = if (key in selectedKeys) selectedKeys - key else selectedKeys + key
                        },
                        onSwipeOpenChanged = { open ->
                            openedSwipeKey = if (open) {
                                expandedKey = null
                                key
                            } else {
                                if (openedSwipeKey == key) null else openedSwipeKey
                            }
                        },
                        onEditAlias = { editingAliasTarget = mem },
                        onPickCategory = { editingCategoryTarget = mem },
                        onRequestDelete = { deletingTarget = mem },
                    )
                }
            }
        }

        if (selectionMode && visibleKeys.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            val allSelected = visibleKeys.isNotEmpty() && visibleKeys.all { it in selectedKeys }
            MemoryBatchActionBar(
                selectedCount = selectedKeys.size,
                allSelected = allSelected,
                onToggleSelectAll = {
                    selectedKeys = if (allSelected) emptySet() else visibleKeys
                },
                onDelete = { if (selectedKeys.isNotEmpty()) confirmingBatchDelete = true },
            )
        }
    }

    editingCategoryTarget?.let { target ->
        CategoryPickerDialog(
            merchantName = target.displayAlias.ifBlank { target.rawSample }.ifBlank { target.merchantNormalized },
            currentCategoryId = target.categoryId,
            categories = categories,
            onSelect = { catId ->
                onUpdateCategory(target, catId)
                editingCategoryTarget = null
            },
            onDismiss = { editingCategoryTarget = null },
        )
    }

    editingAliasTarget?.let { target ->
        AliasEditDialog(
            rawMerchant = target.rawSample.ifBlank { target.merchantNormalized },
            initialAlias = target.displayAlias,
            onSave = { alias ->
                onUpdateAlias(target, alias)
                editingAliasTarget = null
            },
            onDismiss = { editingAliasTarget = null },
        )
    }

    deletingTarget?.let { target ->
        val rawLabel = target.rawSample.ifBlank { target.merchantNormalized }
        val scopeLabel = scopeBadgeLabel(target, accountLabels)
        val displayName = if (target.displayAlias.isNotBlank()) {
            "$rawLabel（${target.displayAlias}）"
        } else {
            rawLabel
        }
        AlertDialog(
            onDismissRequest = { deletingTarget = null },
            containerColor = colors.bgSecondary,
            shape = RoundedCornerShape(24.dp),
            titleContentColor = colors.label,
            textContentColor = colors.labelSecondary,
            title = { Text("确认删除商户记忆？") },
            text = { Text("删除「$displayName · $scopeLabel」后，不影响已有历史账单，后续消费需重新学习分类与别名。") },
            confirmButton = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MemoryDialogActionPill("取消", colors.fill, colors.label) { deletingTarget = null }
                    MemoryDialogActionPill("确认删除", colors.red, colors.white) {
                        onDelete(target)
                        openedSwipeKey = null
                        if (expandedKey == target.scopeKey()) expandedKey = null
                        deletingTarget = null
                    }
                }
            },
        )
    }

    if (confirmingBatchDelete) {
        val count = selectedKeys.size
        AlertDialog(
            onDismissRequest = { confirmingBatchDelete = false },
            containerColor = colors.bgSecondary,
            shape = RoundedCornerShape(24.dp),
            titleContentColor = colors.label,
            textContentColor = colors.labelSecondary,
            title = { Text("确认批量删除？") },
            text = { Text("将删除选中的 $count 条商户记忆，历史账单记录不受影响。") },
            confirmButton = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MemoryDialogActionPill("取消", colors.fill, colors.label) { confirmingBatchDelete = false }
                    MemoryDialogActionPill("确认删除 ($count)", colors.red, colors.white) {
                        val toDelete = scopedMemories.filter { it.scopeKey() in selectedKeys }
                        confirmingBatchDelete = false
                        selectionMode = false
                        selectedKeys = emptySet()
                        onDeleteBatch(toDelete)
                    }
                }
            },
        )
    }
}

@Composable
private fun MemoryBatchActionBar(
    selectedCount: Int,
    allSelected: Boolean,
    onToggleSelectAll: () -> Unit,
    onDelete: () -> Unit,
) {
    val isDark = QuietLedgerTheme.isDark
    val barBg = if (isDark) Color(0xFF23302A) else Color(0xFF15241E)
    val barFill = Color.White.copy(alpha = 0.14f)
    val barFg = Color.White
    val coral = Color(0xFFFF7D75)

    Row(
        Modifier.fillMaxWidth()
            .clip(Dimens.cardShape)
            .background(barBg)
            .border(Dimens.cardBorderWidth, Color.White.copy(alpha = 0.08f), Dimens.cardShape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        QuietLedgerText("已选 $selectedCount 条", token = TypeTokens.button, color = barFg, modifier = Modifier.weight(1f))
        val toggleInteraction = remember { MutableInteractionSource() }
        Box(
            Modifier.heightIn(min = Dimens.touchTargetMin)
                .clickable(interactionSource = toggleInteraction, indication = null, role = Role.Button, onClick = onToggleSelectAll),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.height(36.dp).pressScale(toggleInteraction).clip(RoundedCornerShape(10.dp))
                    .background(barFill).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                QuietLedgerText(if (allSelected) "取消全选" else "全选", token = TypeTokens.footnote, color = barFg)
            }
        }
        val deleteInteraction = remember { MutableInteractionSource() }
        Box(
            Modifier.heightIn(min = Dimens.touchTargetMin)
                .clickable(
                    interactionSource = deleteInteraction,
                    indication = null,
                    enabled = selectedCount > 0,
                    role = Role.Button,
                    onClick = onDelete,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.height(36.dp).pressScale(deleteInteraction).clip(RoundedCornerShape(10.dp))
                    .background(coral.copy(alpha = 0.20f)).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                QuietLedgerText(
                    "删除已选 ($selectedCount)",
                    token = TypeTokens.button,
                    color = if (selectedCount > 0) coral else coral.copy(alpha = 0.45f),
                )
            }
        }
    }
}

@Composable
private fun MerchantMemoryAccordionCard(
    memory: MerchantMemoryEntity,
    scopeLabel: String,
    categoryName: String,
    selectionMode: Boolean,
    selected: Boolean,
    isExpanded: Boolean,
    isSwipeOpened: Boolean,
    onToggleExpand: () -> Unit,
    onToggleSelect: () -> Unit,
    onSwipeOpenChanged: (Boolean) -> Unit,
    onEditAlias: () -> Unit,
    onPickCategory: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }
    val snapSpring = remember { spring<Float>(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium) }

    val maxDragPx = with(density) { 88.dp.toPx() }
    val rowShiftPx = with(density) { 78.dp.toPx() }
    val pillSlidePx = with(density) { 88.dp.toPx() }

    LaunchedEffect(isSwipeOpened, selectionMode, isExpanded) {
        if ((!isSwipeOpened || selectionMode || isExpanded) && progress.value > 0f) {
            progress.animateTo(0f, snapSpring)
        }
    }

    val p = if (selectionMode || isExpanded) 0f else progress.value
    val swipedOpen = p > 0.55f
    val pineColor = if (isDark) colors.green else PineInkLight
    val targetBg = when {
        selectionMode && selected -> colors.green.copy(alpha = 0.08f)
        swipedOpen && !isDark -> Color(0xFFF8F6F1)
        isExpanded && !isDark -> Color.White
        else -> colors.bgSecondary
    }
    val targetBorder = when {
        selectionMode && selected -> colors.green.copy(alpha = 0.45f)
        swipedOpen -> Color(0x2ED1433A)
        isExpanded -> pineColor.copy(alpha = if (isDark) 0.42f else 0.28f)
        isDark -> Color.White.copy(alpha = 0.08f)
        else -> Color(0x1415241E)
    }
    val animatedBg by animateColorAsState(targetValue = targetBg, label = "memory_card_bg")
    val animatedBorder by animateColorAsState(targetValue = targetBorder, label = "memory_card_border")
    val chevronRotation by animateFloatAsState(
        targetValue = if (isExpanded) 180f else 0f,
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "memory_chevron_rotation",
    )

    val style = LedgerVisuals.ofCategory(memory.categoryId)
    val catFg = LedgerVisuals.foreground(style.tint)
    val catBg = LedgerVisuals.container(style)
    val scopeChipBg = if (isDark) colors.fill else ScopeChipLight
    val embedBg = if (isDark) colors.fill else WarmAlabasterEmbed
    val aliasBadgeBg = pineColor.copy(alpha = 0.12f)

    val pillBg = if (isDark) colors.red.copy(alpha = 0.16f) else Color(0xFFFCECEB)
    val pillBorder = if (isDark) colors.red.copy(alpha = 0.30f) else Color(0x3DD1433A)
    val pillFg = if (isDark) colors.red else Color(0xFFD1433A)

    val rawLabel = memory.rawSample.ifBlank { memory.merchantNormalized }
    val hasAlias = memory.displayAlias.isNotBlank()
    val primaryTitle = if (hasAlias) memory.displayAlias else rawLabel

    val cardShape = RoundedCornerShape(16.dp)

    Box(
        Modifier.fillMaxWidth()
            .then(
                if (isExpanded && !selectionMode) {
                    Modifier.shadow(elevation = 4.dp, shape = cardShape, clip = false)
                } else {
                    Modifier
                },
            )
            .clip(cardShape)
            .background(animatedBg)
            .border(1.dp, animatedBorder, cardShape)
            .then(
                if (selectionMode) {
                    Modifier.clickable(role = Role.Checkbox, onClick = onToggleSelect)
                } else {
                    Modifier.pointerInput(memory.scopeKey(), isExpanded) {
                        if (isExpanded) return@pointerInput
                        detectHorizontalDragGestures(
                            onHorizontalDrag = { change, dragAmount ->
                                if (dragAmount < 0f || progress.value > 0f) {
                                    change.consume()
                                    val next = (progress.value - dragAmount / maxDragPx).coerceIn(0f, 1f)
                                    if (next > 0.02f) onSwipeOpenChanged(true)
                                    scope.launch { progress.snapTo(next) }
                                }
                            },
                            onDragEnd = {
                                val open = progress.value >= 0.38f
                                onSwipeOpenChanged(open)
                                scope.launch { progress.animateTo(if (open) 1f else 0f, snapSpring) }
                            },
                            onDragCancel = {
                                val open = progress.value >= 0.38f
                                onSwipeOpenChanged(open)
                                scope.launch { progress.animateTo(if (open) 1f else 0f, snapSpring) }
                            },
                        )
                    }.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                    ) {
                        if (p > 0.08f) {
                            onSwipeOpenChanged(false)
                            scope.launch { progress.animateTo(0f, snapSpring) }
                        } else {
                            onToggleExpand()
                        }
                    }
                },
            ),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth()
                        .offset { IntOffset(-(p * rowShiftPx).roundToInt(), 0) }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (selectionMode) {
                        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                            Box(
                                Modifier.size(22.dp).clip(CircleShape)
                                    .background(if (selected) colors.green else Color.Transparent)
                                    .border(1.5.dp, if (selected) colors.green else colors.separator, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (selected) {
                                    LedgerGlyph(GlyphKind.CHECK, Color.White, Modifier.size(13.dp))
                                }
                            }
                        }
                    } else {
                        Box(
                            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(catBg),
                            contentAlignment = Alignment.Center,
                        ) {
                            LedgerGlyph(style.kind, catFg, Modifier.size(20.dp))
                        }
                    }

                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            QuietLedgerText(
                                primaryTitle,
                                token = TypeTokens.subheadline.copy(weight = 600),
                                color = colors.label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                tabular = false,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (hasAlias) {
                                Box(
                                    Modifier.clip(RoundedCornerShape(5.dp))
                                        .background(aliasBadgeBg)
                                        .padding(horizontal = 5.dp, vertical = 2.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    QuietLedgerText(
                                        "别名",
                                        token = TypeTokens.caption2.copy(weight = 650),
                                        color = pineColor,
                                        tabular = false,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                Modifier.clip(RoundedCornerShape(6.dp))
                                    .background(scopeChipBg)
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText(
                                    scopeLabel,
                                    token = TypeTokens.caption2,
                                    color = colors.labelSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    tabular = false,
                                )
                            }
                            QuietLedgerText(
                                "已命中 ${memory.hitCount} 次",
                                token = TypeTokens.caption2,
                                color = colors.labelTertiary,
                                maxLines = 1,
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.graphicsLayer {
                            alpha = (1f - p * 1.45f).coerceIn(0f, 1f)
                        },
                    ) {
                        Box(
                            Modifier.heightIn(min = 32.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(catBg)
                                .border(0.75.dp, catFg.copy(alpha = 0.28f), RoundedCornerShape(8.dp))
                                .then(
                                    if (selectionMode) {
                                        Modifier
                                    } else {
                                        Modifier.clickable(enabled = p <= 0.08f, role = Role.Button, onClick = onPickCategory)
                                    },
                                )
                                .padding(horizontal = 9.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            QuietLedgerText(
                                categoryName,
                                token = TypeTokens.caption2.copy(weight = 650),
                                color = catFg,
                                tabular = false,
                            )
                        }
                        if (!selectionMode) {
                            Box(
                                Modifier.size(20.dp)
                                    .clip(CircleShape)
                                    .background(colors.fill),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = if (isExpanded) "收起详情" else "展开详情",
                                    tint = colors.labelSecondary,
                                    modifier = Modifier.size(16.dp).graphicsLayer {
                                        rotationZ = chevronRotation
                                    },
                                )
                            }
                        }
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
                            .semantics { contentDescription = "删除 $rawLabel" }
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

            AnimatedVisibility(
                visible = isExpanded && !selectionMode,
                enter = expandVertically(
                    animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                ) + fadeIn(animationSpec = tween(durationMillis = 220)),
                exit = shrinkVertically(
                    animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
                ) + fadeOut(animationSpec = tween(durationMillis = 180)),
            ) {
                Column(
                    Modifier.fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(embedBg)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        QuietLedgerText(
                            "原始商户摘要（对账保留）",
                            token = TypeTokens.caption2,
                            color = colors.labelSecondary,
                            tabular = false,
                        )
                        QuietLedgerText(
                            rawLabel,
                            token = TypeTokens.footnote.copy(weight = 550),
                            color = colors.label,
                            tabular = false,
                        )
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val aliasInteraction = remember { MutableInteractionSource() }
                        Box(
                            Modifier.heightIn(min = Dimens.touchTargetMin)
                                .clickable(
                                    interactionSource = aliasInteraction,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onEditAlias,
                                ),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Box(
                                Modifier.height(36.dp)
                                    .pressScale(aliasInteraction)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(pineColor)
                                    .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText(
                                    if (hasAlias) "修改别名" else "设置展示别名",
                                    token = TypeTokens.footnote.copy(weight = 650),
                                    color = Color.White,
                                    tabular = false,
                                )
                            }
                        }

                        val deleteInteraction = remember { MutableInteractionSource() }
                        Box(
                            Modifier.heightIn(min = Dimens.touchTargetMin)
                                .clickable(
                                    interactionSource = deleteInteraction,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onRequestDelete,
                                ),
                            contentAlignment = Alignment.CenterEnd,
                        ) {
                            Box(
                                Modifier.height(36.dp)
                                    .pressScale(deleteInteraction)
                                    .clip(RoundedCornerShape(999.dp))
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText(
                                    "删除记忆",
                                    token = TypeTokens.footnote.copy(weight = 600),
                                    color = colors.red,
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

@Composable
private fun CategoryPickerDialog(
    merchantName: String,
    currentCategoryId: String,
    categories: List<CategoryEntity>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val gridCategories = remember(categories) {
        categories.filter { it.id != "uncategorized" }.map { it.id to it.name }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.bgSecondary,
        shape = RoundedCornerShape(24.dp),
        titleContentColor = colors.label,
        textContentColor = colors.labelSecondary,
        title = {
            Text(
                "修改「$merchantName」分类",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CategoryGrid3x3(
                    categories = gridCategories,
                    selectedId = currentCategoryId,
                    onSelect = onSelect,
                )
                QuietLedgerText(
                    "提示：在设置页修改将同步更新同账户下已入账的历史同名账单与后续新账单。",
                    token = TypeTokens.caption2,
                    color = colors.labelSecondary,
                    tabular = false,
                )
            }
        },
        confirmButton = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                MemoryDialogActionPill("取消", colors.fill, colors.label, onDismiss)
            }
        },
    )
}

@Composable
private fun AliasEditDialog(
    rawMerchant: String,
    initialAlias: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    var draft by remember(initialAlias) {
        mutableStateOf(TextFieldValue(initialAlias, TextRange(initialAlias.length)))
    }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        keyboard?.show()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.bgSecondary,
        shape = RoundedCornerShape(24.dp),
        titleContentColor = colors.label,
        textContentColor = colors.labelSecondary,
        title = { Text("设置显示别名") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                QuietLedgerText(
                    "原摘要：$rawMerchant",
                    token = TypeTokens.footnote,
                    color = colors.labelSecondary,
                    tabular = false,
                )
                Box(
                    Modifier.fillMaxWidth()
                        .heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.fill)
                        .border(1.dp, colors.green.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (draft.text.isEmpty()) {
                        QuietLedgerText(
                            "留空则恢复显示原摘要",
                            token = TypeTokens.subheadline,
                            color = colors.labelTertiary,
                            tabular = false,
                        )
                    }
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        singleLine = true,
                        textStyle = TypeTokens.subheadline.style.copy(color = colors.label),
                        cursorBrush = SolidColor(colors.green),
                        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    )
                }
                QuietLedgerText(
                    "提示：在设置页保存别名将同步更新同账户下已入账的历史同名账单与后续新账单。",
                    token = TypeTokens.caption2,
                    color = colors.labelSecondary,
                    tabular = false,
                )
            }
        },
        confirmButton = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                MemoryDialogActionPill("取消", colors.fill, colors.label, onDismiss)
                MemoryDialogActionPill(
                    "保存",
                    colors.green,
                    if (QuietLedgerTheme.isDark) colors.bgGrouped else colors.white,
                ) { onSave(draft.text) }
            }
        },
    )
}

@Composable
private fun MemoryDialogActionPill(
    text: String,
    background: Color,
    foreground: Color,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .heightIn(min = Dimens.touchTargetMin)
            .pressScale(interaction)
            .clip(RoundedCornerShape(Dimens.radiusCard))
            .background(background)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        QuietLedgerText(text, token = TypeTokens.button, color = foreground, tabular = false)
    }
}
