package com.agclio.ui.designsystem

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.layout
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.agclio.theme.GlassMaterialStyle
import com.agclio.theme.ThemeManager
import kotlin.math.ceil

/**
 * Standard exterior shadow padding reserved inside Popup windows so [dsSoftPopoverShadow]
 * never clips against popup window bounds.
 */
val DS_POPOVER_SHADOW_INSET: Dp = 24.dp

/**
 * Cool slate-indigo shadow tint for light surfaces so exterior depth stays crisp and airy
 * instead of turning muddy grey, paired with deep obsidian in dark mode.
 */
private val DS_LIGHT_SHADOW_COLOR = Color(0xFF0E1726)
private val DS_DARK_SHADOW_COLOR = Color(0xFF000000)

private fun dsShadowTintColor(isDark: Boolean): Color =
    if (isDark) DS_DARK_SHADOW_COLOR else DS_LIGHT_SHADOW_COLOR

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
 * Multi-tier exterior shadow specification:
 * - [contactBlur] / [contactOffsetY] / [contactAlpha]: tight, near-centered ambient occlusion
 *   hugging the perimeter so floating controls separate cleanly without a dark hairline border.
 * - [ambientBlur] / [ambientOffsetY] / [ambientAlpha]: wide, airy diffuse lift with smooth
 *   Gaussian falloff. On Android 13+, an intermediate key-shadow tier is synthesized between
 *   contact and ambient in the same single-pass AGSL shader for natural 3-tier depth.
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
): DsExteriorShadowSpec = when (materialStyle) {
    GlassMaterialStyle.FROSTED -> if (isDark) {
        DsExteriorShadowSpec(
            contactBlur = 5.dp,
            contactOffsetY = 2.dp,
            contactAlpha = 0.24f,
            ambientBlur = 22.dp,
            ambientOffsetY = 8.dp,
            ambientAlpha = 0.36f,
        )
    } else {
        DsExteriorShadowSpec(
            contactBlur = 4.5.dp,
            contactOffsetY = 1.5.dp,
            contactAlpha = 0.055f,
            ambientBlur = 20.dp,
            ambientOffsetY = 6.dp,
            ambientAlpha = 0.095f,
        )
    }
    GlassMaterialStyle.LIQUID_GLASS -> if (isDark) {
        DsExteriorShadowSpec(
            contactBlur = 5.5.dp,
            contactOffsetY = 1.dp,
            contactAlpha = 0.16f,
            ambientBlur = 24.dp,
            ambientOffsetY = 2.5.dp,
            ambientAlpha = 0.20f,
        )
    } else {
        DsExteriorShadowSpec(
            contactBlur = 5.dp,
            contactOffsetY = 1.dp,
            contactAlpha = 0.045f,
            ambientBlur = 24.dp,
            ambientOffsetY = 2.5.dp,
            ambientAlpha = 0.052f,
        )
    }
    GlassMaterialStyle.SOLID -> if (isDark) {
        DsExteriorShadowSpec(
            contactBlur = 6.dp,
            contactOffsetY = 1.2.dp,
            contactAlpha = 0.18f,
            ambientBlur = 22.dp,
            ambientOffsetY = 3.dp,
            ambientAlpha = 0.22f,
        )
    } else {
        DsExteriorShadowSpec(
            contactBlur = 5.5.dp,
            contactOffsetY = 1.2.dp,
            contactAlpha = 0.05f,
            ambientBlur = 22.dp,
            ambientOffsetY = 3.dp,
            ambientAlpha = 0.055f,
        )
    }
}

