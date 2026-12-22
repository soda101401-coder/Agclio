package ai.antigem.ui.designsystem

import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.LocalDarkWorkspaceUi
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
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.luminance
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
    sourceFill: Color = MaterialTheme.colorScheme.background,
    content: @Composable () -> Unit
) {
    val pageActive = enabled && LocalMaterialPageActive.current != false
    val useBackdrop = pageActive && ThemeManager.glassMaterialStyle != GlassMaterialStyle.SOLID &&
        rememberSystemBackdropBlurEnabled()

    // Both LIQUID_GLASS and FROSTED share the single Kyant LayerBackdrop capture engine so
    // toggling LIQUID_GLASS <-> FROSTED keeps useBackdrop == true with zero engine swap,
    // while turning blur off or leaving the route releases the full-screen GraphicsLayer.
    // The canvas can sit outside the captured content subtree. Record its actual fill behind it.
    val currentBackdropFill by rememberUpdatedState(sourceFill)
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
    val liquidBackdrop = LocalLiquidBackdrop.current
    return if (liquidBackdrop != null) layerBackdrop(liquidBackdrop) else this
}

@Composable
fun dsMaterialHasBackdrop(): Boolean =
    LocalLiquidBackdrop.current != null

@Composable
internal fun dsMaterialHandlesOwnPress(): Boolean =
    LocalLiquidBackdrop.current != null && ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS

/** In-route cards only tint their own background; do not sample a source containing themselves. */
@Composable
fun dsMaterialCardColor(base: Color): Color =
    if (ThemeManager.glassMaterialStyle == GlassMaterialStyle.FROSTED) {
        base.copy(alpha = base.alpha * (1f - ThemeManager.cardTransparency / 100f))
    } else {
        base
    }

/** Global hairline width for the unified edge specular rim across all glass, floating, and dark surfaces. */
internal val DS_SPECULAR_RIM_WIDTH: Dp = 0.65.dp

/**
 * Single global 45° continuous specular rim gradient shared across floating glass, sliders/switches,
 * popovers, and dark-surface boundaries. Drawn with [BlendMode.Screen] so it stays invisible over
 * pure white canvases, catches ambient hue over colored backdrops, and renders a soft unbroken edge
 * on dark surfaces without hard solid borders or interior haze.
 */
internal fun dsSpecularRimBrush(
    start: Offset,
    end: Offset,
    isDark: Boolean,
    intensity: Float = 1f,
): Brush {
    val gain = intensity.coerceIn(0f, 1.35f)
    val primaryAlpha = ((if (isDark) 0.40f else 0.48f) * gain).coerceIn(0f, 1f)
    val secondaryAlpha = ((if (isDark) 0.26f else 0.32f) * gain).coerceIn(0f, 1f)
    val midAlpha = ((if (isDark) 0.11f else 0.14f) * gain).coerceIn(0f, 1f)
    return Brush.linearGradient(
        0.00f to Color.White.copy(alpha = primaryAlpha),
        0.24f to Color.White.copy(alpha = (primaryAlpha * 0.44f).coerceAtLeast(midAlpha)),
        0.48f to Color.White.copy(alpha = midAlpha),
        0.54f to Color.White.copy(alpha = midAlpha),
        0.78f to Color.White.copy(alpha = (secondaryAlpha * 0.50f).coerceAtLeast(midAlpha)),
        1.00f to Color.White.copy(alpha = secondaryAlpha),
        start = start,
        end = end,
    )
}

/**
 * Global 0-layer hairline 45° continuous specular rim replacing hard flat borders.
 * Uses pure 2D cached vector drawing with [BlendMode.Screen] and zero interior white sheen.
 */
