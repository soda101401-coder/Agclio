package com.kyant.backdrop.backdrops

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import com.kyant.backdrop.internal.recordLayer

fun Modifier.layerBackdrop(
    backdrop: LayerBackdrop,
    recordEnabled: Boolean = true,
): Modifier =
    this then LayerBackdropElement(backdrop, recordEnabled)

private class LayerBackdropElement(
    val backdrop: LayerBackdrop,
    val recordEnabled: Boolean,
) : ModifierNodeElement<LayerBackdropNode>() {

    override fun create(): LayerBackdropNode {
        return LayerBackdropNode(backdrop, recordEnabled)
    }

    override fun update(node: LayerBackdropNode) {
        val backdropChanged = node.backdrop != backdrop
        val recordChanged = node.recordEnabled != recordEnabled
        if (backdropChanged) {
            node.detachBackdropListener()
            node.backdrop.layerCoordinates = null
            node.backdrop = backdrop
            if (node.isAttached) {
                node.attachBackdropListener()
            }
        }
        node.recordEnabled = recordEnabled
        if (backdropChanged || recordChanged) {
            node.invalidateDraw()
        }
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "layerBackdrop"
        properties["backdrop"] = backdrop
        properties["recordEnabled"] = recordEnabled
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LayerBackdropElement) return false

        if (backdrop != other.backdrop) return false
        if (recordEnabled != other.recordEnabled) return false

        return true
    }

    override fun hashCode(): Int {
        var result = backdrop.hashCode()
        result = 31 * result + recordEnabled.hashCode()
        return result
    }
}

private class LayerBackdropNode(
    var backdrop: LayerBackdrop,
    var recordEnabled: Boolean,
) : DrawModifierNode, GlobalPositionAwareModifierNode, Modifier.Node() {

    private val consumerChangedCallback: () -> Unit = {
        if (isAttached) invalidateDraw()
    }

    internal fun attachBackdropListener() {
        backdrop.onConsumersChanged = consumerChangedCallback
    }

    internal fun detachBackdropListener() {
        if (backdrop.onConsumersChanged === consumerChangedCallback) {
            backdrop.onConsumersChanged = null
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (recordEnabled && backdrop.hasConsumers) {
            recordLayer(backdrop.graphicsLayer) { backdrop.onDraw(this@draw) }
        }
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (coordinates.isAttached) {
            backdrop.layerCoordinates = coordinates
        }
    }

    override fun onAttach() {
        attachBackdropListener()
    }

    override fun onDetach() {
        detachBackdropListener()
        backdrop.layerCoordinates = null
    }
}
