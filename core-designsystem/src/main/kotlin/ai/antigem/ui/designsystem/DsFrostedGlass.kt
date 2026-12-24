package ai.antigem.ui.designsystem

import ai.antigem.theme.GlassMaterialStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls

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

internal fun DrawScope.drawDsDeepChromaBackdrop() {
    DsDeepChromaBrushCache().draw(this)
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
 * Unified root screen background modifier: renders the Deep Chroma ambient canvas when
 * dark mode + [ai.antigem.theme.DarkSurfaceStyle.DEEP_CHROMA] are active, otherwise paints
 * [fallbackColor].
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
        this.background(fallbackColor)
    }
}

/**
 * Single-layer chromatic optical rim parameters for Agclio's frosted glass material:
 * - Backdrop tone controls (saturation lift + gentle brightness/contrast balancing)
 * - ColorDodge chromatic pass picking up underlying backdrop hues along the 45-degree edge
 * - Crisp, restrained 45-degree dual-specular highlight arc (zero inner dark groove double-layer)
 */
internal data class DsFrostedOpticalSpec(
    val backdropBrightness: Float,
    val backdropContrast: Float,
    val backdropSaturation: Float,
    val veilAlphaScale: Float,
    val graphiteLiftAlpha: Float,
    val innerSheenTopAlpha: Float,
    val innerSheenBottomAlpha: Float,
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

internal fun dsFrostedOpticalSpec(isDark: Boolean): DsFrostedOpticalSpec = if (isDark) {
    DsFrostedOpticalSpec(
        backdropBrightness = 0.03f,
        backdropContrast = 0.88f,
        backdropSaturation = 1.10f,
        veilAlphaScale = 0.90f,
        graphiteLiftAlpha = 0.16f,
        innerSheenTopAlpha = 0.04f,
        innerSheenBottomAlpha = 0.018f,
        // Frosted mode uses tonal layering separation rather than liquid-glass chromatic/specular glare
        chromaticRimWidth = 0.dp,
        chromaticPrimaryAlpha = 0f,
        chromaticMidAlpha = 0f,
        chromaticSecondaryAlpha = 0f,
        // Subtle uniform tonal edge contour for frosted depth hierarchy
        specularRimWidth = 0.85.dp,
        specularPrimaryAlpha = 0.14f,
        specularShoulderAlpha = 0.10f,
        specularMidAlpha = 0.07f,
        specularSecondaryAlpha = 0.10f,
    )
} else {
    DsFrostedOpticalSpec(
        backdropBrightness = 0.08f,
        backdropContrast = 0.90f,
        backdropSaturation = 1.08f,
        veilAlphaScale = 0.96f,
        graphiteLiftAlpha = 0f,
        innerSheenTopAlpha = 0.06f,
        innerSheenBottomAlpha = 0.025f,
        // Frosted mode uses tonal layering separation rather than liquid-glass chromatic/specular glare
        chromaticRimWidth = 0.dp,
        chromaticPrimaryAlpha = 0f,
        chromaticMidAlpha = 0f,
        chromaticSecondaryAlpha = 0f,
        // Clean understated tonal contour for frosted depth hierarchy
        specularRimWidth = 0.8.dp,
        specularPrimaryAlpha = 0.10f,
        specularShoulderAlpha = 0.07f,
        specularMidAlpha = 0.055f,
        specularSecondaryAlpha = 0.075f,
    )
}

/**
 * Single-layer chromatic optical rim parameters for Agclio's liquid-glass material,
 * replacing the stacked two-layer [dsSurfaceInnerRim] stroke so lens refraction stays pure.
 */
internal data class DsLiquidOpticalRimSpec(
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
        chromaticRimWidth = 1.1.dp,
        chromaticPrimaryAlpha = 0.34f,
        chromaticMidAlpha = 0.08f,
        chromaticSecondaryAlpha = 0.20f,
        specularRimWidth = 0.9.dp,
        specularPrimaryAlpha = 0.24f,
        specularShoulderAlpha = 0.07f,
        specularMidAlpha = 0.025f,
        specularSecondaryAlpha = 0.12f,
    )
} else {
    DsLiquidOpticalRimSpec(
        chromaticRimWidth = 1.2.dp,
        chromaticPrimaryAlpha = 0.85f,
        chromaticMidAlpha = 0.28f,
        chromaticSecondaryAlpha = 0.68f,
        specularRimWidth = 0.9.dp,
        specularPrimaryAlpha = 0.78f,
        specularShoulderAlpha = 0.16f,
        specularMidAlpha = 0.06f,
        specularSecondaryAlpha = 0.52f,
    )
}

