package ai.antigem.ui.designsystem

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.runtimeShaderEffect
import com.kyant.backdrop.isRuntimeShaderSupported
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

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
        // Tone down busy backgrounds while preserving the user's transparency range.
        tintColor.alpha * if (isDark) 0.63f else 0.53f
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
    )
}

/**
 * Pure-Kotlin counterpart of [FrostedColorShader] (Miuix GlassMaterials 3564634) + theme veil
 * for non-floating surfaces sitting on a solid/static canvas where live backdrop capture would
 * recurse or blur a uniform color. Keeps inset frosted controls visually unified with floating
 * frosted glass at zero offscreen-layer cost.
 */
internal fun dsMiuixFrostedSurfaceColor(
    backdropColor: Color,
    veilTint: Color,
    isDark: Boolean,
): Color {
    val base = if (backdropColor.alpha < 1f) {
        backdropColor.compositeOver(if (isDark) Color(0xFF121214) else Color(0xFFF2F2F7))
    } else {
        backdropColor
    }
    val baseLuma = 0.30f * base.red + 0.59f * base.green + 0.11f * base.blue
    // Guard pure-white light surfaces so an inset pill never vanishes into a #FFFFFF dialog/card.
    val nearWhiteGuard = !isDark && baseLuma >= 0.96f
    val sample = if (nearWhiteGuard) {
        lerp(base, Color(0xFFE4E7EE), 0.42f)
    } else {
        base
    }
    var r = sample.red.coerceIn(0f, 1f)
    var g = sample.green.coerceIn(0f, 1f)
    var b = sample.blue.coerceIn(0f, 1f)

    if (isDark) {
        r = max(r - 26f / 255f, 0f)
        g = max(g - 26f / 255f, 0f)
        b = max(b - 26f / 255f, 0f)
        val (lr, lg, lb) = miuixChangeLuminance(r, g, b, 86f / 255f)
        r += (lr - r) * 0.4f
        g += (lg - g) * 0.4f
        b += (lb - b) * 0.4f
        val gray = 63f / 255f
        r += (miuixOverlay(r, gray) - r) * 0.6f
        g += (miuixOverlay(g, gray) - g) * 0.6f
        b += (miuixOverlay(b, gray) - b) * 0.6f
    } else {
        r = max(r - 5f / 255f, 0f)
        g = max(g - 5f / 255f, 0f)
        b = max(b - 5f / 255f, 0f)
        r += (miuixSoftLightWhite(r) - r) * 0.6f
        g += (miuixSoftLightWhite(g) - g) * 0.6f
        b += (miuixSoftLightWhite(b) - b) * 0.6f
        val whiteMix = if (nearWhiteGuard) 0.18f else 0.4f
        r += (1f - r) * whiteMix
        g += (1f - g) * whiteMix
        b += (1f - b) * whiteMix
    }

    val frostedBase = Color(
        red = r.coerceIn(0f, 1f),
        green = g.coerceIn(0f, 1f),
        blue = b.coerceIn(0f, 1f),
        alpha = 1f,
    )
    val veilAlpha = (veilTint.alpha * if (isDark) 0.63f else if (nearWhiteGuard) 0.34f else 0.53f).coerceIn(0f, 1f)
    return veilTint.copy(alpha = veilAlpha).compositeOver(frostedBase)
}

private fun miuixChangeLuminance(r: Float, g: Float, b: Float, wanted: Float): Triple<Float, Float, Float> {
    val luma = 0.30f * r + 0.59f * g + 0.11f * b
    val sr = r + wanted - luma
    val sg = g + wanted - luma
    val sb = b + wanted - luma
    val low = min(sr, min(sg, sb))
    val high = max(sr, max(sg, sb))
    var range = 1f
    if (low < 0f && wanted != low) range = min(range, wanted / (wanted - low))
    if (high > 1f && high != wanted) range = min(range, (1f - wanted) / (high - wanted))
    return Triple(
        wanted + (sr - wanted) * range,
        wanted + (sg - wanted) * range,
        wanted + (sb - wanted) * range,
    )
}

private fun miuixOverlay(channel: Float, gray: Float): Float =
    if (channel < 0.5f) 2f * channel * gray else 1f - 2f * (1f - channel) * (1f - gray)

private fun miuixSoftLightWhite(channel: Float): Float =
    if (channel < 0.25f) channel * (channel * (16f * channel - 12f) + 4f) else sqrt(channel)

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
