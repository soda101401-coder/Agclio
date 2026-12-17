package ai.antigem.ui.designsystem

import androidx.compose.ui.graphics.GraphicsLayerScope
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


/** Rendered card bounds without the shadow inset, computed only during popup placement. */
internal data class PopupMorphTarget(
    val origin: TransformOrigin,
    val closedScaleX: Float,
    val closedScaleY: Float,
    val closedShiftX: Float,
    val closedShiftY: Float,
)

internal fun popupMorphTarget(anchor: IntRect, offset: IntOffset, size: IntSize, inset: Int): PopupMorphTarget? {
    val width = size.width - inset * 2
    val height = size.height - inset * 2
    if (width <= 0 || height <= 0 || anchor.width <= 0 || anchor.height <= 0) return null
    val origin = popupAnchorOrigin(anchor, offset, size) ?: return null
    val scaleX = (anchor.width.toFloat() / width).coerceAtMost(1f)
    val scaleY = (anchor.height.toFloat() / height).coerceAtMost(1f)
    val pivotX = origin.pivotFractionX * size.width
    val pivotY = origin.pivotFractionY * size.height
    // Android Popup clips at its own window bounds. Land as near the trigger as that window can draw.
    val halfWidth = width * scaleX / 2f
    val halfHeight = height * scaleY / 2f
    val centerX = (anchor.center.x - offset.x).toFloat().coerceIn(halfWidth, size.width - halfWidth)
    val centerY = (anchor.center.y - offset.y).toFloat().coerceIn(halfHeight, size.height - halfHeight)
    return PopupMorphTarget(
        origin = origin,
        closedScaleX = scaleX,
        closedScaleY = scaleY,
        closedShiftX = centerX - (pivotX + (size.width / 2f - pivotX) * scaleX),
        closedShiftY = centerY - (pivotY + (size.height / 2f - pivotY) * scaleY),
    )
}

/** Reuse the existing two axes as progress, including spring overshoot and mid-flight reversal. */
internal fun GraphicsLayerScope.applyPopupMorph(
    target: PopupMorphTarget,
    x: Float,
    y: Float,
    startX: Float,
    startY: Float,
) {
    val openX = (x - startX) / (1f - startX)
    val openY = (y - startY) / (1f - startY)
    transformOrigin = target.origin
    scaleX = (target.closedScaleX + (1f - target.closedScaleX) * openX).coerceAtLeast(0.01f)
    scaleY = (target.closedScaleY + (1f - target.closedScaleY) * openY).coerceAtLeast(0.01f)
    translationX = target.closedShiftX * (1f - openX.coerceIn(0f, 1f))
    translationY = target.closedShiftY * (1f - openY.coerceIn(0f, 1f))
}
