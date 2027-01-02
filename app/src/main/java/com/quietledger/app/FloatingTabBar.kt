package com.quietledger.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TABULAR_NUMBERS_FEATURE
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.ledger.common.pressScale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

enum class AppTab(val labelRes: Int, val icon: ImageVector, val outline: ImageVector = icon) {
    HOME(R.string.tab_home, Icons.Rounded.Home, Icons.Outlined.Home),
    LEDGER(R.string.tab_ledger, Icons.AutoMirrored.Rounded.List),
    INBOX(R.string.tab_inbox, Icons.Rounded.Notifications, Icons.Outlined.Notifications),
    ME(R.string.tab_me, Icons.Rounded.Person, Icons.Outlined.Person),
}

val TAB_BAR_MIN_HEIGHT = Dimens.tabBarHeight
val TAB_TOUCH_TARGET = Dimens.touchTargetMin

private val slideSpring = spring<Float>(dampingRatio = 0.88f, stiffness = 550f, visibilityThreshold = 0.001f)

@Composable
internal fun QuietLedgerTabBar(
    current: AppTab,
    pendingCount: Int,
    pager: PagerState? = null,
    onSelect: (AppTab) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val dark = QuietLedgerTheme.isDark
    val surface = if (dark) colors.bgSecondary else Color.White
    val highlight = colors.blue.copy(alpha = if (dark) 0.14f else 0.10f).compositeOver(surface)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val scope = rememberCoroutineScope()
    val select by rememberUpdatedState(onSelect)
    val latestTab by rememberUpdatedState(current)
    val slider = remember { Animatable(current.ordinal.toFloat()) }
    var drag by remember(current) { mutableStateOf<Float?>(null) }
    // 手势和惯性期间直接读页面坐标。停稳到业务回调之间也沿用这个坐标，避免回跳。
    val pagePosition = {
        if (pager == null) latestTab.ordinal.toFloat() else pager.currentPage + pager.currentPageOffsetFraction
    }
    val position = {
        drag ?: when {
            pager?.isScrollInProgress == true -> pagePosition()
            slider.isRunning && slider.targetValue == latestTab.ordinal.toFloat() -> slider.value
            else -> pagePosition()
        }
    }
    val preview by remember(current, pager) {
        derivedStateOf {
            (drag ?: pagePosition()).roundToInt().coerceIn(0, AppTab.entries.lastIndex)
        }
    }
    // 只有直接操作底栏才启动弹簧。接手翻页时取消未完成的动画，回拖也不会恢复旧轨迹。
    LaunchedEffect(pager) {
        if (pager != null) {
            snapshotFlow { pager.isScrollInProgress }.collect { scrolling ->
                if (scrolling) slider.stop()
            }
        }
    }
    fun slideTo(target: AppTab) {
        val start = position()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            slider.snapTo(start)
            drag = null
            slider.animateTo(target.ordinal.toFloat(), slideSpring)
        }
    }

    Box(
        Modifier.fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.widthIn(max = 460.dp).fillMaxWidth()
                .shadow(10.dp, CircleShape, clip = false)
                .background(surface, CircleShape)
                .border(0.5.dp, if (dark) Color(0x24FFFFFF) else Color(0x0F152B48), CircleShape)
                .padding(5.dp)
                .selectableGroup()
                .tabDrag(
                    current = current,
                    rtl = rtl,
                    sliderPosition = position,
                    onMove = { drag = it },
                    onFinish = { commit ->
                        val end = drag
                        if (end != null && current == latestTab) {
                            val target = if (commit) AppTab.entries[end.roundToInt()] else current
                            // 从手指最后的位置继续运动。拖回原位和取消手势均不触发重选。
                            slideTo(target)
                            if (target != current) select(target)
                        }
                    },
                )
                .drawBehind {
                    val last = AppTab.entries.lastIndex.toFloat()
                    val slot = size.width / AppTab.entries.size
                    val logical = position().coerceIn(0f, last)
                    val left = (if (rtl) last - logical else logical) * slot
                    drawRoundRect(
                        color = highlight,
                        topLeft = Offset(left, 0f),
                        size = Size(slot, size.height),
                        cornerRadius = CornerRadius(size.height / 2),
                    )
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppTab.entries.forEach { tab ->
                TabItem(
                    tab = tab,
                    selected = tab == current,
                    highlighted = tab.ordinal == preview,
                    trackingPage = pager?.isScrollInProgress == true,
                    badgeCount = if (tab == AppTab.INBOX) pendingCount else 0,
                    surface = surface,
                    onClick = {
                        slideTo(tab)
                        select(tab)
                    },
                )
            }
        }
    }
}

