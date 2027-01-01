package com.agclio.ui.designsystem

import com.agclio.theme.ThemeManager
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.effects.runtimeShaderEffect
import com.kyant.backdrop.isRenderEffectSupported
import com.kyant.backdrop.isRuntimeShaderSupported

private const val FrostedProgressiveBlurShader = """
uniform shader content;
uniform float2 uAxis;
uniform float2 uMinBound;
uniform float2 uMaxBound;
uniform float uInvHeight;
uniform float uPadding;
uniform float uMaxRadius;
uniform float uEdgeTop;
uniform float uFadeOpenBoundary;

half4 main(float2 coord) {
    float normY = clamp((coord.y - uPadding) * uInvHeight, 0.0, 1.0);
    float edgeT = uEdgeTop > 0.5 ? (1.0 - normY) : normY;
    float curve = edgeT * edgeT * (3.0 - 2.0 * edgeT);
    float radius = uMaxRadius * curve;
    // Fade only the final, already near-zero-blur tail of the light chat top
    // backdrop. AGSL colors are premultiplied, so scale all channels together.
    half coverage = half(uFadeOpenBoundary > 0.5
        ? smoothstep(0.0, 0.12, edgeT)
        : 1.0);
    if (radius < 0.35) {
        return content.eval(coord) * coverage;
    }
    if (radius < 4.0) {
        float2 stepVec = uAxis * (radius * 0.5);
        half4 acc = content.eval(clamp(coord, uMinBound, uMaxBound)) * 0.49911642;
        acc += (content.eval(clamp(coord + stepVec, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec, uMinBound, uMaxBound))) * 0.22851215;
        acc += (content.eval(clamp(coord + stepVec * 2.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 2.0, uMinBound, uMaxBound))) * 0.02192964;
        return acc * coverage;
    }
    if (radius < 12.0) {
        float2 stepVec = uAxis * (radius * 0.25);
        half4 acc = content.eval(clamp(coord, uMinBound, uMaxBound)) * 0.25040447;
        acc += (content.eval(clamp(coord + stepVec * 1.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 1.0, uMinBound, uMaxBound))) * 0.20597710;
        acc += (content.eval(clamp(coord + stepVec * 2.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 2.0, uMinBound, uMaxBound))) * 0.11464352;
        acc += (content.eval(clamp(coord + stepVec * 3.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 3.0, uMinBound, uMaxBound))) * 0.04317515;
        acc += (content.eval(clamp(coord + stepVec * 4.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 4.0, uMinBound, uMaxBound))) * 0.01100200;
        return acc * coverage;
    }
    float2 stepVec = uAxis * (radius * 0.125);
    half4 acc = content.eval(clamp(coord, uMinBound, uMaxBound)) * 0.12563068;
    acc += (content.eval(clamp(coord + stepVec * 1.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 1.0, uMinBound, uMaxBound))) * 0.11964373;
    acc += (content.eval(clamp(coord + stepVec * 2.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 2.0, uMinBound, uMaxBound))) * 0.10334098;
    acc += (content.eval(clamp(coord + stepVec * 3.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 3.0, uMinBound, uMaxBound))) * 0.08095500;
    acc += (content.eval(clamp(coord + stepVec * 4.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 4.0, uMinBound, uMaxBound))) * 0.05751792;
    acc += (content.eval(clamp(coord + stepVec * 5.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 5.0, uMinBound, uMaxBound))) * 0.03706390;
    acc += (content.eval(clamp(coord + stepVec * 6.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 6.0, uMinBound, uMaxBound))) * 0.02166145;
    acc += (content.eval(clamp(coord + stepVec * 7.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 7.0, uMinBound, uMaxBound))) * 0.01148186;
    acc += (content.eval(clamp(coord + stepVec * 8.0, uMinBound, uMaxBound)) + content.eval(clamp(coord - stepVec * 8.0, uMinBound, uMaxBound))) * 0.00551983;
    return acc * coverage;
}
"""

internal fun dsFrostedProgressiveEdgeVeil(
    base: Color,
    edge: DsEdge,
    isDark: Boolean,
): Brush {
    val peak = if (isDark) 0.72f else 0.68f
    val midHigh = if (isDark) 0.46f else 0.44f
    val midLow = if (isDark) 0.16f else 0.14f
    return when (edge) {
        DsEdge.Top -> Brush.verticalGradient(
            0.00f to base.copy(alpha = peak),
            0.36f to base.copy(alpha = midHigh),
            0.72f to base.copy(alpha = midLow),
            1.00f to base.copy(alpha = 0f),
        )
        DsEdge.Bottom -> Brush.verticalGradient(
            0.00f to base.copy(alpha = 0f),
            0.28f to base.copy(alpha = midLow),
            0.64f to base.copy(alpha = midHigh),
            1.00f to base.copy(alpha = peak),
        )
    }
}

