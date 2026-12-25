package ai.antigem.ui.designsystem

import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.LocalDarkWorkspaceUi
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
import android.app.ActivityManager
import android.os.Build
import android.view.View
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
import androidx.compose.ui.platform.LocalView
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
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

private class DsWindowBackdrop(val owner: View, val backdrop: Backdrop)

private val LocalDsWindowBackdrop = compositionLocalOf<DsWindowBackdrop?> { null }

private val LocalLiquidBackdrop = compositionLocalOf<LayerBackdrop?> { null }

/** Foreground or visible back-preview route; null lets standalone surfaces use their own visibility. */
val LocalMaterialPageActive = compositionLocalOf<Boolean?> { null }

/** Internal flag set by [DsPageFrame] when it already provides the full-bleed top edge scrim. */
internal val LocalDsTopBarEdgeMaterialProvided = compositionLocalOf { false }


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
    provideWindowBackdrop: Boolean = true,
    useDeepChromaBackground: Boolean = false,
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
    val deepChromaActive = useDeepChromaBackground && isAppInDarkTheme() && ThemeManager.deepChromaEnabled
    val currentDeepChroma by rememberUpdatedState(deepChromaActive)
    val deepChromaBrushCache = remember { DsDeepChromaBrushCache() }
    val cachedLiquidBackdrop = if (useBackdrop) {
        rememberLayerBackdrop {
            if (currentDeepChroma) {
                deepChromaBrushCache.draw(this)
            } else {
                drawRect(currentBackdropFill)
            }
            drawContent()
        }
    } else {
        null
    }

    val view = LocalView.current
    val windowBackdrop = remember(cachedLiquidBackdrop, view, provideWindowBackdrop) {
        if (provideWindowBackdrop) cachedLiquidBackdrop?.let { DsWindowBackdrop(view, it.inScreenSpace()) } else null
    }
    if (provideWindowBackdrop) {
        CompositionLocalProvider(
            LocalDsWindowBackdrop provides windowBackdrop,
            LocalLiquidBackdrop provides cachedLiquidBackdrop,
            content = content
        )
    } else {
        CompositionLocalProvider(
            LocalLiquidBackdrop provides cachedLiquidBackdrop,
            content = content
        )
    }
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

/**
 * Both backdrop styles use frosted card surfaces for readability. Inline cards stay
 * outside their own capture source; separate Popup/Dialog windows can read that source.
 */
@Composable
internal fun dsFrostedCardBackdrop(): Backdrop? {
    if (ThemeManager.glassMaterialStyle == GlassMaterialStyle.SOLID) return null
    val window = LocalDsWindowBackdrop.current
    return if (window != null && window.owner.rootView !== LocalView.current.rootView) window.backdrop
    else LocalLiquidBackdrop.current
}

/**
 * Backdrop for same-window root overlays hosted outside any [dsMaterialSource] subtree.
 * Prefers the screen-space window backdrop so popups launched from inside a cleared
 * [DsClearMaterialBackdrop] subtree still sample the live page backdrop without feedback.
 */
@Composable
internal fun dsOverlayCardBackdrop(): Backdrop? {
    if (ThemeManager.glassMaterialStyle == GlassMaterialStyle.SOLID) return null
    return LocalDsWindowBackdrop.current?.backdrop ?: LocalLiquidBackdrop.current
}

/**
 * Unified material role tiers. Callers declare *what surface they are* instead of
 * branching on [GlassMaterialStyle], for surface tint calculation:
 * - [FLOATING]: top-bar capsules, dock pills, floating buttons, floating search bar.
 * - [EXPANDED]: elevated fallback tint for popovers, expanded cards and pull-down HUD.
 * - [STATIC]: in-page cards and full-screen stages.
 */
enum class DsMaterialTier {
    FLOATING,
    EXPANDED,
    STATIC,
}

@Composable
internal fun dsMaterialHandlesOwnPress(): Boolean =
    LocalLiquidBackdrop.current != null && ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS

@Composable
internal fun dsMaterialUsesGlassControlLift(reducedMotion: Boolean): Boolean =
    !reducedMotion && ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS

@Composable
internal fun dsMaterialUsesFrostedControlLift(reducedMotion: Boolean): Boolean =
    !reducedMotion && ThemeManager.glassMaterialStyle == GlassMaterialStyle.FROSTED

