package com.agclio.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * AntiGem CN 统一视觉令牌体系（圆角阶梯与 G2 超椭圆曲率对齐 FlClash `prism_ui` / iOS 26–27 规范）。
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

/**
 * Width-aware page margin & row inset ruler aligned with FlClash `prism_ui` `ListInsets` (iOS 27):
 * keeps top bar buttons, section headers, and grouped cards aligned to one horizontal grid across
 * compact (<400dp), regular (400..402dp), and wide (>402dp) phone viewports.
 */
@Immutable
data class DsListInsets(
    val margin: Dp,
    val leading: Dp,
) {
    val trailing: Dp get() = margin

    companion object {
        val Compact = DsListInsets(margin = 16.dp, leading = 16.dp)
        val Regular = DsListInsets(margin = 20.dp, leading = 16.dp)
        val Wide = DsListInsets(margin = 20.dp, leading = 20.dp)

        fun forWidth(widthDp: Int): DsListInsets = when {
            widthDp > 402 -> Wide
            widthDp >= 400 -> Regular
            else -> Compact
        }
    }
}

/** Resolves the current viewport's [DsListInsets] from [LocalConfiguration.screenWidthDp]. */
@Composable
@ReadOnlyComposable
fun dsListInsets(): DsListInsets = DsListInsets.forWidth(LocalConfiguration.current.screenWidthDp)

@Immutable
data class AppRadii(
    val xs: Dp = 4.dp,
    val sm: Dp = 8.dp,
    val md: Dp = 16.dp,
    val lg: Dp = 20.dp,
    val xl: Dp = 24.dp,
    val xxl: Dp = 28.dp,
    val pill: Dp = 999.dp,
    /** Inset grouped settings & section cards (`prism_ui` AppCorner.listGroup = 26dp). */
    val cardGroup: Dp = 26.dp,
    /** Anchored floating menus & popovers (`prism_ui` AppCorner.xl = 24dp). */
    val popover: Dp = 24.dp,
    /** Bottom sheets & floating modal sheets (`prism_ui` AppCorner.xxl = 28dp). */
    val sheet: Dp = 28.dp,
    /** Modal alert dialogs (`prism_ui` AppCorner.alert = 34dp). */
    val alert: Dp = 34.dp,
    /** Unified floating chat composer (`prism_ui` AppCorner.xxl = 28dp; concentric with 36dp buttons + 10dp inset). */
    val composer: Dp = 28.dp,
) {
    /** Snap a small container's corner radius to `shortestSide / 3` on the canonical scale (`prism_ui` AppCorner.fit). */
    fun fit(shortestSide: Dp): Dp {
        val limit = shortestSide / 3f
        return when {
            limit >= xxl -> xxl
            limit >= xl -> xl
            limit >= lg -> lg
            limit >= md -> md
            limit >= sm -> sm
            limit >= xs -> xs
            else -> 0.dp
        }
    }

    /** Concentric inner corner radius: `max(minimum, outer - inset)`. */
    fun concentric(outer: Dp, inset: Dp, minimum: Dp = xs): Dp =
        (outer - inset).coerceAtLeast(minimum)

    val materialShapes: Shapes
        get() = Shapes(
            extraSmall = RoundedCornerShape(xs),
            small = RoundedCornerShape(sm),
            medium = RoundedCornerShape(md),
            large = RoundedCornerShape(lg),
            extraLarge = RoundedCornerShape(xl),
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
    val agentExecutionIcon: Dp = 16.dp,
    val sheetHeaderMinHeight: Dp = 44.dp,
    val sheetDragHandleWidth: Dp = 28.dp,
    val sheetDragHandleHeight: Dp = 4.dp,
    val sheetDragHandleTopInset: Dp = 6.dp,
    val sheetDragHandleBottomInset: Dp = 2.dp,
) {
    /** Compact send affordance within a 56dp composer; touch target stays 48dp. */
    val compactComposerSendButton: Dp
        get() = 34.dp

    val sheetDragHandleStripHeight: Dp
        get() = sheetDragHandleTopInset + sheetDragHandleHeight + sheetDragHandleBottomInset
}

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
