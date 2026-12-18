package ai.antigem.ui.designsystem

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.effects.lens
import kotlin.math.roundToInt

/**
 * Per-frame indicator geometry updated during the draw phase so [DsSlidingPillGlassOverlay]
 * follows press/drag animations with zero recomposition per frame.
 */
@Stable
internal class SlidingPillGeometry {
    var left by mutableFloatStateOf(0f)
    var top by mutableFloatStateOf(0f)
    var width by mutableFloatStateOf(0f)
    var height by mutableFloatStateOf(0f)
    var cornerRadiusPx by mutableFloatStateOf(0f)
    var liftProgress by mutableFloatStateOf(0f)

    fun update(left: Float, top: Float, width: Float, height: Float, cornerRadiusPx: Float, liftProgress: Float) {
        this.left = left
        this.top = top
        this.width = width
        this.height = height
        this.cornerRadiusPx = cornerRadiusPx
        this.liftProgress = liftProgress
    }
}

/**
 * Draws the solid resting indicator (and non-glass fallback rim).
 * When [glassLiftEnabled] is true, the resting solid fill fades completely out as [liftProgress]
 * rises so the captured track + icons remain clean beneath [DsSlidingPillGlassOverlay].
 */
internal fun DrawScope.drawSlidingPillSurface(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    radiusPx: Float,
    liftProgress: Float,
    isDark: Boolean,
    indicatorColor: Color,
    indicatorBorderColor: Color,
    hairlineWidthPx: Float,
    glassLiftEnabled: Boolean,
) {
    val corner = CornerRadius(radiusPx, radiusPx)
    val fillAlpha = if (glassLiftEnabled) (1f - liftProgress * 1.15f).coerceIn(0f, 1f) else 1f
    if (fillAlpha > 0.01f) {
        drawRoundRect(
            color = indicatorColor.copy(alpha = indicatorColor.alpha * fillAlpha),
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = corner,
        )
    }
    if (!glassLiftEnabled && liftProgress > 0.01f) {
        drawGlassSpecularRim(
            left = left,
            top = top,
            width = width,
            height = height,
            radiusPx = radiusPx,
            liftProgress = liftProgress,
            isDark = isDark,
        )
    } else if (indicatorBorderColor.alpha > 0f && fillAlpha > 0.01f) {
        drawRoundRect(
            color = indicatorBorderColor.copy(alpha = indicatorBorderColor.alpha * fillAlpha),
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = corner,
            style = Stroke(width = hairlineWidthPx),
        )
    }
}

private fun DrawScope.drawGlassSpecularRim(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    radiusPx: Float,
    liftProgress: Float,
    isDark: Boolean,
) {
    val primaryAlpha = (if (isDark) 0.74f else 0.94f) * liftProgress
    val secondaryAlpha = (if (isDark) 0.45f else 0.62f) * liftProgress
    val midAlpha = (if (isDark) 0.05f else 0.08f) * liftProgress
    val rimBrush = Brush.linearGradient(
        0.00f to Color.White.copy(alpha = primaryAlpha),
        0.24f to Color.White.copy(alpha = primaryAlpha * 0.24f),
        0.48f to Color.White.copy(alpha = midAlpha),
        0.54f to Color.White.copy(alpha = midAlpha),
        0.78f to Color.White.copy(alpha = secondaryAlpha * 0.28f),
        1.00f to Color.White.copy(alpha = secondaryAlpha),
        start = Offset(left, top),
        end = Offset(left + width, top + height),
    )
    drawRoundRect(
        brush = rimBrush,
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = CornerRadius(radiusPx, radiusPx),
        style = Stroke(width = 1.15.dp.toPx()),
    )
}

/**
 * Sibling optical glass loupe layer rendered ABOVE the captured track + icons/labels.
 * Provides live optical magnification (loupe zoom), convex edge lens refraction with chromatic
 * dispersion, a soft directional drop shadow outside the pill, and a specular glass rim.
 * Remains completely transparent and bypasses Backdrop shader work while resting (`liftProgress <= 0.01`).
 */