/** 只在底栏观察初始事件。轻触交给子项的 selectable，越过横向阈值后才接管拖动。 */
private fun Modifier.tabDrag(
    current: AppTab,
    rtl: Boolean,
    sliderPosition: () -> Float,
    onMove: (Float) -> Unit,
    onFinish: (commit: Boolean) -> Unit,
) = pointerInput(current, rtl) {
    awaitEachGesture {
        val down = awaitFirstDown(pass = PointerEventPass.Initial)
        val slot = size.width.toFloat() / AppTab.entries.size
        if (slot <= 0f) return@awaitEachGesture
        val direction = if (rtl) -1f else 1f
        val start = (if (rtl) size.width - down.position.x else down.position.x) / slot - 0.5f
        val thumb = sliderPosition()
        val origin = if (abs(start - thumb) <= 0.5f) thumb else start
        val slop = viewConfiguration.touchSlop
        var dragging = false
        var commit = false
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (change.isConsumed) break
                val delta = change.position - down.position
                if (event.changes.size != 1) {
                    event.changes.forEach { it.consume() }
                    break
                }
                if (change.position.y !in -slop..(size.height + slop)) {
                    change.consume()
                    break
                }
                if (!dragging) {
                    if (abs(delta.y) > slop && abs(delta.y) >= abs(delta.x)) {
                        change.consume() // 取消原按键的 click，纵向滑动不能切页。
                        break
                    }
                    if (abs(delta.x) <= slop) {
                        if (!change.pressed) break
                        continue
                    }
                    dragging = true
                }
                change.consume()
                onMove((origin + direction * delta.x / slot).coerceIn(0f, AppTab.entries.lastIndex.toFloat()))
                if (!change.pressed) {
                    commit = true
                    break
                }
            }
        } finally {
            if (dragging) onFinish(commit)
        }
    }
}

@Composable
private fun RowScope.TabItem(
    tab: AppTab,
    selected: Boolean,
    highlighted: Boolean,
    trackingPage: Boolean,
    badgeCount: Int,
    surface: Color,
    onClick: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val target = if (highlighted) colors.blue else colors.labelSecondary
    val tint = if (trackingPage) target else animateColorAsState(
        targetValue = target,
        animationSpec = tween(110),
        label = "tabTint",
    ).value
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Column(
        Modifier.weight(1f).heightIn(min = TAB_TOUCH_TARGET + 8.dp)
            .then(if (focused) Modifier.border(2.dp, colors.blue, CircleShape) else Modifier)
            .selectable(
                selected = selected, role = Role.Tab, interactionSource = interaction,
                indication = null, onClick = onClick,
            )
            .semantics { if (badgeCount > 0) stateDescription = "${badgeCount} 条待处理" }
            .pressScale(interaction)
            .padding(vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        Box(Modifier.size(24.dp)) {
            Icon(if (highlighted) tab.icon else tab.outline, contentDescription = null, tint = tint)
            if (badgeCount > 0) InboxBadge(badgeCount, surface)
        }
        QuietLedgerText(
            stringResource(tab.labelRes), token = TypeTokens.caption2.copy(weight = if (highlighted) 650 else 550),
            color = tint, tabular = false, maxLines = 1,
        )
    }
}

@Composable
private fun InboxBadge(count: Int, surface: Color) {
    Box(
        Modifier.offset(x = 12.dp, y = (-4).dp)
            .wrapContentSize(Alignment.TopStart, unbounded = true)
            .clearAndSetSemantics {}
            .sizeIn(minHeight = 16.dp, minWidth = 16.dp)
            .background(Color(0xFFD92D36), CircleShape)
            .border(1.dp, surface, CircleShape)
            .padding(horizontal = 4.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = if (count > 99) "99+" else count.toString(),
            style = TextStyle(
                color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                lineHeight = 12.sp, fontFeatureSettings = TABULAR_NUMBERS_FEATURE,
            ),
            maxLines = 1,
        )
    }
}