@Composable
fun Modifier.dsSubtleSpecularHighlight(
    shape: Shape,
    enabled: Boolean = true,
    @Suppress("UNUSED_PARAMETER") includeSheen: Boolean = false,
): Modifier {
    if (!enabled) return this
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    return drawWithCache {
        if (size.width <= 0f || size.height <= 0f) {
            onDrawWithContent { drawContent() }
        } else {
            val outline = shape.createOutline(size, layoutDirection, this)
            val clipOutlinePath = Path().apply { addOutline(outline) }
            // Stroke is centered on the outline and clipped inward, so 2x width yields a crisp 0.65dp inner hairline.
            val innerRimStrokePx = (DS_SPECULAR_RIM_WIDTH * 2f).toPx()
            val rimBrush = dsSpecularRimBrush(
                start = Offset.Zero,
                end = Offset(size.width, size.height),
                isDark = isDark,
            )
            val rimStroke = Stroke(width = innerRimStrokePx)
            onDrawWithContent {
                drawContent()
                clipPath(clipOutlinePath) {
                    drawOutline(
                        outline = outline,
                        brush = rimBrush,
                        style = rimStroke,
                        blendMode = BlendMode.Screen,
                    )
                }
            }
        }
    }
}

/**
 * Restrained chamfered inner bevel for filled capsule buttons (especially dark/black primary pills).
 * Uses a finer 0.55dp top-to-bottom specular gradient rather than a uniform high-alpha white ring
 * so the button gains sculpted depth without showing an overt double-circle edge.
 */
