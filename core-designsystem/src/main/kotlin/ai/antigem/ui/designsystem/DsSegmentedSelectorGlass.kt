package ai.antigem.ui.designsystem

import ai.antigem.theme.SlidingGlassStyle
import android.graphics.BlurMaskFilter
import android.graphics.Paint
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.unit.IntSize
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
    // Keep translated position and optics fractional, while measuring only on pixel-size changes.
    var measuredSize by mutableStateOf(IntSize.Zero)
        private set
    var cornerRadiusPx by mutableFloatStateOf(0f)
    var liftProgress by mutableFloatStateOf(0f)

    fun update(left: Float, top: Float, width: Float, height: Float, cornerRadiusPx: Float, liftProgress: Float) {
        this.left = left
        this.top = top
        measuredSize = IntSize(width.roundToInt().coerceAtLeast(0), height.roundToInt().coerceAtLeast(0))
        this.cornerRadiusPx = cornerRadiusPx
        this.liftProgress = liftProgress
    }
}

private class SlidingPillShadow {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var blurRadius = Float.NaN

    fun paintAt(radius: Float, color: Int): Paint {
        if (radius != blurRadius) {
            paint.maskFilter = BlurMaskFilter(radius, BlurMaskFilter.Blur.NORMAL)
            blurRadius = radius
        }
        paint.color = color
        return paint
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
            highlightGain = 1f,
            strokeWidthPx = 1.1.dp.toPx(),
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

internal fun DrawScope.drawGlassSpecularRim(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    radiusPx: Float,
    liftProgress: Float,
    isDark: Boolean,
    highlightGain: Float,
    strokeWidthPx: Float,
) {
    val primaryAlpha = ((if (isDark) 0.78f else 0.96f) * highlightGain * liftProgress).coerceIn(0f, 1f)
    val secondaryAlpha = ((if (isDark) 0.48f else 0.68f) * highlightGain * liftProgress).coerceIn(0f, 1f)
    val midAlpha = ((if (isDark) 0.08f else 0.12f) * highlightGain * liftProgress).coerceIn(0f, 1f)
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
        style = Stroke(width = strokeWidthPx),
    )
}

/**
 * Draws a rainbow prismatic dispersion fringe tucked right inside the curved glass bevel
 * shoulders (strongest at the four rounded corners, fading cleanly along flat center edges) to
 * complement the GPU lens chromatic aberration on both colorful and neutral light/dark tracks.
 */
private fun DrawScope.drawPrismaticBevelDispersion(
    width: Float,
    height: Float,
    radiusPx: Float,
    liftProgress: Float,
    isDark: Boolean,
    dispersionStrength: Float,
    isDroplet: Boolean,
) {
    val clampedDisp = dispersionStrength.coerceIn(0f, 1f)
    if (clampedDisp <= 0.02f) return
    val inset = (if (isDroplet) 1.6f else 1.4f).dp.toPx()
    val strokeW = (if (isDroplet) 2.7f else 2.1f).dp.toPx()
    val innerW = (width - inset * 2f).coerceAtLeast(1f)
    val innerH = (height - inset * 2f).coerceAtLeast(1f)
    val innerR = (radiusPx - inset).coerceAtLeast(0f)
    val basePeak = if (isDroplet) {
        if (isDark) 0.62f else 0.42f
    } else {
        if (isDark) 0.48f else 0.32f
    }
    val peak = (basePeak * clampedDisp * liftProgress).coerceIn(0f, 0.85f)
    val blend = if (isDark) BlendMode.Screen else BlendMode.SrcOver
    val center = Offset(width * 0.5f, height * 0.5f)
    val dispersionBrush = Brush.sweepGradient(
        0.00f to Color(0xFF38BDF8).copy(alpha = peak * 0.92f),
        0.08f to Color(0xFF818CF8).copy(alpha = peak * 0.96f),
        0.16f to Color(0xFFF472B6).copy(alpha = peak * 0.68f),
        0.25f to Color.Transparent,
        0.34f to Color(0xFF34D399).copy(alpha = peak * 0.72f),
        0.42f to Color(0xFF38BDF8).copy(alpha = peak * 0.96f),
        0.50f to Color(0xFFA78BFA).copy(alpha = peak * 0.90f),
        0.58f to Color(0xFFFB923C).copy(alpha = peak * 0.94f),
        0.66f to Color(0xFFFACC15).copy(alpha = peak * 0.68f),
        0.75f to Color.Transparent,
        0.84f to Color(0xFF34D399).copy(alpha = peak * 0.74f),
        0.92f to Color(0xFF60A5FA).copy(alpha = peak * 0.96f),
        1.00f to Color(0xFF38BDF8).copy(alpha = peak * 0.92f),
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
 * Water-droplet surface optics drawn inside the lifted liquid bead:
 * 1) Subtle capillary contact-angle refraction hairline along the lower perimeter so the bead
 *    reads as 3D plump water even on bright light-mode tracks.
 * 2) Glossy overhead wet crescent reflection tucked along the upper dome curvature.
 * 3) Crisp top-left pinpoint specular catchlight.
 * 4) Focused inner bottom caustic bright band simulating light converging through the dome.
 */
