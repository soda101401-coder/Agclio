package ai.antigem.ui.designsystem

import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.ThemeManager
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeProgressive
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.glass.GlassOptics
import dev.chrisbanes.haze.glass.GlassStyle
import dev.chrisbanes.haze.glass.OpticalSizeValue
import dev.chrisbanes.haze.glass.hazeGlass
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState

private val LocalMaterialBackdrop = compositionLocalOf<HazeState?> { null }

/** Minimum tint opacity so underlying chat text is always cleanly frosted/obscured. */
private const val MIN_FROSTED_TINT_ALPHA = 0.78f
private const val MIN_LIQUID_GLASS_TINT_ALPHA = 0.74f
private const val MIN_FALLBACK_SURFACE_ALPHA = 0.88f

/** One capture coordinator per app host. Standard mode installs no capture or effect modifiers. */
@Composable
fun DsMaterialHost(content: @Composable () -> Unit) {
    val state = rememberHazeState()
    CompositionLocalProvider(LocalMaterialBackdrop provides state, content = content)
}

/** Capture only the visible route. Never capture floating chrome inside its own source. */
@Composable
fun Modifier.dsMaterialSource(visible: Boolean = true): Modifier {
    val state = LocalMaterialBackdrop.current
    return if (visible && ThemeManager.frostedGlassEnabled && state != null) hazeSource(state) else this
}

@Composable
fun dsMaterialHasBackdrop(): Boolean =
    ThemeManager.frostedGlassEnabled && LocalMaterialBackdrop.current != null

/** In-route cards only tint their own background; do not sample a source containing themselves. */
@Composable
fun dsMaterialCardColor(base: Color): Color =
    base.copy(alpha = base.alpha * (1f - ThemeManager.cardTransparency / 100f))

/**
 * Call on an overlay outside the captured layout, not on the text or its background source.
 * Always guarantees a readable translucent/frosted surface tint even if the Haze capture source
 * is unavailable or skipped (e.g. inside a source subtree), so underlying text never bleeds through.
 */
@Composable
fun Modifier.dsMaterialBackdrop(shape: Shape, base: Color): Modifier {
    val state = LocalMaterialBackdrop.current
    val rawTintAlpha = dsMaterialCardColor(base).alpha
    val fallbackAlpha = rawTintAlpha.coerceIn(MIN_FALLBACK_SURFACE_ALPHA, 0.96f)
    if (!ThemeManager.frostedGlassEnabled || state == null) {
        return clip(shape).background(base.copy(alpha = fallbackAlpha))
    }
    val radius = ThemeManager.glassBlurRadius.dp
    if (ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS) {
        val tintAlpha = rawTintAlpha.coerceIn(MIN_LIQUID_GLASS_TINT_ALPHA, 0.94f)
        val glassShape = (shape as? RoundedCornerShape) ?: RoundedCornerShape(16.dp)
        val glassStyle = remember(base, radius, tintAlpha, glassShape) {
            GlassStyle.regular.then {
                backgroundColor(base.copy(alpha = 1f))
                tint(base.copy(alpha = tintAlpha))
                optics(
                    GlassOptics.regular.copy(
                        blurRadius = OpticalSizeValue.Fixed(radius),
                    )
                )
                shape(glassShape)
            }
        }
        return clip(shape)
            .background(base.copy(alpha = fallbackAlpha))
            .hazeGlass(
                input = HazeInput.Sources(state = state),
                style = glassStyle
            )
    }
    val tintAlpha = rawTintAlpha.coerceIn(MIN_FROSTED_TINT_ALPHA, 0.96f)
    val style = remember(base, radius, tintAlpha, fallbackAlpha) {
        HazeBlurStyle {
            backgroundColor(base.copy(alpha = 1f))
            colorEffects(listOf(HazeColorEffect.tint(base.copy(alpha = tintAlpha))))
            blurRadius(radius)
            noiseFactor(0f)
            fallbackColorEffect(HazeColorEffect.tint(base.copy(alpha = fallbackAlpha)))
        }
    }
    return clip(shape)
        .background(base.copy(alpha = fallbackAlpha))
        .hazeBlur(
            input = HazeInput.Sources(state = state),
            style = style
        )
}

enum class DsEdge { Top, Bottom }

