package ai.antigem.ui.designsystem

import ai.antigem.theme.GlassMaterialStyle
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Unified hairline width calibrated to FlClash `prism_ui` (`LiquidGlassRim.paintLine` / `kLine`). */
val DS_PRISM_HAIRLINE_WIDTH: Dp = 0.67.dp

data class DsMaterialAlphaTier(
    val dark: Float,
    val light: Float,
) {
    fun resolve(isDark: Boolean): Float = if (isDark) dark else light
}

data class DsPopoverElevationTier(
    val dark: Dp,
    val light: Dp,
) {
    fun resolve(isDark: Boolean): Dp = if (isDark) dark else light
}

/**
 * Single source of truth for material alpha, blur, and popover elevation presets across
 * SOLID, FROSTED, and LIQUID_GLASS surfaces (calibrated to FlClash `prism_ui`).
 */
object DsMaterialPreset {
    const val minSurfaceAlpha: Float = 0.40f

    /** FROSTED user cardTransparency clamp bounds. */
    val frostedTintMin = DsMaterialAlphaTier(dark = 0.40f, light = 0.64f)
    val frostedTintMax = DsMaterialAlphaTier(dark = 0.94f, light = 0.96f)

    /** LIQUID_GLASS fixed optical tint alphas (independent of hidden FROSTED sliders). */
    val liquidGlassFloatingTint = DsMaterialAlphaTier(dark = 0.56f, light = 0.72f)

    /** Default readability floors for EXPANDED surfaces (popovers, expanded cards, HUD). */
    val expandedFloor = DsMaterialAlphaTier(dark = 0.92f, light = 0.96f)

    /** Preview miniature card/chrome bounds used by Appearance live preview. */
    const val previewCardMinAlpha: Float = 0.92f
    const val previewCardTransparencyFactor: Float = 0.35f

    /** Edge scrim / progressive blur defaults. */
    val liquidEdgeBlurRadius: Dp = 12.dp

    /** Default popover shadow elevation. */
    val popoverShadowElevation = DsPopoverElevationTier(dark = 14.dp, light = 16.dp)

    fun resolvePreviewCardColor(
        solidBase: Color,
        translucentBase: Color,
        material: GlassMaterialStyle,
    ): Color = when (material) {
        GlassMaterialStyle.SOLID -> solidBase
        GlassMaterialStyle.LIQUID_GLASS -> translucentBase.copy(alpha = previewCardMinAlpha)
        GlassMaterialStyle.FROSTED -> translucentBase.copy(alpha = previewCardMinAlpha)
    }

    fun resolvePreviewCardColor(
        solidBase: Color,
        translucentBase: Color,
        material: GlassMaterialStyle,
        frostedTransparency: Float,
    ): Color = when (material) {
        GlassMaterialStyle.SOLID -> solidBase
        GlassMaterialStyle.FROSTED -> translucentBase.copy(
            alpha = (1f - frostedTransparency * previewCardTransparencyFactor)
                .coerceIn(previewCardMinAlpha, 1f),
        )
        GlassMaterialStyle.LIQUID_GLASS -> translucentBase.copy(alpha = previewCardMinAlpha)
    }

    fun resolvePreviewChromeColor(
        base: Color,
        material: GlassMaterialStyle,
        frostedTransparency: Float,
        isDark: Boolean = false,
    ): Color = when (material) {
        GlassMaterialStyle.SOLID -> base
        GlassMaterialStyle.FROSTED -> base.copy(
            alpha = (1f - frostedTransparency).coerceIn(
                frostedTintMin.resolve(isDark),
                frostedTintMax.resolve(isDark),
            ),
        )
        GlassMaterialStyle.LIQUID_GLASS -> base.copy(
            alpha = liquidGlassFloatingTint.resolve(isDark),
        )
    }
}
