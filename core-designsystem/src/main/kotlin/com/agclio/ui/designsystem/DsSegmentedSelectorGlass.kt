package com.agclio.ui.designsystem

import com.agclio.theme.GlassMaterialStyle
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
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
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
    // Keep base layout size stable across press/lift so drawBackdrop never reallocates per frame.
    var measuredSize by mutableStateOf(IntSize.Zero)
        private set
    var scaleX by mutableFloatStateOf(1f)
    var scaleY by mutableFloatStateOf(1f)
    var cornerRadiusPx by mutableFloatStateOf(0f)
    var liftProgress by mutableFloatStateOf(0f)

    fun update(
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        scaleX: Float = 1f,
        scaleY: Float = 1f,
        cornerRadiusPx: Float,
        liftProgress: Float,
    ) {
        this.left = left
        this.top = top
        val nextSize = IntSize(width.roundToInt().coerceAtLeast(0), height.roundToInt().coerceAtLeast(0))
        if (nextSize.width > 0 && nextSize.height > 0) {
            measuredSize = nextSize
        }
        this.scaleX = scaleX
        this.scaleY = scaleY
        this.cornerRadiusPx = cornerRadiusPx
        this.liftProgress = liftProgress
    }
}

internal class SlidingPillShadow {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var blurRadius = Float.NaN

    fun paintAt(radius: Float, color: Int): Paint {
        val quantized = (radius * 2f).roundToInt().coerceAtLeast(1) * 0.5f
        if (quantized != blurRadius) {
            paint.maskFilter = BlurMaskFilter(quantized, BlurMaskFilter.Blur.NORMAL)
            blurRadius = quantized
        }
        paint.color = color
        return paint
    }
}

