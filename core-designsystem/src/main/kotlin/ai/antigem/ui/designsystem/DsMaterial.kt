package ai.antigem.ui.designsystem

import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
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
private val LocalLiquidBackdrop = compositionLocalOf<LayerBackdrop?> { null }

/** Foreground or visible back-preview route; null lets standalone surfaces use their own visibility. */
val LocalMaterialPageActive = compositionLocalOf<Boolean?> { null }

/** Internal flag set by [DsPageFrame] when it already provides the full-bleed top edge scrim. */
internal val LocalDsTopBarEdgeMaterialProvided = compositionLocalOf { false }

/** Translucent glass tint bounds that still honor user cardTransparency (0%..60%). */
private const val MIN_FROSTED_TINT_ALPHA_DARK = 0.40f
private const val MIN_FROSTED_TINT_ALPHA_LIGHT = 0.48f
private const val MAX_FROSTED_TINT_ALPHA_DARK = 0.94f
private const val MAX_FROSTED_TINT_ALPHA_LIGHT = 0.96f
private const val MIN_LIQUID_GLASS_TINT_ALPHA_DARK = 0.36f
private const val MIN_LIQUID_GLASS_TINT_ALPHA_LIGHT = 0.44f
private const val MAX_LIQUID_GLASS_TINT_ALPHA_DARK = 0.90f
private const val MAX_LIQUID_GLASS_TINT_ALPHA_LIGHT = 0.92f
private const val MIN_SURFACE_ALPHA = 0.40f

/**
 * One capture coordinator per host. Required for progressive edge blur and glass controls.
 * With the standard material and blur at zero, neither capture engine is allocated.
 * The liquid-glass preset owns its effect parameters and enables [LayerBackdrop] only when active.
 */
@Composable
fun DsMaterialHost(
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val isLiquidGlass = ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS
    val pageActive = enabled && LocalMaterialPageActive.current != false
    val useLiquidBackdrop = pageActive && isLiquidGlass
    val useHazeBackdrop = pageActive && !isLiquidGlass && ThemeManager.frostedGlassEnabled

    // Keep each engine's capture state alive for the lifetime of this host once allocated so
    // toggling LIQUID_GLASS <-> FROSTED or dragging overlays never disposes a GraphicsLayer
    // mid-frame while RenderThread is still draining backdrop shader commands.
    val hazeAllocated = remember { booleanArrayOf(false) }
    if (useHazeBackdrop) hazeAllocated[0] = true
    val cachedHazeState = if (hazeAllocated[0]) rememberHazeState() else null

    val liquidAllocated = remember { booleanArrayOf(false) }
    if (useLiquidBackdrop) liquidAllocated[0] = true
    val currentBackdropFill by rememberUpdatedState(MaterialTheme.colorScheme.background)
    val cachedLiquidBackdrop = if (liquidAllocated[0]) {
        rememberLayerBackdrop {
            drawRect(currentBackdropFill)
            drawContent()
        }
    } else {
        null
    }

    // Strictly mutually exclusive: never stack Haze and Kyant LayerBackdrop on the same source.
    CompositionLocalProvider(
        LocalMaterialBackdrop provides if (useHazeBackdrop) cachedHazeState else null,
        LocalLiquidBackdrop provides if (useLiquidBackdrop) cachedLiquidBackdrop else null,
        content = content
    )
}

/**
 * Clears ancestor backdrop capture locals inside a [dsMaterialSource] subtree so child overlays or
 * buttons inside the captured content can never recursively sample the same [LayerBackdrop] that is
 * recording them (which would trigger a RuntimeShader render-feedback crash in LIQUID_GLASS mode).
 */
@Composable
fun DsClearMaterialBackdrop(content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalMaterialBackdrop provides null,
        LocalLiquidBackdrop provides null,
        content = content,
    )
}

/**
 * Capture only the visible scrollable content when blur is enabled.
 * Never capture floating chrome inside its own source; returns [this] with zero overhead when blur is off.
 */
@Composable
fun Modifier.dsMaterialSource(visible: Boolean = true): Modifier {
    if (!visible || LocalMaterialPageActive.current == false) return this
    val isLiquidGlass = ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS
    if (isLiquidGlass) {
        val liquidBackdrop = LocalLiquidBackdrop.current
        return if (liquidBackdrop != null) layerBackdrop(liquidBackdrop) else this
    }
    if (!ThemeManager.frostedGlassEnabled) return this
    val state = LocalMaterialBackdrop.current
    return if (state != null) hazeSource(state) else this
}

@Composable
fun dsMaterialHasBackdrop(): Boolean =
    (ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS || ThemeManager.frostedGlassEnabled) &&
        (LocalMaterialBackdrop.current != null || LocalLiquidBackdrop.current != null)

/** In-route cards only tint their own background; do not sample a source containing themselves. */
@Composable
fun dsMaterialCardColor(base: Color): Color =
    if (ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS) {
        base
    } else {
        base.copy(alpha = base.alpha * (1f - ThemeManager.cardTransparency / 100f))
    }

