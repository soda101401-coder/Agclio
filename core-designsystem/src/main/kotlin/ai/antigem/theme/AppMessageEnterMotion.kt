package ai.antigem.theme

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.TransformOrigin

/**
 * Dual-channel send-enter physics shared by regular user bubbles, supplement cards,
 * and two-beat agent status relays (spatial transform decoupled from critically damped alpha).
 */
@Immutable
object AppMessageEnterMotion {
    const val BUBBLE_ALPHA_RAMP = 0.28f
    const val SUPPLEMENT_ALPHA_RAMP = 0.28f

    // Regular right-aligned user bubble: crisp upward glide from the bottom-right send corner.
    private const val BUBBLE_MIN_START_SCALE = 0.88f
    private const val BUBBLE_FULL_MOTION_HEIGHT_DP = 120f
    private const val BUBBLE_MAX_WIDTH_GROWTH_DP = 56f
    private const val BUBBLE_MAX_HEIGHT_GROWTH_DP = 44f
    const val BUBBLE_OFFSET_X_DP = 6f
    const val BUBBLE_OFFSET_Y_DP = 16f
    const val BUBBLE_OFFSET_WIDTH_FRACTION = 0.04f
    const val BUBBLE_OFFSET_HEIGHT_FRACTION = 0.16f
    val BubbleOrigin = TransformOrigin(1f, 1f)

    // Full-width left-indented supplement card: calm bottom-center tuck-in into the running turn.
    private const val SUPPLEMENT_MIN_START_SCALE = 0.90f
    private const val SUPPLEMENT_MAX_TOP_INSET_DP = 14f
    private const val SUPPLEMENT_MAX_SIDE_INSET_DP = 18f
    const val SUPPLEMENT_OFFSET_Y_DP = 14f
    const val SUPPLEMENT_OFFSET_HEIGHT_FRACTION = 0.20f
    val SupplementOrigin = TransformOrigin(0.5f, 1f)

    // Two-beat agent working/thinking status relay: waits for the user bubble entrance to settle
    // (bounded at 260ms so slow devices never stall) before launching the status beat.
    const val STATUS_RELAY_MAX_WAIT_MS = 260L
    const val STATUS_STIFFNESS = 380f
    const val STATUS_DAMPING_RATIO = 0.84f
    const val STATUS_ALPHA_RAMP = 0.36f
    const val STATUS_START_SCALE = 0.96f
    const val STATUS_OFFSET_Y_DP = 10f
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
            val heightRatio = (heightDp / BUBBLE_FULL_MOTION_HEIGHT_DP).coerceIn(0f, 1f)
            minOf(
                (1f - BUBBLE_MIN_START_SCALE) * heightRatio,
                BUBBLE_MAX_WIDTH_GROWTH_DP / widthDp,
                BUBBLE_MAX_HEIGHT_GROWTH_DP / heightDp,
            )
        }
        return 1f - shrink
    }

    fun springSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        AppMotion.Springs.spatialBubbleEnter(reducedMotion)

    fun statusSpringSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        AppMotion.Springs.spatialStatus(reducedMotion)

    fun effectsAlphaSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        AppMotion.Springs.effectsAlpha(reducedMotion)
}
