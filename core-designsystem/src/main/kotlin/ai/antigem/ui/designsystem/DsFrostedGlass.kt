package ai.antigem.ui.designsystem

import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.effects.lens

/** Base canvas color for [ai.antigem.theme.DarkSurfaceStyle.DEEP_CHROMA]. */
val DS_DEEP_CHROMA_BASE_COLOR: Color = Color(0xFF0B0D12)

/**
 * Draws the Deep Chroma ambient dark backdrop: a deep obsidian base with four soft corner
 * radial glows (cobalt, warm amber-coral, emerald, violet) calibrated so text stays high-contrast
 * while frosted and liquid-glass chrome naturally picks up chromatic rim tinting.
 */
/**
 * Size-keyed cache for Deep Chroma ambient radial gradients so full-screen backdrop capture
 * allocates zero [Brush], [List], or [Array] instances during scroll and animation frames.
 */
internal class DsDeepChromaBrushCache {
    private var cachedWidth = -1f
    private var cachedHeight = -1f
    private var brushes: Array<Brush> = emptyArray()

    fun draw(scope: DrawScope) {
        val w = scope.size.width
        val h = scope.size.height
        if (w <= 0f || h <= 0f) return
        if (w != cachedWidth || h != cachedHeight || brushes.isEmpty()) {
            cachedWidth = w
            cachedHeight = h
            val maxDim = maxOf(w, h)
            brushes = arrayOf(
                buildGlowBrush(Offset(w * 0.18f, h * 0.15f), maxDim * 0.56f, Color(0xFF3B82F6).copy(alpha = 0.40f)),
                buildGlowBrush(Offset(w * 0.82f, h * 0.28f), maxDim * 0.52f, Color(0xFFEC7648).copy(alpha = 0.34f)),
                buildGlowBrush(Offset(w * 0.22f, h * 0.76f), maxDim * 0.54f, Color(0xFF10B981).copy(alpha = 0.32f)),
                buildGlowBrush(Offset(w * 0.84f, h * 0.84f), maxDim * 0.54f, Color(0xFFA855F7).copy(alpha = 0.34f)),
            )
        }
        scope.drawRect(DS_DEEP_CHROMA_BASE_COLOR)
        for (brush in brushes) {
            scope.drawRect(brush = brush)
        }
    }

    private fun buildGlowBrush(center: Offset, radius: Float, color: Color): Brush =
        Brush.radialGradient(
            colorStops = arrayOf(
                0.0f to color,
                0.58f to color.copy(alpha = color.alpha * 0.22f),
                1.0f to Color.Transparent,
            ),
            center = center,
            radius = radius.coerceAtLeast(1f),
        )
}

/**
 * Renders the Deep Chroma radial backdrop directly in a cached draw node (zero per-frame
 * Brush allocation), suitable for full-screen canvases and appearance thumbnails.
 */
internal fun Modifier.dsDeepChromaSurfaceBackdrop(): Modifier = drawWithCache {
    if (size.width <= 0f || size.height <= 0f) {
        onDrawBehind {}
    } else {
        val maxDim = maxOf(size.width, size.height)
        val brushes = listOf(
            Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to Color(0xFF3B82F6).copy(alpha = 0.40f),
                    0.58f to Color(0xFF3B82F6).copy(alpha = 0.088f),
                    1.0f to Color.Transparent,
                ),
                center = Offset(size.width * 0.18f, size.height * 0.15f),
                radius = (maxDim * 0.56f).coerceAtLeast(1f),
            ),
            Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to Color(0xFFEC7648).copy(alpha = 0.34f),
                    0.58f to Color(0xFFEC7648).copy(alpha = 0.075f),
                    1.0f to Color.Transparent,
                ),
                center = Offset(size.width * 0.82f, size.height * 0.28f),
                radius = (maxDim * 0.52f).coerceAtLeast(1f),
            ),
            Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to Color(0xFF10B981).copy(alpha = 0.32f),
                    0.58f to Color(0xFF10B981).copy(alpha = 0.070f),
                    1.0f to Color.Transparent,
                ),
                center = Offset(size.width * 0.22f, size.height * 0.76f),
                radius = (maxDim * 0.54f).coerceAtLeast(1f),
            ),
            Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to Color(0xFFA855F7).copy(alpha = 0.34f),
                    0.58f to Color(0xFFA855F7).copy(alpha = 0.075f),
                    1.0f to Color.Transparent,
                ),
                center = Offset(size.width * 0.84f, size.height * 0.84f),
                radius = (maxDim * 0.54f).coerceAtLeast(1f),
            ),
        )
        onDrawBehind {
            drawRect(DS_DEEP_CHROMA_BASE_COLOR)
            for (brush in brushes) {
                drawRect(brush)
            }
        }
    }
}