/**
 * Lightweight 0-layer specular rim highlight + faint top sheen for floating controls when
 * blur rendering is turned off. Uses pure 2D cached vector drawing (no offscreen layers or blur).
 */
@Composable
fun Modifier.dsSubtleSpecularHighlight(
    shape: Shape,
    enabled: Boolean = !ThemeManager.frostedGlassEnabled
): Modifier {
    if (!enabled) return this
    val isDark = isAppInDarkTheme()
    return drawWithCache {
        if (size.width <= 0f || size.height <= 0f) {
            onDrawWithContent { drawContent() }
        } else {
            val outline = shape.createOutline(size, layoutDirection, this)
            val clipOutlinePath = Path().apply { addOutline(outline) }
            val strokePx = 1.dp.toPx()
            val sheenStops = if (isDark) {
                arrayOf(
                    0f to Color.White.copy(alpha = 0.08f),
                    0.18f to Color.White.copy(alpha = 0.025f),
                    0.38f to Color.Transparent
                )
            } else {
                arrayOf(
                    0f to Color.White.copy(alpha = 0.28f),
                    0.18f to Color.White.copy(alpha = 0.08f),
                    0.38f to Color.Transparent
                )
            }
            val sheenBrush = Brush.verticalGradient(
                *sheenStops,
                startY = 0f,
                endY = size.height
            )
            val rimStops = if (isDark) {
                arrayOf(
                    0f to Color.White.copy(alpha = 0.20f),
                    0.35f to Color.White.copy(alpha = 0.05f),
                    1f to Color.White.copy(alpha = 0.02f)
                )
            } else {
                arrayOf(
                    0f to Color.White.copy(alpha = 0.82f),
                    0.38f to Color.White.copy(alpha = 0.20f),
                    1f to Color.Black.copy(alpha = 0.04f)
                )
            }
            val rimBrush = Brush.linearGradient(
                *rimStops,
                start = Offset(0f, 0f),
                end = Offset(0f, size.height)
            )
            val rimStroke = Stroke(width = strokePx)
            onDrawWithContent {
                drawContent()
                clipPath(clipOutlinePath) {
                    drawRect(brush = sheenBrush)
                    drawOutline(outline = outline, brush = rimBrush, style = rimStroke)
                }
            }
        }
    }
}

/**
 * Call on an overlay outside the captured layout, not on the text or its background source.
 * Honors both [ThemeManager.glassBlurRadius] and [ThemeManager.cardTransparency].
 * - Blur OFF: skips all Haze/Backdrop rendering and applies only surface tint + subtle rim highlight.
 * - LIQUID_GLASS + [LayerBackdrop]: renders Kyant interactive liquid glass with lens refraction,
 *   5x5 luminance adaptation, directional rim highlight, and pointer-following press glow.
 * - FROSTED: renders hardware-accelerated Haze uniform blur.
 */
