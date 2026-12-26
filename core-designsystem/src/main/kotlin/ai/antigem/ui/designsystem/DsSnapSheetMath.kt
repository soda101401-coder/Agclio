package ai.antigem.ui.designsystem

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/**
 * Pure physics and geometry math for [DsSnapBottomSheet]'s unified floating-card-to-full-width
 * SnapSheet (UIKit `UISheetPresentationController` / FlClash `prism_ui` model).
 *
 * Kept free of Android/Compose imports so every equation is directly unit-testable on the JVM.
 */
internal object DsSnapSheetMath {
    /** Normalized UIKit spring stiffness (`mass = 3, stiffness = 1000` -> `k / m = 333.33334`). */
    const val SPRING_STIFFNESS = 1000f / 3f

    /** Natural angular frequency `sqrt(1000 / 3) ≈ 18.25742 rad/s`. */
    const val SPRING_OMEGA = 18.257418f

    /** Slight overshoot damping ratio when thrown fast toward a detent. */
    const val THROWN_DAMPING_RATIO = 0.8f
    const val FULL_THROW = 0.3f
    const val HARDEST_THROW = 0.75f

    /** `UIScrollView.DecelerationRate.fast` projection horizon (`0.99 / (1 - 0.99) / 1000`). */
    const val PROJECTION_TIME_SEC = 0.099f

    /** UIKit rubber-band stretch past the tallest detent. */
    const val RUBBER_BAND_EXTENT_DP = 100f
    const val RUBBER_BAND_COEFFICIENT = 0.55f

    const val FLOAT_INSET_DP = 8f
    const val MAX_CORNER_DP = 38f
    const val KEYBOARD_UNFLOAT_DP = 120f
    const val PEAK_EASE_DP = 120f
    const val STACKED_SCALE = 0.9204f
    const val STACKED_PEEK_DP = 10f
    const val STACKED_SCRIM_SHARE = 0.6f
    const val DETENT_MEDIUM = 9f / 16f
    const val DETENT_LARGE = 0.9f

    data class SheetLaunch(val velocity: Float, val dampingRatio: Float)

    data class SheetCornerRadiiPx(
        val topStart: Float,
        val topEnd: Float,
        val bottomStart: Float,
        val bottomEnd: Float,
    )

    /**
     * Shapes release velocity and damping ratio to match UIKit's sheet spring:
     * - Throws away from [distance] drop their velocity and land critically damped (`1.0f`).
     * - Throws toward [distance] preserve velocity up to [HARDEST_THROW] and lower damping
     *   toward [THROWN_DAMPING_RATIO] when [overshoots] is true.
     */
    fun computeLaunch(
        distance: Float,
        velocity: Float,
        overshoots: Boolean,
    ): SheetLaunch {
        if (distance == 0f || velocity == 0f || (velocity > 0f) != (distance > 0f)) {
            return SheetLaunch(velocity = 0f, dampingRatio = 1f)
        }
        val reach = SPRING_OMEGA * abs(distance)
        val strength = abs(velocity) / reach
        if (!overshoots) {
            return SheetLaunch(
                velocity = sign(velocity) * min(strength, 1f) * reach,
                dampingRatio = 1f,
            )
        }
        val clampedRatio = 1f - (1f - THROWN_DAMPING_RATIO) * min(strength / FULL_THROW, 1f)
        return SheetLaunch(
            velocity = sign(velocity) * min(strength, HARDEST_THROW) * reach,
            dampingRatio = clampedRatio,
        )
    }

    /** C1-continuous asymptotic rubber-band stretch past the tallest detent. */
    fun rubberBand(overshootPx: Float, extentPx: Float): Float {
        if (overshootPx <= 0f || extentPx <= 0f) return 0f
        return (1f - 1f / (overshootPx * RUBBER_BAND_COEFFICIENT / extentPx + 1f)) * extentPx
    }

    /** Inverse of [rubberBand] for continuous drag continuity. */
    fun overshootOf(stretchPx: Float, extentPx: Float): Float {
        if (stretchPx <= 0f || extentPx <= 0f) return 0f
        val clamped = min(stretchPx, extentPx * 0.99f)
        return extentPx / RUBBER_BAND_COEFFICIENT * clamped / (extentPx - clamped)
    }

    /** Smooth `max(x, 0)` with quadratic fillet across `[-w, w]`. */
    fun roundedMaxZero(x: Float, w: Float): Float {
        if (w <= 0f) return max(x, 0f)
        if (x <= -w) return 0f
        if (x >= w) return x
        val t = x + w
        return (t * t) / (4f * w)
    }