/**
 * Draws the indicator pill behind the labels across all 3 material tiers with zero per-frame allocations:
 * - [GlassMaterialStyle.SOLID]: 100% opaque elevated keycap with cached dual elevation shadow + crisp top rim.
 * - [GlassMaterialStyle.FROSTED]: transitions smoothly into a restrained translucent mist pill
 *   BEHIND the labels (so label text stays 100% razor-sharp) with soft shadow + 0.85dp frosted hairline.
 * - [GlassMaterialStyle.LIQUID_GLASS]: resting solid fill fades out cleanly as [liftProgress] rises so
 *   the sibling [DsSlidingPillGlassOverlay] clear optical lens refracts the labels underneath.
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
    materialStyle: GlassMaterialStyle,
    glassLiftEnabled: Boolean,
    ambientShadow: SlidingPillShadow,
    contactShadow: SlidingPillShadow,
    restingShadowEnabled: Boolean = true,
) {
    val corner = CornerRadius(radiusPx, radiusPx)
    val isFrosted = !glassLiftEnabled && materialStyle == GlassMaterialStyle.FROSTED
    val fillAlpha = if (glassLiftEnabled) (1f - liftProgress * 1.15f).coerceIn(0f, 1f) else 1f

    // Cached exterior elevation shadow: subtle keycap lift at rest, smoothly deepened on press/drag.
    if (width > 0f && height > 0f) {
        val restAmbientAlpha = if (restingShadowEnabled) (if (isDark) 0.20f else 0.08f) else 0f
        val restContactAlpha = if (restingShadowEnabled) (if (isDark) 0.10f else 0.05f) else 0f
        val restElevBlur = 4.dp.toPx()
        val restElevDy = 1.5.dp.toPx()
        val restContactBlur = 1.2.dp.toPx()
        val restContactDy = 0.5.dp.toPx()

        val elevBlur: Float
        val elevDy: Float
        val contactBlur: Float
        val contactDy: Float
        val ambientAlpha: Float
        val contactAlpha: Float

        if (glassLiftEnabled) {
            elevBlur = restElevBlur
            elevDy = restElevDy
            contactBlur = restContactBlur
            contactDy = restContactDy
            ambientAlpha = restAmbientAlpha * fillAlpha
            contactAlpha = restContactAlpha * fillAlpha
        } else {
            val liftT = liftProgress.coerceIn(0f, 1f)
            val liftElevBlur = (if (isFrosted) 9.dp else 10.dp).toPx()
            val liftElevDy = (if (isFrosted) 3.dp else 3.5.dp).toPx()
            val liftContactBlur = 2.6.dp.toPx()
            val liftContactDy = 1.dp.toPx()
            val liftAmbient = if (isFrosted) {
                if (isDark) 0.20f else 0.09f
            } else {
                if (isDark) 0.34f else 0.18f
            }
            val liftContact = if (isFrosted) {
                if (isDark) 0.12f else 0.05f
            } else {
                if (isDark) 0.22f else 0.10f
            }
            elevBlur = (restElevBlur + (liftElevBlur - restElevBlur) * liftT).coerceAtLeast(0.5f)
            elevDy = restElevDy + (liftElevDy - restElevDy) * liftT
            contactBlur = (restContactBlur + (liftContactBlur - restContactBlur) * liftT).coerceAtLeast(0.5f)
            contactDy = restContactDy + (liftContactDy - restContactDy) * liftT
            ambientAlpha = restAmbientAlpha + (liftAmbient - restAmbientAlpha) * liftT
            contactAlpha = restContactAlpha + (liftContact - restContactAlpha) * liftT
        }

        if (ambientAlpha > 0.004f || contactAlpha > 0.004f) {
            drawIntoCanvas { canvas ->
                if (ambientAlpha > 0.004f) {
                    canvas.nativeCanvas.drawRoundRect(
                        left,
                        top + elevDy,
                        left + width,
                        top + height + elevDy,
                        radiusPx,
                        radiusPx,
                        ambientShadow.paintAt(elevBlur.coerceAtLeast(0.5f), Color.Black.copy(alpha = ambientAlpha).toArgb()),
                    )
                }
                if (contactAlpha > 0.004f) {
                    canvas.nativeCanvas.drawRoundRect(
                        left,
                        top + contactDy,
                        left + width,
                        top + height + contactDy,
                        radiusPx,
                        radiusPx,
                        contactShadow.paintAt(contactBlur.coerceAtLeast(0.5f), Color.Black.copy(alpha = contactAlpha).toArgb()),
                    )
                }
            }
        }
    }

    if (fillAlpha > 0.01f) {
        val drawColor = if (isFrosted && liftProgress > 0.01f) {
            // Restrained translucent mist pill behind sharp labels
            val mistTarget = if (isDark) {
                Color(0xFF323232).copy(alpha = 0.72f)
            } else {
                Color.White.copy(alpha = 0.80f)
            }
            lerp(indicatorColor, mistTarget, liftProgress)
        } else {
            indicatorColor.copy(alpha = indicatorColor.alpha * fillAlpha)
        }
        drawRoundRect(
            color = drawColor,
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = corner,
        )
    }

    if (!glassLiftEnabled && liftProgress > 0.01f) {
        if (isFrosted) {
            // Crisp restrained frosted glass hairline border
            val borderTint = if (isDark) {
                Color.White.copy(alpha = 0.18f * liftProgress)
            } else {
                Color(0xFF12141A).copy(alpha = 0.11f * liftProgress)
            }
            drawRoundRect(
                color = borderTint,
                topLeft = Offset(left, top),
                size = Size(width, height),
                cornerRadius = corner,
                style = Stroke(width = 0.85.dp.toPx()),
            )
        } else {
            // SOLID physical keycap subtle top-edge highlight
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
        }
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

/** Single unified optical preset for all LIQUID_GLASS press and drag interactions. */
internal object DsLiquidGlassPressSpec {
    const val REFRACTION = 0.72f
    const val DISPERSION = 0.78f
    const val JELLY = 0.75f
    const val HIGHLIGHT = 0.82f
}

