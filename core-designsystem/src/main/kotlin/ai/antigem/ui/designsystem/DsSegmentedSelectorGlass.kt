package ai.antigem.ui.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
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
 * Draws the solid resting indicator, elevation halo, and directional specular rim.
 * When [glassLiftEnabled] is true, the solid fill cross-fades out as [liftProgress] rises so
 * [DsSlidingPillGlassOverlay] reveals live Kyant Backdrop refraction during press/drag.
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
    if (liftProgress > 0.01f) {
        val haloPad = 2.5.dp.toPx() * liftProgress
        drawRoundRect(
            color = Color.Black.copy(alpha = (if (isDark) 0.28f else 0.12f) * liftProgress),
            topLeft = Offset(left - haloPad * 0.5f, top + 1.5.dp.toPx() * liftProgress),
            size = Size(width + haloPad, height + haloPad),
            cornerRadius = CornerRadius(radiusPx + haloPad * 0.5f, radiusPx + haloPad * 0.5f),
        )
    }
    val fillAlpha = if (glassLiftEnabled) (1f - liftProgress * 0.90f).coerceIn(0f, 1f) else 1f
    if (fillAlpha > 0.01f) {
        drawRoundRect(
            color = indicatorColor.copy(alpha = indicatorColor.alpha * fillAlpha),
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = corner,
        )
    }
    if (liftProgress > 0.01f) {
        val primaryAlpha = (if (isDark) 0.72f else 0.90f) * liftProgress
        val secondaryAlpha = (if (isDark) 0.44f else 0.60f) * liftProgress
        val midAlpha = (if (isDark) 0.04f else 0.06f) * liftProgress
        val rimBrush = Brush.linearGradient(
            0.00f to Color.White.copy(alpha = primaryAlpha),
            0.24f to Color.White.copy(alpha = primaryAlpha * 0.22f),
            0.48f to Color.White.copy(alpha = midAlpha),
            0.54f to Color.White.copy(alpha = midAlpha),
            0.78f to Color.White.copy(alpha = secondaryAlpha * 0.26f),
            1.00f to Color.White.copy(alpha = secondaryAlpha),
            start = Offset(left, top),
            end = Offset(left + width, top + height),
        )
        drawRoundRect(
            brush = rimBrush,
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = corner,
            style = Stroke(width = 1.15.dp.toPx()),
        )
    } else if (indicatorBorderColor.alpha > 0f) {
        drawRoundRect(
            color = indicatorBorderColor,
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = corner,
            style = Stroke(width = hairlineWidthPx),
        )
    }
}

/**
 * Sibling optical lens layer for the lifted sliding-selector pill.
 * Remains completely transparent and bypasses Backdrop shader work while resting (`liftProgress <= 0.01`).
 * Must be placed as a sibling of the `layerBackdrop(backdrop)` source track.
 */
@Composable
internal fun DsSlidingPillGlassOverlay(
    backdrop: LayerBackdrop,
    geometry: SlidingPillGeometry,
    isDark: Boolean,
    plusMode: Boolean,
) {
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
            .drawBackdrop(
                backdrop = backdrop,
                shape = { RoundedCornerShape(geometry.cornerRadiusPx) },
                shadow = null,
                innerShadow = null,
                highlight = null,
                effects = {
                    val lift = geometry.liftProgress.coerceIn(0f, 1f)
                    if (lift > 0.01f && size.minDimension >= 4f) {
                        colorControls(brightness = if (isDark) 0.04f else 0.02f, contrast = 1.04f, saturation = 1.35f)
                        blur((2.dp.toPx() * lift).coerceAtLeast(0.5f))
                        val maxLens = (size.minDimension / 2f).coerceAtLeast(1f)
                        val lensHeight = (size.minDimension * 0.28f * lift).coerceIn(1f, maxLens)
                        val lensAmount = (size.minDimension * 0.55f * lift).coerceAtLeast(1f)
                        lens(
                            refractionHeight = lensHeight,
                            refractionAmount = lensAmount,
                            depthEffect = true,
                            chromaticAberration = plusMode,
                        )
                    }
                },
                onDrawBackdrop = { drawBackdrop ->
                    if (geometry.liftProgress > 0.01f && size.width > 0f && size.height > 0f) drawBackdrop()
                },
                onDrawSurface = {
                    val lift = geometry.liftProgress.coerceIn(0f, 1f)
                    if (lift > 0.01f) {
                        val tint = if (isDark) Color.White.copy(alpha = 0.08f * lift) else Color.White.copy(alpha = 0.22f * lift)
                        drawRect(tint)
                    }
                },
            ),
    )
}
