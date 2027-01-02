package com.agclio.ui.designsystem

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import com.agclio.theme.GlassMaterialStyle
import com.agclio.theme.ThemeManager
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Standard exterior shadow padding reserved inside Popup windows so [dsSoftPopoverShadow]
 * never clips against popup window bounds.
 */
val DS_POPOVER_SHADOW_INSET: Dp = 24.dp

/**
 * Drop-in [graphicsLayer] for animated cards/popovers that draw exterior shadows
 * ([dsSoftPopoverShadow] / [dsFloatingControlElevation]) while animating alpha below `1f`.
 *
 * When `0f < alpha < 1f`, HWUI allocates an offscreen layer clipped to the layer's layout bounds;
 * without reserving [shadowInset] inside the layer, exterior shadows are clipped throughout the
 * animation and abruptly pop in once `alpha` reaches `1f`. Expanding the layer by [shadowInset]
 * on each side while reporting the child's original size keeps layout identical and lets shadows
 * scale and fade in lockstep from frame 0.
 */
fun Modifier.dsShadowSafeGraphicsLayer(
    shadowInset: Dp = DS_POPOVER_SHADOW_INSET,
    block: GraphicsLayerScope.() -> Unit,
): Modifier = this
    .layout { measurable, constraints ->
        val insetPx = shadowInset.roundToPx().coerceAtLeast(0)
        val extra = insetPx * 2
        val maxW = if (constraints.hasBoundedWidth) {
            (constraints.maxWidth.toLong() + extra).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else {
            Constraints.Infinity
        }
        val maxH = if (constraints.hasBoundedHeight) {
            (constraints.maxHeight.toLong() + extra).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else {
            Constraints.Infinity
        }
        val minW = (constraints.minWidth.toLong() + extra).coerceAtMost(maxW.toLong()).toInt().coerceAtLeast(0)
        val minH = (constraints.minHeight.toLong() + extra).coerceAtMost(maxH.toLong()).toInt().coerceAtLeast(0)
        val placeable = measurable.measure(
            constraints.copy(minWidth = minW, maxWidth = maxW, minHeight = minH, maxHeight = maxH)
        )
        val reportedW = (placeable.width - extra).coerceAtLeast(0)
        val reportedH = (placeable.height - extra).coerceAtLeast(0)
        layout(reportedW, reportedH) {
            placeable.place(-insetPx, -insetPx)
        }
    }
    .graphicsLayer(block)
    .padding(shadowInset)

/**
 * Two-tier omnidirectional exterior shadow specification:
 * - [contactBlur] / [contactOffsetY] / [contactAlpha]: tight, near-centered soft aura hugging
 *   all 360 degrees of the outer white glass ring so floating controls separate cleanly without
 *   a dark hairline border.
 * - [ambientBlur] / [ambientOffsetY] / [ambientAlpha]: wide, airy diffuse lift with minimal
 *   vertical droop so light surfaces never develop a muddy puddle underneath.
 */
internal data class DsExteriorShadowSpec(
    val contactBlur: Dp,
    val contactOffsetY: Dp,
    val contactAlpha: Float,
    val ambientBlur: Dp,
    val ambientOffsetY: Dp,
    val ambientAlpha: Float,
)

internal fun dsFloatingControlShadowSpec(
    isDark: Boolean,
    materialStyle: GlassMaterialStyle = GlassMaterialStyle.SOLID,
): DsExteriorShadowSpec = if (materialStyle == GlassMaterialStyle.FROSTED) {
    if (isDark) {
        DsExteriorShadowSpec(
            contactBlur = 5.dp,
            contactOffsetY = 2.dp,
            contactAlpha = 0.22f,
            ambientBlur = 22.dp,
            ambientOffsetY = 8.dp,
            ambientAlpha = 0.34f,
        )
    } else {
        DsExteriorShadowSpec(
            contactBlur = 4.dp,
            contactOffsetY = 1.5.dp,
            contactAlpha = 0.045f,
            ambientBlur = 18.dp,
            ambientOffsetY = 6.dp,
            ambientAlpha = 0.085f,
        )
    }
} else if (isDark) {
    DsExteriorShadowSpec(
        contactBlur = 6.dp,
        contactOffsetY = 1.dp,
        contactAlpha = 0.14f,
        ambientBlur = 22.dp,
        ambientOffsetY = 3.dp,
        ambientAlpha = 0.16f,
    )
} else {
    DsExteriorShadowSpec(
        contactBlur = 6.dp,
        contactOffsetY = 1.dp,
        contactAlpha = 0.048f,
        ambientBlur = 24.dp,
        ambientOffsetY = 3.dp,
        ambientAlpha = 0.055f,
    )
}

internal fun dsSoftPopoverShadowSpec(
    isDark: Boolean,
    materialStyle: GlassMaterialStyle = GlassMaterialStyle.SOLID,
): DsExteriorShadowSpec = if (materialStyle == GlassMaterialStyle.FROSTED) {
    if (isDark) {
        DsExteriorShadowSpec(
            contactBlur = 8.dp,
            contactOffsetY = 4.dp,
            contactAlpha = 0.26f,
            ambientBlur = 26.dp,
            ambientOffsetY = 10.dp,
            ambientAlpha = 0.42f,
        )
    } else {
        DsExteriorShadowSpec(
            contactBlur = 7.dp,
            contactOffsetY = 3.5.dp,
            contactAlpha = 0.06f,
            ambientBlur = 24.dp,
            ambientOffsetY = 9.dp,
            ambientAlpha = 0.125f,
        )
    }
} else if (isDark) {
    DsExteriorShadowSpec(
        contactBlur = 8.dp,
        contactOffsetY = 1.5.dp,
        contactAlpha = 0.14f,
        ambientBlur = 24.dp,
        ambientOffsetY = 4.dp,
        ambientAlpha = 0.18f,
    )
} else {
    DsExteriorShadowSpec(
        contactBlur = 8.dp,
        contactOffsetY = 1.5.dp,
        contactAlpha = 0.04f,
        ambientBlur = 26.dp,
        ambientOffsetY = 4.dp,
        ambientAlpha = 0.065f,
    )
}

/**
 * Exterior-only two-tier airy omnidirectional shadow for floating controls, punched out with
 * [ClipOp.Difference] so translucent and solid controls float cleanly on all sides without a
 * heavy downward smudge.
 */
private object DsFloatingShadowPaintCache {
    private var cachedDensity = -1f
    private val cache = HashMap<Int, Pair<Paint, Paint>>(4)

    fun paints(
        isDark: Boolean,
        isFrosted: Boolean,
        density: Float,
        spec: DsExteriorShadowSpec,
    ): Pair<Paint, Paint> {
        if (cachedDensity != density) {
            cachedDensity = density
            cache.clear()
        }
        val key = (if (isDark) 1 else 0) or (if (isFrosted) 2 else 0)
        cache[key]?.let { return it }
        val contactBlurPx = (spec.contactBlur.value * density).coerceAtLeast(1f)
        val contactPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.Black.copy(alpha = spec.contactAlpha).toArgb()
            maskFilter = BlurMaskFilter(contactBlurPx, BlurMaskFilter.Blur.NORMAL)
        }
        val ambientBlurPx = (spec.ambientBlur.value * density).coerceAtLeast(1f)
        val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.Black.copy(alpha = spec.ambientAlpha).toArgb()
            maskFilter = BlurMaskFilter(ambientBlurPx, BlurMaskFilter.Blur.NORMAL)
        }
        return (contactPaint to ambientPaint).also { cache[key] = it }
    }
}

