package ai.antigem.ui.designsystem

import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize

/** Both rectangles are in window pixels. The animated layer includes the shadow inset. */
internal fun popupAnchorOrigin(anchor: IntRect, offset: IntOffset, size: IntSize): TransformOrigin? {
    if (size.width <= 0 || size.height <= 0) return null
    return TransformOrigin(
        ((anchor.center.x - offset.x).toFloat() / size.width).coerceIn(0f, 1f),
        ((anchor.center.y - offset.y).toFloat() / size.height).coerceIn(0f, 1f)
    )
}