private fun DrawScope.drawWaterDropletOptics(
    width: Float,
    height: Float,
    radiusPx: Float,
    liftProgress: Float,
    isDark: Boolean,
    refractionStrength: Float,
    highlightStrength: Float,
) {
    val wet = highlightStrength.coerceIn(0f, 1f) * liftProgress
    if (wet <= 0.01f || width <= 4f || height <= 4f) return

    // 1. Capillary contact-angle edge depth (strongest along bottom perimeter)
    val contactAlpha = ((if (isDark) 0.24f else 0.14f) * (0.4f + 0.6f * refractionStrength) * liftProgress)
        .coerceIn(0f, 0.35f)
    val contactBrush = Brush.verticalGradient(
        0.00f to Color.Transparent,
        0.45f to Color(0xFF0F172A).copy(alpha = contactAlpha * 0.35f),
        1.00f to Color(0xFF0F172A).copy(alpha = contactAlpha),
    )
    val contactInset = 0.6.dp.toPx()
    drawRoundRect(
        brush = contactBrush,
        topLeft = Offset(contactInset, contactInset),
        size = Size((width - contactInset * 2f).coerceAtLeast(1f), (height - contactInset * 2f).coerceAtLeast(1f)),
        cornerRadius = CornerRadius((radiusPx - contactInset).coerceAtLeast(0f)),
        style = Stroke(width = 1.0.dp.toPx()),
    )

    // 2. Glossy overhead wet crescent reflection along upper water dome
    val glintInsetX = (radiusPx * 0.28f).coerceAtLeast(4.dp.toPx())
    val glintInsetY = 2.dp.toPx()
    val glintW = (width - glintInsetX * 2f).coerceAtLeast(1f)
    val glintH = (height * 0.34f).coerceAtLeast(4.dp.toPx())
    val glintTopAlpha = ((if (isDark) 0.30f else 0.62f) * wet).coerceIn(0f, 0.85f)
    drawRoundRect(
        brush = Brush.verticalGradient(
            0.00f to Color.White.copy(alpha = glintTopAlpha),
            0.55f to Color.White.copy(alpha = glintTopAlpha * 0.24f),
            1.00f to Color.Transparent,
            startY = glintInsetY,
            endY = glintInsetY + glintH,
        ),
        topLeft = Offset(glintInsetX, glintInsetY),
        size = Size(glintW, glintH),
        cornerRadius = CornerRadius(glintH * 0.5f, glintH * 0.5f),
    )

    // 3. Crisp top-left wet catchlight spot
    val spotCenter = Offset(radiusPx * 0.62f, height * 0.26f)
    val spotRadius = (height * 0.24f).coerceAtLeast(4.dp.toPx())
    val spotAlpha = ((if (isDark) 0.62f else 0.88f) * wet).coerceIn(0f, 0.95f)
    drawCircle(
        brush = Brush.radialGradient(
            0.00f to Color.White.copy(alpha = spotAlpha),
            0.42f to Color.White.copy(alpha = spotAlpha * 0.26f),
            1.00f to Color.Transparent,
            center = spotCenter,
            radius = spotRadius,
        ),
        radius = spotRadius,
        center = spotCenter,
    )

    // 4. Inner bottom caustic bright arc (light focusing through the convex droplet)
    val causticH = (height * 0.24f).coerceAtLeast(4.dp.toPx())
    val causticTop = (height - causticH - 1.dp.toPx()).coerceAtLeast(0f)
    val causticInsetX = (radiusPx * 0.18f).coerceAtLeast(2.dp.toPx())
    val causticAlpha = ((if (isDark) 0.28f else 0.52f) * wet).coerceIn(0f, 0.72f)
    drawRoundRect(
        brush = Brush.verticalGradient(
            0.00f to Color.Transparent,
            0.55f to Color.White.copy(alpha = causticAlpha * 0.35f),
            1.00f to Color.White.copy(alpha = causticAlpha),
            startY = causticTop,
            endY = causticTop + causticH,
        ),
        topLeft = Offset(causticInsetX, causticTop),
        size = Size((width - causticInsetX * 2f).coerceAtLeast(1f), causticH),
        cornerRadius = CornerRadius(causticH * 0.5f, causticH * 0.5f),
        blendMode = if (isDark) BlendMode.Screen else BlendMode.SrcOver,
    )
}

