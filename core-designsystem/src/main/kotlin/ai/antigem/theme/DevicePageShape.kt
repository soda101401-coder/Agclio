package ai.antigem.theme

import android.view.RoundedCorner
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView

/**
 * Physical window corners, not component radii. Keep absolute left/right positions in RTL.
 * Falls back to [AgclioDesign.radii.sheet] (28.dp) when hardware rounded corners are 0 or null.
 */
private data class WindowPageShape(val view: View, val shape: Shape)
private val LocalDevicePageShape = compositionLocalOf<WindowPageShape?> { null }

@Composable
fun ProvideDevicePageShape(content: @Composable () -> Unit) {
    val view = LocalView.current
    val shape = observeDevicePageShape()
    CompositionLocalProvider(LocalDevicePageShape provides WindowPageShape(view, shape), content = content)
}

@Composable
fun rememberDevicePageShape(): Shape {
    val view = LocalView.current
    val shared = LocalDevicePageShape.current
    return if (shared?.view === view) shared.shape else observeDevicePageShape()
}

@Composable
private fun observeDevicePageShape(): Shape {
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    val fallbackRadius = AgclioDesign.radii.sheet
    val fallback = remember(fallbackRadius) { AbsoluteRoundedCornerShape(fallbackRadius) }

    fun readShape(insets: WindowInsets): Shape {
        val topLeftPx = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
        val topRightPx = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0
        val bottomRightPx = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0
        val bottomLeftPx = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0
        if (topLeftPx <= 0 && topRightPx <= 0 && bottomRightPx <= 0 && bottomLeftPx <= 0) {
            return fallback
        }
        fun cornerSize(px: Int): CornerSize =
            if (px > 0) CornerSize(px.toFloat()) else CornerSize(fallbackRadius)
        return AbsoluteRoundedCornerShape(
            topLeft = cornerSize(topLeftPx),
            topRight = cornerSize(topRightPx),
            bottomRight = cornerSize(bottomRightPx),
            bottomLeft = cornerSize(bottomLeftPx)
        )
    }

    var shape by remember(view, configuration, fallback) {
        mutableStateOf(view.rootWindowInsets?.let(::readShape) ?: fallback)
    }
    // Observe layout changes without replacing the host's existing insets listener.
    // The resulting shape is cached; gesture frames only use the cached outline.
    DisposableEffect(view, configuration, fallback) {
        var previousInsets = view.rootWindowInsets
        fun refreshShape() {
            val insets = view.rootWindowInsets ?: return
            if (insets == previousInsets) return
            previousInsets = insets
            val next = readShape(insets)
            if (shape != next) shape = next
        }
        val listener = ViewTreeObserver.OnGlobalLayoutListener { refreshShape() }
        val observer = view.viewTreeObserver
        observer.addOnGlobalLayoutListener(listener)
        previousInsets?.let { shape = readShape(it) }
        onDispose {
            if (observer.isAlive) observer.removeOnGlobalLayoutListener(listener)
            else view.viewTreeObserver.removeOnGlobalLayoutListener(listener)
        }
    }
    return shape
}