/**
 * Single source of truth for non-backdrop tinted surface colors across all three modes.
 * - [GlassMaterialStyle.SOLID] and [DsMaterialTier.STATIC]: always return [base] unchanged.
 * - [GlassMaterialStyle.FROSTED]: honors user `cardTransparency` with a strict readability floor
 *   (`minDarkAlpha` / `minLightAlpha`) on [DsMaterialTier.EXPANDED].
 * - [GlassMaterialStyle.LIQUID_GLASS]: shares identical tier coverage as FROSTED but uses fixed
 *   optical preset alphas so hidden frosted sliders never leak into liquid-glass rendering.
 */
@Composable
fun dsMaterialSurfaceColor(
    base: Color,
    tier: DsMaterialTier = DsMaterialTier.STATIC,
    isDark: Boolean = isAppInDarkTheme(),
    minDarkAlpha: Float = DsMaterialPreset.expandedFloor.dark,
    minLightAlpha: Float = DsMaterialPreset.expandedFloor.light,
): Color {
    val style = ThemeManager.glassMaterialStyle
    if (style == GlassMaterialStyle.SOLID || tier == DsMaterialTier.STATIC) return base
    val floor = if (isDark) minDarkAlpha else minLightAlpha
    return when (style) {
        GlassMaterialStyle.FROSTED -> {
            val tinted = base.copy(alpha = base.alpha * (1f - ThemeManager.cardTransparency / 100f))
            when (tier) {
                DsMaterialTier.FLOATING -> tinted
                DsMaterialTier.EXPANDED -> tinted.copy(alpha = tinted.alpha.coerceAtLeast(floor))
                DsMaterialTier.STATIC -> base
            }
        }
        GlassMaterialStyle.LIQUID_GLASS -> when (tier) {
            DsMaterialTier.FLOATING -> {
                val preset = DsMaterialPreset.liquidGlassFloatingTint.resolve(isDark)
                base.copy(alpha = (base.alpha * preset).coerceIn(DsMaterialPreset.minSurfaceAlpha, 1f))
            }
            DsMaterialTier.EXPANDED -> base.copy(alpha = floor)
            DsMaterialTier.STATIC -> base
        }
        GlassMaterialStyle.SOLID -> base
    }
}

/** Convenience wrapper for readability-protected expanded cards, popovers, and HUD panels. */
@Composable
fun dsExpandedSurfaceColor(
    base: Color,
    isDark: Boolean = isAppInDarkTheme(),
    minDarkAlpha: Float = DsMaterialPreset.expandedFloor.dark,
    minLightAlpha: Float = DsMaterialPreset.expandedFloor.light,
): Color = dsMaterialSurfaceColor(
    base = base,
    tier = DsMaterialTier.EXPANDED,
    isDark = isDark,
    minDarkAlpha = minDarkAlpha,
    minLightAlpha = minLightAlpha,
)

/**
 * Fallback/tint color for floating capsules & controls (`DsMaterialTier.FLOATING`).
 * Synchronized across both FROSTED and LIQUID_GLASS so neither mode falls back opaque while the
 * other softens; returns [base] unchanged in SOLID mode.
 */
@Composable
fun dsMaterialCardColor(base: Color): Color =
    dsMaterialSurfaceColor(base = base, tier = DsMaterialTier.FLOATING)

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

internal data class DsPrismHairlineAlphas(
    val side: Float,
    val corner: Float,
    val flat: Float,
)

/**
 * Continuous 0.67dp hairline contour `[side, corner, flat, flat, corner, side]`.
 * Dark surfaces retain subtle corner specular lift; light surfaces stay whisper-light and nearly
 * uniform so pure-white floating chrome lifts cleanly via airy diffuse shadow without dark rims.
 */
internal fun dsPrismHairlineAlphas(
    isDark: Boolean,
    tier: DsSurfaceRimTier,
): DsPrismHairlineAlphas {
    val scale = dsSurfaceRimAlphaScale(tier)
    return if (isDark) {
        DsPrismHairlineAlphas(side = 0.10f * scale, corner = 0.16f * scale, flat = 0.10f * scale)
    } else if (tier == DsSurfaceRimTier.FLOATING) {
        DsPrismHairlineAlphas(side = 0.07f, corner = 0.065f, flat = 0.06f)
    } else {
        DsPrismHairlineAlphas(side = 0.09f, corner = 0.085f, flat = 0.08f)
    }
}