@Composable
fun Modifier.dsMaterialBackdrop(
    shape: Shape,
    base: Color,
    pressedScale: Float = 1.05f,
    adaptiveLuminance: Boolean = false,
): Modifier {
    val state = LocalMaterialBackdrop.current
    val liquidBackdrop = LocalLiquidBackdrop.current
    val isDark = isAppInDarkTheme()
    val rawTintAlpha = dsMaterialCardColor(base).alpha
    val surfaceAlpha = rawTintAlpha.coerceIn(MIN_SURFACE_ALPHA, 1f)
    val isLiquidGlass = ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS
    if ((!isLiquidGlass && !ThemeManager.frostedGlassEnabled) || (state == null && liquidBackdrop == null)) {
        return clip(shape)
            .background(base.copy(alpha = surfaceAlpha))
            .dsSubtleSpecularHighlight(shape = shape, enabled = true)
    }
    val radiusDp = ThemeManager.glassBlurRadius.coerceIn(2, 64)
    val radius = radiusDp.dp
    if (isLiquidGlass) {
        if (liquidBackdrop != null) {
            val sampleLayer = if (adaptiveLuminance) rememberGraphicsLayer() else null
            val luminance = if (sampleLayer != null) rememberDsGlassLuminance(sampleLayer, enabled = true) else null
            val interaction = rememberDsGlassInteraction()
            val reducedMotion = LocalReducedMotion.current
            return dsDrawInteractiveLiquidGlass(
                isDark = isDark,
                backdrop = liquidBackdrop,
                layer = sampleLayer,
                luminance = { luminance?.value ?: 0.5f },
                shape = shape,
                interaction = interaction,
                reducedMotion = reducedMotion,
                pressedScale = pressedScale,
            )
        }
        if (state != null) {
            val minAlpha = if (isDark) MIN_LIQUID_GLASS_TINT_ALPHA_DARK else MIN_LIQUID_GLASS_TINT_ALPHA_LIGHT
            val maxAlpha = if (isDark) MAX_LIQUID_GLASS_TINT_ALPHA_DARK else MAX_LIQUID_GLASS_TINT_ALPHA_LIGHT
            val tintAlpha = rawTintAlpha.coerceIn(minAlpha, maxAlpha)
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
    }
    if (state == null) {
        return clip(shape)
            .background(base.copy(alpha = surfaceAlpha))
            .dsSubtleSpecularHighlight(shape = shape, enabled = true)
    }
    val minAlpha = if (isDark) MIN_FROSTED_TINT_ALPHA_DARK else MIN_FROSTED_TINT_ALPHA_LIGHT
    val maxAlpha = if (isDark) MAX_FROSTED_TINT_ALPHA_DARK else MAX_FROSTED_TINT_ALPHA_LIGHT
    val tintAlpha = rawTintAlpha.coerceIn(minAlpha, maxAlpha)
    val style = remember(base, radius, tintAlpha, surfaceAlpha) {
        HazeBlurStyle {
            backgroundColor(base.copy(alpha = 1f))
            colorEffects(listOf(HazeColorEffect.tint(base.copy(alpha = tintAlpha))))
            blurRadius(radius)
            noiseFactor(0f)
            fallbackColorEffect(HazeColorEffect.tint(base.copy(alpha = surfaceAlpha)))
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
 * When [ThemeManager.frostedGlassEnabled] is true and hosted inside [DsMaterialHost] with [backdrop]
 * enabled, applies hardware-accelerated progressive vertical blur ([HazeProgressive.verticalGradient])
 * scaled by [ThemeManager.glassBlurRadius] and [ThemeManager.cardTransparency].
 * When blur is disabled in Settings, [backdrop] is false, or no [HazeState] is available, skips all
 * blur passes and renders only a lightweight vertical gradient fade.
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
    val isLiquidGlass = ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS
    val useBlur = backdrop && !isLiquidGlass && ThemeManager.frostedGlassEnabled && state != null
    val clampedSolid = solidFraction.coerceIn(0f, 0.85f)
    val transparencyRatio = if (isLiquidGlass) 0f else (ThemeManager.cardTransparency / 100f).coerceIn(0f, 0.60f)

    if (!useBlur || state == null) {
        val alphaScale = (1f - transparencyRatio * 0.45f).coerceIn(0.70f, 1f)
        val fade = remember(base, edge, clampedSolid, alphaScale) {
            when (edge) {
                DsEdge.Top -> if (clampedSolid > 0f) {
                    Brush.verticalGradient(
                        0f to base.copy(alpha = 0.96f * alphaScale),
                        clampedSolid to base.copy(alpha = 0.86f * alphaScale),
                        (clampedSolid + (1f - clampedSolid) * 0.55f) to base.copy(alpha = 0.32f * alphaScale),
                        1f to base.copy(alpha = 0f)
                    )
                } else {
                    Brush.verticalGradient(
                        0f to base.copy(alpha = 0.96f * alphaScale),
                        0.42f to base.copy(alpha = 0.78f * alphaScale),
                        0.76f to base.copy(alpha = 0.28f * alphaScale),
                        1f to base.copy(alpha = 0f)
                    )
                }
                DsEdge.Bottom -> {
                    val solidStart = (1f - clampedSolid).coerceIn(0.15f, 1f)
                    if (clampedSolid > 0f) {
                        Brush.verticalGradient(
                            0f to base.copy(alpha = 0f),
                            solidStart * 0.45f to base.copy(alpha = 0.28f * alphaScale),
                            solidStart to base.copy(alpha = 0.86f * alphaScale),
                            1f to base.copy(alpha = 0.96f * alphaScale)
                        )
                    } else {
                        Brush.verticalGradient(
                            0f to base.copy(alpha = 0f),
                            0.24f to base.copy(alpha = 0.28f * alphaScale),
                            0.58f to base.copy(alpha = 0.78f * alphaScale),
                            1f to base.copy(alpha = 0.96f * alphaScale)
                        )
                    }
                }
            }
        }
        return background(fade)
    }

    val radius = if (isLiquidGlass) 24.dp else ThemeManager.glassBlurRadius.dp.coerceIn(2.dp, 64.dp)
    val tintAlpha = (1f - transparencyRatio).coerceIn(
        if (isDark) 0.42f else 0.48f,
        if (isDark) 0.88f else 0.92f
    )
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
            fallbackColorEffect(HazeColorEffect.tint(base.copy(alpha = tintAlpha)))
        }
    }
    val veilScale = (1f - transparencyRatio * 0.35f).coerceIn(0.75f, 1f)
    val edgeVeil = remember(base, edge, isDark, clampedSolid, veilScale) {
        val peak = (if (isDark) 0.90f else 0.92f) * veilScale
        val mid = (if (isDark) 0.44f else 0.46f) * veilScale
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
