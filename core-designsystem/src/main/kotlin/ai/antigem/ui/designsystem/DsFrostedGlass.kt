package ai.antigem.ui.designsystem

import androidx.compose.ui.Modifier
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.runtimeShaderEffect
import com.kyant.backdrop.isRuntimeShaderSupported

/** Draws the blurred backdrop, then mixes the glass colors before adding the theme veil. */
internal fun Modifier.dsDrawFrostedBackdrop(
    backdrop: Backdrop,
    shape: Shape,
    blurRadius: Dp,
    tintColor: Color,
    isDark: Boolean,
): Modifier {
    val layeredColorSupported = isRuntimeShaderSupported()
    val veilAlpha = if (layeredColorSupported) {
        tintColor.alpha * if (isDark) 0.55f else 0.45f
    } else {
        tintColor.alpha
    }
    val veil = tintColor.copy(alpha = veilAlpha)
    return drawBackdrop(
        backdrop = backdrop,
        shape = { shape },
        shadow = null,
        innerShadow = null,
        highlight = null,
        effects = {
            if (size.width >= 1f && size.height >= 1f) {
                blur(blurRadius.toPx().coerceAtLeast(0.5f))
                if (layeredColorSupported) {
                    runtimeShaderEffect("AgclioFrostedColors", FrostedColorShader, "backdrop") {
                        setFloatUniform("dark", if (isDark) 1f else 0f)
                    }
                }
            }
        },
        onDrawBackdrop = { drawBackdrop ->
            if (size.width > 0f && size.height > 0f) drawBackdrop()
        },
        onDrawSurface = {
            if (size.width > 0f && size.height > 0f) drawRect(veil)
        },
    ).dsFrostedRim(shape, isDark)
}

/** A thin specular edge and a wider reverse light, clipped to the existing component shape. */
private fun Modifier.dsFrostedRim(shape: Shape, isDark: Boolean): Modifier = drawWithCache {
    if (size.width <= 0f || size.height <= 0f) {
        return@drawWithCache onDrawWithContent { drawContent() }
    }
    val outline = shape.createOutline(size, layoutDirection, this)
    val clip = Path().apply { addOutline(outline) }
    val start = Offset.Zero
    val end = Offset(size.width, size.height)
    val key = Brush.linearGradient(
        0f to Color.White.copy(alpha = if (isDark) 0.42f else 0.52f),
        0.55f to Color.Transparent,
        1f to Color.Transparent,
        start = start,
        end = end,
    )
    val fill = Brush.linearGradient(
        0f to Color.White.copy(alpha = if (isDark) 0.18f else 0.26f),
        0.45f to Color.Transparent,
        1f to Color.Transparent,
        start = Offset(end.x, 0f),
        end = Offset(0f, end.y),
    )
    val keyStroke = Stroke(width = 0.8.dp.toPx() * 2)
    val fillStroke = Stroke(width = 1.2.dp.toPx() * 2)
    onDrawWithContent {
        drawContent()
        clipPath(clip) {
            drawOutline(outline, fill, style = fillStroke, blendMode = BlendMode.Screen)
            drawOutline(outline, key, style = keyStroke, blendMode = BlendMode.Screen)
        }
    }
}

// Neutral-color layers follow the floating-bar presets in Miuix GlassMaterials (3564634).
// Only the five blend operations needed by those presets run on the blurred backdrop.
private const val FrostedColorShader = """
    uniform shader backdrop;
    uniform float dark;
    const float3 lumaWeights = float3(0.30, 0.59, 0.11);

    float3 changeLuminance(float3 rgb, float wanted) {
        float3 shifted = rgb + wanted - dot(rgb, lumaWeights);
        float low = min(shifted.r, min(shifted.g, shifted.b));
        float high = max(shifted.r, max(shifted.g, shifted.b));
        float range = 1.0;
        if (low < 0.0) range = min(range, wanted / (wanted - low));
        if (high > 1.0) range = min(range, (1.0 - wanted) / (high - wanted));
        return wanted + (shifted - wanted) * range;
    }

    half4 main(float2 position) {
        half4 pixel = backdrop.eval(position);
        float alpha = float(pixel.a);
        if (alpha <= 0.0) return pixel;
        float3 rgb = clamp(float3(pixel.rgb) / alpha, 0.0, 1.0);

        if (dark > 0.5) {
            rgb = max(rgb - 26.0 / 255.0, 0.0);
            rgb = mix(rgb, changeLuminance(rgb, 86.0 / 255.0), 0.4);
            float gray = 63.0 / 255.0;
            float3 overlay = mix(2.0 * rgb * gray,
                1.0 - 2.0 * (1.0 - rgb) * (1.0 - gray),
                step(float3(0.5), rgb));
            rgb = mix(rgb, overlay, 0.6);
        } else {
            rgb = max(rgb - 5.0 / 255.0, 0.0);
            float3 soft = mix(rgb * (rgb * (16.0 * rgb - 12.0) + 4.0),
                sqrt(rgb), step(float3(0.25), rgb));
            rgb = mix(rgb, soft, 0.6);
            rgb = mix(rgb, float3(1.0), 0.4);
        }
        return half4(half3(clamp(rgb, 0.0, 1.0) * alpha), pixel.a);
    }
"""