/**
 * Resolves the screen canvas fill: in light [GlassMaterialStyle.FROSTED] mode, gently steps pure
 * white page backgrounds to `surfaceContainerLow` so translucent white frosted cards float cleanly
 * without relying on dark inner borders; SOLID, LIQUID_GLASS, and dark mode stay unchanged.
 */
@Composable
internal fun dsResolvedScreenCanvasColor(fallbackColor: Color): Color {
    if (isAppInDarkTheme() || ThemeManager.glassMaterialStyle != GlassMaterialStyle.FROSTED) {
        return fallbackColor
    }
    return if (fallbackColor == MaterialTheme.colorScheme.background) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        fallbackColor
    }
}

/**
 * Unified root screen background modifier: renders the Deep Chroma ambient canvas when
 * dark mode + [ai.antigem.theme.DarkSurfaceStyle.DEEP_CHROMA] are active, otherwise paints
 * [fallbackColor] (or its light frosted canvas tone in [GlassMaterialStyle.FROSTED]).
 */
@Composable
fun Modifier.dsScreenCanvasBackground(
    fallbackColor: Color,
    forceDeepChroma: Boolean? = null,
): Modifier {
    val active = forceDeepChroma ?: (isAppInDarkTheme() && ThemeManager.deepChromaEnabled)
    return if (active) {
        this.dsDeepChromaSurfaceBackdrop()
    } else {
        this.background(dsResolvedScreenCanvasColor(fallbackColor))
    }
}

/**
 * Optical parameters for Agclio's frosted glass material:
 * - Current calibrated frosted backdrop tone controls (preserved intact)
 * - Restored early 2-layer 2.5D optical rim: whisper-soft 3-band concentric inner recessed groove
 *   paired with a crisp 1.15dp 45-degree 5-stop dual-specular outer ring.
 */
internal data class DsFrostedOpticalSpec(
    val backdropBrightness: Float,
    val backdropContrast: Float,
    val backdropSaturation: Float,
    val veilAlphaScale: Float,
    val graphiteLiftAlpha: Float,
    val innerSheenTopAlpha: Float,
    val innerSheenBottomAlpha: Float,
    val outerRingWidth: Dp,
    val outerRingStop0: Float,
    val outerRingStop1: Float,
    val outerRingStop2: Float,
    val outerRingStop3: Float,
    val outerRingStop4: Float,
    val innerGrooveOuterWidth: Dp,
    val innerGrooveMidWidth: Dp,
    val innerGrooveInnerWidth: Dp,
    val innerGrooveOuterAlpha: Float,
    val innerGrooveMidAlpha: Float,
    val innerGrooveInnerAlpha: Float,
    val innerGrooveTint: Color,
)