internal fun dsPrismHairlineBrush(
    width: Float,
    height: Float,
    tint: Color,
    alphas: DsPrismHairlineAlphas,
): Brush {
    val across = ((minOf(width, height) * 0.5f) / width.coerceAtLeast(1f)).coerceIn(0.08f, 0.40f)
    val q = across * 0.25f
    return Brush.linearGradient(
        0.00f to tint.copy(alpha = alphas.side),
        q to tint.copy(alpha = alphas.corner),
        across to tint.copy(alpha = alphas.flat),
        (1f - across) to tint.copy(alpha = alphas.flat),
        (1f - q) to tint.copy(alpha = alphas.corner),
        1.00f to tint.copy(alpha = alphas.side),
        start = Offset(0f, height * 0.5f),
        end = Offset(width, height * 0.5f),
    )
}

internal fun dsFloatingBevelTopAlpha(isDark: Boolean, tier: DsSurfaceRimTier): Float =
    (if (isDark) 0.18f else 0.44f) * dsSurfaceRimAlphaScale(tier)

/**
 * Sculpted 3D inner bevel for filled capsule buttons:
 * combines a continuous 0.67dp horizontal outer hairline on light fills with a two-band inner
 * specular chamfer + soft volume cushion so buttons read as tactile 3D objects rather than flat strokes.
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
            val bevelStroke = Stroke(width = (0.55.dp * 2f).toPx())
            val cushionStroke = Stroke(width = (1.8.dp * 2f).toPx())
            if (isDarkFill) {
                val rimBrush = Brush.verticalGradient(
                    0.00f to Color.White.copy(alpha = if (isDarkTheme) 0.24f else 0.26f),
                    0.42f to Color.White.copy(alpha = 0.08f),
                    1.00f to Color.White.copy(alpha = 0.06f),
                    startY = 0f,
                    endY = size.height,
                )
                val cushionBrush = Brush.verticalGradient(
                    0.00f to Color.White.copy(alpha = 0.07f),
                    0.40f to Color.Transparent,
                    1.00f to Color.Black.copy(alpha = 0.14f),
                    startY = 0f,
                    endY = size.height,
                )
                onDrawWithContent {
                    drawContent()
                    clipPath(clipOutlinePath) {
                        drawOutline(outline = outline, brush = cushionBrush, style = cushionStroke)
                        drawOutline(outline = outline, brush = rimBrush, style = bevelStroke)
                    }
                }
            } else {
                val outerStroke = Stroke(width = (DS_PRISM_HAIRLINE_WIDTH * 2f).toPx())
                val outerBrush = dsPrismHairlineBrush(
                    width = size.width,
                    height = size.height,
                    tint = if (isDarkTheme) Color.White else Color.Black,
                    alphas = dsPrismHairlineAlphas(isDark = isDarkTheme, tier = DsSurfaceRimTier.TACTILE),
                )
                val insetPx = DS_PRISM_HAIRLINE_WIDTH.toPx()
                val innerSize = androidx.compose.ui.geometry.Size(
                    (size.width - insetPx * 2f).coerceAtLeast(0f),
                    (size.height - insetPx * 2f).coerceAtLeast(0f),
                )
                val innerOutline = if (innerSize.width > 0f && innerSize.height > 0f) {
                    shape.createOutline(innerSize, layoutDirection, this)
                } else null
                val innerClipPath = innerOutline?.let { Path().apply { addOutline(it) } }
                val innerH = innerSize.height.coerceAtLeast(1f)
                val innerBrush = Brush.verticalGradient(
                    0.00f to Color.White.copy(alpha = if (isDarkTheme) 0.20f else 0.48f),
                    0.42f to Color.White.copy(alpha = if (isDarkTheme) 0.06f else 0.12f),
                    1.00f to Color.White.copy(alpha = if (isDarkTheme) 0.05f else 0.14f),
                    startY = 0f,
                    endY = innerH,
                )
                val cushionBrush = Brush.verticalGradient(
                    0.00f to Color.White.copy(alpha = if (isDarkTheme) 0.06f else 0.13f),
                    0.40f to Color.Transparent,
                    1.00f to Color.Black.copy(alpha = if (isDarkTheme) 0.08f else 0.03f),
                    startY = 0f,
                    endY = innerH,
                )
                onDrawWithContent {
                    drawContent()
                    clipPath(clipOutlinePath) {
                        drawOutline(outline = outline, brush = outerBrush, style = outerStroke)
                        if (innerOutline != null && innerClipPath != null) {
                            inset(insetPx) {
                                clipPath(innerClipPath) {
                                    drawOutline(outline = innerOutline, brush = cushionBrush, style = cushionStroke)
                                    drawOutline(outline = innerOutline, brush = innerBrush, style = bevelStroke)
                                }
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
    /** Full-strength outer hairline + 3D inner bevel for floating capsules, bars, and popovers. */
    FLOATING,

    /** Crisp (~72%) dimensional rim for in-page cards, tracks, and filter pills so they separate cleanly on pure-white canvases without competing with floating chrome. */
    TACTILE,
}

