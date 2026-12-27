package com.quietledger.app.core.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp

/** 语义色板的 CompositionLocal；默认浅色，避免未包裹时抛异常。 */
val LocalQuietLedgerColors = staticCompositionLocalOf { QuietLedgerLightColors }

/** 当前是否深色：决定卡片用 1dp 投影还是 0.5dp 白色 8% 描边。 */
val LocalQuietLedgerDark = staticCompositionLocalOf { false }

/**
 * 全局主题：语义色板 + Material3 底色映射。
 * 全主题禁止任何渐变与实时模糊；深色卡片靠 0.5dp 描边分层，不投影。
 */
object QuietLedgerTheme {

    val colors: QuietLedgerColors
        @Composable @ReadOnlyComposable get() = LocalQuietLedgerColors.current

    val isDark: Boolean
        @Composable @ReadOnlyComposable get() = LocalQuietLedgerDark.current
}

@Composable
fun QuietLedgerTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colors = if (darkTheme) QuietLedgerDarkColors else QuietLedgerLightColors
    val scheme = if (darkTheme) {
        darkColorScheme(
            primary = colors.green, onPrimary = colors.white, background = colors.bgGrouped,
            onBackground = colors.label, surface = colors.bgSecondary, onSurface = colors.label,
            surfaceVariant = colors.fill, onSurfaceVariant = colors.labelSecondary, error = colors.red,
            surfaceContainer = colors.bgSecondary,
            surfaceContainerHigh = colors.bgSecondary,
            surfaceContainerLow = colors.bgGrouped,
            surfaceContainerHighest = colors.fill,
            secondaryContainer = colors.green.copy(alpha = 0.12f),
        )
    } else {
        lightColorScheme(
            primary = colors.green, onPrimary = colors.white, background = colors.bgGrouped,
            onBackground = colors.label, surface = colors.bgSecondary, onSurface = colors.label,
            surfaceVariant = colors.fill, onSurfaceVariant = colors.labelSecondary, error = colors.red,
            surfaceContainer = colors.bgSecondary,
            surfaceContainerHigh = colors.bgSecondary,
            surfaceContainerLow = colors.bgGrouped,
            surfaceContainerHighest = colors.fill,
            secondaryContainer = colors.green.copy(alpha = 0.12f),
        )
    }
    CompositionLocalProvider(
        LocalQuietLedgerColors provides colors,
        LocalQuietLedgerDark provides darkTheme,
        content = { MaterialTheme(colorScheme = scheme, content = content) },
    )
}

/**
 * 卡片/分组容器统一修饰符：浅色与深色均采用 1dp 细描边替代生硬阴影，裁剪到同一圆角。
 */
fun Modifier.quietLedgerCard(
    dark: Boolean,
    shape: RoundedCornerShape = Dimens.cardShape,
    @Suppress("UNUSED_PARAMETER") elevation: Dp = Dimens.cardElevationLight,
): Modifier = if (dark) {
    clip(shape).background(QuietLedgerDarkColors.bgSecondary)
        .border(Dimens.cardBorderWidth, Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK), shape)
} else {
    clip(shape).background(QuietLedgerLightColors.bgSecondary)
        .border(Dimens.cardBorderWidth, Color(ColorTokens.CARD_BORDER_LIGHT), shape)
}

/** 卡片内容容器：自动按当前主题选择投影或描边。 */
@Composable
fun QuietLedgerCard(
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = Dimens.cardShape,
    content: @Composable () -> Unit,
) {
    Box(modifier.quietLedgerCard(QuietLedgerTheme.isDark, shape)) { content() }
}

/** 账户图标底色：浅/深两套。 */
fun AccountTint.tint(dark: Boolean): Color = if (dark) this.dark else this.light