@Composable
internal fun DsSlidingPillGlassOverlay(
    backdrop: LayerBackdrop,
    geometry: SlidingPillGeometry,
    isDark: Boolean,
    plusMode: Boolean,
) {
    val ambientPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }
    val contactPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }

    Box(
        modifier = Modifier
            .layout { measurable, _ ->
                val w = geometry.width.roundToInt().coerceAtLeast(0)
                val h = geometry.height.roundToInt().coerceAtLeast(0)
                val placeable = measurable.measure(Constraints.fixed(w, h))
                layout(0, 0) { placeable.place(0, 0) }
            }
            .graphicsLayer {
                translationX = geometry.left
                translationY = geometry.top
                alpha = geometry.liftProgress.coerceIn(0f, 1f)
            }
            .drawBehind {
                val lift = geometry.liftProgress.coerceIn(0f, 1f)
                if (lift > 0.01f && size.width > 0f && size.height > 0f) {
                    val r = geometry.cornerRadiusPx.coerceAtMost(size.height / 2f)
                    val ambientBlur = (8.dp.toPx() * lift).coerceAtLeast(0.5f)
                    val ambientDy = 2.5.dp.toPx() * lift
                    val contactBlur = (2.5.dp.toPx() * lift).coerceAtLeast(0.5f)
                    val contactDy = 0.75.dp.toPx() * lift
                    drawIntoCanvas { canvas ->
                        ambientPaint.color = Color.Black.copy(alpha = (if (isDark) 0.36f else 0.14f) * lift).toArgb()
                        ambientPaint.maskFilter = BlurMaskFilter(ambientBlur, BlurMaskFilter.Blur.NORMAL)
                        canvas.nativeCanvas.drawRoundRect(
                            0f,
                            ambientDy,
                            size.width,
                            size.height + ambientDy,
                            r,
                            r,
                            ambientPaint,
                        )
                        contactPaint.color = Color.Black.copy(alpha = (if (isDark) 0.22f else 0.07f) * lift).toArgb()
                        contactPaint.maskFilter = BlurMaskFilter(contactBlur, BlurMaskFilter.Blur.NORMAL)
                        canvas.nativeCanvas.drawRoundRect(
                            0f,
                            contactDy,
                            size.width,
                            size.height + contactDy,
                            r,
                            r,
                            contactPaint,
                        )
                    }
                }
            }
            .drawBackdrop(
                backdrop = backdrop,
                shape = { RoundedCornerShape(geometry.cornerRadiusPx) },
                shadow = null,
                innerShadow = null,
                highlight = null,
                effects = {
                    val lift = geometry.liftProgress.coerceIn(0f, 1f)
                    if (lift > 0.01f && size.minDimension >= 4f) {
                        colorControls(
                            brightness = if (isDark) 0.04f else 0.03f,
                            contrast = 1.05f,
                            saturation = if (plusMode) 1.38f else 1.28f,
                        )
                        val maxLens = (size.minDimension * 0.46f).coerceAtLeast(1f)
                        val lensHeight = (size.minDimension * 0.34f * lift).coerceIn(1f, maxLens)
                        val lensAmount = (size.minDimension * 0.72f * lift).coerceAtLeast(1f)
                        lens(
                            refractionHeight = lensHeight,
                            refractionAmount = lensAmount,
                            depthEffect = true,
                            chromaticAberration = true,
                        )
                    }
                },
                onDrawBackdrop = { drawBackdrop ->
                    val lift = geometry.liftProgress.coerceIn(0f, 1f)
                    if (lift > 0.01f && size.width > 0f && size.height > 0f) {
                        val zoom = 1f + 0.14f * lift
                        scale(scaleX = zoom, scaleY = zoom, pivot = center) {
                            drawBackdrop()
                        }
                    }
                },
                onDrawSurface = {
                    val lift = geometry.liftProgress.coerceIn(0f, 1f)
                    if (lift > 0.01f && size.width > 0f && size.height > 0f) {
                        val topSheen = (if (isDark) 0.10f else 0.20f) * lift
                        val midSheen = (if (isDark) 0.02f else 0.04f) * lift
                        val bottomSheen = (if (isDark) 0.06f else 0.10f) * lift
                        drawRect(
                            brush = Brush.verticalGradient(
                                0.00f to Color.White.copy(alpha = topSheen),
                                0.45f to Color.White.copy(alpha = midSheen),
                                1.00f to Color.White.copy(alpha = bottomSheen),
                            ),
                        )
                        drawGlassSpecularRim(
                            left = 0f,
                            top = 0f,
                            width = size.width,
                            height = size.height,
                            radiusPx = geometry.cornerRadiusPx.coerceAtMost(size.height / 2f),
                            liftProgress = lift,
                            isDark = isDark,
                        )
                    }
                },
            ),
    )
}
