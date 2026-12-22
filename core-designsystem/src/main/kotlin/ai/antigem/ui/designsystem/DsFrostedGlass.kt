package ai.antigem.ui.designsystem

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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

/**
 * Optical tuning parameters for Agclio's 2.5D frosted glass material:
 * - Backdrop tone controls (saturation lift + gentle brightness/contrast balancing)
 * - Outer 45-degree diagonal dual-specular bright ring
 * - Concentric inner soft recessed groove immediately inside the outer bright ring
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
    val outerPrimaryAlpha: Float,
    val outerShoulderAlpha: Float,
    val outerMidAlpha: Float,
    val outerBounceShoulderAlpha: Float,
    val outerSecondaryAlpha: Float,
    val grooveOuterFeatherWidth: Dp,
    val grooveMidWidth: Dp,
    val grooveCoreWidth: Dp,
    val grooveOuterAlpha: Float,
    val grooveMidAlpha: Float,
    val grooveCoreAlpha: Float,
    val lightEdgeGuardAlpha: Float,
)

internal fun dsFrostedOpticalSpec(isDark: Boolean): DsFrostedOpticalSpec = if (isDark) {
    DsFrostedOpticalSpec(
        backdropBrightness = 0.04f,
        backdropContrast = 0.95f,
        backdropSaturation = 1.34f,
        veilAlphaScale = 0.66f,
        graphiteLiftAlpha = 0.22f,
        innerSheenTopAlpha = 0.045f,
        innerSheenBottomAlpha = 0.02f,
        outerRingWidth = 1.15.dp,
        // Restrained OLED 45-degree dual-specular outer ring
        outerPrimaryAlpha = 0.42f,
        outerShoulderAlpha = 0.18f,
        outerMidAlpha = 0.06f,
        outerBounceShoulderAlpha = 0.13f,
        outerSecondaryAlpha = 0.21f,
        // Concentric inner recessed groove directly inside the specular rim
        grooveOuterFeatherWidth = 3.4.dp,
        grooveMidWidth = 2.0.dp,
        grooveCoreWidth = 1.0.dp,
        grooveOuterAlpha = 0.045f,
        grooveMidAlpha = 0.075f,
        grooveCoreAlpha = 0.105f,
        lightEdgeGuardAlpha = 0f,
    )
} else {
    DsFrostedOpticalSpec(
        backdropBrightness = 0.06f,
        backdropContrast = 0.93f,
        backdropSaturation = 1.22f,
        veilAlphaScale = 0.62f,
        graphiteLiftAlpha = 0f,
        innerSheenTopAlpha = 0.12f,
        innerSheenBottomAlpha = 0.05f,
        outerRingWidth = 1.15.dp,
        // Crisp unbroken pure-white outer ring with 45-degree specular emphasis
        outerPrimaryAlpha = 0.94f,
        outerShoulderAlpha = 0.68f,
        outerMidAlpha = 0.46f,
        outerBounceShoulderAlpha = 0.56f,
        outerSecondaryAlpha = 0.72f,
        // Concentric inner soft recessed dark groove inside the outer white ring
        grooveOuterFeatherWidth = 3.8.dp,
        grooveMidWidth = 2.2.dp,
        grooveCoreWidth = 1.1.dp,
        grooveOuterAlpha = 0.024f,
        grooveMidAlpha = 0.038f,
        grooveCoreAlpha = 0.054f,
        lightEdgeGuardAlpha = 0.055f,
    )
}

/**
 * Agclio native 2.5D frosted glass backdrop: applies Gaussian blur + optical color balancing
 * (boosting backdrop saturation while lifting pure-black shadows / preserving clean light mist)
 * before compositing the theme veil and a subtle 45-degree interior volume sheen.
 */
internal fun Modifier.dsDrawFrostedBackdrop(
    backdrop: Backdrop,
    shape: Shape,
    blurRadius: Dp,
    tintColor: Color,
    isDark: Boolean,
): Modifier {
    val spec = dsFrostedOpticalSpec(isDark)
    val veilAlpha = (tintColor.alpha * spec.veilAlphaScale).coerceIn(0f, 1f)
    val veil = tintColor.copy(alpha = veilAlpha)
    val graphiteLift = if (spec.graphiteLiftAlpha > 0f) {
        Color(0xFF202227).copy(alpha = spec.graphiteLiftAlpha)
    } else {
        null
    }
    return drawBackdrop(
        backdrop = backdrop,
        shape = { shape },
        shadow = null,
        innerShadow = null,
        highlight = null,
        effects = {
            if (size.width >= 1f && size.height >= 1f) {
                blur(blurRadius.toPx().coerceAtLeast(0.5f))
                colorControls(
                    brightness = spec.backdropBrightness,
                    contrast = spec.backdropContrast,
                    saturation = spec.backdropSaturation,
                )
            }
        },
        onDrawBackdrop = { drawBackdrop ->
            if (size.width > 0f && size.height > 0f) drawBackdrop()
        },
        onDrawSurface = {
            if (size.width > 0f && size.height > 0f) {
                if (graphiteLift != null) {
                    drawRect(graphiteLift)
                }
                drawRect(veil)
                val sheenBrush = Brush.linearGradient(
                    0.00f to Color.White.copy(alpha = spec.innerSheenTopAlpha),
                    0.48f to Color.Transparent,
                    1.00f to Color.White.copy(alpha = spec.innerSheenBottomAlpha),
                    start = Offset.Zero,
                    end = Offset(size.width, size.height),
                )
                drawRect(sheenBrush)
            }
        },
    )
}