@Composable
internal fun Modifier.dsButtonInnerBevel(
    shape: Shape,
    fillColor: Color,
    enabled: Boolean = true,
): Modifier {
    if (!enabled || fillColor.alpha <= 0.01f) return this
    val isDarkTheme = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val isDarkFill = fillColor.luminance() < 0.35f
    return drawWithCache {
        if (size.width <= 0f || size.height <= 0f) {
            onDrawWithContent { drawContent() }
        } else {
            val outline = shape.createOutline(size, layoutDirection, this)
            val clipOutlinePath = Path().apply { addOutline(outline) }
            val bevelStrokePx = (0.55.dp * 2f).toPx()
            val bevelStroke = Stroke(width = bevelStrokePx)
            if (isDarkFill) {
                val rimBrush = Brush.verticalGradient(
                    0.00f to Color.White.copy(alpha = if (isDarkTheme) 0.22f else 0.24f),
                    0.42f to Color.White.copy(alpha = 0.09f),
                    1.00f to Color.White.copy(alpha = 0.05f),
                    startY = 0f,
                    endY = size.height,
                )
                onDrawWithContent {
                    drawContent()
                    clipPath(clipOutlinePath) {
                        drawOutline(outline = outline, brush = rimBrush, style = bevelStroke)
                    }
                }
            } else {
                val outerStrokePx = (0.5.dp * 2f).toPx()
                val outerColor = Color.Black.copy(alpha = if (isDarkTheme) 0.12f else 0.045f)
                val insetPx = 0.55.dp.toPx()
                val innerSize = androidx.compose.ui.geometry.Size(
                    (size.width - insetPx * 2f).coerceAtLeast(0f),
                    (size.height - insetPx * 2f).coerceAtLeast(0f),
                )
                val innerOutline = if (innerSize.width > 0f && innerSize.height > 0f) {
                    shape.createOutline(innerSize, layoutDirection, this)
                } else null
                val innerBrush = Brush.verticalGradient(
                    0.00f to Color.White.copy(alpha = if (isDarkTheme) 0.18f else 0.42f),
                    0.45f to Color.White.copy(alpha = if (isDarkTheme) 0.06f else 0.14f),
                    1.00f to Color.White.copy(alpha = 0.05f),
                    startY = 0f,
                    endY = innerSize.height.coerceAtLeast(1f),
                )
                onDrawWithContent {
                    drawContent()
                    clipPath(clipOutlinePath) {
                        drawOutline(outline = outline, color = outerColor, style = Stroke(width = outerStrokePx))
                        if (innerOutline != null) {
                            inset(insetPx) {
                                drawOutline(outline = innerOutline, brush = innerBrush, style = Stroke(width = 0.55.dp.toPx()))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Optical rim intensity tier for two-layer dimensional surfaces. */
enum class DsSurfaceRimTier {
    /** Full-strength directional outer hairline + top-down specular bevel for floating capsules, bars, and popovers. */
    FLOATING,

    /** Restrained (~48%) dimensional rim for in-page cards, tracks, and filter pills so they feel sculpted without competing with floating chrome. */
    TACTILE,
}

internal fun dsSurfaceRimAlphaScale(tier: DsSurfaceRimTier): Float = when (tier) {
    DsSurfaceRimTier.FLOATING -> 1f
    DsSurfaceRimTier.TACTILE -> 0.48f
}

/**
 * Unified two-layer dimensional rim: FlClash-calibrated 0.67dp directional outer hairline +
 * 0.55dp inset top-down inner specular bevel across LIQUID_GLASS, FROSTED, and SOLID modes.
 * Light mode uses a directional black sweep matching prism_ui's kLine = 0.67dp edge darkening
 * for crisp legibility on pale canvases, scaled by [tier].
 */
@Composable
fun Modifier.dsSurfaceInnerRim(
    shape: Shape,
    tier: DsSurfaceRimTier = DsSurfaceRimTier.FLOATING,
    enabled: Boolean = true,
): Modifier {
    if (!enabled) return this
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val isSolid = ThemeManager.glassMaterialStyle == GlassMaterialStyle.SOLID
    val scale = dsSurfaceRimAlphaScale(tier)
    return drawWithCache {
        if (size.width <= 0f || size.height <= 0f) {
            onDrawWithContent { drawContent() }
        } else {
            val outline = shape.createOutline(size, layoutDirection, this)
            val clipOutlinePath = Path().apply { addOutline(outline) }
            val outerStroke = Stroke(width = (0.67.dp * 2f).toPx())
            val center = Offset(size.width * 0.5f, size.height * 0.5f)
            val outerBrush = if (isDark) {
                val side = Color.Black.copy(alpha = 0.22f * scale)
                val pole = Color.White.copy(alpha = (if (isSolid) 0.10f else 0.14f) * scale)
                Brush.sweepGradient(
                    0.00f to side,
                    0.25f to pole,
                    0.50f to side,
                    0.75f to pole,
                    1.00f to side,
                    center = center,
                )
            } else {
                val side = Color.Black.copy(alpha = (if (isSolid) 0.15f else 0.19f) * scale)
                val pole = Color.Black.copy(alpha = (if (isSolid) 0.06f else 0.075f) * scale)
                Brush.sweepGradient(
                    0.00f to side,
                    0.25f to pole,
                    0.50f to side,
                    0.75f to pole,
                    1.00f to side,
                    center = center,
                )
            }
            val insetPx = 0.67.dp.toPx()
            val innerSize = androidx.compose.ui.geometry.Size(
                (size.width - insetPx * 2f).coerceAtLeast(0f),
                (size.height - insetPx * 2f).coerceAtLeast(0f),
            )
            val innerOutline = if (innerSize.width > 0f && innerSize.height > 0f) {
                shape.createOutline(innerSize, layoutDirection, this)
            } else null
            val innerStroke = Stroke(width = 0.55.dp.toPx())
            val topAlpha = when {
                isDark && isSolid -> 0.10f
                isDark -> 0.20f
                isSolid -> 0.32f
                else -> 0.52f
            } * scale
            val innerBrush = Brush.verticalGradient(
                0.00f to Color.White.copy(alpha = topAlpha),
                0.45f to Color.White.copy(alpha = topAlpha * 0.28f),
                1.00f to Color.White.copy(alpha = topAlpha * 0.14f),
                startY = 0f,
                endY = innerSize.height.coerceAtLeast(1f),
            )
            onDrawWithContent {
                drawContent()
                clipPath(clipOutlinePath) {
                    drawOutline(outline = outline, brush = outerBrush, style = outerStroke)
                    if (innerOutline != null) {
                        inset(insetPx) {
                            drawOutline(outline = innerOutline, brush = innerBrush, style = innerStroke)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Convenience alias for full-strength floating circular buttons and top-bar capsules.
 */
@Composable
internal fun Modifier.dsFloatingInnerRim(
    shape: Shape,
    enabled: Boolean = true,
): Modifier = dsSurfaceInnerRim(
    shape = shape,
    tier = DsSurfaceRimTier.FLOATING,
    enabled = enabled,
)

/**
 * Call on an overlay outside the captured layout, not on the text or its background source.
 * Honors both [ThemeManager.glassBlurRadius] and [ThemeManager.cardTransparency].
 * - Blur OFF: draws the surface tint and subtle rim highlight.
 * - LIQUID_GLASS + [LayerBackdrop]: renders Kyant interactive liquid glass with lens refraction,
 *   5x5 luminance adaptation, directional rim highlight, and pointer-following press glow.
 * - FROSTED: applies layered color to the shared Kyant backdrop with the standard specular rim.
 */
@Composable
fun Modifier.dsMaterialBackdrop(
    shape: Shape,
    base: Color,
    pressedScale: Float = 1.05f,
    adaptiveLuminance: Boolean = false,
    observePress: Boolean = true,
): Modifier {
    val material = ThemeManager.glassMaterialStyle
    if (material == GlassMaterialStyle.SOLID) return clip(shape).background(base)
    val liquidBackdrop = LocalLiquidBackdrop.current
    val isDark = isAppInDarkTheme()
    val rawTintAlpha = dsMaterialCardColor(base).alpha
    val surfaceAlpha = rawTintAlpha.coerceIn(MIN_SURFACE_ALPHA, 1f)
    if (liquidBackdrop == null) {
        return clip(shape)
            .background(base.copy(alpha = surfaceAlpha))
            .dsSubtleSpecularHighlight(shape = shape, enabled = true)
    }
    if (material == GlassMaterialStyle.LIQUID_GLASS) {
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
        tintColor = base.copy(alpha = tintAlpha),
        isDark = isDark,
    )
    return frosted.dsSubtleSpecularHighlight(shape = shape, enabled = true)
}

/**
 * Resolves the effective reference fill color for non-floating controls (e.g. inset search bars)
 * across all three [GlassMaterialStyle] tiers so foreground contrast calculations stay exact.
 */
@Composable
internal fun dsInsetMaterialFillColor(
    base: Color,
    canvasBackground: Color,
    isDark: Boolean,
): Color = when (ThemeManager.glassMaterialStyle) {
    GlassMaterialStyle.SOLID -> base
    GlassMaterialStyle.FROSTED -> {
        val rawTintAlpha = dsMaterialCardColor(base).alpha
        val minAlpha = if (isDark) MIN_FROSTED_TINT_ALPHA_DARK else MIN_FROSTED_TINT_ALPHA_LIGHT
        val maxAlpha = if (isDark) MAX_FROSTED_TINT_ALPHA_DARK else MAX_FROSTED_TINT_ALPHA_LIGHT
        val tintAlpha = rawTintAlpha.coerceIn(minAlpha, maxAlpha)
        dsMiuixFrostedSurfaceColor(
            backdropColor = canvasBackground,
            veilTint = base.copy(alpha = tintAlpha),
            isDark = isDark,
        )
    }
    GlassMaterialStyle.LIQUID_GLASS -> {
        dsMiuixFrostedSurfaceColor(
            backdropColor = canvasBackground,
            veilTint = base.copy(alpha = if (isDark) 0.56f else 0.72f),
            isDark = isDark,
        )
    }
}

/**
 * Three-tier surface treatment for non-floating capsules (such as inset search bars inside cards,
 * dialogs, and scrollable lists) that cannot sample a live [LayerBackdrop] without recursion:
 * - [GlassMaterialStyle.SOLID]: crisp solid capsule with zero rim or shadow clutter.
 * - [GlassMaterialStyle.FROSTED]: pure-Kotlin Miuix frosted color mix + subtle hairline rim.
 * - [GlassMaterialStyle.LIQUID_GLASS]: luminous thin-glass vertical sheen + 45° specular rim +
 *   soft outer elevation shadow (intensified gently when [focused]).
 */
@Composable
internal fun Modifier.dsInsetMaterialSurface(
    shape: Shape,
    base: Color,
    canvasBackground: Color,
    focused: Boolean = false,
): Modifier {
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val style = ThemeManager.glassMaterialStyle
    val fill = dsInsetMaterialFillColor(base = base, canvasBackground = canvasBackground, isDark = isDark)
    return when (style) {
        GlassMaterialStyle.SOLID -> this
            .clip(shape)
            .background(fill)
        GlassMaterialStyle.FROSTED -> {
            val hairlineAlpha = when {
                isDark -> if (focused) 0.22f else 0.14f
                else -> if (focused) 0.14f else 0.08f
            }
            val hairlineColor = if (isDark) Color.White.copy(alpha = hairlineAlpha) else Color.Black.copy(alpha = hairlineAlpha)
            this
                .clip(shape)
                .background(fill)
                .drawWithCache {
                    if (size.width <= 0f || size.height <= 0f) {
                        onDrawWithContent { drawContent() }
                    } else {
                        val outline = shape.createOutline(size, layoutDirection, this)
                        val clipOutlinePath = Path().apply { addOutline(outline) }
                        val strokePx = (DS_SPECULAR_RIM_WIDTH * 2f).toPx()
                        val stroke = Stroke(width = strokePx)
                        onDrawWithContent {
                            drawContent()
                            clipPath(clipOutlinePath) {
                                drawOutline(outline = outline, color = hairlineColor, style = stroke)
                            }
                        }
                    }
                }
                .dsSubtleSpecularHighlight(shape = shape, enabled = true)
        }
        GlassMaterialStyle.LIQUID_GLASS -> {
            val topSheenAlpha = when {
                isDark -> if (focused) 0.18f else 0.11f
                else -> if (focused) 0.46f else 0.34f
            }
            val bottomBounceAlpha = when {
                isDark -> if (focused) 0.08f else 0.04f
                else -> if (focused) 0.16f else 0.10f
            }
            val outerEdgeAlpha = if (isDark) {
                if (focused) 0.28f else 0.18f
            } else {
                if (focused) 0.16f else 0.10f
            }
            val outerEdgeColor = if (isDark) Color.White.copy(alpha = outerEdgeAlpha) else Color.Black.copy(alpha = outerEdgeAlpha)
            this
                .dsFloatingControlElevation(shape = shape, isDark = isDark, enabled = true)
                .clip(shape)
                .background(fill)
                .drawWithCache {
                    if (size.width <= 0f || size.height <= 0f) {
                        onDrawWithContent { drawContent() }
                    } else {
                        val sheen = Brush.verticalGradient(
                            0.0f to Color.White.copy(alpha = topSheenAlpha),
                            0.45f to Color.Transparent,
                            1.0f to Color.White.copy(alpha = bottomBounceAlpha),
                        )
                        val outline = shape.createOutline(size, layoutDirection, this)
                        val clipOutlinePath = Path().apply { addOutline(outline) }
                        val strokePx = (DS_SPECULAR_RIM_WIDTH * 2f).toPx()
                        val stroke = Stroke(width = strokePx)
                        onDrawWithContent {
                            drawContent()
                            drawRect(brush = sheen)
                            clipPath(clipOutlinePath) {
                                drawOutline(outline = outline, color = outerEdgeColor, style = stroke)
                            }
                        }
                    }
                }
                .dsSubtleSpecularHighlight(shape = shape, enabled = true)
        }
    }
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
    val transparencyRatio = if (ThemeManager.glassMaterialStyle == GlassMaterialStyle.FROSTED) {
        ThemeManager.cardTransparency / 100f
    } else 0f
    val alphaScale = (1f - transparencyRatio * 0.45f).coerceIn(0.70f, 1f)
    val liquidBackdrop = if (backdrop) LocalLiquidBackdrop.current else null
    val useProgressiveBlur = liquidBackdrop != null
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
