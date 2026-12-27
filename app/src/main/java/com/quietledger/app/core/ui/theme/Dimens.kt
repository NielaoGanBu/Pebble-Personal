package com.quietledger.app.core.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

/**
 * 间距 / 圆角 / 热区：逐项对齐 `design/ui_tokens.json` 的
 * `spacing.semantic`、`radii` 与 `accessibility`。
 */
object Dimens {

    // spacing.semantic
    val screenPaddingX = 16.dp
    val screenPaddingBottom = 28.dp
    val pageHeadTop = 8.dp
    val pageHeadGap = 14.dp
    val sectionGapTop = 22.dp
    val sectionGapBottom = 10.dp
    val cardGap = 12.dp
    val walletCardPaddingX = 15.dp
    val walletCardPaddingTop = 14.dp
    val walletCardPaddingBottom = 15.dp
    val listRowPaddingV = 9.dp
    val listRowGap = 11.dp
    val listCardPaddingX = 14.dp
    val inboxCardPadding = 14.dp
    val inboxActionGap = 6.dp
    val sheetPaddingX = 16.dp
    val sheetPaddingBottom = 26.dp
    val tabBarHeight = 84.dp

    /** 0.5dp 分隔线；所有可点元素热区下限（minimumInteractiveComponentSize 兜底）。 */
    val tabBarTopLine = 0.5.dp
    val touchTargetMin = 48.dp

    // radii
    val radiusHeroCard = 26.dp
    val radiusCard = 20.dp
    val radiusWalletCard = 22.dp
    val radiusTabCapsule = 24.dp
    val radiusIcon = 10.dp
    val radiusSheet = 24.dp
    val radiusPill = 999.dp

    /** 卡片统一使用 1dp 细描边替代生硬阴影。 */
    val cardElevationLight = 0.dp
    val cardBorderWidth = 1.dp

    val heroCardShape = RoundedCornerShape(radiusHeroCard)
    val cardShape = RoundedCornerShape(radiusCard)
    val walletCardShape = RoundedCornerShape(radiusWalletCard)
    val tabCapsuleShape = RoundedCornerShape(radiusTabCapsule)
    val iconShape = RoundedCornerShape(radiusIcon)
    val sheetShape = RoundedCornerShape(topStart = radiusSheet, topEnd = radiusSheet)
    val pillShape = RoundedCornerShape(radiusPill)
}
