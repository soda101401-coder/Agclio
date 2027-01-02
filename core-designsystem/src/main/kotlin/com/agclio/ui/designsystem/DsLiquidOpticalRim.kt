package com.agclio.ui.designsystem

import android.graphics.RuntimeShader
import android.os.Build
import android.util.LruCache
import androidx.annotation.RequiresApi
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Kyant Backdrop SDF normal highlight AGSL shader (premultiplied white output).
 * Computes `pow(abs(dot(gradSdRoundedRect, normal45)), falloff)` directly along the
 * rounded-rect/squircle perimeter so top-left and bottom-right corners peak while opposite
 * corners decay cleanly to zero, with zero offscreen GraphicsLayer re-records.
 */
private const val KyantSdfNormalHighlightShader = """
uniform float2 uHalfSize;
uniform float4 uCornerRadii;
uniform float2 uNormal;
uniform float uFalloff;
uniform float uAlpha;

float radiusAt(float2 centeredCoord, float4 radii) {
    if (centeredCoord.x >= 0.0) {
        if (centeredCoord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (centeredCoord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}

half4 main(float2 coord) {
    float2 centeredCoord = coord - uHalfSize;
    float radius = radiusAt(centeredCoord, uCornerRadii);
    float gradRadius = min(radius * 1.5, min(uHalfSize.x, uHalfSize.y));
    float2 grad = gradSdRoundedRect(centeredCoord, uHalfSize, gradRadius);
    float d = dot(grad, uNormal);
    float intensity = pow(abs(d), uFalloff);
    float a = clamp(uAlpha * intensity, 0.0, 1.0);
    return half4(a, a, a, a);
}
"""

private val LIQUID_HIGHLIGHT_NORMAL_X: Float = cos(45.0 * PI / 180.0).toFloat()
private val LIQUID_HIGHLIGHT_NORMAL_Y: Float = sin(45.0 * PI / 180.0).toFloat()

private fun extractCornerRadiiPx(
    shape: Shape,
    size: Size,
    layoutDirection: LayoutDirection,
    density: Density,
): FloatArray {
    val maxRadius = size.minDimension * 0.5f
    val cornerShape = shape as? CornerBasedShape ?: return FloatArray(4) { maxRadius }
    val isLtr = layoutDirection == LayoutDirection.Ltr
    val topLeft = (if (isLtr) cornerShape.topStart else cornerShape.topEnd).toPx(size, density)
    val topRight = (if (isLtr) cornerShape.topEnd else cornerShape.topStart).toPx(size, density)
    val bottomRight = (if (isLtr) cornerShape.bottomEnd else cornerShape.bottomStart).toPx(size, density)
    val bottomLeft = (if (isLtr) cornerShape.bottomStart else cornerShape.bottomEnd).toPx(size, density)
    return floatArrayOf(
        topLeft.coerceIn(0f, maxRadius),
        topRight.coerceIn(0f, maxRadius),
        bottomRight.coerceIn(0f, maxRadius),
        bottomLeft.coerceIn(0f, maxRadius),
    )
}

private data class SdfNormalBrushKey(
    val widthPx: Int,
    val heightPx: Int,
    val r0: Int,
    val r1: Int,
    val r2: Int,
    val r3: Int,
    val alphaBits: Int,
    val falloffBits: Int,
)

private val sdfNormalBrushCache = LruCache<SdfNormalBrushKey, Brush>(48)

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun createSdfNormalBrush(
    size: Size,
    radii: FloatArray,
    alpha: Float,
    falloff: Float,
): Brush {
    val clampedAlpha = alpha.coerceIn(0f, 1f)
    val key = SdfNormalBrushKey(
        widthPx = size.width.toInt(),
        heightPx = size.height.toInt(),
        r0 = radii[0].toInt(),
        r1 = radii[1].toInt(),
        r2 = radii[2].toInt(),
        r3 = radii[3].toInt(),
        alphaBits = clampedAlpha.toRawBits(),
        falloffBits = falloff.toRawBits(),
    )
    sdfNormalBrushCache.get(key)?.let { return it }
    val shader = RuntimeShader(KyantSdfNormalHighlightShader).apply {
        setFloatUniform("uHalfSize", size.width * 0.5f, size.height * 0.5f)
        setFloatUniform("uCornerRadii", radii[0], radii[1], radii[2], radii[3])
        setFloatUniform("uNormal", LIQUID_HIGHLIGHT_NORMAL_X, LIQUID_HIGHLIGHT_NORMAL_Y)
        setFloatUniform("uFalloff", falloff)
        setFloatUniform("uAlpha", clampedAlpha)
    }
    return ShaderBrush(shader).also { sdfNormalBrushCache.put(key, it) }
}