internal fun dsFrostedOpticalSpec(isDark: Boolean): DsFrostedOpticalSpec = if (isDark) {
    DsFrostedOpticalSpec(
        backdropBrightness = 0.04f,
        backdropContrast = 0.92f,
        backdropSaturation = 1.24f,
        veilAlphaScale = 0.84f,
        graphiteLiftAlpha = 0.14f,
        innerSheenTopAlpha = 0.035f,
        innerSheenBottomAlpha = 0.015f,
        outerRingWidth = 1.1.dp,
        outerRingStop0 = 0.46f,
        outerRingStop1 = 0.16f,
        outerRingStop2 = 0.05f,
        outerRingStop3 = 0.14f,
        outerRingStop4 = 0.34f,
        innerGrooveOuterWidth = 0.dp,
        innerGrooveMidWidth = 0.dp,
        innerGrooveInnerWidth = 0.dp,
        innerGrooveOuterAlpha = 0f,
        innerGrooveMidAlpha = 0f,
        innerGrooveInnerAlpha = 0f,
        innerGrooveTint = Color.Transparent,
    )
} else {
    DsFrostedOpticalSpec(
        backdropBrightness = 0.06f,
        backdropContrast = 0.94f,
        backdropSaturation = 1.22f,
        veilAlphaScale = 0.84f,
        graphiteLiftAlpha = 0f,
        innerSheenTopAlpha = 0.045f,
        innerSheenBottomAlpha = 0.020f,
        outerRingWidth = 1.1.dp,
        outerRingStop0 = 0.96f,
        outerRingStop1 = 0.42f,
        outerRingStop2 = 0.14f,
        outerRingStop3 = 0.34f,
        outerRingStop4 = 0.84f,
        innerGrooveOuterWidth = 0.dp,
        innerGrooveMidWidth = 0.dp,
        innerGrooveInnerWidth = 0.dp,
        innerGrooveOuterAlpha = 0f,
        innerGrooveMidAlpha = 0f,
        innerGrooveInnerAlpha = 0f,
        innerGrooveTint = Color.Transparent,
    )
}

/**
 * Optical rim parameters for Agclio's liquid-glass material:
 * - Outer 0.67dp side-weighted dark hairline anchoring the glass silhouette against any backdrop
 * - Inset exponential-decay luminous tail + ColorDodge chromatic pickup
 * - Razor-sharp dual-corner & top/bottom specular catchlight (zero frosted inner groove)
 */
internal data class DsLiquidOpticalRimSpec(
    val outerHairlineWidth: Dp,
    val outerHairlineSideAlpha: Float,
    val outerHairlineCornerAlpha: Float,
    val outerHairlineFlatAlpha: Float,
    val luminousTailWidth: Dp,
    val luminousTailPrimaryAlpha: Float,
    val luminousTailSecondaryAlpha: Float,
    val chromaticRimWidth: Dp,
    val chromaticPrimaryAlpha: Float,
    val chromaticMidAlpha: Float,
    val chromaticSecondaryAlpha: Float,
    val specularRimWidth: Dp,
    val specularPrimaryAlpha: Float,
    val specularShoulderAlpha: Float,
    val specularMidAlpha: Float,
    val specularSecondaryAlpha: Float,
)

internal fun dsLiquidOpticalRimSpec(isDark: Boolean): DsLiquidOpticalRimSpec = if (isDark) {
    DsLiquidOpticalRimSpec(
        outerHairlineWidth = DS_PRISM_HAIRLINE_WIDTH,
        outerHairlineSideAlpha = 0.52f,
        outerHairlineCornerAlpha = 0.18f,
        outerHairlineFlatAlpha = 0.10f,
        luminousTailWidth = 3.2.dp,
        luminousTailPrimaryAlpha = 0.14f,
        luminousTailSecondaryAlpha = 0.09f,
        chromaticRimWidth = 1.25.dp,
        chromaticPrimaryAlpha = 0.42f,
        chromaticMidAlpha = 0.08f,
        chromaticSecondaryAlpha = 0.26f,
        specularRimWidth = 1.0.dp,
        specularPrimaryAlpha = 0.46f,
        specularShoulderAlpha = 0.14f,
        specularMidAlpha = 0.04f,
        specularSecondaryAlpha = 0.28f,
    )
} else {
    DsLiquidOpticalRimSpec(
        outerHairlineWidth = DS_PRISM_HAIRLINE_WIDTH,
        outerHairlineSideAlpha = 0.36f,
        outerHairlineCornerAlpha = 0.18f,
        outerHairlineFlatAlpha = 0.12f,
        luminousTailWidth = 3.2.dp,
        luminousTailPrimaryAlpha = 0.22f,
        luminousTailSecondaryAlpha = 0.14f,
        chromaticRimWidth = 1.25.dp,
        chromaticPrimaryAlpha = 0.85f,
        chromaticMidAlpha = 0.22f,
        chromaticSecondaryAlpha = 0.68f,
        specularRimWidth = 1.0.dp,
        specularPrimaryAlpha = 0.90f,
        specularShoulderAlpha = 0.28f,
        specularMidAlpha = 0.08f,
        specularSecondaryAlpha = 0.64f,
    )
}