private fun prismaticBevelBrush(center: Offset, peak: Float): Brush = Brush.sweepGradient(
    0.00f to Color(0xFF38BDF8).copy(alpha = peak * 0.92f),
    0.08f to Color(0xFF818CF8).copy(alpha = peak * 0.95f),
    0.16f to Color(0xFFF472B6).copy(alpha = peak * 0.70f),
    0.25f to Color.Transparent,
    0.34f to Color(0xFF34D399).copy(alpha = peak * 0.72f),
    0.42f to Color(0xFF38BDF8).copy(alpha = peak * 0.95f),
    0.50f to Color(0xFFA78BFA).copy(alpha = peak * 0.90f),
    0.58f to Color(0xFFFB923C).copy(alpha = peak * 0.94f),
    0.66f to Color(0xFFFACC15).copy(alpha = peak * 0.68f),
    0.75f to Color.Transparent,
    0.84f to Color(0xFF34D399).copy(alpha = peak * 0.74f),
    0.92f to Color(0xFF60A5FA).copy(alpha = peak * 0.95f),
    1.00f to Color(0xFF38BDF8).copy(alpha = peak * 0.92f),
    center = center,
)

/**
 * Side-concentrated prismatic rainbow bevel fringe shared across Liquid Glass press interactions
 * (strongest on left/right curved shoulders, fading cleanly along flat top/bottom edges).
 */
internal fun DrawScope.drawPrismaticBevelDispersion(
    width: Float,
    height: Float,
    radiusPx: Float,
    liftProgress: Float,
    isDark: Boolean,
    dispersionStrength: Float = DsLiquidGlassPressSpec.DISPERSION,
) {
    val clampedDisp = dispersionStrength.coerceIn(0f, 1f)
    if (clampedDisp <= 0.02f || liftProgress <= 0.01f) return
    val insetPx = 1.3.dp.toPx()
    val strokeW = 2.0.dp.toPx()
    val innerW = (width - insetPx * 2f).coerceAtLeast(1f)
    val innerH = (height - insetPx * 2f).coerceAtLeast(1f)
    val innerR = (radiusPx - insetPx).coerceAtLeast(0f)
    val basePeak = if (isDark) 0.44f else 0.32f
    val peak = (basePeak * clampedDisp * liftProgress).coerceIn(0f, 0.46f)
    val blend = if (isDark) BlendMode.Screen else BlendMode.SrcOver
    val dispersionBrush = prismaticBevelBrush(Offset(width * 0.5f, height * 0.5f), peak)
    drawRoundRect(
        brush = dispersionBrush,
        topLeft = Offset(insetPx, insetPx),
        size = Size(innerW, innerH),
        cornerRadius = CornerRadius(innerR, innerR),
        style = Stroke(width = strokeW),
        blendMode = blend,
    )
}

/**
 * Sibling optical glass loupe rendered ABOVE the captured track + labels in [GlassMaterialStyle.LIQUID_GLASS].
 * Uses the single unified crystal-clear droplet refraction + prismatic rainbow bevel dispersion preset.
 */