/** Shared masked edge backdrop (top or bottom) driven by [ThemeManager] glass/blur settings.
 * Keep floating controls outside the captured [dsMaterialSource].
 * In standard mode the same gradient uses [base] without capturing any content.
 */
@Composable
fun Modifier.dsEdgeMaterial(
    base: Color,
    edge: DsEdge = DsEdge.Top,
    backdrop: Boolean = true,
    solidFraction: Float = 0.72f
): Modifier {
    val state = LocalMaterialBackdrop.current
    val glass = backdrop && ThemeManager.frostedGlassEnabled && state != null
    val clampedSolid = solidFraction.coerceIn(0f, 0.95f)
    val fade = remember(base, edge, clampedSolid) {
        when (edge) {
            DsEdge.Top -> if (clampedSolid > 0f) {
                Brush.verticalGradient(0f to base, clampedSolid to base, 1f to base.copy(alpha = 0f))
            } else {
                Brush.verticalGradient(
                    0f to base,
                    0.35f to base.copy(alpha = 0.72f),
                    0.70f to base.copy(alpha = 0.24f),
                    1f to base.copy(alpha = 0f)
                )
            }
            DsEdge.Bottom -> {
                val solidStart = (1f - clampedSolid).coerceIn(0.05f, 1f)
                if (clampedSolid > 0f) {
                    Brush.verticalGradient(
                        0f to base.copy(alpha = 0f),
                        solidStart * 0.45f to base.copy(alpha = 0.24f),
                        solidStart to base,
                        1f to base
                    )
                } else {
                    Brush.verticalGradient(
                        0f to base.copy(alpha = 0f),
                        0.30f to base.copy(alpha = 0.24f),
                        0.65f to base.copy(alpha = 0.72f),
                        1f to base
                    )
                }
            }
        }
    }
    if (!glass || state == null) return background(fade)
    val radius = ThemeManager.glassBlurRadius.dp
    val tintAlpha = dsMaterialCardColor(base).alpha.coerceIn(MIN_FROSTED_TINT_ALPHA, 0.96f)
    val useProgressive = ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS
    val maskBrush = remember(edge, clampedSolid) {
        when (edge) {
            DsEdge.Top -> if (clampedSolid > 0f) {
                Brush.verticalGradient(0f to Color.Black, clampedSolid to Color.Black, 1f to Color.Transparent)
            } else {
                Brush.verticalGradient(
                    0f to Color.Black,
                    0.35f to Color.Black.copy(alpha = 0.72f),
                    0.70f to Color.Black.copy(alpha = 0.24f),
                    1f to Color.Transparent
                )
            }
            DsEdge.Bottom -> {
                val solidStart = (1f - clampedSolid).coerceIn(0.05f, 1f)
                if (clampedSolid > 0f) {
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        solidStart * 0.45f to Color.Black.copy(alpha = 0.24f),
                        solidStart to Color.Black,
                        1f to Color.Black
                    )
                } else {
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.30f to Color.Black.copy(alpha = 0.24f),
                        0.65f to Color.Black.copy(alpha = 0.72f),
                        1f to Color.Black
                    )
                }
            }
        }
    }
    val style = remember(base, radius, tintAlpha, useProgressive, edge, maskBrush) {
        HazeBlurStyle {
            backgroundColor(base.copy(alpha = 1f))
            colorEffects(listOf(HazeColorEffect.tint(base.copy(alpha = tintAlpha))))
            blurRadius(radius)
            noiseFactor(0f)
            if (useProgressive) {
                progressive(
                    HazeProgressive.verticalGradient(
                        startIntensity = if (edge == DsEdge.Top) 1f else 0f,
                        endIntensity = if (edge == DsEdge.Top) 0f else 1f,
                    )
                )
            }
            mask(maskBrush)
            fallbackColorEffect(HazeColorEffect.tint(base.copy(alpha = 1f)))
        }
    }
    return background(fade).hazeBlur(
        input = HazeInput.Sources(state = state),
        style = style
    )
}

/** A single masked backdrop for a separated header. Delegates to [dsEdgeMaterial]. */
@Composable
fun Modifier.dsTopEdgeMaterial(base: Color, backdrop: Boolean): Modifier =
    dsEdgeMaterial(base = base, edge = DsEdge.Top, backdrop = backdrop)
