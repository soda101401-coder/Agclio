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

    override fun onAttach() {
        coroutineScope.launch {
            interactionSource.interactions.collect { interaction ->
                val reduced = currentValueOf(LocalReducedMotion)
                when (interaction) {
                    is PressInteraction.Press -> {
                        launch {
                            if (reduced) {
                                highlightAlpha.snapTo(pressedAlpha)
                            } else {
                                highlightAlpha.animateTo(
                                    targetValue = pressedAlpha,
                                    animationSpec = AppMotion.standardTween(AppMotion.Durations.PRESS_HIGHLIGHT_IN)
                                )
                            }
                        }
                    }
                    is PressInteraction.Release,
                    is PressInteraction.Cancel -> {
                        launch {
                            if (reduced) {
                                highlightAlpha.snapTo(0f)
                            } else {
                                highlightAlpha.animateTo(
                                    targetValue = 0f,
                                    animationSpec = AppMotion.standardTween(AppMotion.Durations.PRESS_HIGHLIGHT_OUT)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        val alpha = highlightAlpha.value
        if (alpha > 0.001f) {
            drawRect(color = color.copy(alpha = alpha))
        }
    }
}
