package ai.antigem.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.currentValueOf
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Uniform soft-highlight press indication replacing Material's spreading circular ripple.
 * Strictly follows the host surface's exact clip shape (sharp rows stay sharp; pills stay rounded).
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

    private val highlightAlpha = Animatable(0f)
    private var animJob: Job? = null
    private var pressCount: Int = 0

    override fun onAttach() {
        pressCount = 0
        animJob?.cancel()
        animJob = null
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            highlightAlpha.snapTo(0f)
        }
        coroutineScope.launch {
            interactionSource.interactions.collect { interaction ->
                val reduced = currentValueOf(LocalReducedMotion)
                when (interaction) {
                    is PressInteraction.Press -> {
                        pressCount++
                        if (pressCount == 1) {
                            animateHighlight(
                                target = pressedAlpha,
                                durationMs = AppMotion.Durations.PRESS_HIGHLIGHT_IN,
                                reduced = reduced
                            )
                        }
                    }
                    is PressInteraction.Release,
                    is PressInteraction.Cancel -> {
                        pressCount = (pressCount - 1).coerceAtLeast(0)
                        if (pressCount == 0) {
                            animateHighlight(
                                target = 0f,
                                durationMs = AppMotion.Durations.PRESS_HIGHLIGHT_OUT,
                                reduced = reduced
                            )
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

    private fun animateHighlight(target: Float, durationMs: Int, reduced: Boolean) {
        animJob?.cancel()
        animJob = coroutineScope.launch {
            if (reduced) {
                highlightAlpha.snapTo(target)
            } else {
                highlightAlpha.animateTo(
                    targetValue = target,
                    animationSpec = AppMotion.standardTween(durationMs)
                )
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (!isAttached) return
        val alpha = highlightAlpha.value
        if (alpha > 0.001f) {
            drawRect(color = color.copy(alpha = alpha))
        }
    }
}