internal fun dsSoftPopoverShadowSpec(
    isDark: Boolean,
    materialStyle: GlassMaterialStyle = GlassMaterialStyle.SOLID,
): DsExteriorShadowSpec = when (materialStyle) {
    GlassMaterialStyle.FROSTED -> if (isDark) {
        DsExteriorShadowSpec(
            contactBlur = 8.dp,
            contactOffsetY = 4.dp,
            contactAlpha = 0.28f,
            ambientBlur = 26.dp,
            ambientOffsetY = 10.dp,
            ambientAlpha = 0.44f,
        )
    } else {
        DsExteriorShadowSpec(
            contactBlur = 7.dp,
            contactOffsetY = 3.5.dp,
            contactAlpha = 0.068f,
            ambientBlur = 24.dp,
            ambientOffsetY = 9.dp,
            ambientAlpha = 0.13f,
        )
    }
    GlassMaterialStyle.LIQUID_GLASS -> if (isDark) {
        DsExteriorShadowSpec(
            contactBlur = 7.5.dp,
            contactOffsetY = 1.5.dp,
            contactAlpha = 0.18f,
            ambientBlur = 26.dp,
            ambientOffsetY = 4.dp,
            ambientAlpha = 0.24f,
        )
    } else {
        DsExteriorShadowSpec(
            contactBlur = 7.dp,
            contactOffsetY = 1.5.dp,
            contactAlpha = 0.048f,
            ambientBlur = 26.dp,
            ambientOffsetY = 4.dp,
            ambientAlpha = 0.072f,
        )
    }
    GlassMaterialStyle.SOLID -> if (isDark) {
        DsExteriorShadowSpec(
            contactBlur = 8.dp,
            contactOffsetY = 2.dp,
            contactAlpha = 0.20f,
            ambientBlur = 24.dp,
            ambientOffsetY = 4.5.dp,
            ambientAlpha = 0.26f,
        )
    } else {
        DsExteriorShadowSpec(
            contactBlur = 7.5.dp,
            contactOffsetY = 1.8.dp,
            contactAlpha = 0.052f,
            ambientBlur = 24.dp,
            ambientOffsetY = 4.5.dp,
            ambientAlpha = 0.078f,
        )
    }
}

/**
 * Single-pass analytical 3-tier exterior SDF shadow shader (Android 13+ / API 33):
 * - Computes exact per-corner rounded/squircle signed distance (continuous superellipse metric
 *   when [uSquircle] > 0 so shadows hug [DsSquircleShape] corners without circular mismatch).
 * - Evaluates 3 physically graded Gaussian falloffs (contact occlusion, mid key lift, wide
 *   airy ambient) via Abramowitz-Stegun `erfc` approximation with zero offscreen layers or
 *   `BlurMaskFilter` mask uploads.
 * - Subpixel exterior mask (`smoothstep(-0.35, 0.75, d0)`) eliminates interior bleed-through
 *   behind translucent glass surfaces with zero `ClipOp.Difference` dark seam.
 * - Smooth outer-edge taper (`uBounds`) guarantees zero hard cutoff inside bounded popup windows.
 */
