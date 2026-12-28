package com.agclio.core.video

import android.content.Context
import android.graphics.Matrix
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.RgbMatrix
import kotlin.math.PI
import kotlin.math.abs

/**
 * Single-pass Media3 `1.11.2` GPU effects for Agclio short-form vertical editing:
 * - [MaskGlEffect]: circle, rounded-rect, linear-gradient, and split-screen masks with smoothstep feathering
 * - [ShortFormEffectGlEffect]: vignette & 9-tap GPU blur backdrop
 * - [FlashWhiteRgbMatrix]: punchy dip-to-white transition
 * - [ClipMotionMatrixTransformation]: unified keyframe + zoom_punch + shake matrix transform
 */
@OptIn(UnstableApi::class)
internal class MaskGlEffect(
    private val mask: MaskSpec,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        MaskShaderProgram(mask, useHdr)

    private class MaskShaderProgram(
        private val mask: MaskSpec,
        useHdr: Boolean,
    ) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {

        private val glProgram: GlProgram = try {
            GlProgram(VERTEX_SHADER, MASK_FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }
        } catch (e: Exception) {
            throw VideoFrameProcessingException("Failed to compile Agclio MaskShaderProgram", e)
        }

        private var width: Int = 1
        private var height: Int = 1

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            width = inputWidth.coerceAtLeast(1)
            height = inputHeight.coerceAtLeast(1)
            return Size(width, height)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, /* texUnitIndex= */ 0)
                val kindCode = when (mask.kind) {
                    MaskKind.NONE -> 0
                    MaskKind.CIRCLE -> 1
                    MaskKind.ROUNDED_RECT -> 2
                    MaskKind.LINEAR_GRADIENT -> 3
                    MaskKind.SPLIT_SCREEN -> 4
                }
                glProgram.setIntUniform("uMaskKind", kindCode)
                glProgram.setFloatsUniform("uCenter", floatArrayOf(mask.centerX.coerceIn(0f, 1f), mask.centerY.coerceIn(0f, 1f)))
                glProgram.setFloatsUniform("uSize", floatArrayOf(mask.width.coerceIn(0.05f, 1f), mask.height.coerceIn(0.05f, 1f)))
                glProgram.setFloatUniform("uCornerRadius", mask.cornerRadius.coerceIn(0f, 0.5f))
                glProgram.setFloatUniform("uFeather", mask.feather.coerceIn(0.001f, 0.5f))
                glProgram.setFloatUniform("uAngleRad", (mask.angleDegrees * PI / 180.0).toFloat())
                glProgram.setFloatUniform("uSplitRatio", mask.splitRatio.coerceIn(0.05f, 0.95f))
                glProgram.setFloatUniform("uAspect", width.toFloat() / height.toFloat())
                glProgram.setIntUniform("uInvert", if (mask.invert) 1 else 0)
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: Exception) {
                throw VideoFrameProcessingException("MaskShaderProgram drawFrame failed", e)
            }
        }

        override fun release() {
            super.release()
            try {
                glProgram.delete()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        internal const val VERTEX_SHADER = """
            #version 100
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
            }
        """

        private const val MASK_FRAGMENT_SHADER = """
            #version 100
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform int uMaskKind;
            uniform vec2 uCenter;
            uniform vec2 uSize;
            uniform float uCornerRadius;
            uniform float uFeather;
            uniform float uAngleRad;
            uniform float uSplitRatio;
            uniform float uAspect;
            uniform int uInvert;
            varying vec2 vTexSamplingCoord;

            void main() {
                vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
                // Convert OpenGL bottom-left UV to top-left normalized coordinates matching Rust IR
                vec2 uv = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
                float alpha = 1.0;

                if (uMaskKind == 1) {
                    // Circle / ellipse mask with aspect-ratio correction so equal width/height stays a true circle
                    vec2 delta = uv - uCenter;
                    vec2 aspectScale = vec2(max(uAspect, 0.001), 1.0);
                    vec2 halfRadius = max(uSize * 0.5, vec2(0.001));
                    // When width == height (circle), normalize in aspect-corrected space using min(rx, ry)
                    float ratioDiff = abs(uSize.x - uSize.y);
                    vec2 d = (ratioDiff < 0.005)
                        ? (delta * aspectScale) / vec2(halfRadius.x * min(uAspect, 1.0))
                        : (delta / halfRadius);
                    float dist = length(d) - 1.0;
                    alpha = 1.0 - smoothstep(-uFeather, uFeather, dist);
                } else if (uMaskKind == 2) {
                    // Rounded rectangle SDF with aspect-corrected uniform corner radius
                    vec2 aspectScale = vec2(max(uAspect, 0.001), 1.0);
                    vec2 halfSize = max(uSize * 0.5, vec2(0.001)) * aspectScale;
                    float r = min(uCornerRadius * min(uAspect, 1.0), min(halfSize.x, halfSize.y));
                    vec2 q = abs((uv - uCenter) * aspectScale) - (halfSize - vec2(r));
                    float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
                    alpha = 1.0 - smoothstep(-uFeather, uFeather, dist);
                } else if (uMaskKind == 3 || uMaskKind == 4) {
                    // Linear gradient / split-screen along uAngleRad
                    vec2 dir = vec2(cos(uAngleRad), sin(uAngleRad));
                    float proj = dot(uv - vec2(0.5), dir) + 0.5;
                    float edge = uSplitRatio;
                    float f = (uMaskKind == 4) ? min(uFeather, 0.01) : max(uFeather, 0.02);
                    alpha = 1.0 - smoothstep(edge - f, edge + f, proj);
                }

                if (uInvert == 1) {
                    alpha = 1.0 - alpha;
                }
                gl_FragColor = vec4(src.rgb * alpha, src.a * alpha);
            }
        """
    }
}

