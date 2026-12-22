package ai.antigem.theme

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.TransformOrigin

/**
 * Unified critically-damped send-enter physics shared by regular user bubbles and
 * in-turn supplement instruction cards (zero overshoot, pure graphicsLayer).
 */
@Immutable
object AppMessageEnterMotion {
    const val BUBBLE_ALPHA_RAMP = 0.12f
    const val SUPPLEMENT_ALPHA_RAMP = 0.22f

    // Regular right-aligned user bubble: emerges from the bottom-right send corner.
    private const val BUBBLE_MIN_START_SCALE = 0.18f
    private const val BUBBLE_FULL_MOTION_HEIGHT_DP = 152f
    private const val BUBBLE_MAX_WIDTH_GROWTH_DP = 248f
    private const val BUBBLE_MAX_HEIGHT_GROWTH_DP = 128f
    const val BUBBLE_OFFSET_X_DP = 20f
    const val BUBBLE_OFFSET_Y_DP = 8f
    const val BUBBLE_OFFSET_WIDTH_FRACTION = 0.065f
    const val BUBBLE_OFFSET_HEIGHT_FRACTION = 0.10f
    val BubbleOrigin = TransformOrigin(1f, 1f)

    // Full-width left-indented supplement card: calm bottom-center tuck-in into the running turn.
    private const val SUPPLEMENT_MIN_START_SCALE = 0.88f
    private const val SUPPLEMENT_MAX_TOP_INSET_DP = 14f
    private const val SUPPLEMENT_MAX_SIDE_INSET_DP = 18f
    const val SUPPLEMENT_OFFSET_Y_DP = 10f
    const val SUPPLEMENT_OFFSET_HEIGHT_FRACTION = 0.20f
    val SupplementOrigin = TransformOrigin(0.5f, 1f)

    // Agent working/thinking status relay: overlaps the tail of the user bubble spring
    // instead of waiting for the full mathematical convergence tail (~300ms+).
    const val STATUS_RELAY_MAX_WAIT_MS = 64L
    const val STATUS_STIFFNESS = 420f
    const val STATUS_DAMPING_RATIO = Spring.DampingRatioNoBouncy
    const val STATUS_ALPHA_RAMP = 0.45f
    const val STATUS_START_SCALE = 0.97f
    const val STATUS_OFFSET_Y_DP = 6f
    val StatusOrigin = TransformOrigin(0f, 0.5f)

    /** Uniform scale keeps glyphs and rounded corners proportional; cap growth for large rows. */
    internal fun startScale(widthDp: Float, heightDp: Float, isSupplement: Boolean): Float {
        val shrink = if (isSupplement) {
            minOf(
                1f - SUPPLEMENT_MIN_START_SCALE,
                SUPPLEMENT_MAX_TOP_INSET_DP / heightDp,
                2f * SUPPLEMENT_MAX_SIDE_INSET_DP / widthDp,
            )
        } else {
            minOf(
                minOf(1f - BUBBLE_MIN_START_SCALE, heightDp / BUBBLE_FULL_MOTION_HEIGHT_DP),
                BUBBLE_MAX_WIDTH_GROWTH_DP / widthDp,
                BUBBLE_MAX_HEIGHT_GROWTH_DP / heightDp,
            )
        }
        return 1f - shrink
    }

    fun springSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        AppMotion.Springs.disclosureFloat(reducedMotion)

    fun statusSpringSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(dampingRatio = STATUS_DAMPING_RATIO, stiffness = STATUS_STIFFNESS)
}