private const val DsAnalyticalSdfShadowShader = """
uniform float2 uCenter;
uniform float2 uHalfSize;
uniform float4 uRadii;
uniform float uSquircle;
uniform float3 uContact;
uniform float3 uKey;
uniform float3 uAmbient;
uniform float4 uColor;
uniform float4 uBounds;
uniform float uEdgeFade;

float erfcApprox(float x) {
    float ax = abs(x);
    float t = 1.0 / (1.0 + 0.3275911 * ax);
    float poly = t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429))));
    float res = poly * exp(-ax * ax);
    return x >= 0.0 ? res : 2.0 - res;
}

float sdCornerBox(float2 p, float2 halfSize, float4 radii, float squircle) {
    float2 rPair = p.x >= 0.0 ? float2(radii.y, radii.z) : float2(radii.x, radii.w);
    float r = p.y >= 0.0 ? rPair.y : rPair.x;
    float minHalf = min(halfSize.x, halfSize.y);
    r = clamp(r, 0.0, minHalf);
    float2 q = abs(p) - (halfSize - float2(r));
    float2 posQ = max(q, 0.0);
    float circ = length(posQ) + min(max(q.x, q.y), 0.0) - r;
    if (squircle <= 0.01 || r <= 0.5 || r >= minHalf * 0.96 || posQ.x <= 1e-4 || posQ.y <= 1e-4) {
        return circ;
    }
    // Continuous squircle corner approximation (Lp superellipse blend strictly inside corner quadrant,
    // avoiding pow(0.0, p) undefined behavior on Adreno/Mali GPUs along straight edges).
    float2 nq = posQ / max(r, 1.0);
    float lp = pow(pow(nq.x, 2.55) + pow(nq.y, 2.55), 1.0 / 2.55) * r;
    float sq = lp + min(max(q.x, q.y), 0.0) - r;
    return mix(circ, sq, squircle);
}

half4 main(float2 coord) {
    float2 rel = coord - uCenter;
    float d0 = sdCornerBox(rel, uHalfSize, uRadii, uSquircle);
    float exteriorMask = smoothstep(-0.35, 0.75, d0);
    if (exteriorMask <= 0.001) {
        return half4(0.0);
    }

    float conSigma = 0.57735 * max(0.75, uContact.x) + 0.45;
    float dCon = sdCornerBox(rel - float2(0.0, uContact.y), uHalfSize, uRadii, uSquircle);
    float conShade = 0.5 * erfcApprox(dCon / (1.41421356 * conSigma)) * uContact.z;

    float keySigma = 0.57735 * max(1.0, uKey.x) + 0.5;
    float dKey = sdCornerBox(rel - float2(0.0, uKey.y), uHalfSize, uRadii, uSquircle);
    float keyShade = 0.5 * erfcApprox(dKey / (1.41421356 * keySigma)) * uKey.z;

    float ambSigma = 0.57735 * max(1.0, uAmbient.x) + 0.5;
    float dAmb = sdCornerBox(rel - float2(0.0, uAmbient.y), uHalfSize, uRadii, uSquircle);
    float ambShade = 0.5 * erfcApprox(dAmb / (1.41421356 * ambSigma)) * uAmbient.z;

    float combined = ambShade + keyShade * (1.0 - ambShade);
    combined = combined + conShade * (1.0 - combined);
    float a = clamp(combined * uColor.a * exteriorMask, 0.0, 1.0);

    if (uEdgeFade > 0.5) {
        float distEdge = min(
            min(coord.x - uBounds.x, uBounds.z - coord.x),
            min(coord.y - uBounds.y, uBounds.w - coord.y)
        );
        a *= smoothstep(0.0, uEdgeFade, distEdge);
    }
    return half4(half3(uColor.rgb * a), half(a));
}
"""

private fun extractShadowRadiiPx(
    shape: Shape,
    size: Size,
    layoutDirection: LayoutDirection,
    density: Density,
    fallbackCornerRadiusPx: Float = -1f,
): FloatArray {
    val maxRadius = size.minDimension * 0.5f
    if (shape is CornerBasedShape) {
        val isLtr = layoutDirection == LayoutDirection.Ltr
        val tl = (if (isLtr) shape.topStart else shape.topEnd).toPx(size, density).coerceIn(0f, maxRadius)
        val tr = (if (isLtr) shape.topEnd else shape.topStart).toPx(size, density).coerceIn(0f, maxRadius)
        val br = (if (isLtr) shape.bottomEnd else shape.bottomStart).toPx(size, density).coerceIn(0f, maxRadius)
        val bl = (if (isLtr) shape.bottomStart else shape.bottomEnd).toPx(size, density).coerceIn(0f, maxRadius)
        return floatArrayOf(tl, tr, br, bl)
    }
    val r = if (fallbackCornerRadiusPx >= 0f) fallbackCornerRadiusPx.coerceIn(0f, maxRadius) else maxRadius
    return floatArrayOf(r, r, r, r)
}

