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
    const val STIFFNESS = 520f
    const val DAMPING_RATIO = Spring.DampingRatioNoBouncy
    const val ALPHA_RAMP = 0.22f

    // Regular right-aligned user bubble: emerges from the bottom-right send corner.
    const val BUBBLE_START_SCALE = 0.08f
    const val BUBBLE_OFFSET_X_DP = 20f
    const val BUBBLE_OFFSET_Y_DP = 8f
    val BubbleOrigin = TransformOrigin(1f, 1f)

    // Full-width left-indented supplement card: calm bottom-center tuck-in into the running turn.
    const val SUPPLEMENT_START_SCALE = 0.92f
    const val SUPPLEMENT_OFFSET_X_DP = 0f
    const val SUPPLEMENT_OFFSET_Y_DP = 12f
    val SupplementOrigin = TransformOrigin(0.5f, 1f)

    // Agent working/thinking status relay: enters ~70% through the user bubble spring
    // from a left-center anchor so layout stays single-scroll while visuals hand off cleanly.
    const val STATUS_RELAY_DELAY_MS = 110L
    const val STATUS_STIFFNESS = 460f
    const val STATUS_DAMPING_RATIO = Spring.DampingRatioNoBouncy
    const val STATUS_ALPHA_RAMP = 0.45f
    const val STATUS_START_SCALE = 0.96f
    const val STATUS_OFFSET_Y_DP = 8f
    val StatusOrigin = TransformOrigin(0f, 0.5f)

    fun springSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(dampingRatio = DAMPING_RATIO, stiffness = STIFFNESS)

    fun statusSpringSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<Float> =
        if (reducedMotion) snap()
        else spring(dampingRatio = STATUS_DAMPING_RATIO, stiffness = STATUS_STIFFNESS)
}
