package com.agclio.core.video

import android.content.Context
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

/**
 * Single-pass OpenGL ES 2.0/3.0 shader combining:
 * - Pro color grading: temperature, highlights, shadows, and unsharp-mask sharpen.
 * - Pure-GLSL talking-head beauty: YCbCr skin-masked edge-preserving bilateral smoothing,
 *   natural skin brightening (whitening), and subtle rosy warmth (zero external ML weights).
 */
@OptIn(UnstableApi::class)
internal class BeautyAndColorGlEffect(
    private val temperature: Float = 0f,
    private val highlights: Float = 0f,
    private val shadows: Float = 0f,
    private val sharpen: Float = 0f,
    private val skinSmooth: Float = 0f,
    private val skinWhiten: Float = 0f,
    private val skinRosy: Float = 0f,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        BeautyColorShaderProgram(
            temperature = temperature.coerceIn(-1f, 1f),
            highlights = highlights.coerceIn(-1f, 1f),
            shadows = shadows.coerceIn(-1f, 1f),
            sharpen = sharpen.coerceIn(0f, 1f),
            skinSmooth = skinSmooth.coerceIn(0f, 1f),
            skinWhiten = skinWhiten.coerceIn(0f, 1f),
            skinRosy = skinRosy.coerceIn(0f, 1f),
            useHdr = useHdr,
        )

    private class BeautyColorShaderProgram(
        private val temperature: Float,
        private val highlights: Float,
        private val shadows: Float,
        private val sharpen: Float,
        private val skinSmooth: Float,
        private val skinWhiten: Float,
        private val skinRosy: Float,
        useHdr: Boolean,
    ) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {

        private val glProgram: GlProgram = try {
            GlProgram(MaskGlEffect.VERTEX_SHADER, FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }
        } catch (e: Exception) {
            throw VideoFrameProcessingException("Failed to compile BeautyColorShaderProgram", e)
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
                glProgram.setFloatsUniform("uTexelSize", floatArrayOf(1f / width.toFloat(), 1f / height.toFloat()))
                glProgram.setFloatUniform("uTemperature", temperature)
                glProgram.setFloatUniform("uHighlights", highlights)
                glProgram.setFloatUniform("uShadows", shadows)
                glProgram.setFloatUniform("uSharpen", sharpen)
                glProgram.setFloatUniform("uSkinSmooth", skinSmooth)
                glProgram.setFloatUniform("uSkinWhiten", skinWhiten)
                glProgram.setFloatUniform("uSkinRosy", skinRosy)
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: Exception) {
                throw VideoFrameProcessingException("BeautyColorShaderProgram drawFrame failed", e)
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
        private const val FRAGMENT_SHADER = """
            #version 100
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform vec2 uTexelSize;
            uniform float uTemperature;
            uniform float uHighlights;
            uniform float uShadows;
            uniform float uSharpen;
            uniform float uSkinSmooth;
            uniform float uSkinWhiten;
            uniform float uSkinRosy;
            varying vec2 vTexSamplingCoord;

            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            // Soft YCbCr skin-tone probability mask (keeps hair, eyes, teeth, and background crisp)
            float skinMask(vec3 rgb) {
                float cb = 0.5 - 0.168736 * rgb.r - 0.331264 * rgb.g + 0.5 * rgb.b;
                float cr = 0.5 + 0.5 * rgb.r - 0.418688 * rgb.g - 0.081312 * rgb.b;
                float cbW = smoothstep(0.28, 0.34, cb) * (1.0 - smoothstep(0.47, 0.53, cb));
                float crW = smoothstep(0.51, 0.55, cr) * (1.0 - smoothstep(0.66, 0.72, cr));
                float yW = smoothstep(0.14, 0.24, luma(rgb));
                return clamp(cbW * crW * yW, 0.0, 1.0);
            }

            vec3 bilateralSmooth(vec2 uv, vec3 center, float radius) {
                vec2 step1 = uTexelSize * radius;
                vec2 step2 = uTexelSize * (radius * 1.85);
                vec3 sum = center * 1.5;
                float weightSum = 1.5;
                float sigma = 0.12;

                vec2 offsets[8];
                offsets[0] = vec2(-step1.x, 0.0);
                offsets[1] = vec2( step1.x, 0.0);
                offsets[2] = vec2(0.0, -step1.y);
                offsets[3] = vec2(0.0,  step1.y);
                offsets[4] = vec2(-step2.x, -step2.y);
                offsets[5] = vec2( step2.x, -step2.y);
                offsets[6] = vec2(-step2.x,  step2.y);
                offsets[7] = vec2( step2.x,  step2.y);

                for (int i = 0; i < 8; i++) {
                    vec3 s = texture2D(uTexSampler, clamp(uv + offsets[i], 0.001, 0.999)).rgb;
                    float diff = length(s - center);
                    float w = exp(-(diff * diff) / (2.0 * sigma * sigma));
                    sum += s * w;
                    weightSum += w;
                }
                return sum / max(weightSum, 1e-4);
            }

            void main() {
                vec2 uv = vTexSamplingCoord;
                vec4 src = texture2D(uTexSampler, uv);
                vec3 color = src.rgb;

                // 1. Talking-head beauty (skin-masked bilateral smooth + natural whiten + rosy tint)
                if (uSkinSmooth > 0.001 || uSkinWhiten > 0.001 || uSkinRosy > 0.001) {
                    float mask = skinMask(color);
                    if (mask > 0.01) {
                        if (uSkinSmooth > 0.001) {
                            vec3 smoothCol = bilateralSmooth(uv, color, 1.6 + uSkinSmooth * 2.8);
                            color = mix(color, smoothCol, mask * uSkinSmooth * 0.78);
                        }
                        if (uSkinWhiten > 0.001) {
                            // Gentle log-like highlight-safe skin lift
                            vec3 lifted = pow(max(color, vec3(1e-4)), vec3(1.0 - 0.22 * uSkinWhiten));
                            lifted = mix(lifted, lifted + vec3(0.04, 0.045, 0.05) * uSkinWhiten, 0.5);
                            color = mix(color, clamp(lifted, 0.0, 1.0), mask * uSkinWhiten * 0.72);
                        }
                        if (uSkinRosy > 0.001) {
                            vec3 rosy = clamp(color * vec3(1.0 + 0.09 * uSkinRosy, 1.0 - 0.02 * uSkinRosy, 1.0 - 0.01 * uSkinRosy), 0.0, 1.0);
                            color = mix(color, rosy, mask * uSkinRosy * 0.65);
                        }
                    }
                }

                // 2. Unsharp-mask sharpen
                if (uSharpen > 0.001) {
                    vec3 n = texture2D(uTexSampler, clamp(uv + vec2(0.0, -uTexelSize.y), 0.001, 0.999)).rgb;
                    vec3 s = texture2D(uTexSampler, clamp(uv + vec2(0.0,  uTexelSize.y), 0.001, 0.999)).rgb;
                    vec3 w = texture2D(uTexSampler, clamp(uv + vec2(-uTexelSize.x, 0.0), 0.001, 0.999)).rgb;
                    vec3 e = texture2D(uTexSampler, clamp(uv + vec2( uTexelSize.x, 0.0), 0.001, 0.999)).rgb;
                    vec3 blur4 = (n + s + w + e) * 0.25;
                    color = clamp(color + (color - blur4) * (1.15 * uSharpen), 0.0, 1.0);
                }

                // 3. Temperature (warm amber <-> cool blue, luma-balanced)
                if (abs(uTemperature) > 0.001) {
                    float t = uTemperature * 0.14;
                    color.r = clamp(color.r + t, 0.0, 1.0);
                    color.g = clamp(color.g + t * 0.15, 0.0, 1.0);
                    color.b = clamp(color.b - t, 0.0, 1.0);
                }

                // 4. Shadows & Highlights tonal shaping
                if (abs(uShadows) > 0.001 || abs(uHighlights) > 0.001) {
                    float y = luma(color);
                    float shadowMask = 1.0 - smoothstep(0.0, 0.55, y);
                    float highlightMask = smoothstep(0.45, 1.0, y);
                    float delta = shadowMask * (uShadows * 0.24) + highlightMask * (uHighlights * 0.24);
                    color = clamp(color + vec3(delta), 0.0, 1.0);
                }

                gl_FragColor = vec4(color, src.a);
            }
        """
    }
}