/**
 * Resolves the active optical rim spec for frosted panels and fluid popup transitions:
 * in [GlassMaterialStyle.LIQUID_GLASS], panels keep their frosted backdrop for legibility
 * while adopting the exact same liquid-glass optical rim as glass buttons.
 */
internal fun dsActivePanelOpticalRimSpec(
    isDark: Boolean,
    style: GlassMaterialStyle = ThemeManager.glassMaterialStyle,
): DsLiquidOpticalRimSpec = if (style == GlassMaterialStyle.LIQUID_GLASS) {
    dsLiquidOpticalRimSpec(isDark)
} else {
    val frosted = dsFrostedOpticalSpec(isDark)
    DsLiquidOpticalRimSpec(
        chromaticRimWidth = frosted.chromaticRimWidth,
        chromaticPrimaryAlpha = frosted.chromaticPrimaryAlpha,
        chromaticMidAlpha = frosted.chromaticMidAlpha,
        chromaticSecondaryAlpha = frosted.chromaticSecondaryAlpha,
        specularRimWidth = frosted.specularRimWidth,
        specularPrimaryAlpha = frosted.specularPrimaryAlpha,
        specularShoulderAlpha = frosted.specularShoulderAlpha,
        specularMidAlpha = frosted.specularMidAlpha,
        specularSecondaryAlpha = frosted.specularSecondaryAlpha,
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
    val tint = base.copy(alpha = dsFrostedTintAlpha(tintAlpha, isDark))
    val surface = dsDrawFrostedBackdrop(
        backdrop = backdrop,
        shape = shape,
        blurRadius = ThemeManager.glassBlurRadius.coerceIn(2, 28).dp,
        tintColor = tint,
        isDark = isDark,
        fallback = fallback,
    )
    if (!rim) return surface
    return if (ThemeManager.glassMaterialStyle == GlassMaterialStyle.LIQUID_GLASS) {
        surface.dsLiquidOpticalRim(shape = shape, isDark = isDark)
    } else {
        surface.dsFrostedOpticalRim(shape = shape, isDark = isDark)
    }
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
 * Single-layer chromatic optical rim shared by [dsFrostedOpticalRim] and [dsLiquidOpticalRim]
 * (zero offscreen layer allocation):
 * 1) 45-degree [BlendMode.ColorDodge] pass that illuminates the underlying blurred backdrop's
 *    own hue along the perimeter (blue over blue, warm amber over warm, restrained smoke on black);
 * 2) Clean 45-degree dual-specular white highlight arc directly on the same contour, with zero
 *    secondary inner dark ring.
 */