/**
 * Resolves the active optical rim spec for frosted/liquid panels and fluid popup transitions.
 */
internal fun dsActivePanelOpticalRimSpec(
    isDark: Boolean,
    style: GlassMaterialStyle = ThemeManager.glassMaterialStyle,
): DsLiquidOpticalRimSpec = if (style == GlassMaterialStyle.LIQUID_GLASS) {
    dsLiquidOpticalRimSpec(isDark)
} else {
    val frosted = dsFrostedOpticalSpec(isDark)
    DsLiquidOpticalRimSpec(
        outerHairlineWidth = 0.dp,
        outerHairlineSideAlpha = 0f,
        outerHairlineCornerAlpha = 0f,
        outerHairlineFlatAlpha = 0f,
        luminousTailWidth = 0.dp,
        luminousTailPrimaryAlpha = 0f,
        luminousTailSecondaryAlpha = 0f,
        chromaticRimWidth = 0.dp,
        chromaticPrimaryAlpha = 0f,
        chromaticMidAlpha = 0f,
        chromaticSecondaryAlpha = 0f,
        specularRimWidth = frosted.outerRingWidth,
        specularPrimaryAlpha = frosted.outerRingStop0,
        specularShoulderAlpha = frosted.outerRingStop1,
        specularMidAlpha = frosted.outerRingStop2,
        specularSecondaryAlpha = frosted.outerRingStop4,
    )
}

private fun dsFrostedTintAlpha(alpha: Float, isDark: Boolean): Float = alpha.coerceIn(
    DsMaterialPreset.frostedTintMin.resolve(isDark),
    DsMaterialPreset.frostedTintMax.resolve(isDark),
)

@Composable
internal fun Modifier.dsFrostedSurface(
    backdrop: Backdrop?,
    shape: Shape,
    base: Color,
    isDark: Boolean,
    rim: Boolean = true,
    fallback: Color = base.copy(alpha = 1f),
): Modifier {
    if (backdrop == null) return this
    val tintAlpha = base.alpha * (1f - ThemeManager.cardTransparency / 100f)
    val blurRadius = ThemeManager.glassBlurRadius.coerceIn(2, 28).dp
    if (ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS) {
        val liquidTint = base.copy(
            alpha = (tintAlpha * if (isDark) 0.58f else 0.70f).coerceIn(
                if (isDark) 0.28f else 0.40f,
                if (isDark) 0.68f else 0.78f,
            ),
        )
        val surface = dsDrawLiquidCardBackdrop(
            backdrop = backdrop,
            shape = shape,
            blurRadius = blurRadius,
            tintColor = liquidTint,
            isDark = isDark,
            fallback = fallback,
        )
        return if (rim) surface.dsLiquidOpticalRim(shape = shape, isDark = isDark) else surface
    }
    val tint = base.copy(alpha = dsFrostedTintAlpha(tintAlpha, isDark))
    val surface = dsDrawFrostedBackdrop(
        backdrop = backdrop,
        shape = shape,
        blurRadius = blurRadius,
        tintColor = tint,
        isDark = isDark,
        fallback = fallback,
    )
    return if (rim) surface.dsFrostedOpticalRim(shape = shape, isDark = isDark) else surface
}

/** Background for a text-heavy floating surface with caller-owned content and shadow. */
@Composable
fun Modifier.dsReadableFloatingBackground(
    shape: Shape,
    base: Color,
    isDark: Boolean = isAppInDarkTheme(),
    rim: Boolean = true,
): Modifier {
    val backdrop = dsFrostedCardBackdrop()
    return if (backdrop != null) {
        dsFrostedSurface(backdrop, shape, base, isDark, rim)
    } else {
        background(base, shape).dsSurfaceInnerRim(shape, DsSurfaceRimTier.FLOATING, enabled = rim)
    }
}

/**
 * Agclio native frosted glass backdrop: applies Gaussian blur + optical color balancing
 * (boosting backdrop saturation while lifting pure-black shadows / preserving clean light mist)
 * before compositing the theme veil and a subtle 45-degree interior volume sheen.
 */
