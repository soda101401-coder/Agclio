package ai.antigem.ui.components

import ai.antigem.theme.AppMotion

import ai.antigem.theme.LocalReducedMotion

import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SweepGradient
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ai.antigem.data.preferences.ComposerGlowConfig

/**
 * Renders an OpenCode-inspired luminous travelling halo & soft rim around the **stationary**
 * rounded rectangle of the chat composer — **only while [active] is true**.
 *
 * - Interleaves translucent tail stops into the rotating [SweepGradient] so light sweeps smoothly
 *   like a glowing beam rather than a heavy solid band.
 * - Composites a feathered, hardware-accelerated halo within the composer's available outer spacing,
 *   keeping the original crisp 1.4dp rim and travelling animation.
 * - Reads animation values exclusively in `drawWithContent` so `BasicTextField` / `TextFieldState`
 *   never recompose on animation frames.
 */
fun Modifier.composerActiveBorderGlow(
    active: Boolean,
    config: ComposerGlowConfig,
    cornerRadius: Dp = 20.dp,
    borderWidth: Dp = 1.4.dp,
    isDark: Boolean = false
): Modifier {
    if (!active || !config.isEnabled) return this
    return composed {
        val animationsEnabled = !LocalReducedMotion.current
        // Build a luminous travelling-beam stop array (soft dim tail -> bright crest -> soft fade)
        val argbStops = remember(config, isDark) {
            val base = config.resolvedArgbColors().map { Color(it) }
            if (base.size < 2) return@remember IntArray(0)
            val tailAlpha = if (isDark) 0.16f else 0.10f
            val midAlpha = if (isDark) 0.65f else 0.52f
            val peakAlpha = if (isDark) 0.96f else 0.86f
            val beam = listOf(
                base[0].copy(alpha = tailAlpha),
                base[0].copy(alpha = midAlpha),
                base[1 % base.size].copy(alpha = peakAlpha),
                base[2 % base.size].copy(alpha = peakAlpha),
                base[3 % base.size].copy(alpha = midAlpha),
                base[0].copy(alpha = tailAlpha)
            )
            beam.map { it.toArgb() }.toIntArray()
        }
        if (argbStops.size < 2) return@composed Modifier

        val transition = if (animationsEnabled) {
            rememberInfiniteTransition(label = "composer_active_glow")
        } else null

        val angleState = transition?.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = AppMotion.Durations.COMPOSER_GLOW_ROTATION_CYCLE, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "composer_glow_angle"
        )
        val breathState = transition?.animateFloat(
            initialValue = 0.78f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = AppMotion.Durations.COMPOSER_GLOW_BREATH_HALF_CYCLE, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "composer_glow_breath"
        )

        val matrix = remember { Matrix() }
        val haloPaint = remember {
            Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        }
        val borderPaint = remember {
            Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        }
        // Wide-to-narrow falloff: the outermost layers are nearly transparent, so the
        // halo fades before reaching the surrounding Surface's rectangular bounds.
        val haloWeights = remember { floatArrayOf(0.015f, 0.025f, 0.045f, 0.075f, 0.11f, 0.16f, 0.24f, 0.30f) }
        val baseHaloAlpha = if (isDark) 130f else 88f
        val baseBorderAlpha = if (isDark) 235f else 210f

        Modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val cx = w * 0.5f
            val cy = h * 0.5f
            val strokePx = borderWidth.toPx()
            val inset = strokePx * 0.5f
            val radiusPx = (cornerRadius.toPx() - inset)
                .coerceIn(0f, ((minOf(w, h) - strokePx) * 0.5f).coerceAtLeast(0f))
            // Keep the feather inside the available clearance.
            val haloSpreadPx = 1.8.dp.toPx()
            // Cache by draw size/configuration, not by the animation frame.
            val shader = SweepGradient(cx, cy, argbStops, null)
            onDrawWithContent {
                if (w <= 0f || h <= 0f) {
                    drawContent()
                    return@onDrawWithContent
                }
                val angle = angleState?.value ?: 35f
                val breath = breathState?.value ?: 0.9f
                matrix.reset()
                matrix.setRotate(angle, cx, cy)
                shader.setLocalMatrix(matrix)

                // 1. Feathered halo, drawn on the exact same rounded outline as the rim.
                // No BlurMaskFilter: antialiased strokes retain smooth edges on GPU canvases.
                haloPaint.shader = shader
                drawIntoCanvas { canvas ->
                    val nativeCanvas = canvas.nativeCanvas
                    haloWeights.forEachIndexed { index, weight ->
                        val spread = haloSpreadPx * (haloWeights.size - index) / haloWeights.size
                        haloPaint.strokeWidth = strokePx + 2f * spread
                        haloPaint.alpha = (baseHaloAlpha * breath * weight).toInt().coerceIn(0, 255)
                        nativeCanvas.drawRoundRect(
                            inset,
                            inset,
                            w - inset,
                            h - inset,
                            radiusPx,
                            radiusPx,
                            haloPaint
                        )
                    }
                }

                // 2. Composer card content
                drawContent()

                // 3. Crisp luminous travelling rim on the stationary perimeter
                borderPaint.shader = shader
                borderPaint.strokeWidth = strokePx
                borderPaint.alpha = (baseBorderAlpha * (0.88f + 0.12f * breath)).toInt().coerceIn(0, 255)

                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawRoundRect(
                        inset,
                        inset,
                        w - inset,
                        h - inset,
                        radiusPx,
                        radiusPx,
                        borderPaint
                    )
                }
            }
        }
    }
}
