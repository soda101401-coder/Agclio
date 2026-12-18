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
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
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
    val primaryAlpha = (if (isDark) 0.78f else 0.96f) * liftProgress
    val secondaryAlpha = (if (isDark) 0.48f else 0.66f) * liftProgress
    val midAlpha = (if (isDark) 0.08f else 0.12f) * liftProgress
    val rimBrush = Brush.linearGradient(
        0.00f to Color.White.copy(alpha = primaryAlpha),
        0.22f to Color.White.copy(alpha = primaryAlpha * 0.28f),
        0.48f to Color.White.copy(alpha = midAlpha),
        0.54f to Color.White.copy(alpha = midAlpha),
        0.78f to Color.White.copy(alpha = secondaryAlpha * 0.30f),
        1.00f to Color.White.copy(alpha = secondaryAlpha),
        start = Offset(left, top),
        end = Offset(left + width, top + height),
    )
    drawRoundRect(
        brush = rimBrush,
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = CornerRadius(radiusPx, radiusPx),
        style = Stroke(width = 1.1.dp.toPx()),
    )
}

/**
 * Draws a delicate rainbow prismatic dispersion fringe tucked right inside the curved glass bevel
 * shoulders (strongest at the four rounded corners, fading cleanly along flat center edges) to
 * complement the GPU lens chromatic aberration on both colorful and neutral light/dark tracks.
 */
private fun DrawScope.drawPrismaticBevelDispersion(
    width: Float,
    height: Float,
    radiusPx: Float,
    liftProgress: Float,
    isDark: Boolean,
) {
    val inset = 1.4.dp.toPx()
    val strokeW = 2.1.dp.toPx()
    val innerW = (width - inset * 2f).coerceAtLeast(1f)
    val innerH = (height - inset * 2f).coerceAtLeast(1f)
    val innerR = (radiusPx - inset).coerceAtLeast(0f)
    val peak = (if (isDark) 0.44f else 0.30f) * liftProgress
    val blend = if (isDark) BlendMode.Screen else BlendMode.SrcOver
    val center = Offset(width * 0.5f, height * 0.5f)
    val dispersionBrush = Brush.sweepGradient(
        0.00f to Color(0xFF38BDF8).copy(alpha = peak * 0.90f), // right shoulder cyan
        0.08f to Color(0xFF818CF8).copy(alpha = peak * 0.95f), // bottom-right indigo
        0.16f to Color(0xFFF472B6).copy(alpha = peak * 0.65f), // bottom-right magenta
        0.25f to Color.Transparent,                             // bottom flat center clear
        0.34f to Color(0xFF34D399).copy(alpha = peak * 0.70f), // bottom-left emerald
        0.42f to Color(0xFF38BDF8).copy(alpha = peak * 0.95f), // bottom-left sky
        0.50f to Color(0xFFA78BFA).copy(alpha = peak * 0.88f), // left shoulder violet
        0.58f to Color(0xFFFB923C).copy(alpha = peak * 0.92f), // top-left warm amber
        0.66f to Color(0xFFFACC15).copy(alpha = peak * 0.65f), // top-left gold
        0.75f to Color.Transparent,                             // top flat center clear
        0.84f to Color(0xFF34D399).copy(alpha = peak * 0.72f), // top-right mint
        0.92f to Color(0xFF60A5FA).copy(alpha = peak * 0.95f), // top-right blue
        1.00f to Color(0xFF38BDF8).copy(alpha = peak * 0.90f), // wrap to right shoulder
        center = center,
    )
    drawRoundRect(
        brush = dispersionBrush,
        topLeft = Offset(inset, inset),
        size = Size(innerW, innerH),
        cornerRadius = CornerRadius(innerR, innerR),
        style = Stroke(width = strokeW),
        blendMode = blend,
    )
}

