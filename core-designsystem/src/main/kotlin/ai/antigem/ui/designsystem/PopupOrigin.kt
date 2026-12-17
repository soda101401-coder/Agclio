package ai.antigem.ui.designsystem

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.Shader
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.pow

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

/**
 * Anchor rectangle projected into the un-insetted card coordinate space for JELLY-only
 * single-container Container Transform morphing across all 9 anchor alignments
 * (corners, top-center, bottom-center, and dead-center).
 */
internal data class PopupContainerBounds(
    val anchorLeft: Float,
    val anchorTop: Float,
    val anchorWidth: Float,
    val anchorHeight: Float,
    val cardWidth: Float,
    val cardHeight: Float,
    val alignX: Float,
    val alignY: Float,
)

internal data class PopupContainerFrame(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val radius: Float,
)

internal fun popupContainerBounds(
    anchor: IntRect,
    offset: IntOffset,
    size: IntSize,
    inset: Int,
): PopupContainerBounds? {
    val cardWidth = (size.width - inset * 2).toFloat()
    val cardHeight = (size.height - inset * 2).toFloat()
    if (cardWidth <= 0f || cardHeight <= 0f || anchor.width <= 0 || anchor.height <= 0) return null
    val dockedW = anchor.width.toFloat().coerceAtMost(cardWidth)
    val dockedH = anchor.height.toFloat().coerceAtMost(cardHeight)
    val spanX = (cardWidth - dockedW).coerceAtLeast(0f)
    val spanY = (cardHeight - dockedH).coerceAtLeast(0f)
    val anchorLeft = (anchor.left - offset.x - inset).toFloat().coerceIn(0f, spanX)
    val anchorTop = (anchor.top - offset.y - inset).toFloat().coerceIn(0f, spanY)
    val alignX = if (spanX > 0.5f) (anchorLeft / spanX).coerceIn(0f, 1f) else 0.5f
    val alignY = if (spanY > 0.5f) (anchorTop / spanY).coerceIn(0f, 1f) else 0.5f
    return PopupContainerBounds(
        anchorLeft = anchorLeft,
        anchorTop = anchorTop,
        anchorWidth = dockedW,
        anchorHeight = dockedH,
        cardWidth = cardWidth,
        cardHeight = cardHeight,
        alignX = alignX,
        alignY = alignY,
    )
}

internal fun popupContainerFrame(
    bounds: PopupContainerBounds,
    progress: Float,
    openRadiusPx: Float,
): PopupContainerFrame {
    val p = progress.coerceIn(0f, 1.04f)
    val clamped = p.coerceIn(0f, 1f)
    val width = (bounds.anchorWidth + (bounds.cardWidth - bounds.anchorWidth) * p).coerceAtLeast(1f)
    val height = (bounds.anchorHeight + (bounds.cardHeight - bounds.anchorHeight) * p).coerceAtLeast(1f)
    val left = bounds.anchorLeft * (1f - clamped)
    val top = bounds.anchorTop * (1f - clamped)
    val dockedRadius = minOf(bounds.anchorWidth, bounds.anchorHeight) * 0.5f
    val radius = dockedRadius + (openRadiusPx - dockedRadius) * clamped.pow(0.7f)
    return PopupContainerFrame(left = left, top = top, width = width, height = height, radius = radius)
}

internal fun jellyShellAlpha(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    return if (p < 0.16f) (p / 0.16f).coerceIn(0f, 1f) else 1f
}

internal fun jellyFadeThroughContentAlpha(progress: Float, closing: Boolean): Float {
    val p = progress.coerceIn(0f, 1f)
    return if (closing) {
        val phase = ((p - 0.56f) / 0.44f).coerceIn(0f, 1f)
        phase.pow(1.15f)
    } else {
        val phase = ((p - 0.18f) / 0.66f).coerceIn(0f, 1f)
        1f - (1f - phase).pow(4)
    }
}

internal fun jellyFadeThroughContentBlurPx(progress: Float, closing: Boolean, maxBlurPx: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    if (p <= 0.01f || p >= 0.985f || maxBlurPx <= 0f) return 0f
    return if (closing) {
        val phase = ((p - 0.56f) / 0.44f).coerceIn(0f, 1f)
        (1f - phase) * maxBlurPx
    } else {
        val phase = ((p - 0.18f) / 0.66f).coerceIn(0f, 1f)
        (1f - phase) * (maxBlurPx * 0.85f)
    }
}

private data class JellyContainerClipShape(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val radius: Float,
) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val r = radius.coerceAtLeast(0f)
        return Outline.Rounded(
            RoundRect(
                left = left.coerceIn(0f, size.width),
                top = top.coerceIn(0f, size.height),
                right = right.coerceIn(0f, size.width),
                bottom = bottom.coerceIn(0f, size.height),
                cornerRadius = CornerRadius(r, r),
            )
        )
    }
}

/**
 * Draw-phase JELLY-only single-container clip: morphs the rounded-rect silhouette between the
 * anchor trigger and the full card with zero recomposition and zero trapezoidal distortion.
 */
internal fun Modifier.dsJellyContainerClip(
    boundsProvider: () -> PopupContainerBounds?,
    progressProvider: () -> Float,
    openRadius: Dp,
    visible: () -> Boolean = { true },
): Modifier = graphicsLayer {
    if (!visible()) {
        alpha = 0f
        return@graphicsLayer
    }
    val bounds = boundsProvider() ?: run {
        alpha = 0f
        return@graphicsLayer
    }
    val progress = progressProvider()
    alpha = jellyShellAlpha(progress)
    // At rest the original surface keeps drawing into its reserved outer shadow inset.
    if (progress >= 1f) return@graphicsLayer
    val frame = popupContainerFrame(bounds, progress, openRadius.toPx())
    clip = true
    shape = JellyContainerClipShape(
        left = frame.left,
        top = frame.top,
        right = frame.left + frame.width,
        bottom = frame.top + frame.height,
        radius = frame.radius,
    )
}

/**
 * Draw-phase JELLY-only Fade-Through for inner menu content: keeps full natural text width
 * (never squished), gently scales around the anchor alignment, and applies short native GPU blur
 * only during mid-flight transitions (null at rest).
 */
internal fun Modifier.dsJellyContentFadeThrough(
    boundsProvider: () -> PopupContainerBounds?,
    progressProvider: () -> Float,
    closingProvider: () -> Boolean,
    maxBlur: Dp = 6.dp,
): Modifier = graphicsLayer {
    val bounds = boundsProvider() ?: return@graphicsLayer
    val progress = progressProvider()
    val closing = closingProvider()
    val contentAlpha = jellyFadeThroughContentAlpha(progress, closing)
    val blurPx = jellyFadeThroughContentBlurPx(progress, closing, maxBlur.toPx())
    val scale = 0.95f + 0.05f * contentAlpha
    transformOrigin = TransformOrigin(bounds.alignX, bounds.alignY)
    scaleX = scale
    scaleY = scale
    alpha = contentAlpha
    renderEffect = if (blurPx >= 0.5f) {
        AndroidRenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP).asComposeRenderEffect()
    } else {
        null
    }
}
