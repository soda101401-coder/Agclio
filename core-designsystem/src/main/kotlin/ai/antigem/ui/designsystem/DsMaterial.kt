package ai.antigem.ui.designsystem

import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
import android.app.ActivityManager
import android.os.Build
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.util.function.Consumer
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
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

private val LocalLiquidBackdrop = compositionLocalOf<LayerBackdrop?> { null }

/** Foreground or visible back-preview route; null lets standalone surfaces use their own visibility. */
val LocalMaterialPageActive = compositionLocalOf<Boolean?> { null }

/** Internal flag set by [DsPageFrame] when it already provides the full-bleed top edge scrim. */
internal val LocalDsTopBarEdgeMaterialProvided = compositionLocalOf { false }

/** Translucent glass tint bounds that still honor user cardTransparency (0%..60%). */
private const val MIN_FROSTED_TINT_ALPHA_DARK = 0.40f
private const val MIN_FROSTED_TINT_ALPHA_LIGHT = 0.64f
private const val MAX_FROSTED_TINT_ALPHA_DARK = 0.94f
private const val MAX_FROSTED_TINT_ALPHA_LIGHT = 0.96f
private const val MIN_SURFACE_ALPHA = 0.40f

internal val LightGlassVeil = Color(0xFFE0E2E5)

internal fun dsGlassSurfaceTint(base: Color, isDark: Boolean): Color =
    if (isDark || base.alpha <= 0f || base.luminance() < 0.72f) base
    else lerp(base, LightGlassVeil.copy(alpha = base.alpha), 0.72f)

private fun frostedBackdropRadius(): Dp = ThemeManager.glassBlurRadius.coerceIn(2, 28).dp

/**
 * One capture coordinator per host. Required for progressive edge blur and glass controls.
 * With the standard material and blur at zero, neither capture engine is allocated.
 * The liquid-glass preset owns its effect parameters and enables [LayerBackdrop] only when active.
 */
@Composable
private fun rememberSystemBackdropBlurEnabled(): Boolean {
    val context = LocalContext.current
    val isLowRam = remember(context) {
        val am = context.getSystemService(ActivityManager::class.java)
        am?.isLowRamDevice == true
    }
    if (isLowRam) return false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
    val windowManager = remember(context) {
        context.getSystemService(WindowManager::class.java)
    } ?: return true
    var blurAllowed by remember(windowManager) {
        mutableStateOf(runCatching { windowManager.isCrossWindowBlurEnabled }.getOrDefault(true))
    }
    DisposableEffect(windowManager) {
        val listener = Consumer<Boolean> { enabled -> blurAllowed = enabled }
        val registered = runCatching {
            windowManager.addCrossWindowBlurEnabledListener(listener)
            true
        }.getOrDefault(false)
        onDispose {
            if (registered) {
                runCatching { windowManager.removeCrossWindowBlurEnabledListener(listener) }
            }
        }
    }
    return blurAllowed
}