private class DsAnalyticalShadowElement(
    val shape: Shape?,
    val cornerRadius: Dp,
    val spec: DsExteriorShadowSpec,
    val isDark: Boolean,
    val strength: Float,
    val alphaScale: Float,
    val boundedInset: Dp,
) : ModifierNodeElement<DsAnalyticalShadowNode>() {

    override fun create(): DsAnalyticalShadowNode = DsAnalyticalShadowNode(
        shape = shape,
        cornerRadius = cornerRadius,
        spec = spec,
        isDark = isDark,
        strength = strength,
        alphaScale = alphaScale,
        boundedInset = boundedInset,
    )

    override fun update(node: DsAnalyticalShadowNode) {
        node.shape = shape
        node.cornerRadius = cornerRadius
        node.spec = spec
        node.isDark = isDark
        node.strength = strength
        node.alphaScale = alphaScale
        node.boundedInset = boundedInset
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "dsAnalyticalShadow"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DsAnalyticalShadowElement) return false
        return shape == other.shape &&
            cornerRadius == other.cornerRadius &&
            spec == other.spec &&
            isDark == other.isDark &&
            strength == other.strength &&
            alphaScale == other.alphaScale &&
            boundedInset == other.boundedInset
    }

    override fun hashCode(): Int {
        var result = shape?.hashCode() ?: 0
        result = 31 * result + cornerRadius.hashCode()
        result = 31 * result + spec.hashCode()
        result = 31 * result + isDark.hashCode()
        result = 31 * result + strength.hashCode()
        result = 31 * result + alphaScale.hashCode()
        result = 31 * result + boundedInset.hashCode()
        return result
    }
}

private class DsAnalyticalShadowNode(
    var shape: Shape?,
    var cornerRadius: Dp,
    var spec: DsExteriorShadowSpec,
    var isDark: Boolean,
    var strength: Float,
    var alphaScale: Float,
    var boundedInset: Dp,
) : DrawModifierNode, Modifier.Node() {

    private var cachedShader: Any? = null
    private var cachedBrush: ShaderBrush? = null

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun obtainBrush(): Pair<RuntimeShader, ShaderBrush> {
        val existingShader = cachedShader as? RuntimeShader
        val existingBrush = cachedBrush
        if (existingShader != null && existingBrush != null) {
            return existingShader to existingBrush
        }
        val shader = RuntimeShader(DsAnalyticalSdfShadowShader)
        val brush = ShaderBrush(shader)
        cachedShader = shader
        cachedBrush = brush
        return shader to brush
    }

    override fun ContentDrawScope.draw() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            alphaScale > 0.001f &&
            size.width > 0.5f &&
            size.height > 0.5f
        ) {
            val (shader, brush) = obtainBrush()
            val s = strength.coerceIn(0.35f, 1f)
            val conBlur = (spec.contactBlur.toPx() * s).coerceAtLeast(0.75f)
            val conY = spec.contactOffsetY.toPx() * s
            val conA = spec.contactAlpha

            val ambBlur = (spec.ambientBlur.toPx() * s).coerceAtLeast(1f)
            val ambY = spec.ambientOffsetY.toPx() * s
            val ambA = spec.ambientAlpha

            // Synthesize intermediate key shadow between contact occlusion and wide ambient lift.
            val keyBlur = (conBlur + (ambBlur - conBlur) * 0.36f).coerceAtLeast(1f)
            val keyY = conY + (ambY - conY) * 0.45f
            val keyA = (conA * 0.52f + ambA * 0.32f).coerceIn(0f, 0.55f)

            val activeShape = shape
            val radii = if (activeShape != null) {
                extractShadowRadiiPx(activeShape, size, layoutDirection, this, cornerRadius.toPx())
            } else {
                val r = cornerRadius.toPx().coerceIn(0f, size.minDimension * 0.5f)
                floatArrayOf(r, r, r, r)
            }
            val squircleFactor = when (activeShape) {
                is DsSquircleShape -> activeShape.cornerSmoothing.coerceIn(0f, 1f) * 0.65f
                null -> 0.42f // Popovers use DsSquircleShape corners by default
                else -> 0f
            }

            val boundedPx = if (boundedInset > 0.dp) boundedInset.toPx() else 0f
            val rawPadX = ceil(ambBlur * 2.15f)
            val rawPadTop = ceil(ambBlur * 1.95f)
            val rawPadBottom = ceil(ambBlur * 2.35f + ambY)

            val padLeft = if (boundedPx > 0f) minOf(rawPadX, boundedPx) else rawPadX
            val padRight = if (boundedPx > 0f) minOf(rawPadX, boundedPx) else rawPadX
            val padTop = if (boundedPx > 0f) minOf(rawPadTop, boundedPx) else rawPadTop
            val padBottom = if (boundedPx > 0f) minOf(rawPadBottom, boundedPx) else rawPadBottom

            val left = -padLeft
            val top = -padTop
            val right = size.width + padRight
            val bottom = size.height + padBottom
            val edgeFade = if (boundedPx > 0f) minOf(boundedPx * 0.45f, ambBlur * 0.6f) else 0f

            val tint = dsShadowTintColor(isDark)
            shader.setFloatUniform("uCenter", size.width * 0.5f, size.height * 0.5f)
            shader.setFloatUniform("uHalfSize", size.width * 0.5f, size.height * 0.5f)
            shader.setFloatUniform("uRadii", radii[0], radii[1], radii[2], radii[3])
            shader.setFloatUniform("uSquircle", squircleFactor)
            shader.setFloatUniform("uContact", conBlur, conY, conA)
            shader.setFloatUniform("uKey", keyBlur, keyY, keyA)
            shader.setFloatUniform("uAmbient", ambBlur, ambY, ambA)
            shader.setFloatUniform("uColor", tint.red, tint.green, tint.blue, alphaScale.coerceIn(0f, 1f))
            shader.setFloatUniform("uBounds", left, top, right, bottom)
            shader.setFloatUniform("uEdgeFade", edgeFade)

            drawRect(
                brush = brush,
                topLeft = Offset(left, top),
                size = Size(right - left, bottom - top),
            )
        }
        drawContent()
    }
}

