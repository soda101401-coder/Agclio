package ai.antigem.ui.designsystem

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Standard exterior shadow padding reserved inside Popup windows so [dsSoftPopoverShadow]
 * (`17.dp` Skia blur sigma + `8.dp` vertical offset) never clips against popup window bounds.
 */
val DS_POPOVER_SHADOW_INSET: Dp = 24.dp

/**
 * Transparent placeholder border for floating controls; edge definition is owned by the
 * unified FlClash `prism_ui`-calibrated [dsSurfaceInnerRim] so all material modes share
 * one crisp outer hairline without double borders.
 */
@Composable
fun dsFloatingControlBorder(): BorderStroke = BorderStroke(0.dp, Color.Transparent)

/**
 * Exterior-only single-layer airy iOS diffuse shadow for floating controls, punched out with
 * [ClipOp.Difference] so translucent and solid controls lift cleanly without a muddy contact ring.
 */
fun Modifier.dsFloatingControlElevation(
    shape: Shape = CircleShape,
    isDark: Boolean = false,
    enabled: Boolean = true,
): Modifier = if (!enabled) this else drawWithCache {
    if (size.width <= 0f || size.height <= 0f) {
        onDrawBehind {}
    } else {
        val outline = shape.createOutline(size, layoutDirection, this)
        val clipOutlinePath = Path().apply { addOutline(outline) }
        val androidPath = clipOutlinePath.asAndroidPath()
        val ambientBlur = 18.dp.toPx().coerceAtLeast(1f)
        val ambientOffsetY = 6.dp.toPx()
        val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.Black.copy(alpha = if (isDark) 0.18f else 0.065f).toArgb()
            maskFilter = BlurMaskFilter(ambientBlur, BlurMaskFilter.Blur.NORMAL)
        }

        onDrawBehind {
            clipPath(clipOutlinePath, clipOp = ClipOp.Difference) {
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    native.save()
                    native.translate(0f, ambientOffsetY)
                    native.drawPath(androidPath, ambientPaint)
                    native.restore()
                }
            }
        }
    }
}

/**
 * Exterior-only single-layer wide iOS diffuse shadow for popovers and dialogs:
 * one clean soft veil (`22.dp` blur, `8.dp` vertical offset) with zero dark contact outline.
 */
fun Modifier.dsSoftPopoverShadow(
    elevation: Dp,
    cornerRadius: Dp,
    isDark: Boolean,
    alphaScale: Float,
): Modifier = drawWithCache {
    val strength = (elevation / 16.dp).coerceIn(0.35f, 1f)
    val radius = cornerRadius.toPx().coerceIn(0f, minOf(size.width, size.height) / 2f)
    val clipOutlinePath = Path().apply {
        addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(radius, radius)))
    }
    val ambientBlur = (22.dp.toPx() * strength).coerceAtLeast(1f)
    val ambientOffsetY = 8.dp.toPx() * strength
    val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.Black.copy(alpha = (if (isDark) 0.20f else 0.09f) * alphaScale).toArgb()
        maskFilter = BlurMaskFilter(ambientBlur, BlurMaskFilter.Blur.NORMAL)
    }

    onDrawBehind {
        clipPath(clipOutlinePath, clipOp = ClipOp.Difference) {
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRoundRect(
                    0f,
                    ambientOffsetY,
                    size.width,
                    size.height + ambientOffsetY,
                    radius,
                    radius,
                    ambientPaint,
                )
            }
        }
    }
}

/**
 * Grouped settings and content cards rely on clean iOS tonal surface contrast rather than
 * heavy 2D/3D drop shadows.
 */
fun Modifier.dsCardElevationShadow(
    @Suppress("UNUSED_PARAMETER") shape: Shape,
    @Suppress("UNUSED_PARAMETER") isDark: Boolean,
    @Suppress("UNUSED_PARAMETER") enabled: Boolean = true,
): Modifier = this

/**
 * Shared floating surface modifier chain:
 * exterior shadow (floating control or soft popover) + optional live backdrop/glass + inner rim.
 */
@Composable
internal fun Modifier.dsFloatingSurfaceChrome(
    shape: Shape,
    isDark: Boolean,
    backdropBase: Color? = null,
    pressedScale: Float = 1.06f,
    usePopoverShadow: Boolean = false,
    popoverCornerRadius: Dp = 0.dp,
    popoverElevation: Dp = DsMaterialPreset.popoverShadowElevation.resolve(isDark),
    shadowAlphaScale: Float = 1f,
    rimTier: DsSurfaceRimTier = DsSurfaceRimTier.FLOATING,
    rimEnabled: Boolean = true,
    elevationEnabled: Boolean = true,
): Modifier {
    val shadowMod = when {
        !elevationEnabled || shadowAlphaScale <= 0.001f -> Modifier
        usePopoverShadow && popoverElevation > 0.dp -> Modifier.dsSoftPopoverShadow(
            elevation = popoverElevation,
            cornerRadius = popoverCornerRadius,
            isDark = isDark,
            alphaScale = shadowAlphaScale,
        )
        else -> Modifier.dsFloatingControlElevation(
            shape = shape,
            isDark = isDark,
            enabled = true,
        )
    }
    val hasGlass = backdropBase != null && backdropBase.alpha > 0f && dsMaterialHasBackdrop()
    val materialMod = when {
        hasGlass && backdropBase != null -> Modifier.dsMaterialBackdrop(
            shape = shape,
            base = backdropBase,
            pressedScale = pressedScale,
        )
        rimEnabled -> Modifier.dsSurfaceInnerRim(
            shape = shape,
            tier = rimTier,
            enabled = true,
        )
        else -> Modifier
    }
    return this.then(shadowMod).then(materialMod)
}