@Composable
internal fun DsSlidingPillGlassOverlay(
    backdrop: LayerBackdrop,
    geometry: SlidingPillGeometry,
    isDark: Boolean,
) {
    val ambientShadow = remember { SlidingPillShadow() }
    val contactShadow = remember { SlidingPillShadow() }
    val pillClipPath = remember { Path() }
    val refract = DsLiquidGlassPressSpec.REFRACTION
    val disp = DsLiquidGlassPressSpec.DISPERSION
    val highlight = DsLiquidGlassPressSpec.HIGHLIGHT
    val shapeLambda = remember(geometry) {
        var cachedRadius = Float.NaN
        var cachedShape: RoundedCornerShape? = null
        val block: () -> androidx.compose.ui.graphics.Shape = {
            val r = geometry.cornerRadiusPx
            cachedShape?.takeIf { cachedRadius == r }
                ?: RoundedCornerShape(r).also {
                    cachedRadius = r
                    cachedShape = it
                }
        }
        block
    }
    val effectsLambda = remember(geometry, isDark, refract) {
        val block: com.kyant.backdrop.BackdropEffectScope.() -> Unit = {
            val lift = geometry.liftProgress.coerceIn(0f, 1f)
            if (lift > 0.01f && size.minDimension >= 4f) {
                colorControls(
                    brightness = if (isDark) 0.06f else 0.03f,
                    contrast = if (isDark) 1.06f else 1.04f,
                    saturation = if (isDark) 1.52f else 1.42f,
                )
                val maxLens = (size.minDimension * 0.28f).coerceAtLeast(1f)
                val lensHeight = (size.minDimension * (0.16f + 0.08f * refract) * lift).coerceIn(1f, maxLens)
                val lensAmount = (size.minDimension * (0.34f + 0.24f * refract) * lift).coerceAtLeast(1f)
                lens(
                    refractionHeight = lensHeight,
                    refractionAmount = lensAmount,
                    depthEffect = false,
                    chromaticAberration = true,
                )
            }
        }
        block
    }
    val onDrawBackdropLambda = remember(geometry, refract) {
        val block: androidx.compose.ui.graphics.drawscope.DrawScope.(androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit) -> Unit = { drawBackdrop ->
            val lift = geometry.liftProgress.coerceIn(0f, 1f)
            if (lift > 0.01f && size.width > 0f && size.height > 0f) {
                val zoomGain = 0.03f + 0.025f * refract
                val zoom = 1f + zoomGain * lift
                scale(scaleX = zoom, scaleY = zoom, pivot = center) {
                    drawBackdrop()
                }
            }
        }
        block
    }
    val onDrawSurfaceLambda = remember(geometry, isDark, highlight, disp) {
        val block: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit = {
            val lift = geometry.liftProgress.coerceIn(0f, 1f)
            if (lift > 0.01f && size.width > 0f && size.height > 0f) {
                val r = geometry.cornerRadiusPx.coerceAtMost(size.height / 2f)
                val highlightGain = 0.55f + 0.45f * highlight
                val topSheen = ((if (isDark) 0.055f else 0.14f) * highlightGain * lift).coerceIn(0f, 0.24f)
                val bottomSheen = ((if (isDark) 0.035f else 0.08f) * highlightGain * lift).coerceIn(0f, 0.14f)
                drawRect(
                    brush = Brush.verticalGradient(
                        0.00f to Color.White.copy(alpha = topSheen),
                        0.50f to Color.Transparent,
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
                )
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
        block
    }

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
                scaleX = geometry.scaleX
                scaleY = geometry.scaleY
                transformOrigin = TransformOrigin.Center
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
                    // Restrained exterior-only shadow matching prism_ui (0.07..0.22 alpha, zero muddy halo)
                    val ambientBlur = (7.5.dp.toPx() * lift).coerceAtLeast(0.5f)
                    val ambientDy = 4.5.dp.toPx() * lift
                    val contactBlur = (2.2.dp.toPx() * lift).coerceAtLeast(0.5f)
                    val contactDy = 0.8.dp.toPx() * lift
                    val ambientAlpha = if (isDark) 0.22f else 0.10f
                    val contactAlpha = if (isDark) 0.10f else 0.04f

                    clipPath(pillClipPath, clipOp = ClipOp.Difference) {
                        drawIntoCanvas { canvas ->
                            canvas.nativeCanvas.drawRoundRect(
                                0f,
                                ambientDy,
                                size.width,
                                size.height + ambientDy,
                                r,
                                r,
                                ambientShadow.paintAt(ambientBlur, Color.Black.copy(alpha = ambientAlpha * lift).toArgb()),
                            )
                            canvas.nativeCanvas.drawRoundRect(
                                0f,
                                contactDy,
                                size.width,
                                size.height + contactDy,
                                r,
                                r,
                                contactShadow.paintAt(contactBlur, Color.Black.copy(alpha = contactAlpha * lift).toArgb()),
                            )
                        }
                    }
                }
            }
            .drawBackdrop(
                backdrop = backdrop,
                shape = shapeLambda,
                shadow = null,
                innerShadow = null,
                highlight = null,
                effects = effectsLambda,
                onDrawBackdrop = onDrawBackdropLambda,
                onDrawSurface = onDrawSurfaceLambda,
            ),
    )
}