@Composable
internal fun Modifier.dsDrawFrostedBackdrop(
    backdrop: Backdrop,
    shape: Shape,
    blurRadius: Dp,
    tintColor: Color,
    isDark: Boolean,
    fallback: Color = Color.Transparent,
): Modifier {
    val spec = remember(isDark) { dsFrostedOpticalSpec(isDark) }
    val veilAlpha = (tintColor.alpha * spec.veilAlphaScale).coerceIn(0f, 1f)
    val veil = tintColor.copy(alpha = veilAlpha)
    val graphiteLift = remember(spec.graphiteLiftAlpha) {
        if (spec.graphiteLiftAlpha > 0f) Color(0xFF202227).copy(alpha = spec.graphiteLiftAlpha) else null
    }
    val sheenTop = remember(spec.innerSheenTopAlpha) { Color.White.copy(alpha = spec.innerSheenTopAlpha) }
    val sheenBottom = remember(spec.innerSheenBottomAlpha) { Color.White.copy(alpha = spec.innerSheenBottomAlpha) }
    val shapeLambda = remember(shape) { { shape } }
    val effectsLambda = remember(blurRadius, spec) {
        val b = spec.backdropBrightness
        val c = spec.backdropContrast
        val s = spec.backdropSaturation
        val block: com.kyant.backdrop.BackdropEffectScope.() -> Unit = {
            if (size.width >= 1f && size.height >= 1f) {
                // Compress contrast & apply subtle ambient saturation before Gaussian blur so
                // blur() receives an active RenderEffect chain + full radius padding and never
                // streaks edge pixels; cap sigma below Skia's aggressive >48px mipmap shimmer tier.
                colorControls(
                    brightness = b,
                    contrast = c,
                    saturation = s,
                )
                val sigmaPx = (blurRadius.toPx() * 0.72f).coerceIn(1f, 44f)
                blur(sigmaPx)
            }
        }
        block
    }
    val onDrawBehindLambda = remember(fallback) {
        if (fallback.alpha > 0f) {
            val block: DrawScope.() -> Unit = { drawRect(fallback) }
            block
        } else {
            null
        }
    }
    val onDrawBackdropLambda = remember {
        val block: DrawScope.(DrawScope.() -> Unit) -> Unit = { drawBackdrop ->
            if (size.width > 0f && size.height > 0f) drawBackdrop()
        }
        block
    }
    val onDrawSurfaceLambda = remember(veil, graphiteLift, sheenTop, sheenBottom) {
        var cachedSheenW = -1f
        var cachedSheenH = -1f
        var cachedSheenBrush: Brush? = null
        val block: DrawScope.() -> Unit = {
            if (size.width > 0f && size.height > 0f) {
                if (graphiteLift != null) {
                    drawRect(graphiteLift)
                }
                drawRect(veil)
                val sheenBrush = cachedSheenBrush?.takeIf { cachedSheenW == size.width && cachedSheenH == size.height }
                    ?: Brush.linearGradient(
                        0.00f to sheenTop,
                        0.48f to Color.Transparent,
                        1.00f to sheenBottom,
                        start = Offset.Zero,
                        end = Offset(size.width, size.height),
                    ).also {
                        cachedSheenW = size.width
                        cachedSheenH = size.height
                        cachedSheenBrush = it
                    }
                drawRect(sheenBrush)
            }
        }
        block
    }
    return drawBackdrop(
        backdrop = backdrop,
        shape = shapeLambda,
        shadow = null,
        innerShadow = null,
        highlight = null,
        effects = effectsLambda,
        onDrawBehind = onDrawBehindLambda,
        onDrawBackdrop = onDrawBackdropLambda,
        onDrawSurface = onDrawSurfaceLambda,
    )
}

/**
 * Agclio liquid-glass card backdrop: combines high-vibrancy translucent clarity with true GPU
 * edge bevel lens refraction and chromatic dispersion, keeping interior text 100% legible.
 */