/**
 * Sibling optical glass loupe layer rendered ABOVE the captured track + icons/labels.
 * Supports two selectable presets ([SlidingGlassStyle.PRISM] and [SlidingGlassStyle.DROPLET])
 * driven by live appearance tuning sliders ([refractionStrength], [dispersionStrength],
 * [highlightStrength]), with exterior-only shadows clipped out of the glass interior so the
 * optical center never muddies on translucent tracks.
 */
@Composable
internal fun DsSlidingPillGlassOverlay(
    backdrop: LayerBackdrop,
    geometry: SlidingPillGeometry,
    isDark: Boolean,
    plusMode: Boolean,
    glassStyle: SlidingGlassStyle,
    refractionStrength: Float,
    dispersionStrength: Float,
    highlightStrength: Float,
) {
    val ambientShadow = remember { SlidingPillShadow() }
    val contactShadow = remember { SlidingPillShadow() }
    val causticShadow = remember { SlidingPillShadow() }
    val pillClipPath = remember { Path() }
    val isDroplet = glassStyle == SlidingGlassStyle.DROPLET
    val refract = refractionStrength.coerceIn(0f, 1f)
    val disp = dispersionStrength.coerceIn(0f, 1f)
    val highlight = highlightStrength.coerceIn(0f, 1f)

    Box(
        modifier = Modifier
            .layout { measurable, _ ->
                val size = geometry.measuredSize
                val placeable = measurable.measure(Constraints.fixed(size.width, size.height))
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
                    val ambientBlur = ((if (isDroplet) 12.dp else 9.dp).toPx() * lift).coerceAtLeast(0.5f)
                    val ambientDy = (if (isDroplet) 3.8.dp else 2.5.dp).toPx() * lift
                    val contactBlur = ((if (isDroplet) 3.2.dp else 2.5.dp).toPx() * lift).coerceAtLeast(0.5f)
                    val contactDy = (if (isDroplet) 1.1.dp else 0.75.dp).toPx() * lift
                    // Clip out the pill interior so shadows only render outside the glass capsule,
                    // keeping the optical center crystal clear instead of muddying translucent tracks.
                    clipPath(pillClipPath, clipOp = ClipOp.Difference) {
                        drawIntoCanvas { canvas ->
                            val ambientTint = Color.Black
                                .copy(alpha = (if (isDark) (if (isDroplet) 0.48f else 0.42f) else (if (isDroplet) 0.16f else 0.14f)) * lift)
                                .toArgb()
                            canvas.nativeCanvas.drawRoundRect(
                                0f,
                                ambientDy,
                                size.width,
                                size.height + ambientDy,
                                r,
                                r,
                                ambientShadow.paintAt(ambientBlur, ambientTint),
                            )
                            val contactTint = Color.Black
                                .copy(alpha = (if (isDark) 0.26f else 0.09f) * lift)
                                .toArgb()
                            canvas.nativeCanvas.drawRoundRect(
                                0f,
                                contactDy,
                                size.width,
                                size.height + contactDy,
                                r,
                                r,
                                contactShadow.paintAt(contactBlur, contactTint),
                            )
                            // Droplet-only subtle caustic ground glow right below the bead
                            if (isDroplet && highlight > 0.05f) {
                                val causticBlur = (6.dp.toPx() * lift).coerceAtLeast(0.5f)
                                val causticDy = 2.2.dp.toPx() * lift
                                val causticInset = (size.width * 0.14f).coerceAtLeast(4.dp.toPx())
                                val causticColor = if (isDark) Color(0xFF93D2FF) else Color.White
                                val causticTint = causticColor
                                    .copy(alpha = (if (isDark) 0.20f else 0.45f) * highlight * lift)
                                    .toArgb()
                                canvas.nativeCanvas.drawRoundRect(
                                    causticInset,
                                    size.height - 2.dp.toPx() + causticDy,
                                    (size.width - causticInset).coerceAtLeast(causticInset + 1f),
                                    size.height + 2.dp.toPx() + causticDy,
                                    r * 0.5f,
                                    r * 0.5f,
                                    causticShadow.paintAt(causticBlur, causticTint),
                                )
                            }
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
                        val satBase = if (isDark) {
                            if (plusMode) 1.55f else 1.42f
                        } else {
                            if (plusMode) 1.45f else 1.35f
                        }
                        colorControls(
                            brightness = if (isDark) (if (isDroplet) 0.07f else 0.06f) else (if (isDroplet) 0.05f else 0.04f),
                            contrast = if (isDark) (if (isDroplet) 1.08f else 1.06f) else (if (isDroplet) 1.04f else 1.03f),
                            saturation = satBase + if (isDroplet) 0.10f * disp else 0f,
                        )
                        if (refract > 0.02f) {
                            val heightFrac = if (isDroplet) {
                                0.16f + 0.16f * refract
                            } else {
                                0.12f + 0.14f * refract
                            }
                            val amountFrac = if (isDroplet) {
                                0.28f + 0.40f * refract
                            } else {
                                0.18f + 0.36f * refract
                            }
                            val maxLens = (size.minDimension * if (isDroplet) 0.34f else 0.28f).coerceAtLeast(1f)
                            val lensHeight = (size.minDimension * heightFrac * lift).coerceIn(1f, maxLens)
                            val lensAmount = (size.minDimension * amountFrac * lift).coerceAtLeast(1f)
                            lens(
                                refractionHeight = lensHeight,
                                refractionAmount = lensAmount,
                                depthEffect = false,
                                chromaticAberration = disp > 0.05f,
                            )
                        }
                    }
                },
                onDrawBackdrop = { drawBackdrop ->
                    val lift = geometry.liftProgress.coerceIn(0f, 1f)
                    if (lift > 0.01f && size.width > 0f && size.height > 0f) {
                        val zoomGain = if (isDroplet) (0.05f + 0.08f * refract) else (0.02f + 0.05f * refract)
                        val zoom = 1f + zoomGain * lift
                        scale(scaleX = zoom, scaleY = zoom, pivot = center) {
                            drawBackdrop()
                        }
                    }
                },
                onDrawSurface = {
                    val lift = geometry.liftProgress.coerceIn(0f, 1f)
                    if (lift > 0.01f && size.width > 0f && size.height > 0f) {
                        val r = geometry.cornerRadiusPx.coerceAtMost(size.height / 2f)
                        val highlightGain = 0.35f + 0.85f * highlight
                        val topSheen = ((if (isDark) 0.08f else 0.16f) * highlightGain * lift).coerceIn(0f, 0.45f)
                        val midSheen = (0.01f * lift).coerceIn(0f, 0.05f)
                        val bottomSheen = ((if (isDark) 0.05f else 0.08f) * highlightGain * lift).coerceIn(0f, 0.30f)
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
                            dispersionStrength = disp,
                            isDroplet = isDroplet,
                        )
                        if (isDroplet) {
                            drawWaterDropletOptics(
                                width = size.width,
                                height = size.height,
                                radiusPx = r,
                                liftProgress = lift,
                                isDark = isDark,
                                refractionStrength = refract,
                                highlightStrength = highlight,
                            )
                        }
                        drawGlassSpecularRim(
                            left = 0f,
                            top = 0f,
                            width = size.width,
                            height = size.height,
                            radiusPx = r,
                            liftProgress = lift,
                            isDark = isDark,
                            highlightGain = highlightGain,
                            strokeWidthPx = (if (isDroplet) 1.25.dp else 1.1.dp).toPx(),
                        )
                    }
                },
            ),
    )
}
