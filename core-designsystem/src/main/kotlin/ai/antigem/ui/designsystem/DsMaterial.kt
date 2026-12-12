package ai.antigem.ui.designsystem

import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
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

/** Internal flag set by [DsPageFrame] when it already provides the full-bleed top edge scrim. */
internal val LocalDsTopBarEdgeMaterialProvided = compositionLocalOf { false }

/** Telegram-calibrated translucent glass tint floors (creamy blur without milky washout). */
private const val MIN_FROSTED_TINT_ALPHA_DARK = 0.56f
private const val MIN_FROSTED_TINT_ALPHA_LIGHT = 0.72f
private const val MIN_LIQUID_GLASS_TINT_ALPHA_DARK = 0.50f
private const val MIN_LIQUID_GLASS_TINT_ALPHA_LIGHT = 0.66f
private const val MIN_FALLBACK_SURFACE_ALPHA = 0.88f

/** One capture coordinator per host. Required for Telegram-style progressive edge scrims and glass controls. */
@Composable
fun DsMaterialHost(content: @Composable () -> Unit) {
    val state = rememberHazeState()
    CompositionLocalProvider(LocalMaterialBackdrop provides state, content = content)
}

/** Capture only the visible scrollable content. Never capture floating chrome inside its own source. */
@Composable
fun Modifier.dsMaterialSource(visible: Boolean = true): Modifier {
    val state = LocalMaterialBackdrop.current
    return if (visible && state != null) hazeSource(state) else this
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
    val isDark = isAppInDarkTheme()
    val rawTintAlpha = dsMaterialCardColor(base).alpha
    val fallbackAlpha = rawTintAlpha.coerceIn(MIN_FALLBACK_SURFACE_ALPHA, 0.96f)
    if (!ThemeManager.frostedGlassEnabled || state == null) {
        return clip(shape).background(base.copy(alpha = fallbackAlpha))
    }
    val radius = ThemeManager.glassBlurRadius.dp.coerceIn(18.dp, 30.dp)
    if (ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS) {
        val minAlpha = if (isDark) MIN_LIQUID_GLASS_TINT_ALPHA_DARK else MIN_LIQUID_GLASS_TINT_ALPHA_LIGHT
        val tintAlpha = rawTintAlpha.coerceIn(minAlpha, if (isDark) 0.72f else 0.84f)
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
            .hazeGlass(
                input = HazeInput.Sources(state = state),
                style = glassStyle
            )
    }
    val minAlpha = if (isDark) MIN_FROSTED_TINT_ALPHA_DARK else MIN_FROSTED_TINT_ALPHA_LIGHT
    val tintAlpha = rawTintAlpha.coerceIn(minAlpha, if (isDark) 0.74f else 0.86f)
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
        .hazeBlur(
            input = HazeInput.Sources(state = state),
            style = style
        )
}

enum class DsEdge { Top, Bottom }

/**
 * Shared Telegram-style progressive frosted-glass edge scrim (top or bottom).
 * Keep floating controls outside the captured [dsMaterialSource].
 *
 * When hosted inside [DsMaterialHost] with [backdrop] enabled, applies hardware-accelerated
 * progressive vertical blur ([HazeProgressive.verticalGradient]) + a smooth multi-stop alpha
 * mask with translucent tint — no opaque flat shelf and no hard cut line.
 * When [backdrop] is false or no [HazeState] is available, falls back to a smooth curved gradient.
 */
