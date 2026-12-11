package ai.antigem.ui.designsystem

import android.graphics.Paint
import android.graphics.RuntimeShader
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion

/**
 * Decorative top-edge lighting. Both the viewport and its floating header consume the same phase.
 * Motion stops in reading mode, when hidden, or when reduced motion is requested.
 */
@Composable
fun rememberDsAmbientGlow(animate: Boolean, running: Boolean): DsAmbientGlow {
    val reduced = AntiGemDesign.reducedMotion
    val phase = remember { Animatable(0.5f) }
    LaunchedEffect(animate, reduced) {
        if (reduced) {
            phase.snapTo(0.5f)
        } else if (animate) {
            var target = if (phase.value >= 1f) 0f else 1f
            while (true) {
                phase.animateTo(target, tween(AppMotion.Durations.TOP_AMBIENT_GLOW_CYCLE / 2, easing = FastOutSlowInEasing))
                target = 1f - target
            }
        }
    }
    val intensity = animateFloatAsState(
        targetValue = if (running) 1.12f else 1f,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.SLOW, reduced),
        label = "ambient_glow_intensity"
    )
    return remember { DsAmbientGlow(phase.asState(), intensity) }
}

class DsAmbientGlow internal constructor(
    private val phase: State<Float>,
    private val intensity: State<Float>
) {
    private val shader = RuntimeShader(AMBIENT_SHADER)
    private val paint = Paint().apply { shader = this@DsAmbientGlow.shader; isDither = true }

    fun draw(
        scope: DrawScope,
        glowColor: Color,
        lumaGain: Float,
        isDarkTheme: Boolean,
        cx: Float,
        glowHeightPx: Float,
        fadeHeaderEdge: Boolean = false
    ) = with(scope) {
        if (size.width <= 0f || size.height <= 0f || glowHeightPx <= 0f) return@with
        shader.setFloatUniform("extent", size.width, glowHeightPx)
        shader.setFloatUniform("centerX", cx)
        shader.setFloatUniform("phase", phase.value)
        shader.setFloatUniform("peak", (if (isDarkTheme) 0.28f * lumaGain else 0.15f) * intensity.value)
        shader.setFloatUniform("headerHeight", if (fadeHeaderEdge) size.height else 0f)
        shader.setColorUniform("brand", glowColor.toArgb())
        drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, paint)
        }
    }
}

private const val AMBIENT_SHADER = """
    uniform float2 extent;
    uniform float centerX;
    uniform float phase;
    uniform float peak;
    uniform float headerHeight;
    layout(color) uniform half4 brand;

    float falloff(float2 d) {
        // Continuous Gaussian profile: no visible color-stop rings.
        return exp(-3.0 * dot(d, d));
    }

    half4 main(float2 p) {
        float t = phase * 2.0 - 1.0;
        float2 a = (p - float2(centerX - extent.x * (0.13 + t * 0.07),
                              extent.y * (-0.03 + t * 0.025)))
                   / (extent * float2(0.88, 0.84));
        float2 b = (p - float2(centerX + extent.x * (0.23 - t * 0.06),
                              extent.y * (-0.07 - t * 0.025)))
                   / (extent * float2(0.73, 0.78));
        float key = falloff(a);
        float fill = 0.42 * falloff(b);
        float3 warm = mix(float3(brand.rgb), float3(0.59, 0.52, 0.44), 0.68);
        float3 rgb = (float3(brand.rgb) * key + warm * fill) / max(key + fill, 0.0001);
        // Both the long viewport tail and the optional header edge reach exact transparency.
        float fade = 1.0 - smoothstep(0.10, 1.0, p.y / extent.y);
        if (headerHeight > 0.0) {
            fade *= 1.0 - smoothstep(0.58, 1.0, p.y / headerHeight);
        }
        float alpha = peak * (key + fill) / 1.42 * fade;
        // Stable, sub-visual spatial dither; never introduce noise into the transparent tail.
        float noise = fract(52.9829189 * fract(dot(floor(p), float2(0.06711056, 0.00583715)))) - 0.5;
        alpha = clamp(alpha + noise * (1.5 / 255.0) * smoothstep(0.0, 0.025, alpha) * fade, 0.0, 1.0);
        return half4(rgb * alpha, alpha);
    }
"""