/**
 * Legacy API < 33 fallback paint cache (keyed by density, mode, material, and quantized strength/alpha)
 * so pre-Android-13 devices never allocate Paint / BlurMaskFilter per frame.
 */
private object DsLegacyShadowPaintCache {
    private var cachedDensity = -1f
    private val cache = HashMap<Int, Pair<Paint, Paint>>(16)

    fun paints(
        isDark: Boolean,
        materialStyle: GlassMaterialStyle,
        isPopover: Boolean,
        density: Float,
        strength: Float,
        alphaScale: Float,
        spec: DsExteriorShadowSpec,
    ): Pair<Paint, Paint> {
        if (cachedDensity != density) {
            cachedDensity = density
            cache.clear()
        }
        val qStrength = (strength * 20f).toInt()
        val qAlpha = (alphaScale * 32f).toInt()
        val key = (if (isDark) 1 else 0) or
            (materialStyle.ordinal shl 1) or
            ((if (isPopover) 1 else 0) shl 4) or
            (qStrength shl 5) or
            (qAlpha shl 11)
        cache[key]?.let { return it }
        if (cache.size > 48) cache.clear()

        val tint = dsShadowTintColor(isDark)
        val contactBlurPx = (spec.contactBlur.value * density * strength).coerceAtLeast(1f)
        val contactPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint.copy(alpha = (spec.contactAlpha * alphaScale).coerceIn(0f, 1f)).toArgb()
            maskFilter = BlurMaskFilter(contactBlurPx, BlurMaskFilter.Blur.NORMAL)
        }
        val ambientBlurPx = (spec.ambientBlur.value * density * strength).coerceAtLeast(1f)
        val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint.copy(alpha = (spec.ambientAlpha * alphaScale).coerceIn(0f, 1f)).toArgb()
            maskFilter = BlurMaskFilter(ambientBlurPx, BlurMaskFilter.Blur.NORMAL)
        }
        return (contactPaint to ambientPaint).also { cache[key] = it }
    }
}