internal fun dsSurfaceRimAlphaScale(tier: DsSurfaceRimTier): Float = when (tier) {
    DsSurfaceRimTier.FLOATING -> 1f
    DsSurfaceRimTier.TACTILE -> 0.72f
}

/**
 * Unified dimensional surface rim:
 * 1) Continuous 0.67dp horizontal gradient outer hairline keeping top, bottom, and side contours
 *    crisp and unbroken on light canvases;
 * 2) Two-band inset 3D specular chamfer + soft volume cushion giving cards, buttons, bars, and
 *    popovers subtle sculpted depth rather than a flat pasted stroke.
 */
@Composable
fun Modifier.dsSurfaceInnerRim(
    shape: Shape,
    tier: DsSurfaceRimTier = DsSurfaceRimTier.FLOATING,
    enabled: Boolean = true,
): Modifier {
    if (!enabled) return this
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    if (tier == DsSurfaceRimTier.FLOATING) {
        when (ThemeManager.glassMaterialStyle) {
            GlassMaterialStyle.FROSTED -> return dsFrostedOpticalRim(shape = shape, isDark = isDark)
            GlassMaterialStyle.LIQUID_GLASS -> return dsLiquidOpticalRim(shape = shape, isDark = isDark)
            GlassMaterialStyle.SOLID -> Unit
        }
    }
    val hairlineAlphas = dsPrismHairlineAlphas(isDark = isDark, tier = tier)
    return drawWithCache {
        if (size.width <= 0f || size.height <= 0f) {
            onDrawWithContent { drawContent() }
        } else {
            val outline = shape.createOutline(size, layoutDirection, this)
            val clipOutlinePath = Path().apply { addOutline(outline) }
            val outerStroke = Stroke(width = (DS_PRISM_HAIRLINE_WIDTH * 2f).toPx())
            val outerBrush = dsPrismHairlineBrush(
                width = size.width,
                height = size.height,
                tint = if (isDark) Color.White else Color.Black,
                alphas = hairlineAlphas,
            )
            val insetPx = DS_PRISM_HAIRLINE_WIDTH.toPx()
            val innerSize = androidx.compose.ui.geometry.Size(
                (size.width - insetPx * 2f).coerceAtLeast(0f),
                (size.height - insetPx * 2f).coerceAtLeast(0f),
            )
            val innerOutline = if (innerSize.width > 0f && innerSize.height > 0f) {
                shape.createOutline(innerSize, layoutDirection, this)
            } else null
            val innerClipPath = innerOutline?.let { Path().apply { addOutline(it) } }
            val innerH = innerSize.height.coerceAtLeast(1f)
            val useFloatingBevel = tier == DsSurfaceRimTier.FLOATING
            val chamferStroke = Stroke(width = (0.55.dp * 2f).toPx())
            val topAlpha = dsFloatingBevelTopAlpha(isDark, tier)
            val innerBrush = if (useFloatingBevel) {
                Brush.verticalGradient(
                    0.00f to Color.White.copy(alpha = topAlpha),
                    0.38f to Color.White.copy(alpha = topAlpha * 0.12f),
                    1.00f to Color.White.copy(alpha = topAlpha * 0.20f),
                    startY = 0f,
                    endY = innerH,
                )
            } else null
            onDrawWithContent {
                drawContent()
                clipPath(clipOutlinePath) {
                    drawOutline(outline = outline, brush = outerBrush, style = outerStroke)
                    if (useFloatingBevel && innerBrush != null && innerOutline != null && innerClipPath != null) {
                        inset(insetPx) {
                            clipPath(innerClipPath) {
                                drawOutline(outline = innerOutline, brush = innerBrush, style = chamferStroke)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Call on an overlay outside the captured layout, not on the text or its background source.
 * Honors both [ThemeManager.glassBlurRadius] and [ThemeManager.cardTransparency].
 * - Blur OFF: draws the surface tint and subtle rim highlight.
 * - LIQUID_GLASS + [LayerBackdrop]: renders interactive liquid glass with lens refraction,
 *   5x5 luminance adaptation, single-layer chromatic rim, and pointer-following press glow.
 * - FROSTED: applies optical frosted blur + single-layer chromatic optical rim.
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
    if (material == GlassMaterialStyle.SOLID) {
        return clip(shape)
            .background(base)
            .dsSurfaceInnerRim(
                shape = shape,
                tier = DsSurfaceRimTier.FLOATING,
                enabled = base.alpha > 0.01f,
            )
    }
    val liquidBackdrop = LocalLiquidBackdrop.current
    val isDark = isAppInDarkTheme()
    val rawTintAlpha = dsMaterialCardColor(base).alpha
    val surfaceAlpha = rawTintAlpha.coerceIn(DsMaterialPreset.minSurfaceAlpha, 1f)
    if (liquidBackdrop == null) {
        val baseModifier = clip(shape).background(base.copy(alpha = surfaceAlpha))
        return if (material == GlassMaterialStyle.FROSTED) {
            baseModifier.dsFrostedOpticalRim(shape = shape, isDark = isDark)
        } else {
            baseModifier.dsLiquidOpticalRim(shape = shape, isDark = isDark)
        }
    }
    if (material == GlassMaterialStyle.LIQUID_GLASS) {
        val sampleLayer = if (adaptiveLuminance) rememberGraphicsLayer() else null
        val luminance = if (sampleLayer != null) rememberDsGlassLuminance(sampleLayer, enabled = true) else null
        val interaction = if (observePress) rememberDsGlassInteraction() else null
        val reducedMotion = LocalReducedMotion.current
        val glassModifier = dsDrawInteractiveLiquidGlass(
            isDark = isDark,
            backdrop = liquidBackdrop,
            layer = sampleLayer,
            luminance = { luminance?.value ?: 0.5f },
            shape = shape,
            interaction = interaction,
            reducedMotion = reducedMotion,
            pressedScale = pressedScale,
        )
        return glassModifier.dsLiquidOpticalRim(shape = shape, isDark = isDark)
    }
    return dsFrostedSurface(liquidBackdrop, shape, base, isDark, fallback = Color.Transparent)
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
        val tintAlpha = rawTintAlpha.coerceIn(
            DsMaterialPreset.frostedTintMin.resolve(isDark),
            DsMaterialPreset.frostedTintMax.resolve(isDark),
        )
        dsFrostedSurfaceColor(
            backdropColor = canvasBackground,
            veilTint = base.copy(alpha = tintAlpha),
            isDark = isDark,
        )
    }
    GlassMaterialStyle.LIQUID_GLASS -> {
        val alpha = DsMaterialPreset.liquidGlassFloatingTint.resolve(isDark)
        base.copy(alpha = (base.alpha * alpha).coerceIn(DsMaterialPreset.minSurfaceAlpha, 1f))
    }
}

/**
 * Unified surface treatment for non-floating capsules (such as inset search bars inside cards,
 * dialogs, and scrollable lists) that cannot sample a live [LayerBackdrop] without recursion.
 * All three [GlassMaterialStyle] modes share the exact same [DsSurfaceRimTier.TACTILE] outer rim
 * while varying only their optical fill via [dsInsetMaterialFillColor].
 */
@Composable
internal fun Modifier.dsInsetMaterialSurface(
    shape: Shape,
    base: Color,
    canvasBackground: Color,
): Modifier {
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    val fill = dsInsetMaterialFillColor(base = base, canvasBackground = canvasBackground, isDark = isDark)
    return this
        .clip(shape)
        .background(fill)
        .dsSurfaceInnerRim(shape = shape, tier = DsSurfaceRimTier.TACTILE, enabled = true)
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
    @Suppress("UNUSED_PARAMETER") backdrop: Boolean = true,
    solidFraction: Float = 0f
): Modifier {
    val deepChromaActive = isAppInDarkTheme() && ThemeManager.deepChromaEnabled
    val effectiveBase = if (deepChromaActive) DS_DEEP_CHROMA_BASE_COLOR else base
    val isSolid = ThemeManager.glassMaterialStyle == GlassMaterialStyle.SOLID && !deepChromaActive
    val clampedSolid = (if (isSolid) maxOf(solidFraction, 0.34f) else solidFraction).coerceIn(0f, 0.72f)
    val transparencyRatio = if (ThemeManager.glassMaterialStyle == GlassMaterialStyle.FROSTED) {
        ThemeManager.cardTransparency / 100f
    } else 0f
    val baseAlphaScale = (1f - transparencyRatio * 0.35f).coerceIn(0.76f, 1f)
    val alphaScale = if (deepChromaActive) baseAlphaScale * 0.72f else baseAlphaScale
    // Pure multi-stop ease-out veil in the exact canvas color: mathematically zero color shift
    // or horizontal seam over uniform backgrounds, while smoothly dissolving scrolled content.
    // Solid mode holds true 100% opaque canvas color through clampedSolid so scrolled text never
    // ghosts behind status bars or underneath floating bottom composers.
    val fade = remember(effectiveBase, edge, clampedSolid, alphaScale, isSolid) {
        fun stopAt(t: Float): Float = clampedSolid + (1f - clampedSolid) * t
        val a0 = if (isSolid) 1f else 0.98f * alphaScale
        when (edge) {
            DsEdge.Top -> Brush.verticalGradient(
                0.00f to effectiveBase.copy(alpha = a0),
                clampedSolid to effectiveBase.copy(alpha = a0),
                stopAt(0.15f) to effectiveBase.copy(alpha = 0.94f * alphaScale),
                stopAt(0.32f) to effectiveBase.copy(alpha = 0.82f * alphaScale),
                stopAt(0.48f) to effectiveBase.copy(alpha = 0.64f * alphaScale),
                stopAt(0.64f) to effectiveBase.copy(alpha = 0.42f * alphaScale),
                stopAt(0.78f) to effectiveBase.copy(alpha = 0.22f * alphaScale),
                stopAt(0.90f) to effectiveBase.copy(alpha = 0.07f * alphaScale),
                1.00f to effectiveBase.copy(alpha = 0f),
            )
            DsEdge.Bottom -> Brush.verticalGradient(
                0.00f to effectiveBase.copy(alpha = 0f),
                (1f - stopAt(0.90f)) to effectiveBase.copy(alpha = 0.07f * alphaScale),
                (1f - stopAt(0.78f)) to effectiveBase.copy(alpha = 0.22f * alphaScale),
                (1f - stopAt(0.64f)) to effectiveBase.copy(alpha = 0.42f * alphaScale),
                (1f - stopAt(0.48f)) to effectiveBase.copy(alpha = 0.64f * alphaScale),
                (1f - stopAt(0.32f)) to effectiveBase.copy(alpha = 0.82f * alphaScale),
                (1f - stopAt(0.15f)) to effectiveBase.copy(alpha = 0.94f * alphaScale),
                (1f - clampedSolid) to effectiveBase.copy(alpha = a0),
                1.00f to effectiveBase.copy(alpha = a0),
            )
        }
    }
    return background(fade)
}

/** A single progressive frosted-glass backdrop for a top header. Delegates to [dsEdgeMaterial]. */
@Composable
fun Modifier.dsTopEdgeMaterial(base: Color, backdrop: Boolean = true): Modifier =
    dsEdgeMaterial(base = base, edge = DsEdge.Top, backdrop = backdrop, solidFraction = 0.56f)

/**
 * Whisper-light translucent edge veil for screens whose top/bottom chrome consists entirely of
 * floating glass capsules (e.g. main chat stage).
 * Keeps scrolled messages crisp around the floating capsules while gently protecting status-bar
 * and gesture-bar legibility without full-width blur or an opaque shelf.
 */
@Composable
fun Modifier.dsFloatingChromeEdgeScrim(
    base: Color,
    edge: DsEdge = DsEdge.Top
): Modifier {
    val deepChromaActive = isAppInDarkTheme() && ThemeManager.deepChromaEnabled
    val effectiveBase = if (deepChromaActive) DS_DEEP_CHROMA_BASE_COLOR else base
    val peakAlpha = if (deepChromaActive) 0.42f else 0.56f
    val midAlpha = if (deepChromaActive) 0.16f else 0.24f
    val veil = remember(effectiveBase, edge, peakAlpha, midAlpha) {
        when (edge) {
            DsEdge.Top -> Brush.verticalGradient(
                0f to effectiveBase.copy(alpha = peakAlpha),
                0.48f to effectiveBase.copy(alpha = midAlpha),
                1f to effectiveBase.copy(alpha = 0f)
            )
            DsEdge.Bottom -> Brush.verticalGradient(
                0f to effectiveBase.copy(alpha = 0f),
                0.52f to effectiveBase.copy(alpha = midAlpha),
                1f to effectiveBase.copy(alpha = peakAlpha)
            )
        }
    }
    return background(veil)
}
