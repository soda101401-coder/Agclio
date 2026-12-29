package com.agclio.core.video

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure-Kotlin transform keyframe & entrance-animation interpolation engine shared by:
 * - Track 0 video clips ([ClipMotionMatrixTransformation])
 * - 2-stream Picture-in-Picture (`VideoCompositorSettings`)
 * - Animated sticker / image overlays ([StickerBitmapOverlay])
 */
object KeyframeInterpolator {

    data class TransformState(
        val scale: Float = 1f,
        val translateX: Float = 0f,
        val translateY: Float = 0f,
        val rotationDegrees: Float = 0f,
        val opacity: Float = 1f,
    )

    fun applyEasing(t: Float, easing: EasingKind): Float {
        val x = t.coerceIn(0f, 1f)
        return when (easing) {
            EasingKind.LINEAR -> x
            EasingKind.EASE_IN -> x * x * x
            EasingKind.EASE_OUT -> 1f - (1f - x).pow(3)
            EasingKind.EASE_IN_OUT -> (0.5 * (1.0 - cos(PI * x))).toFloat()
        }
    }

    /**
     * Evaluates sorted [keyframes] at [timeMs] (relative to item start).
     * Returns [fallback] when [keyframes] is empty.
     */
    fun evaluate(
        keyframes: List<TransformKeyframe>,
        timeMs: Long,
        fallback: TransformState = TransformState(),
    ): TransformState {
        if (keyframes.isEmpty()) return fallback
        if (keyframes.size == 1 || timeMs <= keyframes.first().timeMs) {
            return keyframes.first().toState()
        }
        val last = keyframes.last()
        if (timeMs >= last.timeMs) return last.toState()

        var idx = 0
        while (idx + 1 < keyframes.size && keyframes[idx + 1].timeMs <= timeMs) {
            idx++
        }
        val a = keyframes[idx]
        val b = keyframes[(idx + 1).coerceAtMost(keyframes.lastIndex)]
        val span = (b.timeMs - a.timeMs).coerceAtLeast(1L)
        val rawT = ((timeMs - a.timeMs).toFloat() / span.toFloat()).coerceIn(0f, 1f)
        val eased = applyEasing(rawT, b.easing)
        return TransformState(
            scale = lerp(a.scale, b.scale, eased),
            translateX = lerp(a.translateX, b.translateX, eased),
            translateY = lerp(a.translateY, b.translateY, eased),
            rotationDegrees = lerp(a.rotationDegrees, b.rotationDegrees, eased),
            opacity = lerp(a.opacity, b.opacity, eased).coerceIn(0f, 1f),
        )
    }

