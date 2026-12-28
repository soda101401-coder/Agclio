package com.agclio.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.currentValueOf
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Transient touch feedback stays neutral even when the theme tints its surface roles. */
internal fun neutralPressFill(dark: Boolean): Color =
    if (dark) Color.White.copy(alpha = AppMotion.Press.HIGHLIGHT_ALPHA_DARK)
    else Color.Black.copy(alpha = AppMotion.Press.HIGHLIGHT_ALPHA_LIGHT)

internal val dsPressHighlightRadius = AppRadii().sm

internal fun DrawScope.drawRoundedPressHighlight(color: Color) {
    val radius = dsPressHighlightRadius.toPx().coerceAtMost(size.minDimension * 0.5f)
    drawRoundRect(color = color, cornerRadius = CornerRadius(radius))
}

/**
 * Global Tier 1 fallback indication: instant rounded tint on press and fade-out on release.
 * A host shape can further clip the highlight.
 */
class DsPressIndication(
    private val color: Color
) : IndicationNodeFactory {

    override fun create(interactionSource: InteractionSource): DelegatableNode =
        DsPressIndicationNode(interactionSource, color)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DsPressIndication) return false
        return color == other.color
    }

    override fun hashCode(): Int = color.hashCode()
}

private class DsPressIndicationNode(
    private val interactionSource: InteractionSource,
    private val color: Color
) : Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {

    private val highlightProgress = Animatable(0f, 0.001f)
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
        animJob = coroutineScope.launch(start = if (pressing) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT) {
            if (reduced || pressing) {
                highlightProgress.snapTo(target)
            } else {
                highlightProgress.animateTo(
                    targetValue = target,
                    animationSpec = AppMotion.standardTween(
                        durationMs = AppMotion.Durations.PRESS_HIGHLIGHT_OUT,
                        reducedMotion = false,
                    )
                )
            }
        }
    }

    override fun ContentDrawScope.draw() {
        if (isAttached) {
            val progress = highlightProgress.value
            if (progress > 0.001f && size.width > 0f && size.height > 0f) {
                drawRoundedPressHighlight(color.copy(alpha = (color.alpha * progress).coerceIn(0f, 1f)))
            }
        }
        drawContent()
    }
}