/**
 * Sibling optical glass loupe layer rendered ABOVE the captured track + icons/labels.
 * Provides crystal-clear optical magnification, tight rim lens refraction with rainbow chromatic
 * dispersion, an exterior-only drop shadow (clipped out of the glass interior so the lens never
 * muddies on translucent tracks), and a crisp specular glass rim.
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
    val pillClipPath = remember { Path() }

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
                    pillClipPath.reset()
                    pillClipPath.addRoundRect(
                        RoundRect(
                            left = 0f,
                            top = 0f,
                            right = size.width,
                            bottom = size.height,
                            cornerRadius = CornerRadius(r, r),
                        )
                    )
                    val ambientBlur = (9.dp.toPx() * lift).coerceAtLeast(0.5f)
                    val ambientDy = 2.5.dp.toPx() * lift
                    val contactBlur = (2.5.dp.toPx() * lift).coerceAtLeast(0.5f)
                    val contactDy = 0.75.dp.toPx() * lift
                    // Clip out the pill interior so shadows only render outside the glass capsule,
                    // keeping the optical center crystal clear instead of muddying translucent tracks.
                    clipPath(pillClipPath, clipOp = ClipOp.Difference) {
                        drawIntoCanvas { canvas ->
                            ambientPaint.color = Color.Black.copy(alpha = (if (isDark) 0.42f else 0.14f) * lift).toArgb()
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
                            contactPaint.color = Color.Black.copy(alpha = (if (isDark) 0.24f else 0.08f) * lift).toArgb()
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
                            brightness = if (isDark) 0.06f else 0.04f,
                            contrast = if (isDark) 1.06f else 1.03f,
                            saturation = if (isDark) {
                                if (plusMode) 1.55f else 1.42f
                            } else {
                                if (plusMode) 1.45f else 1.35f
                            },
                        )
                        // Tight outer bevel (~20% of height) leaves ~60% crystal-clear optical center
                        // and prevents centered labels from tearing/duplicating into the top/bottom rims.
                        val maxLens = (size.minDimension * 0.28f).coerceAtLeast(1f)
                        val lensHeight = (size.minDimension * 0.20f * lift).coerceIn(1f, maxLens)
                        val lensAmount = (size.minDimension * 0.40f * lift).coerceAtLeast(1f)
                        lens(
                            refractionHeight = lensHeight,
                            refractionAmount = lensAmount,
                            depthEffect = false,
                            chromaticAberration = true,
                        )
                    }
                },
                onDrawBackdrop = { drawBackdrop ->
                    val lift = geometry.liftProgress.coerceIn(0f, 1f)
                    if (lift > 0.01f && size.width > 0f && size.height > 0f) {
                        val zoom = 1f + 0.05f * lift
                        scale(scaleX = zoom, scaleY = zoom, pivot = center) {
                            drawBackdrop()
                        }
                    }
                },
                onDrawSurface = {
                    val lift = geometry.liftProgress.coerceIn(0f, 1f)
                    if (lift > 0.01f && size.width > 0f && size.height > 0f) {
                        val r = geometry.cornerRadiusPx.coerceAtMost(size.height / 2f)
                        val topSheen = (if (isDark) 0.08f else 0.16f) * lift
                        val midSheen = 0.01f * lift
                        val bottomSheen = (if (isDark) 0.05f else 0.08f) * lift
                        drawRect(
                            brush = Brush.verticalGradient(
                                0.00f to Color.White.copy(alpha = topSheen),
                                0.45f to Color.White.copy(alpha = midSheen),
                                1.00f to Color.White.copy(alpha = bottomSheen),
                            ),
                        )
                        drawPrismaticBevelDispersion(
                            width = size.width,
                            height = size.height,
                            radiusPx = r,
                            liftProgress = lift,
                            isDark = isDark,
                        )
                        drawGlassSpecularRim(
                            left = 0f,
                            top = 0f,
                            width = size.width,
                            height = size.height,
                            radiusPx = r,
                            liftProgress = lift,
                            isDark = isDark,
                        )
                    }
                },
            ),
    )
}