private fun Modifier.dsLegacyExteriorShadow(
    shape: Shape?,
    cornerRadius: Dp,
    spec: DsExteriorShadowSpec,
    isDark: Boolean,
    materialStyle: GlassMaterialStyle,
    isPopover: Boolean,
    strength: Float,
    alphaScale: Float,
): Modifier = drawWithCache {
    if (size.width <= 0f || size.height <= 0f || alphaScale <= 0.001f) {
        onDrawBehind {}
    } else {
        val resolvedOutline = shape?.createOutline(size, layoutDirection, this)
        val radius = cornerRadius.toPx().coerceIn(0f, minOf(size.width, size.height) / 2f)
        val clipOutlinePath = Path().apply {
            if (resolvedOutline != null) {
                addOutline(resolvedOutline)
            } else {
                addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(radius, radius)))
            }
        }
        val uniformCorner = if (resolvedOutline != null) {
            (resolvedOutline as? Outline.Rounded)?.roundRect?.let { rr ->
                val tl = rr.topLeftCornerRadius
                if (tl == rr.topRightCornerRadius && tl == rr.bottomLeftCornerRadius && tl == rr.bottomRightCornerRadius) {
                    tl
                } else null
            }
        } else {
            CornerRadius(radius, radius)
        }
        val androidPath = if (uniformCorner == null) clipOutlinePath.asAndroidPath() else null
        val contactOffsetYPx = spec.contactOffsetY.toPx() * strength
        val ambientOffsetYPx = spec.ambientOffsetY.toPx() * strength
        val (contactPaint, ambientPaint) = DsLegacyShadowPaintCache.paints(
            isDark = isDark,
            materialStyle = materialStyle,
            isPopover = isPopover,
            density = density,
            strength = strength,
            alphaScale = alphaScale,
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
 * Exterior-only multi-tier airy shadow for floating controls:
 * - Android 13+: single-pass analytical 3-tier SDF Gaussian shadow (zero offscreen layers,
 *   continuous squircle corner matching, cool-slate light tint, zero interior bleed-through).
 * - Below Android 13: cached two-tier exterior `BlurMaskFilter` fallback.
 */
fun Modifier.dsFloatingControlElevation(
    shape: Shape = CircleShape,
    isDark: Boolean = false,
    enabled: Boolean = true,
    materialStyle: GlassMaterialStyle = ThemeManager.glassMaterialStyle,
): Modifier {
    if (!enabled) return this
    val spec = dsFloatingControlShadowSpec(isDark, materialStyle)
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        this then DsAnalyticalShadowElement(
            shape = shape,
            cornerRadius = 0.dp,
            spec = spec,
            isDark = isDark,
            strength = 1f,
            alphaScale = 1f,
            boundedInset = 0.dp,
        )
    } else {
        dsLegacyExteriorShadow(
            shape = shape,
            cornerRadius = 0.dp,
            spec = spec,
            isDark = isDark,
            materialStyle = materialStyle,
            isPopover = false,
            strength = 1f,
            alphaScale = 1f,
        )
    }
}

/**
 * Exterior-only multi-tier diffuse shadow for popovers, menus, and dialogs:
 * - Android 13+: single-pass analytical 3-tier SDF Gaussian shadow with smooth edge attenuation
 *   inside [DS_POPOVER_SHADOW_INSET] so wide ambient tails never hard-clip against popup bounds.
 * - Below Android 13: cached two-tier exterior `BlurMaskFilter` fallback.
 */
fun Modifier.dsSoftPopoverShadow(
    elevation: Dp,
    cornerRadius: Dp,
    isDark: Boolean,
    alphaScale: Float,
    materialStyle: GlassMaterialStyle = ThemeManager.glassMaterialStyle,
    shape: Shape? = null,
): Modifier {
    if (alphaScale <= 0.001f || elevation <= 0.dp) return this
    val spec = dsSoftPopoverShadowSpec(isDark, materialStyle)
    val strength = (elevation / 16.dp).coerceIn(0.35f, 1f)
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        this then DsAnalyticalShadowElement(
            shape = shape,
            cornerRadius = cornerRadius,
            spec = spec,
            isDark = isDark,
            strength = strength,
            alphaScale = alphaScale,
            boundedInset = DS_POPOVER_SHADOW_INSET,
        )
    } else {
        dsLegacyExteriorShadow(
            shape = shape,
            cornerRadius = cornerRadius,
            spec = spec,
            isDark = isDark,
            materialStyle = materialStyle,
            isPopover = true,
            strength = strength,
            alphaScale = alphaScale,
        )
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
            shape = shape,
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