fun Modifier.dsFloatingControlElevation(
    shape: Shape = CircleShape,
    isDark: Boolean = false,
    enabled: Boolean = true,
    materialStyle: GlassMaterialStyle = ThemeManager.glassMaterialStyle,
): Modifier = if (!enabled) this else drawWithCache {
    if (size.width <= 0f || size.height <= 0f) {
        onDrawBehind {}
    } else {
        val spec = dsFloatingControlShadowSpec(isDark, materialStyle)
        val outline = shape.createOutline(size, layoutDirection, this)
        val clipOutlinePath = Path().apply { addOutline(outline) }
        val uniformCorner = (outline as? Outline.Rounded)?.roundRect?.let { rr ->
            val tl = rr.topLeftCornerRadius
            if (tl == rr.topRightCornerRadius && tl == rr.bottomLeftCornerRadius && tl == rr.bottomRightCornerRadius) {
                tl
            } else null
        }
        val androidPath = if (uniformCorner == null) clipOutlinePath.asAndroidPath() else null
        val contactOffsetYPx = spec.contactOffsetY.toPx()
        val ambientOffsetYPx = spec.ambientOffsetY.toPx()
        val (contactPaint, ambientPaint) = DsFloatingShadowPaintCache.paints(
            isDark = isDark,
            isFrosted = materialStyle == GlassMaterialStyle.FROSTED,
            density = density,
            spec = spec,
        )

        onDrawBehind {
            clipPath(clipOutlinePath, clipOp = ClipOp.Difference) {
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    if (uniformCorner != null) {
                        val rx = uniformCorner.x
                        val ry = uniformCorner.y
                        native.save()
                        native.translate(0f, ambientOffsetYPx)
                        native.drawRoundRect(0f, 0f, size.width, size.height, rx, ry, ambientPaint)
                        native.restore()

                        native.save()
                        native.translate(0f, contactOffsetYPx)
                        native.drawRoundRect(0f, 0f, size.width, size.height, rx, ry, contactPaint)
                        native.restore()
                    } else if (androidPath != null) {
                        native.save()
                        native.translate(0f, ambientOffsetYPx)
                        native.drawPath(androidPath, ambientPaint)
                        native.restore()

                        native.save()
                        native.translate(0f, contactOffsetYPx)
                        native.drawPath(androidPath, contactPaint)
                        native.restore()
                    }
                }
            }
        }
    }
}