@Composable
fun Modifier.dsEdgeMaterial(
    base: Color,
    edge: DsEdge = DsEdge.Top,
    backdrop: Boolean = true,
    solidFraction: Float = 0f
): Modifier {
    val state = LocalMaterialBackdrop.current
    val isDark = isAppInDarkTheme()
    val useBlur = backdrop && state != null
    val clampedSolid = solidFraction.coerceIn(0f, 0.85f)

    if (!useBlur || state == null) {
        val fade = remember(base, edge, clampedSolid) {
            when (edge) {
                DsEdge.Top -> if (clampedSolid > 0f) {
                    Brush.verticalGradient(
                        0f to base.copy(alpha = 0.96f),
                        clampedSolid to base.copy(alpha = 0.88f),
                        (clampedSolid + (1f - clampedSolid) * 0.55f) to base.copy(alpha = 0.36f),
                        1f to base.copy(alpha = 0f)
                    )
                } else {
                    Brush.verticalGradient(
                        0f to base.copy(alpha = 0.96f),
                        0.42f to base.copy(alpha = 0.80f),
                        0.76f to base.copy(alpha = 0.30f),
                        1f to base.copy(alpha = 0f)
                    )
                }
                DsEdge.Bottom -> {
                    val solidStart = (1f - clampedSolid).coerceIn(0.15f, 1f)
                    if (clampedSolid > 0f) {
                        Brush.verticalGradient(
                            0f to base.copy(alpha = 0f),
                            solidStart * 0.45f to base.copy(alpha = 0.32f),
                            solidStart to base.copy(alpha = 0.88f),
                            1f to base.copy(alpha = 0.96f)
                        )
                    } else {
                        Brush.verticalGradient(
                            0f to base.copy(alpha = 0f),
                            0.24f to base.copy(alpha = 0.30f),
                            0.58f to base.copy(alpha = 0.80f),
                            1f to base.copy(alpha = 0.96f)
                        )
                    }
                }
            }
        }
        return background(fade)
    }

    val radius = if (ThemeManager.frostedGlassEnabled) {
        ThemeManager.glassBlurRadius.dp.coerceIn(20.dp, 30.dp)
    } else {
        22.dp
    }
    val tintAlpha = if (isDark) 0.72f else 0.76f
    val maskBrush = remember(edge, clampedSolid) {
        when (edge) {
            DsEdge.Top -> if (clampedSolid > 0f) {
                Brush.verticalGradient(
                    0f to Color.Black,
                    clampedSolid to Color.Black.copy(alpha = 0.92f),
                    (clampedSolid + (1f - clampedSolid) * 0.55f) to Color.Black.copy(alpha = 0.38f),
                    1f to Color.Transparent
                )
            } else {
                Brush.verticalGradient(
                    0f to Color.Black,
                    0.52f to Color.Black.copy(alpha = 0.88f),
                    0.82f to Color.Black.copy(alpha = 0.36f),
                    1f to Color.Transparent
                )
            }
            DsEdge.Bottom -> {
                val solidStart = (1f - clampedSolid).coerceIn(0.15f, 1f)
                if (clampedSolid > 0f) {
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        solidStart * 0.45f to Color.Black.copy(alpha = 0.36f),
                        solidStart to Color.Black.copy(alpha = 0.92f),
                        1f to Color.Black
                    )
                } else {
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.18f to Color.Black.copy(alpha = 0.36f),
                        0.48f to Color.Black.copy(alpha = 0.88f),
                        1f to Color.Black
                    )
                }
            }
        }
    }
    val style = remember(base, radius, tintAlpha, edge, maskBrush) {
        HazeBlurStyle {
            backgroundColor(base.copy(alpha = 1f))
            colorEffects(listOf(HazeColorEffect.tint(base.copy(alpha = tintAlpha))))
            blurRadius(radius)
            noiseFactor(0f)
            progressive(
                HazeProgressive.verticalGradient(
                    startIntensity = if (edge == DsEdge.Top) 1f else 0f,
                    endIntensity = if (edge == DsEdge.Top) 0f else 1f,
                )
            )
            mask(maskBrush)
            fallbackColorEffect(HazeColorEffect.tint(base.copy(alpha = 0.90f)))
        }
    }
    val edgeVeil = remember(base, edge, isDark, clampedSolid) {
        val peak = if (isDark) 0.82f else 0.78f
        val mid = if (isDark) 0.36f else 0.32f
        when (edge) {
            DsEdge.Top -> Brush.verticalGradient(
                0f to base.copy(alpha = peak),
                (clampedSolid + 0.42f).coerceAtMost(0.75f) to base.copy(alpha = mid),
                1f to Color.Transparent
            )
            DsEdge.Bottom -> Brush.verticalGradient(
                0f to Color.Transparent,
                (1f - clampedSolid - 0.42f).coerceAtLeast(0.25f) to base.copy(alpha = mid),
                1f to base.copy(alpha = peak)
            )
        }
    }
    return hazeBlur(
        input = HazeInput.Sources(state = state),
        style = style
    ).background(edgeVeil)
}

/** A single progressive frosted-glass backdrop for a top header. Delegates to [dsEdgeMaterial]. */
@Composable
fun Modifier.dsTopEdgeMaterial(base: Color, backdrop: Boolean = true): Modifier =
    dsEdgeMaterial(base = base, edge = DsEdge.Top, backdrop = backdrop, solidFraction = 0f)

/**
 * Whisper-light translucent edge veil for screens whose top/bottom chrome consists entirely of
 * floating glass capsules (e.g. main chat stage, matching Telegram chat).
 * Keeps scrolled messages crisp around the floating capsules while gently protecting status-bar
 * and gesture-bar legibility without full-width blur or an opaque shelf.
 */
@Composable
fun Modifier.dsFloatingChromeEdgeScrim(
    base: Color,
    edge: DsEdge = DsEdge.Top
): Modifier {
    val veil = remember(base, edge) {
        when (edge) {
            DsEdge.Top -> Brush.verticalGradient(
                0f to base.copy(alpha = 0.56f),
                0.48f to base.copy(alpha = 0.24f),
                1f to base.copy(alpha = 0f)
            )
            DsEdge.Bottom -> Brush.verticalGradient(
                0f to base.copy(alpha = 0f),
                0.52f to base.copy(alpha = 0.22f),
                1f to base.copy(alpha = 0.56f)
            )
        }
    }
    return background(veil)
}