/**
 * 2.5D concentric optical frosted glass rim (zero offscreen layer allocation):
 * 1) Concentric inner soft recessed dark groove tucked immediately inside the outer ring,
 *    built from three feathered inset bands to create physical chamfered glass thickness;
 * 2) Crisp 45-degree diagonal dual-specular bright outer ring (strong top-left primary,
 *    secondary bottom-right bounce, unbroken mid-arc);
 * 3) Whisper-thin light-mode exterior edge guard so pure-white outer rings remain distinct
 *    even on flat #FFFFFF surfaces.
 */
internal fun Modifier.dsFrostedOpticalRim(
    shape: Shape,
    isDark: Boolean,
): Modifier {
    val spec = dsFrostedOpticalSpec(isDark)
    return drawWithCache {
        if (size.width <= 0f || size.height <= 0f) {
            onDrawWithContent { drawContent() }
        } else {
            val outline = shape.createOutline(size, layoutDirection, this)
            val clipOutlinePath = Path().apply { addOutline(outline) }

            val outerRingInsetPx = spec.outerRingWidth.toPx()
            val outerRingStroke = Stroke(width = outerRingInsetPx * 2f)
            val outerRingBrush = Brush.linearGradient(
                0.00f to Color.White.copy(alpha = spec.outerPrimaryAlpha),
                0.25f to Color.White.copy(alpha = spec.outerShoulderAlpha),
                0.50f to Color.White.copy(alpha = spec.outerMidAlpha),
                0.77f to Color.White.copy(alpha = spec.outerBounceShoulderAlpha),
                1.00f to Color.White.copy(alpha = spec.outerSecondaryAlpha),
                start = Offset.Zero,
                end = Offset(size.width, size.height),
            )
            val outerBlendMode = if (isDark) BlendMode.Screen else DrawScope.DefaultBlendMode

            val innerSize = Size(
                (size.width - outerRingInsetPx * 2f).coerceAtLeast(0f),
                (size.height - outerRingInsetPx * 2f).coerceAtLeast(0f),
            )
            val innerOutline = if (innerSize.width > 1f && innerSize.height > 1f) {
                shape.createOutline(innerSize, layoutDirection, this)
            } else {
                null
            }
            val innerClipPath = innerOutline?.let { Path().apply { addOutline(it) } }
            val grooveTint = if (isDark) Color.Black else Color(0xFF10141C)
            val innerEnd = Offset(innerSize.width.coerceAtLeast(1f), innerSize.height.coerceAtLeast(1f))

            fun grooveBrush(baseAlpha: Float): Brush = Brush.linearGradient(
                0.00f to grooveTint.copy(alpha = baseAlpha),
                0.50f to grooveTint.copy(alpha = baseAlpha * 0.84f),
                1.00f to grooveTint.copy(alpha = baseAlpha * 0.68f),
                start = Offset.Zero,
                end = innerEnd,
            )

            val grooveOuterStroke = Stroke(width = (spec.grooveOuterFeatherWidth * 2f).toPx())
            val grooveMidStroke = Stroke(width = (spec.grooveMidWidth * 2f).toPx())
            val grooveCoreStroke = Stroke(width = (spec.grooveCoreWidth * 2f).toPx())
            val grooveOuterBrush = grooveBrush(spec.grooveOuterAlpha)
            val grooveMidBrush = grooveBrush(spec.grooveMidAlpha)
            val grooveCoreBrush = grooveBrush(spec.grooveCoreAlpha)

            val edgeGuardStroke = if (spec.lightEdgeGuardAlpha > 0f) {
                Stroke(width = (0.45.dp * 2f).toPx())
            } else {
                null
            }
            val edgeGuardColor = Color.Black.copy(alpha = spec.lightEdgeGuardAlpha)

            onDrawWithContent {
                drawContent()
                clipPath(clipOutlinePath) {
                    if (innerOutline != null && innerClipPath != null) {
                        inset(outerRingInsetPx) {
                            clipPath(innerClipPath) {
                                drawOutline(
                                    outline = innerOutline,
                                    brush = grooveOuterBrush,
                                    style = grooveOuterStroke,
                                )
                                drawOutline(
                                    outline = innerOutline,
                                    brush = grooveMidBrush,
                                    style = grooveMidStroke,
                                )
                                drawOutline(
                                    outline = innerOutline,
                                    brush = grooveCoreBrush,
                                    style = grooveCoreStroke,
                                )
                            }
                        }
                    }
                    drawOutline(
                        outline = outline,
                        brush = outerRingBrush,
                        style = outerRingStroke,
                        blendMode = outerBlendMode,
                    )
                    if (edgeGuardStroke != null) {
                        drawOutline(
                            outline = outline,
                            color = edgeGuardColor,
                            style = edgeGuardStroke,
                        )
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
