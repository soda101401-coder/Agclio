package ai.antigem.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Uniform press highlight with rounded corners, clipped further by the host where applicable.
 * Finger-anchored glow is owned by liquid-glass controls, not this shared indication.
 */
class DsPressIndication(
    private val color: Color,
    private val pressedAlpha: Float = AppMotion.Press.HIGHLIGHT_ALPHA_DARK
) : IndicationNodeFactory {

    override fun create(interactionSource: InteractionSource): DelegatableNode =
        DsPressIndicationNode(interactionSource, color, pressedAlpha)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DsPressIndication) return false
        return color == other.color && pressedAlpha == other.pressedAlpha
    }

    override fun hashCode(): Int = 31 * color.hashCode() + pressedAlpha.hashCode()
}

private class DsPressIndicationNode(
    private val interactionSource: InteractionSource,
    private val color: Color,
    private val pressedAlpha: Float
) : Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {

    private val highlightProgress = Animatable(0f, 0.001f)
    private val pressInSpec = AppMotion.Springs.tactileHighlightEnter()
    private val pressOutSpec = AppMotion.Springs.tactileHighlightExit()
    private var animJob: Job? = null
    private var pressCount: Int = 0

    override fun onAttach() {
        pressCount = 0
        animJob?.cancel()
        animJob = null
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            highlightProgress.snapTo(0f)
        }
        coroutineScope.launch {
            interactionSource.interactions.collect { interaction ->
                val reduced = currentValueOf(LocalReducedMotion)
                when (interaction) {
                    is PressInteraction.Press -> {
                        pressCount++
                        if (pressCount == 1) {
                            animateHighlight(target = 1f, pressing = true, reduced = reduced)
                        }
                    }
                    is PressInteraction.Release,
                    is PressInteraction.Cancel -> {
                        pressCount = (pressCount - 1).coerceAtLeast(0)
                        if (pressCount == 0) {
                            animateHighlight(target = 0f, pressing = false, reduced = reduced)
                        }
                    }
                }
            }
        }
    }

    override fun onDetach() {
        pressCount = 0
        animJob?.cancel()
        animJob = null
    }

    private fun animateHighlight(target: Float, pressing: Boolean, reduced: Boolean) {
        animJob?.cancel()
        animJob = coroutineScope.launch {
            if (reduced) {
                highlightProgress.snapTo(target)
            } else {
                highlightProgress.animateTo(
                    targetValue = target,
                    animationSpec = if (pressing) pressInSpec else pressOutSpec
                )
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (!isAttached) return
        val progress = highlightProgress.value
        if (progress > 0.001f && size.width > 0f && size.height > 0f) {
            val minDim = minOf(size.width, size.height)
            val maxDim = maxOf(size.width, size.height)
            val cornerPx = when {
                maxDim <= 64.dp.toPx() && maxDim <= minDim * 1.25f -> minDim / 2f
                minDim <= 56.dp.toPx() -> minOf(minDim / 2f, 14.dp.toPx())
                else -> minOf(minDim / 2f, 16.dp.toPx())
            }
            drawRoundRect(
                color = color.copy(alpha = (pressedAlpha * progress).coerceIn(0f, 1f)),
                cornerRadius = CornerRadius(cornerPx),
            )
        }
    }
}