@Composable
fun DsMaterialHost(
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val isLiquidGlass = ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS
    val systemBlurEnabled = rememberSystemBackdropBlurEnabled()
    val pageActive = enabled && LocalMaterialPageActive.current != false
    val useBackdrop = pageActive && systemBlurEnabled && (isLiquidGlass || ThemeManager.frostedGlassEnabled)

    // Both LIQUID_GLASS and FROSTED share the single Kyant LayerBackdrop capture engine so
    // toggling LIQUID_GLASS <-> FROSTED keeps useBackdrop == true with zero engine swap,
    // while turning blur off or leaving the route releases the full-screen GraphicsLayer.
    val currentBackdropFill by rememberUpdatedState(MaterialTheme.colorScheme.background)
    val cachedLiquidBackdrop = if (useBackdrop) {
        rememberLayerBackdrop {
            drawRect(currentBackdropFill)
            drawContent()
        }
    } else {
        null
    }

    CompositionLocalProvider(
        LocalLiquidBackdrop provides cachedLiquidBackdrop,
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
    if (!isLiquidGlass && !ThemeManager.frostedGlassEnabled) return this
    val liquidBackdrop = LocalLiquidBackdrop.current
    return if (liquidBackdrop != null) layerBackdrop(liquidBackdrop) else this
}

@Composable
fun dsMaterialHasBackdrop(): Boolean =
    (ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS || ThemeManager.frostedGlassEnabled) &&
        LocalLiquidBackdrop.current != null

/** In-route cards only tint their own background; do not sample a source containing themselves. */
@Composable
fun dsMaterialCardColor(base: Color): Color =
    if (ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS) {
        base
    } else {
        base.copy(alpha = base.alpha * (1f - ThemeManager.cardTransparency / 100f))
    }

/**
 * Lightweight 0-layer 45° diagonal bipolar specular rim (top-left primary + bottom-right reflection,
 * fading cleanly across the waist) plus optional diagonal glass sheen. Uses pure 2D cached vector
 * drawing with zero offscreen layers across all glass and fallback surfaces.
 */
@Composable
fun Modifier.dsSubtleSpecularHighlight(
    shape: Shape,
    enabled: Boolean = true,
    includeSheen: Boolean = true,
): Modifier {
    if (!enabled) return this
    val isDark = isAppInDarkTheme()
    return drawWithCache {
        if (size.width <= 0f || size.height <= 0f) {
            onDrawWithContent { drawContent() }
        } else {
            val outline = shape.createOutline(size, layoutDirection, this)
            val clipOutlinePath = Path().apply { addOutline(outline) }
            // The centered stroke is clipped to the inside of the surface.
            val innerRimStrokePx = (0.7.dp * 2f).toPx()
            val diagStart = Offset(0f, 0f)
            val diagEnd = Offset(size.width, size.height)
            val sheenBrush = if (includeSheen) {
                val sheenStops = if (isDark) {
                    arrayOf(
                        0f to Color.White.copy(alpha = 0.045f),
                        0.22f to Color.White.copy(alpha = 0.015f),
                        0.45f to Color.Transparent
                    )
                } else {
                    arrayOf(
                        0f to Color.White.copy(alpha = 0.07f),
                        0.22f to Color.White.copy(alpha = 0.025f),
                        0.46f to Color.Transparent
                    )
                }
                Brush.linearGradient(
                    *sheenStops,
                    start = diagStart,
                    end = diagEnd
                )
            } else null
            // 45° bipolar specular rim: bright top-left primary arc + bottom-right reflection arc,
            // tapering to near-transparent across the top-right / bottom-left waist.
            val primaryAlpha = if (isDark) 0.48f else 0.52f
            val secondaryAlpha = if (isDark) 0.26f else 0.30f
            val midAlpha = if (isDark) 0.025f else 0.035f
            val rimBrush = Brush.linearGradient(
                0.00f to Color.White.copy(alpha = primaryAlpha),
                0.24f to Color.White.copy(alpha = primaryAlpha * 0.22f),
                0.48f to Color.White.copy(alpha = midAlpha),
                0.54f to Color.White.copy(alpha = midAlpha),
                0.78f to Color.White.copy(alpha = secondaryAlpha * 0.26f),
                1.00f to Color.White.copy(alpha = secondaryAlpha),
                start = diagStart,
                end = diagEnd
            )
            val rimStroke = Stroke(width = innerRimStrokePx)
            // On pure-white light canvases, a delicate cool-slate outer contour keeps white glass
            // silhouettes crisp without stamping a flat gray box over the bright specular arcs.
            val lightContourBrush = if (isDark) null else Brush.linearGradient(
                0.00f to Color(0xFF0F172A).copy(alpha = 0.045f),
                0.48f to Color(0xFF0F172A).copy(alpha = 0.105f),
                1.00f to Color(0xFF0F172A).copy(alpha = 0.055f),
                start = diagStart,
                end = diagEnd
            )
            val lightContourStroke = if (isDark) null else Stroke(width = 0.75.dp.toPx())
            onDrawWithContent {
                drawContent()
                clipPath(clipOutlinePath) {
                    if (sheenBrush != null) {
                        drawRect(brush = sheenBrush)
                    }
                    drawOutline(outline = outline, brush = rimBrush, style = rimStroke)
                }
                if (lightContourBrush != null && lightContourStroke != null) {
                    drawOutline(outline = outline, brush = lightContourBrush, style = lightContourStroke)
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
    observePress: Boolean = true,
): Modifier {
    val liquidBackdrop = LocalLiquidBackdrop.current
    val isDark = isAppInDarkTheme()
    val rawTintAlpha = dsMaterialCardColor(base).alpha
    val surfaceAlpha = rawTintAlpha.coerceIn(MIN_SURFACE_ALPHA, 1f)
    val tint = dsGlassSurfaceTint(base, isDark)
    val isLiquidGlass = ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS
    if ((!isLiquidGlass && !ThemeManager.frostedGlassEnabled) || liquidBackdrop == null) {
        return clip(shape)
            .background(tint.copy(alpha = surfaceAlpha))
            .dsSubtleSpecularHighlight(shape = shape, enabled = true)
    }
    if (isLiquidGlass) {
        val sampleLayer = if (adaptiveLuminance) rememberGraphicsLayer() else null
        val luminance = if (sampleLayer != null) rememberDsGlassLuminance(sampleLayer, enabled = true) else null
        val interaction = if (observePress) rememberDsGlassInteraction() else null
        val reducedMotion = LocalReducedMotion.current
        val plusMode = ThemeManager.liquidGlassPlus
        val glassModifier = dsDrawInteractiveLiquidGlass(
            isDark = isDark,
            backdrop = liquidBackdrop,
            layer = sampleLayer,
            luminance = { luminance?.value ?: 0.5f },
            shape = shape,
            interaction = interaction,
            reducedMotion = reducedMotion,
            pressedScale = pressedScale,
            plusMode = plusMode,
        )
        return glassModifier.dsSubtleSpecularHighlight(
            shape = shape,
            enabled = true,
            includeSheen = !plusMode
        )
    }
    val radius = frostedBackdropRadius()
    val minAlpha = if (isDark) MIN_FROSTED_TINT_ALPHA_DARK else MIN_FROSTED_TINT_ALPHA_LIGHT
    val maxAlpha = if (isDark) MAX_FROSTED_TINT_ALPHA_DARK else MAX_FROSTED_TINT_ALPHA_LIGHT
    val tintAlpha = rawTintAlpha.coerceIn(minAlpha, maxAlpha)
    val frosted = dsDrawFrostedBackdrop(
        backdrop = liquidBackdrop,
        shape = shape,
        blurRadius = radius,
        tintColor = tint.copy(alpha = tintAlpha),
    )
    return frosted.dsSubtleSpecularHighlight(shape = shape, enabled = true, includeSheen = false)
}

enum class DsEdge { Top, Bottom }

/**
 * Lightweight zero-offscreen-layer vertical edge scrim (top or bottom) protecting floating chrome
 * legibility without stacking a second full-screen RenderEffect on top of [DsMaterialHost].
 */
@Composable
fun Modifier.dsEdgeMaterial(
    base: Color,
    edge: DsEdge = DsEdge.Top,
    backdrop: Boolean = true,
    solidFraction: Float = 0f
): Modifier {
    val isLiquidGlass = ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS
    val clampedSolid = solidFraction.coerceIn(0f, 0.85f)
    val transparencyRatio = if (isLiquidGlass) 0f else (ThemeManager.cardTransparency / 100f).coerceIn(0f, 0.60f)
    val alphaScale = (1f - transparencyRatio * 0.45f).coerceIn(0.70f, 1f)
    val liquidBackdrop = if (backdrop) LocalLiquidBackdrop.current else null
    val useProgressiveBlur = liquidBackdrop != null && (isLiquidGlass || ThemeManager.frostedGlassEnabled)
    val midAlpha = if (useProgressiveBlur) 0.54f else 0.64f
    val fade = remember(base, edge, clampedSolid, alphaScale, midAlpha) {
        when (edge) {
            DsEdge.Top -> if (clampedSolid > 0f) {
                Brush.verticalGradient(
                    0f to base.copy(alpha = 0.96f * alphaScale),
                    clampedSolid to base.copy(alpha = 0.88f * alphaScale),
                    (clampedSolid + (1f - clampedSolid) * 0.52f) to base.copy(alpha = midAlpha * alphaScale),
                    1f to base.copy(alpha = 0f)
                )
            } else {
                Brush.verticalGradient(
                    0f to base.copy(alpha = 0.96f * alphaScale),
                    0.36f to base.copy(alpha = 0.84f * alphaScale),
                    0.72f to base.copy(alpha = midAlpha * alphaScale),
                    1f to base.copy(alpha = 0f)
                )
            }
            DsEdge.Bottom -> {
                val solidStart = (1f - clampedSolid).coerceIn(0.15f, 1f)
                if (clampedSolid > 0f) {
                    Brush.verticalGradient(
                        0f to base.copy(alpha = 0f),
                        solidStart * 0.42f to base.copy(alpha = midAlpha * alphaScale),
                        solidStart to base.copy(alpha = 0.88f * alphaScale),
                        1f to base.copy(alpha = 0.97f * alphaScale)
                    )
                } else {
                    Brush.verticalGradient(
                        0f to base.copy(alpha = 0f),
                        0.28f to base.copy(alpha = midAlpha * alphaScale),
                        0.64f to base.copy(alpha = 0.84f * alphaScale),
                        1f to base.copy(alpha = 0.97f * alphaScale)
                    )
                }
            }
        }
    }
    if (useProgressiveBlur && liquidBackdrop != null) {
        return dsDrawProgressiveEdgeBackdrop(
            backdrop = liquidBackdrop,
            edge = edge,
            blurRadius = if (isLiquidGlass) 12.dp else frostedBackdropRadius(),
            fadeBrush = fade,
        )
    }
    return background(fade)
}

/** A single progressive frosted-glass backdrop for a top header. Delegates to [dsEdgeMaterial]. */
@Composable
fun Modifier.dsTopEdgeMaterial(base: Color, backdrop: Boolean = true): Modifier =
    dsEdgeMaterial(base = base, edge = DsEdge.Top, backdrop = backdrop, solidFraction = 0.56f)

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