@Composable
internal fun Modifier.dsDrawLiquidCardBackdrop(
    backdrop: Backdrop,
    shape: Shape,
    blurRadius: Dp,
    tintColor: Color,
    isDark: Boolean,
    fallback: Color = Color.Transparent,
): Modifier {
    val shapeLambda = remember(shape) { { shape } }
    val supportsLens = shape is androidx.compose.foundation.shape.CornerBasedShape
    val effectsLambda = remember(blurRadius, isDark, supportsLens) {
        val b = if (isDark) 0.06f else 0.03f
        val sat = if (isDark) 1.85f else 1.75f
        val block: com.kyant.backdrop.BackdropEffectScope.() -> Unit = {
            if (size.width >= 1f && size.height >= 1f) {
                colorControls(
                    brightness = b,
                    contrast = 1.0f,
                    saturation = sat,
                )
                val sigmaPx = (blurRadius.toPx() * 0.55f).coerceIn(1f, 32f)
                blur(sigmaPx)
                if (supportsLens && size.minDimension >= 8f) {
                    val maxLens = (size.minDimension * 0.44f).coerceAtLeast(1f)
                    val lensHeightPx = 18.dp.toPx().coerceIn(1f, maxLens)
                    val lensAmountPx = 46.dp.toPx().coerceAtLeast(1f)
                    lens(
                        refractionHeight = lensHeightPx,
                        refractionAmount = lensAmountPx,
                        depthEffect = true,
                        chromaticAberration = true,
                    )
                }
            }
        }
        block
    }
    val onDrawBehindLambda = remember(fallback) {
        if (fallback.alpha > 0f) {
            val block: DrawScope.() -> Unit = { drawRect(fallback) }
            block
        } else {
            null
        }
    }
    val onDrawBackdropLambda = remember {
        val block: DrawScope.(DrawScope.() -> Unit) -> Unit = { drawBackdrop ->
            if (size.width > 0f && size.height > 0f) drawBackdrop()
        }
        block
    }
    val onDrawSurfaceLambda = remember(tintColor) {
        val block: DrawScope.() -> Unit = {
            if (size.width > 0f && size.height > 0f) {
                drawRect(tintColor)
            }
        }
        block
    }
    return drawBackdrop(
        backdrop = backdrop,
        shape = shapeLambda,
        shadow = null,
        innerShadow = null,
        highlight = null,
        effects = effectsLambda,
        onDrawBehind = onDrawBehindLambda,
        onDrawBackdrop = onDrawBackdropLambda,
        onDrawSurface = onDrawSurfaceLambda,
    )
}

/**
 * Restored early 2-layer frosted optical rim:
 * 1) Whisper-soft 3-band concentric inner recessed groove (omitted on solid accent fills);
 * 2) Crisp 1.15dp 45-degree 5-stop dual-specular outer ring.
 */
internal fun Modifier.dsFrostedOpticalRim(
    shape: Shape,
    isDark: Boolean,
    isAccentFill: Boolean = false,
): Modifier {
    val spec = dsFrostedOpticalSpec(isDark)
    return drawWithCache {
        if (size.width <= 0f || size.height <= 0f) {
            onDrawWithContent { drawContent() }
        } else {
            val outline = shape.createOutline(size, layoutDirection, this)
            val clipOutlinePath = Path().apply { addOutline(outline) }
            val diagEnd = Offset(size.width, size.height)

            val hasGroove = !isAccentFill && spec.innerGrooveOuterAlpha > 0.001f
            val grooveOuterStroke = if (hasGroove) Stroke(width = (spec.innerGrooveOuterWidth * 2f).toPx()) else null
            val grooveMidStroke = if (hasGroove) Stroke(width = (spec.innerGrooveMidWidth * 2f).toPx()) else null
            val grooveInnerStroke = if (hasGroove) Stroke(width = (spec.innerGrooveInnerWidth * 2f).toPx()) else null
            val grooveOuterColor = spec.innerGrooveTint.copy(alpha = spec.innerGrooveOuterAlpha)
            val grooveMidColor = spec.innerGrooveTint.copy(alpha = spec.innerGrooveMidAlpha)
            val grooveInnerColor = spec.innerGrooveTint.copy(alpha = spec.innerGrooveInnerAlpha)

            val ringScale = if (isAccentFill) 0.76f else 1f
            val outerStroke = Stroke(width = (spec.outerRingWidth * 2f).toPx())
            val outerBrush = Brush.linearGradient(
                0.00f to Color.White.copy(alpha = (spec.outerRingStop0 * ringScale).coerceIn(0f, 1f)),
                0.26f to Color.White.copy(alpha = (spec.outerRingStop1 * ringScale).coerceIn(0f, 1f)),
                0.50f to Color.White.copy(alpha = (spec.outerRingStop2 * ringScale).coerceIn(0f, 1f)),
                0.76f to Color.White.copy(alpha = (spec.outerRingStop3 * ringScale).coerceIn(0f, 1f)),
                1.00f to Color.White.copy(alpha = (spec.outerRingStop4 * ringScale).coerceIn(0f, 1f)),
                start = Offset.Zero,
                end = diagEnd,
            )
            val outerBlend = if (isDark || isAccentFill) BlendMode.Screen else DrawScope.DefaultBlendMode

            onDrawWithContent {
                drawContent()
                clipPath(clipOutlinePath) {
                    if (hasGroove && grooveOuterStroke != null && grooveMidStroke != null && grooveInnerStroke != null) {
                        drawOutline(outline = outline, color = grooveOuterColor, style = grooveOuterStroke)
                        drawOutline(outline = outline, color = grooveMidColor, style = grooveMidStroke)
                        drawOutline(outline = outline, color = grooveInnerColor, style = grooveInnerStroke)
                    }
                    drawOutline(
                        outline = outline,
                        brush = outerBrush,
                        style = outerStroke,
                        blendMode = outerBlend,
                    )
                }
            }
        }
    }
}