/**
 * Single-pass GPU fragment effect for short-form `vignette` and `blur_bg` (9-tap blur backdrop).
 */
@OptIn(UnstableApi::class)
internal class ShortFormEffectGlEffect(
    private val vignetteIntensity: Float = 0f,
    private val blurIntensity: Float = 0f,
    private val cropRectForBlurBg: CropRect? = null,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        ShortFormShaderProgram(vignetteIntensity, blurIntensity, cropRectForBlurBg, useHdr)

    private class ShortFormShaderProgram(
        private val vignetteIntensity: Float,
        private val blurIntensity: Float,
        private val cropRectForBlurBg: CropRect?,
        useHdr: Boolean,
    ) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {

        private val glProgram: GlProgram = try {
            GlProgram(MaskGlEffect.VERTEX_SHADER, EFFECT_FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }
        } catch (e: Exception) {
            throw VideoFrameProcessingException("Failed to compile ShortFormShaderProgram", e)
        }

        private var width = 1
        private var height = 1

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            width = inputWidth.coerceAtLeast(1)
            height = inputHeight.coerceAtLeast(1)
            return Size(width, height)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                glProgram.setFloatUniform("uVignette", vignetteIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uBlur", blurIntensity.coerceIn(0f, 1f))
                glProgram.setFloatsUniform("uTexelSize", floatArrayOf(1f / width.toFloat(), 1f / height.toFloat()))
                val c = cropRectForBlurBg
                glProgram.setIntUniform("uHasCropWindow", if (c != null) 1 else 0)
                glProgram.setFloatsUniform(
                    "uCropWindow",
                    if (c != null) floatArrayOf(c.left, c.top, c.right, c.bottom) else floatArrayOf(0f, 0f, 1f, 1f),
                )
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: Exception) {
                throw VideoFrameProcessingException("ShortFormShaderProgram drawFrame failed", e)
            }
        }

        override fun release() {
            super.release()
            try {
                glProgram.delete()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val EFFECT_FRAGMENT_SHADER = """
            #version 100
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform float uVignette;
            uniform float uBlur;
            uniform vec2 uTexelSize;
            uniform int uHasCropWindow;
            uniform vec4 uCropWindow;
            varying vec2 vTexSamplingCoord;

            vec4 sampleClamped(vec2 uv, vec2 lo, vec2 hi) {
                return texture2D(uTexSampler, clamp(uv, lo, hi));
            }

            vec4 blurSmooth(vec2 uv, float radius, vec2 lo, vec2 hi) {
                vec2 r1 = uTexelSize * (radius * 0.45);
                vec2 r2 = uTexelSize * radius;
                vec4 sum = sampleClamped(uv, lo, hi) * 0.16;
                // Inner 4 cardinal taps
                sum += sampleClamped(uv + vec2(-r1.x, 0.0), lo, hi) * 0.10;
                sum += sampleClamped(uv + vec2(r1.x, 0.0), lo, hi) * 0.10;
                sum += sampleClamped(uv + vec2(0.0, -r1.y), lo, hi) * 0.10;
                sum += sampleClamped(uv + vec2(0.0, r1.y), lo, hi) * 0.10;
                // Outer 8 ring taps
                sum += sampleClamped(uv + vec2(-r2.x, 0.0), lo, hi) * 0.06;
                sum += sampleClamped(uv + vec2(r2.x, 0.0), lo, hi) * 0.06;
                sum += sampleClamped(uv + vec2(0.0, -r2.y), lo, hi) * 0.06;
                sum += sampleClamped(uv + vec2(0.0, r2.y), lo, hi) * 0.06;
                sum += sampleClamped(uv + vec2(-r2.x, -r2.y) * 0.7071, lo, hi) * 0.05;
                sum += sampleClamped(uv + vec2(r2.x, -r2.y) * 0.7071, lo, hi) * 0.05;
                sum += sampleClamped(uv + vec2(-r2.x, r2.y) * 0.7071, lo, hi) * 0.05;
                sum += sampleClamped(uv + vec2(r2.x, r2.y) * 0.7071, lo, hi) * 0.05;
                return sum;
            }

            void main() {
                vec2 uvTopLeft = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
                vec4 color = texture2D(uTexSampler, vTexSamplingCoord);

                if (uBlur > 0.001) {
                    bool insideSharpWindow = (uHasCropWindow == 1) &&
                        uvTopLeft.x >= uCropWindow.x && uvTopLeft.x <= uCropWindow.z &&
                        uvTopLeft.y >= uCropWindow.y && uvTopLeft.y <= uCropWindow.w;
                    if (!insideSharpWindow) {
                        vec2 sampleUv = vTexSamplingCoord;
                        vec2 lo = vec2(0.001, 0.001);
                        vec2 hi = vec2(0.999, 0.999);
                        if (uHasCropWindow == 1) {
                            // Map full-frame UV onto the sharp foreground window (aspect-fill cover)
                            // so letterbox bars render a true blurred backdrop of the video content.
                            vec2 winMinGl = vec2(uCropWindow.x, 1.0 - uCropWindow.w);
                            vec2 winMaxGl = vec2(uCropWindow.z, 1.0 - uCropWindow.y);
                            vec2 winSize = max(winMaxGl - winMinGl, vec2(0.01));
                            vec2 winCenter = (winMinGl + winMaxGl) * 0.5;
                            float coverScale = min(winSize.x, winSize.y);
                            sampleUv = winCenter + (vTexSamplingCoord - vec2(0.5)) * coverScale;
                            lo = winMinGl + uTexelSize;
                            hi = winMaxGl - uTexelSize;
                        }
                        vec4 blurred = blurSmooth(sampleUv, 3.0 + uBlur * 6.0, lo, hi);
                        color = vec4(blurred.rgb * 0.74, blurred.a);
                    }
                }

                if (uVignette > 0.001) {
                    vec2 centered = vTexSamplingCoord - vec2(0.5);
                    float dist = length(centered) * 1.4142;
                    float vig = smoothstep(0.45, 1.15, dist) * (0.72 * uVignette);
                    color.rgb *= (1.0 - vig);
                }

                gl_FragColor = color;
            }
        """
    }
}

/**
 * GPU dip-to-white (`flash_white`) transition matrix along a clip's presentation timeline.
 */
@OptIn(UnstableApi::class)
internal class FlashWhiteRgbMatrix(
    private val clipDurationUs: Long,
    private val flashInUs: Long,
    private val flashOutUs: Long,
) : RgbMatrix {
    override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
        var whiteMix = 0f
        if (flashInUs > 0L && presentationTimeUs < flashInUs) {
            val p = (presentationTimeUs.toFloat() / flashInUs.toFloat()).coerceIn(0f, 1f)
            whiteMix = maxOf(whiteMix, 1f - KeyframeInterpolator.applyEasing(p, EasingKind.EASE_OUT))
        }
        if (flashOutUs > 0L && clipDurationUs > 0L) {
            val remaining = clipDurationUs - presentationTimeUs
            if (remaining < flashOutUs) {
                val p = (remaining.toFloat() / flashOutUs.toFloat()).coerceIn(0f, 1f)
                whiteMix = maxOf(whiteMix, 1f - KeyframeInterpolator.applyEasing(p, EasingKind.EASE_OUT))
            }
        }
        val keep = (1f - whiteMix).coerceIn(0f, 1f)
        // Column-major 4x4 RGB matrix: out = keep * rgb + whiteMix * 1.0
        return floatArrayOf(
            keep, 0f, 0f, 0f,
            0f, keep, 0f, 0f,
            0f, 0f, keep, 0f,
            whiteMix, whiteMix, whiteMix, 1f,
        )
    }
}

