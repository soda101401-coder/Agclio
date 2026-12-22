package ai.antigem.ui.designsystem

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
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
): PopupContainerFrame = popupContainerFrame(
    bounds = bounds,
    progressX = progress,
    progressY = progress,
    openRadiusPx = openRadiusPx,
)

/**
 * Dual-axis fluid droplet container frame: X and Y morph independently from the anchor pill to the
 * full card; corners lag by geometry progress rather than Prism's time-delayed corner spring.
 */
internal fun popupContainerFrame(
    bounds: PopupContainerBounds,
    progressX: Float,
    progressY: Float,
    openRadiusPx: Float,
): PopupContainerFrame {
    val clampedX = progressX.coerceIn(0f, 1f)
    val clampedY = progressY.coerceIn(0f, 1f)
    val width = (bounds.anchorWidth + (bounds.cardWidth - bounds.anchorWidth) * clampedX).coerceAtLeast(1f)
    val height = (bounds.anchorHeight + (bounds.cardHeight - bounds.anchorHeight) * clampedY).coerceAtLeast(1f)
    val left = bounds.anchorLeft * (1f - clampedX)
    val top = bounds.anchorTop * (1f - clampedY)
    val dockedRadius = minOf(bounds.anchorWidth, bounds.anchorHeight) * 0.5f
    // Keep the pill corners briefly without a separate timer that would restart on reversal.
    val combinedProgress = minOf(clampedX, clampedY)
    val cornerProgress = ((combinedProgress - 0.14f) / 0.86f).coerceIn(0f, 1f)
    val maxValidRadius = minOf(width, height) * 0.5f
    val radius = (dockedRadius + (openRadiusPx - dockedRadius) * cornerProgress).coerceAtMost(maxValidRadius)
    return PopupContainerFrame(left = left, top = top, width = width, height = height, radius = radius)
}

/**
 * Preserves underdamped spring overshoot (`progress > 1.0`) as a subtle elastic scale breathe
 * around the anchor pivot instead of clipping into a hard wall at `1.0`.
 */
internal fun popupContainerOvershootScale(progress: Float): Float {
    val overshoot = (progress - 1f).coerceAtLeast(0f)
    return (1f + overshoot * 0.55f).coerceAtMost(1.07f)
}

/**
 * Reversal-safe elastic vertical momentum offset for iOS droplet expansion and retraction:
 * peaks smoothly mid-flight and continues through underdamped spring overshoot, landing at exact 0
 * at both `progressY == 0` (docked on trigger) and `progressY == 1` (settled card).
 */
internal fun popupDropletMomentumY(
    bounds: PopupContainerBounds,
    progressY: Float,
    maxDipPx: Float,
): Float {
    val direction = (0.5f - bounds.alignY) * 2f
    if (direction == 0f || maxDipPx <= 0f) return 0f
    val spanY = (bounds.cardHeight - bounds.anchorHeight).coerceAtLeast(0f)
    val amplitude = (spanY * 0.055f).coerceAtMost(maxDipPx)
    val p = progressY.coerceIn(0f, 1f)
    val arc = 4f * p * (1f - p)
    val overshoot = (progressY - 1f).coerceAtLeast(0f)
    return amplitude * direction * (arc * 0.65f + overshoot * 1.6f)
}

internal fun jellyShellAlpha(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    return if (p < 0.16f) (p / 0.16f).coerceIn(0f, 1f) else 1f
}