    /**
     * Evaluates short-form overlay entrance animation over the first [animDurationMs] ms.
     */
    fun evaluateEntrance(
        anim: OverlayEntranceAnim,
        elapsedMs: Long,
        animDurationMs: Long = 260L,
    ): TransformState {
        if (anim == OverlayEntranceAnim.NONE || elapsedMs >= animDurationMs) {
            return TransformState()
        }
        val t = (elapsedMs.coerceAtLeast(0L).toFloat() / animDurationMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
        return when (anim) {
            OverlayEntranceAnim.NONE -> TransformState()
            OverlayEntranceAnim.POP -> {
                // Springy overshoot curve: 0.4 -> 1.12 -> 1.0
                val scale = if (t < 0.7f) {
                    val p = applyEasing(t / 0.7f, EasingKind.EASE_OUT)
                    lerp(0.4f, 1.12f, p)
                } else {
                    val p = applyEasing((t - 0.7f) / 0.3f, EasingKind.EASE_IN_OUT)
                    lerp(1.12f, 1.0f, p)
                }
                TransformState(scale = scale, opacity = (t * 2.5f).coerceIn(0f, 1f))
            }
            OverlayEntranceAnim.SLIDE_UP -> {
                val p = applyEasing(t, EasingKind.EASE_OUT)
                TransformState(
                    translateY = lerp(-0.14f, 0f, p),
                    opacity = p,
                )
            }
            OverlayEntranceAnim.FADE -> {
                TransformState(opacity = applyEasing(t, EasingKind.EASE_OUT))
            }
        }
    }

    /**
     * Evaluates deterministic `zoom_punch` and `shake` motion deltas at [timeMs].
     */
    fun evaluateClipEffects(
        effects: List<VisualEffectSpec>,
        timeMs: Long,
    ): TransformState {
        var scale = 1f
        var tx = 0f
        var ty = 0f
        var rot = 0f
        for (fx in effects) {
            val intensity = fx.intensity.coerceIn(0f, 1f)
            if (intensity <= 1e-3f) continue
            when (fx.kind) {
                VisualEffectKind.ZOOM_PUNCH -> {
                    val dur = (fx.durationMs ?: 280).coerceIn(80, 5_000).toFloat()
                    if (timeMs in 0L..dur.toLong()) {
                        val p = applyEasing(timeMs.toFloat() / dur, EasingKind.EASE_OUT)
                        // Quick punch from (1 + 0.28 * intensity) settling back to 1.0
                        scale *= 1f + (0.28f * intensity) * (1f - p)
                    }
                }
                VisualEffectKind.SHAKE -> {
                    val dur = (fx.durationMs ?: 320).coerceIn(80, 5_000).toFloat()
                    if (timeMs in 0L..dur.toLong()) {
                        val decay = 1f - (timeMs.toFloat() / dur)
                        val phase = timeMs.toFloat() * 0.055f
                        val amp = 0.045f * intensity * decay
                        tx += sin(phase.toDouble()).toFloat() * amp
                        ty += cos((phase * 1.37f).toDouble()).toFloat() * amp
                        rot += sin((phase * 0.85f).toDouble()).toFloat() * (3.5f * intensity * decay)
                    }
                }
                VisualEffectKind.HEARTBEAT -> {
                    val periodMs = (fx.durationMs ?: 750).coerceIn(300, 2_500).toFloat()
                    val cycle = (timeMs.toFloat() % periodMs) / periodMs
                    // Double-peak heartbeat pulse: sharp primary beat + softer secondary beat
                    val beat1 = kotlin.math.exp(-((cycle - 0.14f) * (cycle - 0.14f)) / 0.0045f)
                    val beat2 = 0.55f * kotlin.math.exp(-((cycle - 0.34f) * (cycle - 0.34f)) / 0.006f)
                    scale *= 1f + (0.14f * intensity) * (beat1 + beat2)
                }
                VisualEffectKind.MICRO_SHAKE -> {
                    val t = timeMs.toFloat() * 0.006f
                    val amp = 0.014f * intensity
                    tx += (sin(t.toDouble()) * 0.65 + sin((t * 2.31).toDouble()) * 0.35).toFloat() * amp
                    ty += (cos((t * 1.19).toDouble()) * 0.65 + cos((t * 2.77).toDouble()) * 0.35).toFloat() * amp
                    rot += sin((t * 0.83).toDouble()).toFloat() * (0.9f * intensity)
                }
                VisualEffectKind.VIGNETTE,
                VisualEffectKind.BLUR_BG,
                VisualEffectKind.GLITCH,
                VisualEffectKind.CHROMATIC,
                VisualEffectKind.FILM_GRAIN,
                VisualEffectKind.BLOOM,
                VisualEffectKind.VHS,
                VisualEffectKind.RADIAL_BLUR,
                VisualEffectKind.FLASH_BLACK,
                VisualEffectKind.PIXELATE,
                VisualEffectKind.NEON_EDGE,
                VisualEffectKind.RETRO_WARM -> {
                    // Handled by fragment shader in ShortFormEffectGlEffect.
                }
            }
        }
        return TransformState(scale = scale, translateX = tx, translateY = ty, rotationDegrees = rot, opacity = 1f)
    }

    private fun TransformKeyframe.toState() = TransformState(
        scale = scale,
        translateX = translateX,
        translateY = translateY,
        rotationDegrees = rotationDegrees,
        opacity = opacity,
    )

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