/**
 * Pre-crop source-space pan transformation for smooth 16:9 -> 9:16 auto-reframe tracking.
 *
 * Translates the uncropped source frame BEFORE [androidx.media3.effect.Crop] so the crop
 * window pans across real source pixels without ever exposing black borders.
 */
@OptIn(UnstableApi::class)
internal class PreCropPanMatrixTransformation(
    private val cropRect: CropRect,
    private val keyframes: List<TransformKeyframe>,
) : MatrixTransformation {

    private val matrix = Matrix()
    private val winW = (cropRect.right - cropRect.left).coerceIn(0.05f, 1f)
    private val winH = (cropRect.bottom - cropRect.top).coerceIn(0.05f, 1f)

    override fun getMatrix(presentationTimeUs: Long): Matrix {
        val timeMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
        val kf = KeyframeInterpolator.evaluate(keyframes, timeMs)
        // Convert crop-window normalized shift back to source normalized space and clamp to source [0, 1] bounds.
        val dxNorm = (kf.translateX * winW).coerceIn(cropRect.right - 1f, cropRect.left)
        val dyNorm = (kf.translateY * winH).coerceIn(cropRect.bottom - 1f, cropRect.top)
        // Media3 NDC spans [-1, 1] (width 2.0, +Y up vs top-left +Y down).
        val ndcShiftX = dxNorm * 2f
        val ndcShiftY = -dyNorm * 2f

        matrix.reset()
        if (abs(ndcShiftX) > 1e-4f || abs(ndcShiftY) > 1e-4f) {
            matrix.postTranslate(ndcShiftX, ndcShiftY)
        }
        return matrix
    }
}

