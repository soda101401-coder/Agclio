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
    private val glitchIntensity: Float = 0f,
    private val chromaticIntensity: Float = 0f,
    private val filmGrainIntensity: Float = 0f,
    private val bloomIntensity: Float = 0f,
    private val vhsIntensity: Float = 0f,
    private val radialBlurIntensity: Float = 0f,
    private val flashBlackIntensity: Float = 0f,
    private val pixelateIntensity: Float = 0f,
    private val neonEdgeIntensity: Float = 0f,
    private val retroWarmIntensity: Float = 0f,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        ShortFormShaderProgram(
            vignetteIntensity = vignetteIntensity,
            blurIntensity = blurIntensity,
            cropRectForBlurBg = cropRectForBlurBg,
            glitchIntensity = glitchIntensity,
            chromaticIntensity = chromaticIntensity,
            filmGrainIntensity = filmGrainIntensity,
            bloomIntensity = bloomIntensity,
            vhsIntensity = vhsIntensity,
            radialBlurIntensity = radialBlurIntensity,
            flashBlackIntensity = flashBlackIntensity,
            pixelateIntensity = pixelateIntensity,
            neonEdgeIntensity = neonEdgeIntensity,
            retroWarmIntensity = retroWarmIntensity,
            useHdr = useHdr,
        )

    private class ShortFormShaderProgram(
        private val vignetteIntensity: Float,
        private val blurIntensity: Float,
        private val cropRectForBlurBg: CropRect?,
        private val glitchIntensity: Float,
        private val chromaticIntensity: Float,
        private val filmGrainIntensity: Float,
        private val bloomIntensity: Float,
        private val vhsIntensity: Float,
        private val radialBlurIntensity: Float,
        private val flashBlackIntensity: Float,
        private val pixelateIntensity: Float,
        private val neonEdgeIntensity: Float,
        private val retroWarmIntensity: Float,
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
                glProgram.setFloatUniform("uTimeSec", (presentationTimeUs / 1_000_000.0).toFloat())
                glProgram.setFloatUniform("uVignette", vignetteIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uBlur", blurIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uGlitch", glitchIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uChromatic", chromaticIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uFilmGrain", filmGrainIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uBloom", bloomIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uVhs", vhsIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uRadialBlur", radialBlurIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uFlashBlack", flashBlackIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uPixelate", pixelateIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uNeonEdge", neonEdgeIntensity.coerceIn(0f, 1f))
                glProgram.setFloatUniform("uRetroWarm", retroWarmIntensity.coerceIn(0f, 1f))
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
            uniform float uTimeSec;
            uniform float uVignette;
            uniform float uBlur;
            uniform float uGlitch;
            uniform float uChromatic;
            uniform float uFilmGrain;
            uniform float uBloom;
            uniform float uVhs;
            uniform float uRadialBlur;
            uniform float uFlashBlack;
            uniform float uPixelate;
            uniform float uNeonEdge;
            uniform float uRetroWarm;
            uniform vec2 uTexelSize;
            uniform int uHasCropWindow;
            uniform vec4 uCropWindow;
            varying vec2 vTexSamplingCoord;

            float hash12(vec2 p) {
                vec3 p3 = fract(vec3(p.xyx) * 0.1031);
                p3 += dot(p3, p3.yzx + 33.33);
                return fract((p3.x + p3.y) * p3.z);
            }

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
                vec2 uv = vTexSamplingCoord;
                vec2 uvTopLeft = vec2(uv.x, 1.0 - uv.y);

                // 1. Pixelate mosaic grid
                if (uPixelate > 0.001) {
                    float cells = mix(180.0, 26.0, uPixelate);
                    vec2 grid = vec2(cells, cells * (uTexelSize.x / max(uTexelSize.y, 1e-5)));
                    uv = (floor(uv * grid) + 0.5) / grid;
                }

                // 2. Glitch horizontal slice jitter
                float glitchShift = 0.0;
                if (uGlitch > 0.001) {
                    float band = floor(uv.y * 24.0);
                    float tick = floor(uTimeSec * 15.0);
                    float rnd = hash12(vec2(band, tick));
                    if (rnd > (0.86 - 0.24 * uGlitch)) {
                        glitchShift = (hash12(vec2(band + 17.0, tick)) - 0.5) * 0.08 * uGlitch;
                        uv.x = fract(uv.x + glitchShift);
                    }
                }

                vec4 color = texture2D(uTexSampler, uv);

                // 3. Radial zoom motion blur
                if (uRadialBlur > 0.001) {
                    vec2 dir = (uv - vec2(0.5)) * (0.045 * uRadialBlur);
                    vec4 acc = color * 0.28;
                    acc += texture2D(uTexSampler, clamp(uv - dir * 0.35, 0.001, 0.999)) * 0.22;
                    acc += texture2D(uTexSampler, clamp(uv - dir * 0.70, 0.001, 0.999)) * 0.18;
                    acc += texture2D(uTexSampler, clamp(uv - dir * 1.05, 0.001, 0.999)) * 0.16;
                    acc += texture2D(uTexSampler, clamp(uv - dir * 1.40, 0.001, 0.999)) * 0.16;
                    color = acc;
                }

                // 4. Chromatic aberration (RGB split) + glitch RGB split
                float chromaAmt = uChromatic * 0.012 + abs(glitchShift) * 0.45 + uVhs * 0.004;
                if (chromaAmt > 0.0005) {
                    vec2 radial = uv - vec2(0.5);
                    vec2 off = radial * chromaAmt * 2.2 + vec2(chromaAmt * 0.5, 0.0);
                    float r = texture2D(uTexSampler, clamp(uv + off, 0.001, 0.999)).r;
                    float b = texture2D(uTexSampler, clamp(uv - off, 0.001, 0.999)).b;
                    color.r = mix(color.r, r, clamp(uChromatic + uGlitch + uVhs * 0.6, 0.0, 1.0));
                    color.b = mix(color.b, b, clamp(uChromatic + uGlitch + uVhs * 0.6, 0.0, 1.0));
                }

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

                // 5. Dreamy bloom / halation glow
                if (uBloom > 0.001) {
                    vec4 soft = blurSmooth(uv, 4.0 + uBloom * 6.0, vec2(0.001), vec2(0.999));
                    float lum = dot(soft.rgb, vec3(0.299, 0.587, 0.114));
                    vec3 glow = max(soft.rgb - vec3(0.52), vec3(0.0)) * (1.25 * uBloom * smoothstep(0.42, 0.95, lum));
                    color.rgb = clamp(color.rgb + glow, 0.0, 1.0);
                }

                // 6. Neon Sobel edge overlay
                if (uNeonEdge > 0.001) {
                    vec2 t = uTexelSize * 1.6;
                    float tl = dot(texture2D(uTexSampler, clamp(uv + vec2(-t.x, -t.y), 0.001, 0.999)).rgb, vec3(0.3, 0.59, 0.11));
                    float tr = dot(texture2D(uTexSampler, clamp(uv + vec2( t.x, -t.y), 0.001, 0.999)).rgb, vec3(0.3, 0.59, 0.11));
                    float bl = dot(texture2D(uTexSampler, clamp(uv + vec2(-t.x,  t.y), 0.001, 0.999)).rgb, vec3(0.3, 0.59, 0.11));
                    float br = dot(texture2D(uTexSampler, clamp(uv + vec2( t.x,  t.y), 0.001, 0.999)).rgb, vec3(0.3, 0.59, 0.11));
                    float gx = (tr + br) - (tl + bl);
                    float gy = (bl + br) - (tl + tr);
                    float edge = clamp(sqrt(gx * gx + gy * gy) * 3.2, 0.0, 1.0);
                    vec3 neon = mix(vec3(0.12, 0.88, 1.0), vec3(1.0, 0.22, 0.78), uv.y);
                    color.rgb = mix(color.rgb, clamp(color.rgb * 0.55 + neon * edge * 1.4, 0.0, 1.0), uNeonEdge);
                }

                // 7. Retro warm darkroom curve (lifted blacks + amber highlights)
                if (uRetroWarm > 0.001) {
                    vec3 lifted = color.rgb * 0.88 + vec3(0.06, 0.045, 0.025);
                    vec3 warm = vec3(
                        min(1.0, lifted.r * 1.08),
                        min(1.0, lifted.g * 1.01),
                        lifted.b * 0.86
                    );
                    color.rgb = mix(color.rgb, warm, uRetroWarm);
                }

                // 8. VHS CRT scanlines + subtle tracking flicker
                if (uVhs > 0.001) {
                    float scan = sin(uv.y * 520.0 + uTimeSec * 12.0) * 0.5 + 0.5;
                    float scanDark = mix(1.0, 0.82 + 0.18 * scan, uVhs);
                    color.rgb *= scanDark;
                    color.rgb = mix(color.rgb, color.rgb * vec3(1.04, 0.98, 1.05), uVhs * 0.45);
                }

                // 9. Animated organic film grain
                if (uFilmGrain > 0.001 || uVhs > 0.001) {
                    float grainAmt = max(uFilmGrain, uVhs * 0.45);
                    float n = hash12(uv * vec2(480.0, 480.0) + fract(uTimeSec * 37.0) * 100.0) - 0.5;
                    color.rgb = clamp(color.rgb + vec3(n * 0.18 * grainAmt), 0.0, 1.0);
                }

                // 10. Rhythmic dip-to-black beat flash
                if (uFlashBlack > 0.001) {
                    float beat = fract(uTimeSec * 2.0);
                    float dip = smoothstep(0.0, 0.12, beat) * (1.0 - smoothstep(0.12, 0.26, beat));
                    color.rgb *= (1.0 - dip * 0.88 * uFlashBlack);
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


/**
 * GPU `gl-transitions`-style per-clip transition shader covering zoom, push-slide,
 * directional wipe, circle iris, blur dissolve, glitch cut, and whip-spin blur
 * across both clip intro ([inKind]/[inDurationUs]) and outro ([outKind]/[outDurationUs]).
 */
@OptIn(UnstableApi::class)
internal class ClipTransitionGlEffect(
    private val clipDurationUs: Long,
    private val inKind: TransitionKind = TransitionKind.NONE,
    private val inDurationUs: Long = 0L,
    private val outKind: TransitionKind = TransitionKind.NONE,
    private val outDurationUs: Long = 0L,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        TransitionShaderProgram(clipDurationUs, inKind, inDurationUs, outKind, outDurationUs, useHdr)

    private class TransitionShaderProgram(
        private val clipDurationUs: Long,
        private val inKind: TransitionKind,
        private val inDurationUs: Long,
        private val outKind: TransitionKind,
        private val outDurationUs: Long,
        useHdr: Boolean,
    ) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {

        private val glProgram: GlProgram = try {
            GlProgram(MaskGlEffect.VERTEX_SHADER, TRANSITION_FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }
        } catch (e: Exception) {
            throw VideoFrameProcessingException("Failed to compile TransitionShaderProgram", e)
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
                var activeCode = 0
                // progress: 0.0 = fully transitioned/obscured edge, 1.0 = clean normal frame
                var progress = 1f
                if (inKind != TransitionKind.NONE && inDurationUs > 0L && presentationTimeUs in 0L..inDurationUs) {
                    activeCode = kindToCode(inKind)
                    progress = (presentationTimeUs.toFloat() / inDurationUs.toFloat()).coerceIn(0f, 1f)
                } else if (outKind != TransitionKind.NONE && outDurationUs > 0L && clipDurationUs > 0L) {
                    val remaining = clipDurationUs - presentationTimeUs
                    if (remaining in 0L..outDurationUs) {
                        activeCode = kindToCode(outKind)
                        progress = (remaining.toFloat() / outDurationUs.toFloat()).coerceIn(0f, 1f)
                    }
                }
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                glProgram.setIntUniform("uKind", activeCode)
                glProgram.setFloatUniform("uProgress", progress)
                glProgram.setFloatsUniform("uTexelSize", floatArrayOf(1f / width.toFloat(), 1f / height.toFloat()))
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: Exception) {
                throw VideoFrameProcessingException("TransitionShaderProgram drawFrame failed", e)
            }
        }

        override fun release() {
            super.release()
            try {
                glProgram.delete()
            } catch (_: Exception) {
            }
        }

        private fun kindToCode(kind: TransitionKind): Int = when (kind) {
            TransitionKind.ZOOM_IN -> 1
            TransitionKind.ZOOM_OUT -> 2
            TransitionKind.SLIDE_LEFT -> 3
            TransitionKind.SLIDE_RIGHT -> 4
            TransitionKind.SLIDE_UP -> 5
            TransitionKind.WIPE_LEFT -> 6
            TransitionKind.CIRCLE_IRIS -> 7
            TransitionKind.BLUR_DISSOLVE -> 8
            TransitionKind.GLITCH_CUT -> 9
            TransitionKind.SPIN_BLUR -> 10
            else -> 0
        }
    }

    companion object {
        private const val TRANSITION_FRAGMENT_SHADER = """
            #version 100
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform int uKind;
            uniform float uProgress;
            uniform vec2 uTexelSize;
            varying vec2 vTexSamplingCoord;

            float easeOutCubic(float t) {
                float inv = 1.0 - clamp(t, 0.0, 1.0);
                return 1.0 - inv * inv * inv;
            }

            float hash12(vec2 p) {
                vec3 p3 = fract(vec3(p.xyx) * 0.1031);
                p3 += dot(p3, p3.yzx + 33.33);
                return fract((p3.x + p3.y) * p3.z);
            }

            void main() {
                vec2 uv = vTexSamplingCoord;
                if (uKind == 0 || uProgress >= 0.999) {
                    gl_FragColor = texture2D(uTexSampler, uv);
                    return;
                }
                float p = easeOutCubic(uProgress);
                float inv = 1.0 - p;

                if (uKind == 1 || uKind == 2) {
                    // Zoom In (1) / Zoom Out (2) with radial motion blur
                    float scale = (uKind == 1) ? mix(1.65, 1.0, p) : mix(0.58, 1.0, p);
                    vec2 zUv = (uv - 0.5) / scale + 0.5;
                    vec2 dir = (zUv - 0.5) * (0.055 * inv);
                    vec4 acc = texture2D(uTexSampler, clamp(zUv, 0.001, 0.999)) * 0.34;
                    acc += texture2D(uTexSampler, clamp(zUv - dir * 0.5, 0.001, 0.999)) * 0.33;
                    acc += texture2D(uTexSampler, clamp(zUv - dir, 0.001, 0.999)) * 0.33;
                    gl_FragColor = vec4(acc.rgb * mix(0.35, 1.0, p), acc.a);
                } else if (uKind == 3 || uKind == 4 || uKind == 5) {
                    // Slide Left (3), Slide Right (4), Slide Up (5)
                    vec2 offset = (uKind == 3) ? vec2(inv, 0.0)
                        : (uKind == 4) ? vec2(-inv, 0.0)
                        : vec2(0.0, -inv);
                    vec2 sUv = uv + offset;
                    if (sUv.x < 0.0 || sUv.x > 1.0 || sUv.y < 0.0 || sUv.y > 1.0) {
                        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    } else {
                        vec2 blur = offset * 0.035;
                        vec4 c = texture2D(uTexSampler, clamp(sUv, 0.001, 0.999)) * 0.5
                            + texture2D(uTexSampler, clamp(sUv - blur, 0.001, 0.999)) * 0.5;
                        gl_FragColor = c;
                    }
                } else if (uKind == 6) {
                    // Soft-feather Wipe Left
                    float mask = smoothstep(p - 0.08, p + 0.02, 1.0 - uv.x);
                    vec4 c = texture2D(uTexSampler, uv);
                    gl_FragColor = vec4(c.rgb * (1.0 - mask), c.a);
                } else if (uKind == 7) {
                    // Circle Iris
                    float d = length(uv - vec2(0.5));
                    float radius = mix(0.0, 0.85, p);
                    float mask = 1.0 - smoothstep(radius - 0.04, radius + 0.04, d);
                    vec4 c = texture2D(uTexSampler, uv);
                    gl_FragColor = vec4(c.rgb * mask, c.a);
                } else if (uKind == 8) {
                    // Blur Dissolve
                    vec2 r = uTexelSize * (12.0 * inv);
                    vec4 acc = texture2D(uTexSampler, uv) * 0.24;
                    acc += texture2D(uTexSampler, clamp(uv + vec2(-r.x, 0.0), 0.001, 0.999)) * 0.19;
                    acc += texture2D(uTexSampler, clamp(uv + vec2( r.x, 0.0), 0.001, 0.999)) * 0.19;
                    acc += texture2D(uTexSampler, clamp(uv + vec2(0.0, -r.y), 0.001, 0.999)) * 0.19;
                    acc += texture2D(uTexSampler, clamp(uv + vec2(0.0,  r.y), 0.001, 0.999)) * 0.19;
                    gl_FragColor = vec4(acc.rgb * mix(0.15, 1.0, p), acc.a);
                } else if (uKind == 9) {
                    // Glitch Cut
                    float band = floor(uv.y * 18.0);
                    float shift = (hash12(vec2(band, floor(uProgress * 12.0))) - 0.5) * 0.18 * inv;
                    vec2 gUv = vec2(fract(uv.x + shift), uv.y);
                    float r = texture2D(uTexSampler, clamp(gUv + vec2(0.02 * inv, 0.0), 0.001, 0.999)).r;
                    float g = texture2D(uTexSampler, gUv).g;
                    float b = texture2D(uTexSampler, clamp(gUv - vec2(0.02 * inv, 0.0), 0.001, 0.999)).b;
                    gl_FragColor = vec4(vec3(r, g, b) * mix(0.4, 1.0, p), 1.0);
                } else {
                    // Spin Blur (10)
                    float angle = inv * 1.15;
                    float ca = cos(angle);
                    float sa = sin(angle);
                    vec2 centered = uv - 0.5;
                    vec2 rUv = vec2(centered.x * ca - centered.y * sa, centered.x * sa + centered.y * ca) + 0.5;
                    vec4 c = texture2D(uTexSampler, clamp(rUv, 0.001, 0.999));
                    gl_FragColor = vec4(c.rgb * mix(0.3, 1.0, p), c.a);
                }
            }
        """
    }
}
