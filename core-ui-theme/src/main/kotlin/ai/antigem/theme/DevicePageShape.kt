package ai.antigem.theme

import android.view.RoundedCorner
import android.view.ViewTreeObserver
import android.view.WindowInsets
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.runtime.Composable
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
 * The platform returns null for a corner that does not intersect the current window.
 */
@Composable
fun rememberDevicePageShape(): Shape {
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    val fallbackRadius = AntiGemDesign.radii.sheet
    val fallback = remember(fallbackRadius) { AbsoluteRoundedCornerShape(fallbackRadius) }

    fun readShape(insets: WindowInsets): Shape {
        fun radius(position: Int) = CornerSize(
            (insets.getRoundedCorner(position)?.radius ?: 0).toFloat()
        )
        return AbsoluteRoundedCornerShape(
            topLeft = radius(RoundedCorner.POSITION_TOP_LEFT),
            topRight = radius(RoundedCorner.POSITION_TOP_RIGHT),
            bottomRight = radius(RoundedCorner.POSITION_BOTTOM_RIGHT),
            bottomLeft = radius(RoundedCorner.POSITION_BOTTOM_LEFT)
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