    /** Tallest detent lifted by the keyboard up to a peek below the top. */
    fun topFor(
        availablePx: Float,
        stackedPeekPx: Float,
        imePx: Float,
        peakEasePx: Float,
        tallestFraction: Float = DETENT_LARGE,
    ): Float {
        val peak = max(availablePx - stackedPeekPx, 0f)
        val tallest = availablePx * tallestFraction
        val room = (peak - tallest).coerceIn(0f, peakEasePx)
        return peak - roundedMaxZero(peak - tallest - imePx, room)
    }

    /**
     * Single detent stop in screen-height-from-bottom coordinates (before subtracting [imePx]).
     * Mirrors FlClash `_stopFor`: a short sheet absorbs keyboard height into its blank bottom
     * space via [roundedMaxZero] before lifting.
     */
    fun stopFor(
        detentPx: Float,
        shortestPx: Float,
        topPx: Float,
        fitHeightPx: Float,
        imePx: Float,
    ): Float {
        val rest = fitHeightPx.coerceIn(shortestPx, detentPx)
        val blank = rest - min(fitHeightPx, rest)
        return min(topPx, rest + roundedMaxZero(imePx - blank, blank / 2f))
    }

    /**
     * Computes visible height stops above the keyboard following FlClash's standard:
     * - Short content (`<= mediumPx`): single stop at `mediumPx` (56.25% floor enforced).
     * - Medium content (`mediumPx < fit < tallestPx`): `[mediumPx, fit]`.
     * - Tall content (`>= tallestPx`): `[mediumPx, tallestPx]`.
     */
    fun computeStopsPx(
        measuredContentPx: Float,
        availablePx: Float,
        stackedPeekPx: Float = 0f,
        imePx: Float = 0f,
        peakEasePx: Float = 0f,
        mediumFraction: Float = DETENT_MEDIUM,
        tallestFraction: Float = DETENT_LARGE,
    ): List<Float> {
        val mediumPx = availablePx * mediumFraction
        val tallestPx = availablePx * tallestFraction
        val fitPx = if (measuredContentPx > 0f) {
            measuredContentPx.coerceIn(1f, tallestPx)
        } else {
            mediumPx
        }
        val topPx = topFor(availablePx, stackedPeekPx, imePx, peakEasePx, tallestFraction)
        val mediumStop = max(stopFor(mediumPx, mediumPx, topPx, fitPx, imePx), imePx) - imePx
        if (fitPx <= mediumPx + 0.5f) {
            return listOf(mediumStop)
        }
        val largeStop = max(stopFor(tallestPx, mediumPx, topPx, fitPx, imePx), imePx) - imePx
        return if (largeStop - mediumStop <= 0.5f) {
            listOf(mediumStop)
        } else {
            listOf(mediumStop, largeStop)
        }
    }

    data class ContentFitPlan(val stops: List<Float>, val promote: Boolean)

    /** Single measured floating stop, with the ordinary detents on real overflow. */
    fun contentFitPlan(
        measuredContentPx: Float,
        availablePx: Float,
        effectiveWidthPx: Float,
        floatInsetPx: Float,
        stackedPeekPx: Float = 0f,
        imePx: Float = 0f,
        peakEasePx: Float = 0f,
        keyboardUnfloatPx: Float = 0f,
    ): ContentFitPlan {
        if (measuredContentPx <= 0f || availablePx <= 0f || effectiveWidthPx <= 0f) {
            return ContentFitPlan(emptyList(), promote = false)
        }
        val factor = floatFactor(0f, imePx, keyboardUnfloatPx)
        val scale = scaleAt(factor, effectiveWidthPx, floatInsetPx)
        // Invert compensatedHeight: no clipping on a very short floating card.
        val fit = (measuredContentPx * scale + floatInsetPx * factor).coerceAtLeast(1f)
        val limit = min(availablePx * DETENT_MEDIUM,
            (topFor(availablePx, stackedPeekPx, imePx, peakEasePx) - imePx).coerceAtLeast(1f))
        return if (fit > limit) ContentFitPlan(
            computeStopsPx(measuredContentPx, availablePx, stackedPeekPx, imePx, peakEasePx),
            promote = true,
        ) else ContentFitPlan(listOf(fit), promote = false)
    }

