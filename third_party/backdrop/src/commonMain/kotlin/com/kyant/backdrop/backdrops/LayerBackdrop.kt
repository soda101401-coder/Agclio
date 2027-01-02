package com.kyant.backdrop.backdrops

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Density
import kotlin.math.abs
import kotlin.math.roundToInt
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.internal.InverseLayerScope

private val DefaultOnDraw: ContentDrawScope.() -> Unit = { drawContent() }

@Composable
fun rememberLayerBackdrop(
    graphicsLayer: GraphicsLayer = rememberGraphicsLayer(),
    onDraw: ContentDrawScope.() -> Unit = DefaultOnDraw
): LayerBackdrop {
    return remember(graphicsLayer, onDraw) {
        LayerBackdrop(graphicsLayer, onDraw)
    }
}

@Stable
class LayerBackdrop internal constructor(
    val graphicsLayer: GraphicsLayer,
    internal val onDraw: ContentDrawScope.() -> Unit
) : Backdrop {

    override val isCoordinatesDependent: Boolean = true

    internal var layerCoordinates: LayoutCoordinates? by mutableStateOf(null)

    internal var consumerCount: Int = 0
        private set

    internal var onConsumersChanged: (() -> Unit)? = null

    internal val hasConsumers: Boolean
        get() = consumerCount > 0

    override fun onConsumerAttached() {
        val wasZero = consumerCount == 0
        consumerCount++
        if (wasZero) onConsumersChanged?.invoke()
    }

    override fun onConsumerDetached() {
        if (consumerCount > 0) consumerCount--
    }

    private var inverseLayerScope: InverseLayerScope? = null

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?
    ) {
        val coordinates = coordinates ?: return
        val layerCoordinates = layerCoordinates ?: return
        withTransform({
            if (layerBlock != null) {
                with(obtainInverseLayerScope()) { inverseTransform(density, layerBlock) }
            }
            val offset =
                try {
                    layerCoordinates.localPositionOf(coordinates)
                } catch (_: Exception) {
                    // TODO: outer transformations lead to wrong position calculation
                    coordinates.positionInWindow() - layerCoordinates.positionInWindow()
                }
            translate(-offset.x, -offset.y)
        }) {
            drawLayer(graphicsLayer)
        }
    }

    /** Shared capture for a consumer hosted in a separate Android window. */
    fun inScreenSpace(): Backdrop = object : Backdrop {
        override val isCoordinatesDependent: Boolean = true

        override fun onConsumerAttached() {
            this@LayerBackdrop.onConsumerAttached()
        }

        override fun onConsumerDetached() {
            this@LayerBackdrop.onConsumerDetached()
        }

        override fun DrawScope.drawBackdrop(
            density: Density,
            coordinates: LayoutCoordinates?,
            layerBlock: (GraphicsLayerScope.() -> Unit)?
        ) {
            val source = layerCoordinates?.takeIf { it.isAttached } ?: return
            val target = coordinates?.takeIf { it.isAttached } ?: return
            val originOnScreen = target.localToScreen(Offset.Zero)
            val offset = source.screenToLocal(originOnScreen)
            if (!offset.x.isFinite() || !offset.y.isFinite()) return

            var invScaleX = 1f
            var invScaleY = 1f
            val targetW = target.size.width.toFloat()
            val targetH = target.size.height.toFloat()
            if (targetW > 1f && targetH > 1f) {
                val endXOnScreen = target.localToScreen(Offset(targetW, 0f))
                val endYOnScreen = target.localToScreen(Offset(0f, targetH))
                val sx = (endXOnScreen.x - originOnScreen.x) / targetW
                val sy = (endYOnScreen.y - originOnScreen.y) / targetH
                if (sx.isFinite() && sx > 0.05f && abs(sx - 1f) > 0.002f) invScaleX = 1f / sx
                if (sy.isFinite() && sy > 0.05f && abs(sy - 1f) > 0.002f) invScaleY = 1f / sy
            }

            val snappedX = offset.x.roundToInt().toFloat()
            val snappedY = offset.y.roundToInt().toFloat()
            withTransform({
                if (invScaleX != 1f || invScaleY != 1f) {
                    scale(invScaleX, invScaleY, pivot = Offset.Zero)
                }
                translate(-snappedX, -snappedY)
            }) {
                drawLayer(graphicsLayer)
            }
        }
    }

    private fun obtainInverseLayerScope(): InverseLayerScope {
        return inverseLayerScope?.apply { reset() }
            ?: InverseLayerScope().also { inverseLayerScope = it }
    }
}
