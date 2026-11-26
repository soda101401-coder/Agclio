package ai.antigem.ui.components

import android.graphics.BlurMaskFilter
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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ai.antigem.data.preferences.ComposerGlowConfig

/**
 * Renders an OpenCode-inspired luminous travelling halo & soft rim around the **stationary**
 * rounded rectangle of the chat composer — **only while [active] is true**.
 *
 * - Interleaves translucent tail stops into the rotating [SweepGradient] so light sweeps smoothly
 *   like a glowing beam rather than a heavy solid band.
 * - Combines a soft breathing [BlurMaskFilter] outer halo behind the card with a crisp 1.4dp rim.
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
        val context = LocalContext.current
        val animationsEnabled = remember(context) {
            runCatching {
                android.provider.Settings.Global.getFloat(
                    context.contentResolver,
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f
                ) > 0f
            }.getOrDefault(true)
        }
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
                animation = tween(durationMillis = 3200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "composer_glow_angle"
        )
        val breathState = transition?.animateFloat(
            initialValue = 0.78f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2200, easing = FastOutSlowInEasing),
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
        val baseHaloAlpha = if (isDark) 130f else 88f
        val baseBorderAlpha = if (isDark) 235f else 210f

        Modifier.drawWithContent {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) {
                drawContent()
                return@drawWithContent
            }

            val cx = w * 0.5f
            val cy = h * 0.5f
            val angle = angleState?.value ?: 35f
            val breath = breathState?.value ?: 0.9f
            val radiusPx = cornerRadius.toPx()
            val strokePx = borderWidth.toPx()
            val haloStrokePx = (borderWidth + 5.dp).toPx()
            val blurRadiusPx = 11.dp.toPx()
            val inset = strokePx * 0.5f

            val shader = SweepGradient(cx, cy, argbStops, null)
            matrix.reset()
            matrix.setRotate(angle, cx, cy)
            shader.setLocalMatrix(matrix)

            // 1. Soft breathing outer halo behind the stationary composer card
            haloPaint.shader = shader
            haloPaint.strokeWidth = haloStrokePx
            haloPaint.alpha = (baseHaloAlpha * breath).toInt().coerceIn(0, 255)
            haloPaint.maskFilter = BlurMaskFilter(blurRadiusPx, BlurMaskFilter.Blur.NORMAL)

            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRoundRect(
                    inset,
                    inset,
                    w - inset,
                    h - inset,
                    radiusPx,
                    radiusPx,
                    haloPaint
                )
            }

            // 2. Composer card content
            drawContent()

            // 3. Crisp luminous travelling rim on the stationary perimeter
            borderPaint.shader = shader
            borderPaint.strokeWidth = strokePx
            borderPaint.alpha = (baseBorderAlpha * (0.88f + 0.12f * breath)).toInt().coerceIn(0, 255)
            borderPaint.maskFilter = null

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