/**
 * Per-frame GPU [MatrixTransformation] combining unified [TransformKeyframe]s
 * and short-form motion effects (`zoom_punch`, `shake`).
 */
@OptIn(UnstableApi::class)
internal class ClipMotionMatrixTransformation(
    private val keyframes: List<TransformKeyframe>,
    private val effects: List<VisualEffectSpec>,
    private val outputAspect: Float = 1f,
    private val applyKeyframeTranslation: Boolean = true,
) : MatrixTransformation {

    private val matrix = Matrix()
    private val safeAspect = outputAspect.coerceIn(0.1f, 10f)

    override fun getMatrix(presentationTimeUs: Long): Matrix {
        val timeMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
        val kf = KeyframeInterpolator.evaluate(keyframes, timeMs)
        val fx = KeyframeInterpolator.evaluateClipEffects(effects, timeMs)

        val totalScale = (kf.scale * fx.scale).coerceIn(0.1f, 4.0f)
        val kfTx = if (applyKeyframeTranslation) kf.translateX else 0f
        val kfTy = if (applyKeyframeTranslation) kf.translateY else 0f
        val totalTx = (kfTx + fx.translateX).coerceIn(-1.5f, 1.5f)
        // Keyframe translateY follows top-left screen convention (+Y down); Media3 NDC is +Y up.
        val totalTy = (-kfTy + fx.translateY).coerceIn(-1.5f, 1.5f)
        val totalRot = kf.rotationDegrees + fx.rotationDegrees

        matrix.reset()
        if (abs(totalScale - 1f) > 1e-4f) {
            matrix.postScale(totalScale, totalScale)
        }
        if (abs(totalRot) > 1e-3f) {
            // Aspect-correct rotation in NDC space to prevent shearing on 9:16 / 16:9 frames.
            matrix.postScale(safeAspect, 1f)
            matrix.postRotate(totalRot)
            matrix.postScale(1f / safeAspect, 1f)
        }
        if (abs(totalTx) > 1e-4f || abs(totalTy) > 1e-4f) {
            matrix.postTranslate(totalTx, totalTy)
        }
        return matrix
    }
}