/**
 * Exterior-only two-tier wide omnidirectional diffuse shadow for popovers and dialogs:
 * combines a subtle near-centered contact aura with a wide airy ambient lift.
 */
fun Modifier.dsSoftPopoverShadow(
    elevation: Dp,
    cornerRadius: Dp,
    isDark: Boolean,
    alphaScale: Float,
    materialStyle: GlassMaterialStyle = ThemeManager.glassMaterialStyle,
): Modifier = drawWithCache {
    val spec = dsSoftPopoverShadowSpec(isDark, materialStyle)
    val strength = (elevation / 16.dp).coerceIn(0.35f, 1f)
    val radius = cornerRadius.toPx().coerceIn(0f, minOf(size.width, size.height) / 2f)
    val clipOutlinePath = Path().apply {
        addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(radius, radius)))
    }

    val contactBlurPx = (spec.contactBlur.toPx() * strength).coerceAtLeast(1f)
    val contactOffsetYPx = spec.contactOffsetY.toPx() * strength
    val contactPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.Black.copy(alpha = spec.contactAlpha * alphaScale).toArgb()
        maskFilter = BlurMaskFilter(contactBlurPx, BlurMaskFilter.Blur.NORMAL)
    }

    val ambientBlurPx = (spec.ambientBlur.toPx() * strength).coerceAtLeast(1f)
    val ambientOffsetYPx = spec.ambientOffsetY.toPx() * strength
    val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.Black.copy(alpha = spec.ambientAlpha * alphaScale).toArgb()
        maskFilter = BlurMaskFilter(ambientBlurPx, BlurMaskFilter.Blur.NORMAL)
    }

    onDrawBehind {
        clipPath(clipOutlinePath, clipOp = ClipOp.Difference) {
            drawIntoCanvas { canvas ->
                val native = canvas.nativeCanvas
                native.drawRoundRect(
                    0f,
                    ambientOffsetYPx,
                    size.width,
                    size.height + ambientOffsetYPx,
                    radius,
                    radius,
                    ambientPaint,
                )
                native.drawRoundRect(
                    0f,
                    contactOffsetYPx,
                    size.width,
                    size.height + contactOffsetYPx,
                    radius,
                    radius,
                    contactPaint,
                )
            }
        }
    }
}

/**
 * Shared floating surface modifier chain:
 * exterior shadow (floating control or soft popover) + optional live backdrop/glass + inner rim.
 */
@Composable
fun Modifier.dsFloatingSurfaceChrome(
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
    @Suppress("UNUSED_PARAMETER") continuousControlRim: Boolean = false,
): Modifier {
    val activeMaterial = ThemeManager.glassMaterialStyle
    val shadowMod = when {
        !elevationEnabled || shadowAlphaScale <= 0.001f -> Modifier
        usePopoverShadow && popoverElevation > 0.dp -> Modifier.dsSoftPopoverShadow(
            elevation = popoverElevation,
            cornerRadius = popoverCornerRadius,
            isDark = isDark,
            alphaScale = shadowAlphaScale,
            materialStyle = activeMaterial,
        )
        else -> Modifier.dsFloatingControlElevation(
            shape = shape,
            isDark = isDark,
            enabled = true,
            materialStyle = activeMaterial,
        )
    }
    val hasGlass = backdropBase != null && backdropBase.alpha > 0f && dsMaterialHasBackdrop()
    val materialMod = when {
        hasGlass && backdropBase != null -> Modifier.dsMaterialBackdrop(
            shape = shape,
            base = backdropBase,
            pressedScale = pressedScale,
            rim = rimEnabled,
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