/**
 * Multi-pass crystalline optical rim for liquid-glass surfaces and buttons:
 * 1) Outer 0.67dp side-weighted dark hairline anchoring the edge against any backdrop;
 * 2) Inset exponential-decay luminous tail + ColorDodge chromatic pickup;
 * 3) Crisp dual-corner specular rim highlight.
 */
internal fun Modifier.dsLiquidOpticalRim(
    shape: Shape,
    isDark: Boolean,
    isAccentFill: Boolean = false,
): Modifier {
    val spec = dsLiquidOpticalRimSpec(isDark)
    return drawWithCache {
        if (size.width <= 0f || size.height <= 0f) {
            onDrawWithContent { drawContent() }
        } else {
            val outline = shape.createOutline(size, layoutDirection, this)
            val clipOutlinePath = Path().apply { addOutline(outline) }

            val hairlinePx = spec.outerHairlineWidth.toPx()
            val hairlineStroke = Stroke(width = hairlinePx * 2f)
            val hairlineScale = if (isAccentFill) 0.55f else 1f
            val hairlineBrush = dsPrismHairlineBrush(
                width = size.width,
                height = size.height,
                tint = Color.Black,
                alphas = DsPrismHairlineAlphas(
                    side = spec.outerHairlineSideAlpha * hairlineScale,
                    corner = spec.outerHairlineCornerAlpha * hairlineScale,
                    flat = spec.outerHairlineFlatAlpha * hairlineScale,
                ),
            )

            val innerSize = androidx.compose.ui.geometry.Size(
                (size.width - hairlinePx * 2f).coerceAtLeast(0f),
                (size.height - hairlinePx * 2f).coerceAtLeast(0f),
            )
            val innerOutline = if (innerSize.width > 0f && innerSize.height > 0f) {
                shape.createOutline(innerSize, layoutDirection, this)
            } else {
                outline
            }
            val innerClipPath = Path().apply { addOutline(innerOutline) }
            val innerDiagEnd = Offset(innerSize.width.coerceAtLeast(1f), innerSize.height.coerceAtLeast(1f))

            val gain = if (isAccentFill) 0.72f else 1f
            val tailStroke = Stroke(width = (spec.luminousTailWidth * 2f).toPx())
            val tailBrush = Brush.linearGradient(
                0.00f to Color.White.copy(alpha = (spec.luminousTailPrimaryAlpha * gain).coerceIn(0f, 1f)),
                0.22f to Color.White.copy(alpha = (spec.luminousTailPrimaryAlpha * 0.28f * gain).coerceIn(0f, 1f)),
                0.48f to Color.Transparent,
                0.78f to Color.White.copy(alpha = (spec.luminousTailSecondaryAlpha * 0.28f * gain).coerceIn(0f, 1f)),
                1.00f to Color.White.copy(alpha = (spec.luminousTailSecondaryAlpha * gain).coerceIn(0f, 1f)),
                start = Offset.Zero,
                end = innerDiagEnd,
            )

            val chromaticStroke = Stroke(width = (spec.chromaticRimWidth * 2f).toPx())
            val chromaticBrush = Brush.linearGradient(
                0.00f to Color.White.copy(alpha = (spec.chromaticPrimaryAlpha * gain).coerceIn(0f, 1f)),
                0.48f to Color.White.copy(alpha = (spec.chromaticMidAlpha * gain).coerceIn(0f, 1f)),
                1.00f to Color.White.copy(alpha = (spec.chromaticSecondaryAlpha * gain).coerceIn(0f, 1f)),
                start = Offset.Zero,
                end = innerDiagEnd,
            )

            val specularStroke = Stroke(width = (spec.specularRimWidth * 2f).toPx())
            val specularBrush = Brush.linearGradient(
                0.00f to Color.White.copy(alpha = (spec.specularPrimaryAlpha * gain).coerceIn(0f, 1f)),
                0.28f to Color.White.copy(alpha = (spec.specularShoulderAlpha * gain).coerceIn(0f, 1f)),
                0.52f to Color.White.copy(alpha = (spec.specularMidAlpha * gain).coerceIn(0f, 1f)),
                1.00f to Color.White.copy(alpha = (spec.specularSecondaryAlpha * gain).coerceIn(0f, 1f)),
                start = Offset.Zero,
                end = innerDiagEnd,
            )
            val specularBlend = if (isDark || isAccentFill) BlendMode.Screen else DrawScope.DefaultBlendMode

            onDrawWithContent {
                drawContent()
                clipPath(clipOutlinePath) {
                    if (hairlinePx > 0f) {
                        drawOutline(outline = outline, brush = hairlineBrush, style = hairlineStroke)
                    }
                    inset(hairlinePx) {
                        clipPath(innerClipPath) {
                            drawOutline(
                                outline = innerOutline,
                                brush = tailBrush,
                                style = tailStroke,
                                blendMode = BlendMode.Plus,
                            )
                            if (!isAccentFill) {
                                drawOutline(
                                    outline = innerOutline,
                                    brush = chromaticBrush,
                                    style = chromaticStroke,
                                    blendMode = BlendMode.ColorDodge,
                                )
                            }
                            drawOutline(
                                outline = innerOutline,
                                brush = specularBrush,
                                style = specularStroke,
                                blendMode = specularBlend,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Pure-Kotlin Agclio frosted surface tint for non-floating controls sitting on a solid/static
 * canvas where live backdrop capture would recurse or blur a uniform color. Keeps inset frosted
 * controls visually unified with floating frosted glass at zero offscreen-layer cost.
 */
internal fun dsFrostedSurfaceColor(
    backdropColor: Color,
    veilTint: Color,
    isDark: Boolean,
): Color {
    val base = if (backdropColor.alpha < 1f) {
        backdropColor.compositeOver(if (isDark) Color(0xFF121214) else Color(0xFFF2F2F7))
    } else {
        backdropColor
    }
    val baseLuma = 0.2126f * base.red + 0.7152f * base.green + 0.0722f * base.blue
    // Guard pure-white light surfaces so an inset pill never vanishes into a #FFFFFF dialog/card.
    val nearWhiteGuard = !isDark && baseLuma >= 0.96f
    val frostedBase = if (isDark) {
        lerp(base, Color(0xFF262930), 0.28f)
    } else {
        val sample = if (nearWhiteGuard) lerp(base, Color(0xFFE7EAF0), 0.45f) else base
        lerp(sample, Color(0xFFF7F8FA), if (nearWhiteGuard) 0.22f else 0.42f)
    }
    val veilAlpha = (veilTint.alpha * if (isDark) 0.72f else if (nearWhiteGuard) 0.36f else 0.62f).coerceIn(0f, 1f)
    return veilTint.copy(alpha = veilAlpha).compositeOver(frostedBase.copy(alpha = 1f))
}