private fun Modifier.dsSingleLayerChromaticRim(
    shape: Shape,
    chromaticRimWidth: Dp,
    chromaticPrimaryAlpha: Float,
    chromaticMidAlpha: Float,
    chromaticSecondaryAlpha: Float,
    specularRimWidth: Dp,
    specularPrimaryAlpha: Float,
    specularShoulderAlpha: Float,
    specularMidAlpha: Float,
    specularSecondaryAlpha: Float,
    specularTint: Color = Color.White,
): Modifier = drawWithCache {
    if (size.width <= 0f || size.height <= 0f) {
        onDrawWithContent { drawContent() }
    } else {
        val outline = shape.createOutline(size, layoutDirection, this)
        val clipOutlinePath = Path().apply { addOutline(outline) }
        val diagEnd = Offset(size.width, size.height)

        val drawChromatic = chromaticRimWidth > 0.dp &&
            (chromaticPrimaryAlpha > 0f || chromaticMidAlpha > 0f || chromaticSecondaryAlpha > 0f)
        val chromaticStroke = if (drawChromatic) Stroke(width = (chromaticRimWidth * 2f).toPx()) else null
        val chromaticBrush = if (drawChromatic) {
            Brush.linearGradient(
                0.00f to Color.White.copy(alpha = chromaticPrimaryAlpha),
                0.48f to Color.White.copy(alpha = chromaticMidAlpha),
                1.00f to Color.White.copy(alpha = chromaticSecondaryAlpha),
                start = Offset.Zero,
                end = diagEnd,
            )
        } else null

        val specularStroke = Stroke(width = (specularRimWidth * 2f).toPx())
        val specularBrush = Brush.linearGradient(
            0.00f to specularTint.copy(alpha = specularPrimaryAlpha),
            0.30f to specularTint.copy(alpha = specularShoulderAlpha),
            0.54f to specularTint.copy(alpha = specularMidAlpha),
            1.00f to specularTint.copy(alpha = specularSecondaryAlpha),
            start = Offset.Zero,
            end = diagEnd,
        )

        onDrawWithContent {
            drawContent()
            clipPath(clipOutlinePath) {
                if (chromaticBrush != null && chromaticStroke != null) {
                    drawOutline(
                        outline = outline,
                        brush = chromaticBrush,
                        style = chromaticStroke,
                        blendMode = BlendMode.ColorDodge,
                    )
                }
                drawOutline(
                    outline = outline,
                    brush = specularBrush,
                    style = specularStroke,
                    blendMode = DrawScope.DefaultBlendMode,
                )
            }
        }
    }
}

/** Tonal layering contour for frosted surfaces (without liquid-glass chromatic/specular glare). */
internal fun Modifier.dsFrostedOpticalRim(
    shape: Shape,
    isDark: Boolean,
): Modifier {
    val spec = dsFrostedOpticalSpec(isDark)
    return dsSingleLayerChromaticRim(
        shape = shape,
        chromaticRimWidth = spec.chromaticRimWidth,
        chromaticPrimaryAlpha = spec.chromaticPrimaryAlpha,
        chromaticMidAlpha = spec.chromaticMidAlpha,
        chromaticSecondaryAlpha = spec.chromaticSecondaryAlpha,
        specularRimWidth = spec.specularRimWidth,
        specularPrimaryAlpha = spec.specularPrimaryAlpha,
        specularShoulderAlpha = spec.specularShoulderAlpha,
        specularMidAlpha = spec.specularMidAlpha,
        specularSecondaryAlpha = spec.specularSecondaryAlpha,
        specularTint = if (isDark) Color.White else Color.Black,
    )
}

/** Single-layer chromatic optical rim for liquid-glass surfaces. */
internal fun Modifier.dsLiquidOpticalRim(
    shape: Shape,
    isDark: Boolean,
): Modifier {
    val spec = dsLiquidOpticalRimSpec(isDark)
    return dsSingleLayerChromaticRim(
        shape = shape,
        chromaticRimWidth = spec.chromaticRimWidth,
        chromaticPrimaryAlpha = spec.chromaticPrimaryAlpha,
        chromaticMidAlpha = spec.chromaticMidAlpha,
        chromaticSecondaryAlpha = spec.chromaticSecondaryAlpha,
        specularRimWidth = spec.specularRimWidth,
        specularPrimaryAlpha = spec.specularPrimaryAlpha,
        specularShoulderAlpha = spec.specularShoulderAlpha,
        specularMidAlpha = spec.specularMidAlpha,
        specularSecondaryAlpha = spec.specularSecondaryAlpha,
    )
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
