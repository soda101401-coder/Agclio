package ai.antigem.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * AntiGem CN 统一视觉令牌体系（参考 OpenCode Mobile 3.0.1 视觉参数分层，保留 AntiGem 现有外观基准）。
 * 覆盖间距、圆角、边框、透明度、层级、图标尺寸与等宽代码排版，供设计系统原语与所有 Feature 模块消费。
 */
@Immutable
data class AppSpacing(
    val xxs: Dp = 2.dp,
    val xs: Dp = 4.dp,
    val sm: Dp = 8.dp,
    val md: Dp = 12.dp,
    val lg: Dp = 16.dp,
    val xl: Dp = 20.dp,
    val xxl: Dp = 24.dp,
    val sectionGap: Dp = 28.dp,
    val screenHorizontal: Dp = 16.dp,
    val cardPadding: Dp = 16.dp,
    val listItemGap: Dp = 10.dp
)

@Immutable
data class AppRadii(
    val xs: Dp = 6.dp,
    val sm: Dp = 10.dp,
    val md: Dp = 14.dp,
    val lg: Dp = 18.dp,
    val xl: Dp = 22.dp,
    val pill: Dp = 999.dp,
    /** Soft grouped settings & section cards (Grok-inspired 20–24dp). */
    val cardGroup: Dp = 22.dp,
    /** Anchored floating menus & popovers (24dp). */
    val popover: Dp = 24.dp,
    /** Bottom sheets & modal dialogs (26dp). */
    val sheet: Dp = 26.dp,
    /** Unified floating chat composer (28dp). */
    val composer: Dp = 28.dp
) {
    val materialShapes: Shapes
        get() = Shapes(
            extraSmall = RoundedCornerShape(xs),
            small = RoundedCornerShape(sm),
            medium = RoundedCornerShape(md),
            large = RoundedCornerShape(lg),
            extraLarge = RoundedCornerShape(xl)
        )
}

@Immutable
data class AppComponentSizes(
    val touchTarget: Dp = 48.dp,
    val listRow: Dp = 56.dp,
    val settingsRowMinHeight: Dp = 54.dp,
    val topBarCircleButton: Dp = 44.dp,
    val topBarSelectorMaxWidth: Dp = 180.dp,
    val primaryPillHeight: Dp = 40.dp,
    val composerActionButton: Dp = 36.dp,
    val agentExecutionCompactRow: Dp = 30.dp,
    val agentExecutionRow: Dp = 36.dp,
    val agentExecutionIcon: Dp = 16.dp
)

@Immutable
data class AppBorders(
    val hairline: Dp = 0.75.dp,
    val thin: Dp = 1.dp,
    val focus: Dp = 1.5.dp,
    val strong: Dp = 2.dp
)

@Immutable
data class AppAlpha(
    val disabled: Float = 0.38f,
    val subtleBg: Float = 0.06f,
    val mutedText: Float = 0.62f,
    val secondaryText: Float = 0.78f,
    val scrim: Float = 0.48f,
    val glassSurface: Float = 0.88f,
    val hairlineBorder: Float = 0.12f,
    val emphasisBorder: Float = 0.24f
)

@Immutable
data class AppElevation(
    val flat: Dp = 0.dp,
    val card: Dp = 1.dp,
    val raised: Dp = 3.dp,
    val floating: Dp = 6.dp,
    val modal: Dp = 12.dp
)

@Immutable
data class AppIconSizes(
    val xs: Dp = 14.dp,
    val sm: Dp = 18.dp,
    val md: Dp = 20.dp,
    val lg: Dp = 24.dp,
    val xl: Dp = 32.dp
)

@Immutable
data class AppTypographyTokens(
    val codeBlock: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp
    ),
    val codeInline: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 12.5.sp,
        lineHeight = 18.sp
    ),
    val monoBadge: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp
    ),
    val sectionTitle: TextStyle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.1.sp
    ),
    val pageTitle: TextStyle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        letterSpacing = (-0.1).sp
    ),
    val rowTitle: TextStyle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 15.5.sp,
        lineHeight = 21.sp
    ),
    val rowSubtitle: TextStyle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp
    )
)

val LocalAppSpacing = staticCompositionLocalOf { AppSpacing() }
val LocalAppRadii = staticCompositionLocalOf { AppRadii() }
val LocalAppBorders = staticCompositionLocalOf { AppBorders() }
val LocalAppAlpha = staticCompositionLocalOf { AppAlpha() }
val LocalAppElevation = staticCompositionLocalOf { AppElevation() }
val LocalAppIconSizes = staticCompositionLocalOf { AppIconSizes() }
val LocalAppTypographyTokens = staticCompositionLocalOf { AppTypographyTokens() }
/**
 * 主题表面风格令牌（为后续多主题体系预留统一扩展口）：
 * 未来新增极简平铺、高对比、液态玻璃或自定义密度主题时，仅需在根主题提供不同 [AppSurfaceStyle]，
 * 所有基于 [DsSubPageScaffold] / [DsGroupedCard] / [DsSettingsGroup] 的页面即可自动响应。
 */
@Immutable
data class AppSurfaceStyle(
    val groupedPageSurface: Boolean = true,
    val cardBorderVisible: Boolean = false,
    val radiusScale: Float = 1f,
    val elevationScale: Float = 1f
)

val LocalAppComponentSizes = staticCompositionLocalOf { AppComponentSizes() }
val LocalAppSurfaceStyle = staticCompositionLocalOf { AppSurfaceStyle() }

/** 统一设计令牌访问入口（Composable 内可直接读取当前主题的间距、圆角、边框、透明度、层级、动效等）。 */
object AgclioDesign {
    val spacing: AppSpacing
        @Composable @ReadOnlyComposable get() = LocalAppSpacing.current
    val radii: AppRadii
        @Composable @ReadOnlyComposable get() = LocalAppRadii.current
    val borders: AppBorders
        @Composable @ReadOnlyComposable get() = LocalAppBorders.current
    val alpha: AppAlpha
        @Composable @ReadOnlyComposable get() = LocalAppAlpha.current
    val elevation: AppElevation
        @Composable @ReadOnlyComposable get() = LocalAppElevation.current
    val iconSizes: AppIconSizes
        @Composable @ReadOnlyComposable get() = LocalAppIconSizes.current
    val typography: AppTypographyTokens
        @Composable @ReadOnlyComposable get() = LocalAppTypographyTokens.current
    val sizes: AppComponentSizes
        @Composable @ReadOnlyComposable get() = LocalAppComponentSizes.current
    val surfaceStyle: AppSurfaceStyle
        @Composable @ReadOnlyComposable get() = LocalAppSurfaceStyle.current
    val reducedMotion: Boolean
        @Composable @ReadOnlyComposable get() = LocalReducedMotion.current
}