    /**
     * Normalized progress from shortest detent (`0f`, floating card) to tallest detent (`1f`, full-width).
     */
    fun reach(heightPx: Float, shortestPx: Float, tallestPx: Float): Float {
        if (tallestPx - shortestPx < 0.5f) {
            return if (heightPx >= tallestPx - 0.5f) 1f else 0f
        }
        return ((heightPx - shortestPx) / (tallestPx - shortestPx)).coerceIn(0f, 1f)
    }

    /**
     * Continuous floating-card factor (`1f` = floating card with 8dp 3-side inset, `0f` = full-width).
     * Smoothly unfloats both when dragged toward the tallest detent and when the IME rises.
     */
    fun floatFactor(reach: Float, imePx: Float, keyboardUnfloatPx: Float): Float {
        val imeFactor = if (keyboardUnfloatPx > 0f) {
            1f - (imePx / keyboardUnfloatPx).coerceIn(0f, 1f)
        } else {
            1f
        }
        return (1f - reach.coerceIn(0f, 1f)) * imeFactor
    }

    /**
     * Horizontal & vertical scale that creates `floatInsetPx` left/right margin without changing
     * layout width (preventing text reflow and jitter while dragging between card and full-width).
     */
    fun scaleAt(floatFactor: Float, widthPx: Float, floatInsetPx: Float): Float {
        if (widthPx <= 0f) return 1f
        return (1f - 2f * floatInsetPx * floatFactor.coerceIn(0f, 1f) / widthPx).coerceIn(0.8f, 1f)
    }

    /**
     * Compensates for scaling around `TransformOrigin(0.5f, 0f)` (top-center) so the rendered
     * bottom edge rests at strictly `floatInsetPx * floatFactor` above the screen bottom —
     * identical to the left and right insets.
     */
    fun compensatedHeight(
        sheetPx: Float,
        belowPx: Float,
        stackedPeekPx: Float,
        cover: Float,
        floatInsetPx: Float,
        floatFactor: Float,
        totalScale: Float,
    ): Float {
        if (totalScale <= 0f) return 0f
        return max(
            (sheetPx - belowPx + stackedPeekPx * cover - floatInsetPx * floatFactor) / totalScale,
            0f,
        )
    }

    /**
     * Adaptive concentric corner radii across all display hardware:
     * - Rounded displays (`displayPx > 0`): top stays `min(displayPx, maxCornerPx)`;
     *   bottom stays concentric (`maxCornerPx` when floating -> `min(displayPx, maxCornerPx)` when full-width).
     * - Square / zero-radius displays (`displayPx == 0`): top uses the public sheet fallback radius;
     *   bottom interpolates smoothly from `fallbackCornerPx` (floating) to `0f` (flush full-width).
     */
    fun adaptiveCornerRadiiPx(
        displayTopStartPx: Float,
        displayTopEndPx: Float,
        displayBottomStartPx: Float,
        displayBottomEndPx: Float,
        maxCornerPx: Float,
        fallbackCornerPx: Float,
        floatFactor: Float,
    ): SheetCornerRadiiPx {
        val f = floatFactor.coerceIn(0f, 1f)
        fun top(d: Float): Float = if (d > 0f) min(d, maxCornerPx) else fallbackCornerPx
        fun foot(d: Float): Float {
            val start = min(d, maxCornerPx) // 0f on square display
            val end = if (d > 0f) maxCornerPx else fallbackCornerPx
            return start + (end - start) * f
        }
        return SheetCornerRadiiPx(
            topStart = top(displayTopStartPx),
            topEnd = top(displayTopEndPx),
            bottomStart = foot(displayBottomStartPx),
            bottomEnd = foot(displayBottomEndPx),
        )
    }

    /**
     * Projects release position using [PROJECTION_TIME_SEC] and picks the nearest detent index
     * (`0..stopsPx.lastIndex`), or `-1` for dismiss when [dismissible] is true.
     */
    fun projectedTargetIndex(
        currentHeightPx: Float,
        velocityUpPxPerSec: Float,
        stopsPx: List<Float>,
        imePx: Float,
        dismissible: Boolean,
    ): Int {
        if (stopsPx.isEmpty()) return if (dismissible) -1 else 0
        val projected = currentHeightPx + velocityUpPxPerSec * PROJECTION_TIME_SEC
        var bestIdx = if (dismissible) -1 else 0
        var bestDist = if (dismissible) abs(projected) else abs(projected - (stopsPx[0] + imePx))
        for (i in stopsPx.indices) {
            val dist = abs(projected - (stopsPx[i] + imePx))
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }
}