/**
 * True variable-radius GPU progressive edge blur for [com.agclio.theme.GlassMaterialStyle.FROSTED].
 * Uses a 2-pass separable AGSL Gaussian kernel on Android 13+ so blur ramps smoothly from the
 * screen edge down to 0px with zero ghosting or bottom seam, paired with a light luminance veil.
 */
@Composable
internal fun Modifier.dsDrawFrostedProgressiveEdge(
    backdrop: Backdrop,
    base: Color,
    edge: DsEdge,
    isDark: Boolean,
    fallbackFade: Brush,
    fadeOpenBoundary: Boolean = false,
): Modifier {
    val maxBlurDp: Dp = (ThemeManager.glassBlurRadius.coerceIn(6, 28) * 0.95f).dp
    val veilBrush = remember(base, edge, isDark) {
        dsFrostedProgressiveEdgeVeil(base = base, edge = edge, isDark = isDark)
    }
    val useShader = isRuntimeShaderSupported()
    val useRenderEffect = isRenderEffectSupported()
    if (!useRenderEffect) return background(fallbackFade)
    val isTop = edge == DsEdge.Top

    val effectsLambda = remember(maxBlurDp, isTop, isDark, useShader, useRenderEffect, fadeOpenBoundary) {
        val block: com.kyant.backdrop.BackdropEffectScope.() -> Unit = {
            if (size.width >= 1f && size.height >= 1f && useRenderEffect) {
                if (useShader) {
                    val maxRadiusPx = maxBlurDp.toPx().coerceIn(4f, 36f)
                    val padPx = maxRadiusPx.toInt().toFloat().coerceAtLeast(1f)
                    if (padPx > padding) padding = padPx
                    val activePad = padding.toInt().toFloat()
                    val edgeFlag = if (isTop) 1f else 0f
                    val invHeight = 1f / size.height.coerceAtLeast(1f)
                    val minBoundX = activePad + 0.5f
                    val minBoundY = if (isTop) activePad + 0.5f else 0.5f
                    val maxBoundX = activePad + size.width - 0.5f
                    val maxBoundY = if (isTop) activePad * 2f + size.height - 0.5f else activePad + size.height - 0.5f
                    runtimeShaderEffect(
                        key = "FrostedProgressiveEdgeH",
                        shaderString = FrostedProgressiveBlurShader,
                        uniformShaderName = "content",
                    ) {
                        setFloatUniform("uAxis", 1f, 0f)
                        setFloatUniform("uMinBound", minBoundX, minBoundY)
                        setFloatUniform("uMaxBound", maxBoundX, maxBoundY)
                        setFloatUniform("uInvHeight", invHeight)
                        setFloatUniform("uPadding", activePad)
                        setFloatUniform("uMaxRadius", maxRadiusPx)
                        setFloatUniform("uEdgeTop", edgeFlag)
                        setFloatUniform("uFadeOpenBoundary", 0f)
                    }
                    runtimeShaderEffect(
                        key = "FrostedProgressiveEdgeV",
                        shaderString = FrostedProgressiveBlurShader,
                        uniformShaderName = "content",
                    ) {
                        setFloatUniform("uAxis", 0f, 1f)
                        setFloatUniform("uMinBound", minBoundX, minBoundY)
                        setFloatUniform("uMaxBound", maxBoundX, maxBoundY)
                        setFloatUniform("uInvHeight", invHeight)
                        setFloatUniform("uPadding", activePad)
                        setFloatUniform("uMaxRadius", maxRadiusPx)
                        setFloatUniform("uEdgeTop", edgeFlag)
                        setFloatUniform("uFadeOpenBoundary", if (fadeOpenBoundary) 1f else 0f)
                    }
                } else {
                    colorControls(
                        brightness = if (isDark) 0.02f else 0.04f,
                        contrast = 0.95f,
                        saturation = 1.08f,
                    )
                    blur((maxBlurDp.toPx() * 0.45f).coerceIn(2f, 18f))
                }
            }
        }
        block
    }
    val activeOverlay = if (useShader) veilBrush else fallbackFade
    val shapeLambda = remember { { RectangleShape } }
    val onDrawBackdropLambda = remember {
        val block: DrawScope.(DrawScope.() -> Unit) -> Unit = { drawBackdrop ->
            if (size.width > 0f && size.height > 0f) drawBackdrop()
        }
        block
    }
    val onDrawSurfaceLambda = remember(activeOverlay) {
        val block: DrawScope.() -> Unit = {
            if (size.width > 0f && size.height > 0f) {
                drawRect(brush = activeOverlay)
            }
        }
        block
    }
    return drawBackdrop(
        backdrop = backdrop,
        shape = shapeLambda,
        shadow = null,
        innerShadow = null,
        highlight = null,
        effects = effectsLambda,
        onDrawBehind = null,
        onDrawBackdrop = onDrawBackdropLambda,
        onDrawSurface = onDrawSurfaceLambda,
    )
}
