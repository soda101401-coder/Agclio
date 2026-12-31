package com.agclio.ui.team

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin

/** Compensate for the retained side/top pivot so the rendered centre, rather
 * than only the pivot, actually reaches the source at both endpoints. */
internal fun teamDotContextAnchorTranslation(
    anchor: Offset, bounds: Rect, pivot: TransformOrigin,
    progressX: Float, progressY: Float, scaleX: Float, scaleY: Float,
): Offset {
    val centre = bounds.center
    val pivotPoint = Offset(bounds.left + bounds.width * pivot.pivotFractionX,
        bounds.top + bounds.height * pivot.pivotFractionY)
    return Offset(
        (anchor.x - centre.x) * (1f - progressX) + (centre.x - pivotPoint.x) * (1f - scaleX),
        (anchor.y - centre.y) * (1f - progressY) + (centre.y - pivotPoint.y) * (1f - scaleY),
    )
}

/** A plain text preview may lift the real body only if its rendered dimensions
 * match the actual source. For voice, rich content, or clipped previews the
 * original remains visible under the scrim. */
internal fun canLiftDotBubble(source: Rect?, measured: Rect): Boolean =
    source != null && source.width.isFinite() && source.height.isFinite() &&
        source.width > 0f && source.height > 0f &&
        kotlin.math.abs(source.width - measured.width) <= 1f &&
        kotlin.math.abs(source.height - measured.height) <= 1f