internal fun jellyFadeThroughContentAlpha(progress: Float, closing: Boolean): Float {
    val p = progress.coerceIn(0f, 1f)
    return if (closing) {
        val phase = ((p - 0.68f) / 0.32f).coerceIn(0f, 1f)
        phase.pow(1.25f)
    } else {
        val phase = ((p - 0.18f) / 0.66f).coerceIn(0f, 1f)
        1f - (1f - phase).pow(4)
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
 * Draw-phase JELLY-only dual-axis droplet clip: morphs the rounded-rect silhouette between the
 * anchor trigger and the full card with independent X/Y fluid springs, preserves underdamped
 * overshoot (`progress > 1.0`) via anchor-pivoted scale breathing, and draws a continuous angular
 * specular rim that smoothly crossfades out on settle (zero flat white outline pop-off).
 */
internal fun Modifier.dsJellyContainerClip(
    boundsProvider: () -> PopupContainerBounds?,
    progressProvider: () -> Float,
    openRadius: Dp,
    visible: () -> Boolean = { true },
    settledProvider: () -> Boolean = { false },
    progressXProvider: () -> Float = progressProvider,
    isDark: Boolean = true,
): Modifier = this
    .graphicsLayer {
        if (!visible()) {
            alpha = 0f
            return@graphicsLayer
        }
        val bounds = boundsProvider() ?: run {
            alpha = 0f
            return@graphicsLayer
        }
        val progressX = progressXProvider()
        val progressY = progressProvider()
        val shellDriver = maxOf(progressX, progressY)
        alpha = jellyShellAlpha(shellDriver)

        // Unclipped outer transform layer: overshoot breathe and liquid momentum move card and shadow as one body.
        transformOrigin = TransformOrigin(bounds.alignX, bounds.alignY)
        scaleX = popupContainerOvershootScale(progressX)
        scaleY = popupContainerOvershootScale(progressY)
        translationY = popupDropletMomentumY(bounds, progressY, maxDipPx = 18.dp.toPx())
        clip = false
    }
    .drawWithCache {
        val shadowBlurPx = 22.dp.toPx().coerceAtLeast(1f)
        val shadowOffsetYPx = 8.dp.toPx()
        val baseShadowAlpha = if (isDark) 0.20f else 0.09f
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.Black.toArgb()
            maskFilter = BlurMaskFilter(shadowBlurPx, BlurMaskFilter.Blur.NORMAL)
        }
        val shadowCutout = Path()
        val openRadiusPx = openRadius.toPx()
        onDrawBehind {
            if (!visible()) return@onDrawBehind
            val bounds = boundsProvider() ?: return@onDrawBehind
            val progressX = progressXProvider()
            val progressY = progressProvider()
            val shadowStrength = minOf(progressX, progressY).coerceIn(0f, 1f)
            if (shadowStrength <= 0.01f) return@onDrawBehind
            val settled = progressX >= 0.999f && progressY >= 0.999f && settledProvider()
            val frame = if (settled) {
                PopupContainerFrame(0f, 0f, size.width, size.height, openRadiusPx.coerceAtMost(minOf(size.width, size.height) * 0.5f))
            } else {
                popupContainerFrame(bounds, progressX, progressY, openRadiusPx)
            }
            shadowPaint.alpha = (baseShadowAlpha * shadowStrength * 255f).toInt().coerceIn(0, 255)
            shadowCutout.reset()
            shadowCutout.addRoundRect(
                RoundRect(
                    left = frame.left,
                    top = frame.top,
                    right = frame.left + frame.width,
                    bottom = frame.top + frame.height,
                    cornerRadius = CornerRadius(frame.radius, frame.radius),
                )
            )
            clipPath(shadowCutout, clipOp = ClipOp.Difference) {
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawRoundRect(
                        frame.left,
                        frame.top + shadowOffsetYPx * shadowStrength,
                        frame.left + frame.width,
                        frame.top + frame.height + shadowOffsetYPx * shadowStrength,
                        frame.radius,
                        frame.radius,
                        shadowPaint,
                    )
                }
            }
        }
    }
    .graphicsLayer {
        if (!visible()) return@graphicsLayer
        val bounds = boundsProvider() ?: return@graphicsLayer
        val progressX = progressXProvider()
        val progressY = progressProvider()
        // Clip only the inner card surface during morph; outer shadow stays unclipped and continuous.
        if (progressX >= 0.999f && progressY >= 0.999f && settledProvider()) return@graphicsLayer
        val frame = popupContainerFrame(bounds, progressX, progressY, openRadius.toPx())
        clip = true
        shape = JellyContainerClipShape(
            left = frame.left,
            top = frame.top,
            right = frame.left + frame.width,
            bottom = frame.top + frame.height,
            radius = frame.radius,
        )
    }
    .drawWithContent {
        drawContent()
        if (!visible()) return@drawWithContent
        val bounds = boundsProvider() ?: return@drawWithContent
        val progressX = progressXProvider()
        val progressY = progressProvider()
        val settled = progressX >= 0.999f && progressY >= 0.999f && settledProvider()
        if (settled) return@drawWithContent
        val combined = minOf(progressX, progressY).coerceIn(0f, 1f)
        val shellDriver = maxOf(progressX, progressY).coerceIn(0f, 1f)
        // Smoothly fade the dynamic morph specular rim as the silhouette merges into the resting card rim.
        val morphRimStrength = (1f - ((combined - 0.78f) / 0.22f).coerceIn(0f, 1f)) * jellyShellAlpha(shellDriver)
        if (morphRimStrength <= 0.01f) return@drawWithContent
        val frame = popupContainerFrame(bounds, progressX, progressY, openRadius.toPx())
        val strokePx = 1.dp.toPx()
        val rimBrush = dsSpecularRimBrush(
            start = Offset(frame.left, frame.top),
            end = Offset(frame.left + frame.width, frame.top + frame.height),
            isDark = isDark,
            intensity = morphRimStrength * 0.9f,
        )
        drawRoundRect(
            brush = rimBrush,
            topLeft = Offset(frame.left + strokePx * 0.5f, frame.top + strokePx * 0.5f),
            size = Size(
                (frame.width - strokePx).coerceAtLeast(1f),
                (frame.height - strokePx).coerceAtLeast(1f),
            ),
            cornerRadius = CornerRadius(
                (frame.radius - strokePx * 0.5f).coerceAtLeast(0f),
                (frame.radius - strokePx * 0.5f).coerceAtLeast(0f),
            ),
            style = Stroke(width = strokePx),
            blendMode = BlendMode.Screen,
        )
    }

/**
 * Draw-phase JELLY-only Fade-Through for inner menu content: keeps full natural text width
 * (never squished) and gently scales/fades around the anchor alignment with zero offscreen
 * RenderEffect blur allocations.
 */
internal fun Modifier.dsJellyContentFadeThrough(
    boundsProvider: () -> PopupContainerBounds?,
    progressProvider: () -> Float,
    closingProvider: () -> Boolean,
): Modifier = graphicsLayer {
    val bounds = boundsProvider() ?: return@graphicsLayer
    val progress = progressProvider()
    val closing = closingProvider()
    val contentAlpha = jellyFadeThroughContentAlpha(progress, closing)
    val scale = 0.88f + 0.12f * contentAlpha
    transformOrigin = TransformOrigin(bounds.alignX, bounds.alignY)
    scaleX = scale
    scaleY = scale
    alpha = contentAlpha
}