/**
 * Crystalline optical rim for [com.agclio.theme.GlassMaterialStyle.LIQUID_GLASS] surfaces and controls:
 * - Zero dark outer hairline (eliminates heavy black brackets around liquid glass chrome);
 * - On Android 13+: cached Kyant SDF normal highlight shader driving soft luminous tail (`Plus`),
 *   `ColorDodge` chromatic pickup, and crisp normal-aligned specular rim with zero per-frame layers;
 * - Below Android 13: graceful fallback to clean 45° diagonal multi-pass optical gradient.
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
            val gain = if (isAccentFill) 0.72f else 1f

            val drawTail = spec.luminousTailWidth.value > 0f
            val drawChromatic = !isAccentFill && spec.chromaticRimWidth.value > 0f
            val drawSpecular = spec.specularRimWidth.value > 0f

            val tailStroke = if (drawTail) Stroke(width = (spec.luminousTailWidth * 2f).toPx()) else null
            val chromaticStroke = if (drawChromatic) Stroke(width = (spec.chromaticRimWidth * 2f).toPx()) else null
            val specularStroke = if (drawSpecular) Stroke(width = (spec.specularRimWidth * 2f).toPx()) else null

            val tailBrush: Brush?
            val chromaticBrush: Brush?
            val specularBrush: Brush?

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val radii = if (drawTail || drawChromatic || drawSpecular) {
                    extractCornerRadiiPx(shape, size, layoutDirection, this)
                } else {
                    null
                }
                tailBrush = if (drawTail && radii != null) {
                    createSdfNormalBrush(
                        size = size,
                        radii = radii,
                        alpha = spec.luminousTailPrimaryAlpha * gain,
                        falloff = 1.25f,
                    )
                } else {
                    null
                }
                chromaticBrush = if (drawChromatic && radii != null) {
                    createSdfNormalBrush(
                        size = size,
                        radii = radii,
                        alpha = spec.chromaticPrimaryAlpha * gain,
                        falloff = 1.0f,
                    )
                } else {
                    null
                }
                specularBrush = if (drawSpecular && radii != null) {
                    createSdfNormalBrush(
                        size = size,
                        radii = radii,
                        alpha = spec.specularPrimaryAlpha * gain,
                        falloff = 1.0f,
                    )
                } else {
                    null
                }
            } else {
                val diagEnd = Offset(size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f))
                tailBrush = if (drawTail) {
                    Brush.linearGradient(
                        0.00f to Color.White.copy(alpha = (spec.luminousTailPrimaryAlpha * gain).coerceIn(0f, 1f)),
                        0.22f to Color.White.copy(alpha = (spec.luminousTailPrimaryAlpha * 0.28f * gain).coerceIn(0f, 1f)),
                        0.48f to Color.Transparent,
                        0.78f to Color.White.copy(alpha = (spec.luminousTailSecondaryAlpha * 0.28f * gain).coerceIn(0f, 1f)),
                        1.00f to Color.White.copy(alpha = (spec.luminousTailSecondaryAlpha * gain).coerceIn(0f, 1f)),
                        start = Offset.Zero,
                        end = diagEnd,
                    )
                } else {
                    null
                }
                chromaticBrush = if (drawChromatic) {
                    Brush.linearGradient(
                        0.00f to Color.White.copy(alpha = (spec.chromaticPrimaryAlpha * gain).coerceIn(0f, 1f)),
                        0.48f to Color.White.copy(alpha = (spec.chromaticMidAlpha * gain).coerceIn(0f, 1f)),
                        1.00f to Color.White.copy(alpha = (spec.chromaticSecondaryAlpha * gain).coerceIn(0f, 1f)),
                        start = Offset.Zero,
                        end = diagEnd,
                    )
                } else {
                    null
                }
                specularBrush = if (drawSpecular) {
                    Brush.linearGradient(
                        0.00f to Color.White.copy(alpha = (spec.specularPrimaryAlpha * gain).coerceIn(0f, 1f)),
                        0.28f to Color.White.copy(alpha = (spec.specularShoulderAlpha * gain).coerceIn(0f, 1f)),
                        0.52f to Color.White.copy(alpha = (spec.specularMidAlpha * gain).coerceIn(0f, 1f)),
                        1.00f to Color.White.copy(alpha = (spec.specularSecondaryAlpha * gain).coerceIn(0f, 1f)),
                        start = Offset.Zero,
                        end = diagEnd,
                    )
                } else {
                    null
                }
            }

            val specularBlend = if (isDark || isAccentFill) BlendMode.Screen else DrawScope.DefaultBlendMode

            onDrawWithContent {
                drawContent()
                clipPath(clipOutlinePath) {
                    if (tailBrush != null && tailStroke != null) {
                        drawOutline(
                            outline = outline,
                            brush = tailBrush,
                            style = tailStroke,
                            blendMode = BlendMode.Plus,
                        )
                    }
                    if (chromaticBrush != null && chromaticStroke != null) {
                        drawOutline(
                            outline = outline,
                            brush = chromaticBrush,
                            style = chromaticStroke,
                            blendMode = BlendMode.ColorDodge,
                        )
                    }
                    if (specularBrush != null && specularStroke != null) {
                        drawOutline(
                            outline = outline,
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
