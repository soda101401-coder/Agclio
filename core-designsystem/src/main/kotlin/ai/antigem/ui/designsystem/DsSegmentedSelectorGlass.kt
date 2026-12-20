package ai.antigem.ui.designsystem

import ai.antigem.theme.GlassMaterialStyle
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
 * Draws the solid resting indicator (and physical elevated keycap shadow in SOLID mode).
 * When [backdropLiftEnabled] is true (FROSTED or LIQUID_GLASS), the resting solid fill fades out
 * as [liftProgress] rises so the captured track + labels remain clean beneath [DsSlidingPillGlassOverlay].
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
    backdropLiftEnabled: Boolean,
) {
    val corner = CornerRadius(radiusPx, radiusPx)
    val fillAlpha = if (backdropLiftEnabled) (1f - liftProgress * 1.15f).coerceIn(0f, 1f) else 1f

    // Tier 1 (SOLID): crisp physical elevation shadow when lifted, zero blur or glass shader.
    if (!backdropLiftEnabled && liftProgress > 0.01f && width > 0f && height > 0f) {
        val elevBlur = (10.dp.toPx() * liftProgress).coerceAtLeast(0.5f)
        val elevDy = 3.5.dp.toPx() * liftProgress
        val contactBlur = (2.8.dp.toPx() * liftProgress).coerceAtLeast(0.5f)
        val contactDy = 1.dp.toPx() * liftProgress
        val ambientAlpha = (if (isDark) 0.34f else 0.18f) * liftProgress
        val contactAlpha = (if (isDark) 0.22f else 0.10f) * liftProgress
        drawIntoCanvas { canvas ->
            val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                maskFilter = BlurMaskFilter(elevBlur, BlurMaskFilter.Blur.NORMAL)
                color = Color.Black.copy(alpha = ambientAlpha).toArgb()
            }
            canvas.nativeCanvas.drawRoundRect(
                left,
                top + elevDy,
                left + width,
                top + height + elevDy,
                radiusPx,
                radiusPx,
                ambientPaint,
            )
            val contactPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                maskFilter = BlurMaskFilter(contactBlur, BlurMaskFilter.Blur.NORMAL)
                color = Color.Black.copy(alpha = contactAlpha).toArgb()
            }
            canvas.nativeCanvas.drawRoundRect(
                left,
                top + contactDy,
                left + width,
                top + height + contactDy,
                radiusPx,
                radiusPx,
                contactPaint,
            )
        }
    }

    if (fillAlpha > 0.01f) {
        drawRoundRect(
            color = indicatorColor.copy(alpha = indicatorColor.alpha * fillAlpha),
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = corner,
        )
    }

    if (!backdropLiftEnabled && liftProgress > 0.01f) {
        // Subtle 1dp top-edge physical keycap highlight rim in SOLID mode
        val rimColor = if (isDark) {
            Color.White.copy(alpha = 0.24f * liftProgress)
        } else {
            Color.White.copy(alpha = 0.16f * liftProgress)
        }
        drawRoundRect(
            color = rimColor,
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = corner,
            style = Stroke(width = 0.85.dp.toPx()),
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
    val intensity = (highlightGain * liftProgress).coerceIn(0f, 1.15f)
    if (intensity <= 0.001f) return
    val resolvedStrokePx = minOf(strokeWidthPx, 1.1.dp.toPx())
    val rimBrush = dsSpecularRimBrush(
        start = Offset(left, top),
        end = Offset(left + width, top + height),
        isDark = isDark,
        intensity = intensity,
    )
    drawRoundRect(
        brush = rimBrush,
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = CornerRadius(radiusPx, radiusPx),
        style = Stroke(width = resolvedStrokePx),
        blendMode = BlendMode.Screen,
    )
}

/**
 * Restrained edge-only prismatic bevel fringe (used ONLY when Liquid Glass Plus is enabled).
 * Kept subtle along the outer 1.4dp bevel so corners never show gaudy rainbow blotches.
 */
private fun DrawScope.drawPrismaticBevelDispersion(
    width: Float,
    height: Float,
    radiusPx: Float,
    liftProgress: Float,
    isDark: Boolean,
    dispersionStrength: Float,
) {
    val clampedDisp = dispersionStrength.coerceIn(0f, 1f)
    if (clampedDisp <= 0.02f) return
    val inset = 1.2.dp.toPx()
    val strokeW = 1.5.dp.toPx()
    val innerW = (width - inset * 2f).coerceAtLeast(1f)
    val innerH = (height - inset * 2f).coerceAtLeast(1f)
    val innerR = (radiusPx - inset).coerceAtLeast(0f)
    val basePeak = if (isDark) 0.26f else 0.18f
    val peak = (basePeak * clampedDisp * liftProgress).coerceIn(0f, 0.32f)
    val blend = if (isDark) BlendMode.Screen else BlendMode.SrcOver
    val center = Offset(width * 0.5f, height * 0.5f)
    val dispersionBrush = Brush.sweepGradient(
        0.00f to Color(0xFF78C8FF).copy(alpha = peak * 0.85f),
        0.12f to Color(0xFF93A8FF).copy(alpha = peak * 0.70f),
        0.25f to Color.Transparent,
        0.42f to Color(0xFF78C8FF).copy(alpha = peak * 0.80f),
        0.58f to Color(0xFFFFA582).copy(alpha = peak * 0.80f),
        0.75f to Color.Transparent,
        0.90f to Color(0xFF78C8FF).copy(alpha = peak * 0.85f),
        1.00f to Color(0xFF78C8FF).copy(alpha = peak * 0.85f),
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
 * Sibling lifted pill overlay rendered ABOVE the captured track + labels:
 * - [GlassMaterialStyle.FROSTED]: Restrained Miuix-style translucent frosted glass pill (soft blur,
 *   uniform translucent mist veil, 0.85dp hairline border, zero lens distortion or dispersion).
 * - [GlassMaterialStyle.LIQUID_GLASS]: prism_ui-aligned restrained optical glass wafer (clear center,
 *   zero fake glossy blobs, zero dispersion in standard mode, crisp 1.1dp bevel rim, subtle exterior
 *   shadow; optional restrained edge dispersion & gentle magnification only when [plusMode] is true).
 */
@Composable
internal fun DsSlidingPillGlassOverlay(
    backdrop: LayerBackdrop,
    geometry: SlidingPillGeometry,
    materialStyle: GlassMaterialStyle = GlassMaterialStyle.LIQUID_GLASS,
    isDark: Boolean,
    plusMode: Boolean,
    glassStyle: SlidingGlassStyle,
    refractionStrength: Float,
    dispersionStrength: Float,
    highlightStrength: Float,
) {
    val ambientShadow = remember { SlidingPillShadow() }
    val contactShadow = remember { SlidingPillShadow() }
    val pillClipPath = remember { Path() }
    val isFrosted = materialStyle == GlassMaterialStyle.FROSTED
    val isDroplet = !isFrosted && glassStyle == SlidingGlassStyle.DROPLET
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
                clip = false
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
                    // Restrained exterior-only shadow matching prism_ui (0.06..0.18 alpha, zero muddy halo)
                    val ambientBlur = ((if (isFrosted) 9.dp else 7.5.dp).toPx() * lift).coerceAtLeast(0.5f)
                    val ambientDy = (if (isFrosted) 3.dp else 4.5.dp).toPx() * lift
                    val contactBlur = (2.2.dp.toPx() * lift).coerceAtLeast(0.5f)
                    val contactDy = 0.8.dp.toPx() * lift
                    val ambientAlpha = when {
                        isFrosted -> if (isDark) 0.18f else 0.08f
                        plusMode -> if (isDark) 0.22f else 0.10f
                        else -> if (isDark) 0.16f else 0.07f
                    }
                    val contactAlpha = if (isDark) 0.10f else 0.04f

                    clipPath(pillClipPath, clipOp = ClipOp.Difference) {
                        drawIntoCanvas { canvas ->
                            val ambientTint = Color.Black.copy(alpha = ambientAlpha * lift).toArgb()
                            canvas.nativeCanvas.drawRoundRect(
                                0f,
                                ambientDy,
                                size.width,
                                size.height + ambientDy,
                                r,
                                r,
                                ambientShadow.paintAt(ambientBlur, ambientTint),
                            )
                            val contactTint = Color.Black.copy(alpha = contactAlpha * lift).toArgb()
                            canvas.nativeCanvas.drawRoundRect(
                                0f,
                                contactDy,
                                size.width,
                                size.height + contactDy,
                                r,
                                r,
                                contactShadow.paintAt(contactBlur, contactTint),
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
                        if (isFrosted) {
                            // Tier 2 (FROSTED): Soft restrained mist blur, zero refraction or chromatic aberration
                            blur((10.dp.toPx() * lift).coerceAtLeast(0.5f))
                        } else {
                            // Tier 3 (LIQUID_GLASS): prism_ui restrained optics — clear center, natural saturation
                            colorControls(
                                brightness = if (isDark) (if (plusMode) 0.07f else 0.045f) else 0.0f,
                                contrast = if (plusMode) 1.04f else 1.01f,
                                saturation = if (plusMode) 1.14f else 1.0f,
                            )
                            if (refract > 0.02f) {
                                val heightFrac = if (plusMode && isDroplet) {
                                    0.12f + 0.08f * refract
                                } else {
                                    0.09f + 0.07f * refract
                                }
                                val amountFrac = if (plusMode && isDroplet) {
                                    0.18f + 0.16f * refract
                                } else {
                                    0.12f + 0.14f * refract
                                }
                                val maxLens = (size.minDimension * 0.22f).coerceAtLeast(1f)
                                val lensHeight = (size.minDimension * heightFrac * lift).coerceIn(1f, maxLens)
                                val lensAmount = (size.minDimension * amountFrac * lift).coerceAtLeast(1f)
                                lens(
                                    refractionHeight = lensHeight,
                                    refractionAmount = lensAmount,
                                    depthEffect = false,
                                    // prism_ui SegmentedControl._Thumb explicitly disables dispersion in standard mode
                                    chromaticAberration = plusMode && disp > 0.05f,
                                )
                            }
                        }
                    }
                },
                onDrawBackdrop = { drawBackdrop ->
                    val lift = geometry.liftProgress.coerceIn(0f, 1f)
                    if (lift > 0.01f && size.width > 0f && size.height > 0f) {
                        if (isFrosted) {
                            drawBackdrop()
                        } else {
                            val zoomGain = if (plusMode) (0.03f + 0.025f * refract) else (0.015f * refract)
                            val zoom = 1f + zoomGain * lift
                            scale(scaleX = zoom, scaleY = zoom, pivot = center) {
                                drawBackdrop()
                            }
                        }
                    }
                },
                onDrawSurface = {
                    val lift = geometry.liftProgress.coerceIn(0f, 1f)
                    if (lift > 0.01f && size.width > 0f && size.height > 0f) {
                        val r = geometry.cornerRadiusPx.coerceAtMost(size.height / 2f)
                        if (isFrosted) {
                            // Tier 2 (FROSTED): Clean uniform mist veil + crisp 0.85dp hairline border
                            val mistColor = if (isDark) {
                                Color(0xFF2C303A).copy(alpha = 0.62f * lift)
                            } else {
                                Color.White.copy(alpha = 0.72f * lift)
                            }
                            drawRect(color = mistColor)
                            val borderTint = if (isDark) {
                                Color.White.copy(alpha = 0.16f * lift)
                            } else {
                                Color(0xFF12141A).copy(alpha = 0.10f * lift)
                            }
                            drawRoundRect(
                                color = borderTint,
                                topLeft = Offset.Zero,
                                size = size,
                                cornerRadius = CornerRadius(r, r),
                                style = Stroke(width = 0.85.dp.toPx()),
                            )
                        } else {
                            // Tier 3 (LIQUID_GLASS): Ultra-clean optical wafer — restrained subtle tint + 1.1dp bevel rim
                            val highlightGain = if (plusMode) (0.55f + 0.45f * highlight) else (0.40f + 0.35f * highlight)
                            val topSheen = ((if (isDark) 0.055f else 0.14f) * highlightGain * lift).coerceIn(0f, 0.24f)
                            val bottomSheen = ((if (isDark) 0.035f else 0.08f) * highlightGain * lift).coerceIn(0f, 0.14f)
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0.00f to Color.White.copy(alpha = topSheen),
                                    0.50f to Color.Transparent,
                                    1.00f to Color.White.copy(alpha = bottomSheen),
                                ),
                            )
                            if (plusMode) {
                                drawPrismaticBevelDispersion(
                                    width = size.width,
                                    height = size.height,
                                    radiusPx = r,
                                    liftProgress = lift,
                                    isDark = isDark,
                                    dispersionStrength = disp,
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
                                strokeWidthPx = 1.1.dp.toPx(),
                            )
                        }
                    }
                },
            ),
    )
}
