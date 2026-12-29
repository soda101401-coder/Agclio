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
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Parsed Adobe `.cube` 3D Look-Up Table (e.g., 17x17x17 or 33x33x33).
 * Stored as an unpacked 2D horizontal strip atlas (width = size * size, height = size)
 * so trilinear 3D LUT lookup runs reliably on OpenGL ES 2.0 and 3.0 devices alike.
 */
data class ParsedCubeLut(
    val size: Int,
    val rgbaAtlas: ByteArray,
)

object CubeLutParser {
    private const val MAX_LUT_SIZE = 65

    fun parseFile(path: String): ParsedCubeLut? {
        val file = File(path)
        if (!file.exists() || !file.isFile || file.length() > 8L * 1024L * 1024L) return null
        return runCatching { parseText(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun parseText(text: String): ParsedCubeLut? {
        var size = 0
        val values = ArrayList<Float>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            if (line.startsWith("TITLE", ignoreCase = true) ||
                line.startsWith("DOMAIN_MIN", ignoreCase = true) ||
                line.startsWith("DOMAIN_MAX", ignoreCase = true)
            ) {
                continue
            }
            if (line.startsWith("LUT_3D_SIZE", ignoreCase = true)) {
                size = line.substringAfter(' ').trim().toIntOrNull() ?: 0
                if (size !in 2..MAX_LUT_SIZE) return null
                continue
            }
            val parts = line.split(' ', '\t').filter { it.isNotEmpty() }
            if (parts.size >= 3) {
                val r = parts[0].toFloatOrNull() ?: continue
                val g = parts[1].toFloatOrNull() ?: continue
                val b = parts[2].toFloatOrNull() ?: continue
                values.add(r.coerceIn(0f, 1f))
                values.add(g.coerceIn(0f, 1f))
                values.add(b.coerceIn(0f, 1f))
            }
        }
        val expectedEntries = size * size * size
        if (size < 2 || values.size < expectedEntries * 3) return null

        // Standard Adobe .cube ordering: R varies fastest, then G, then B.
        // Pack into 2D horizontal strip of width = size * size, height = size:
        // pixel (x = b * size + r, y = g).
        val atlasWidth = size * size
        val rgba = ByteArray(atlasWidth * size * 4)
        var srcIdx = 0
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val outR = (values[srcIdx++] * 255f).roundToInt().coerceIn(0, 255).toByte()
                    val outG = (values[srcIdx++] * 255f).roundToInt().coerceIn(0, 255).toByte()
                    val outB = (values[srcIdx++] * 255f).roundToInt().coerceIn(0, 255).toByte()
                    val x = b * size + r
                    val dst = (g * atlasWidth + x) * 4
                    rgba[dst] = outR
                    rgba[dst + 1] = outG
                    rgba[dst + 2] = outB
                    rgba[dst + 3] = 0xFF.toByte()
                }
            }
        }
        return ParsedCubeLut(size = size, rgbaAtlas = rgba)
    }
}

/**
 * GPU 3D `.cube` LUT color grading effect with adjustable blend [intensity] (0..1).
 */
@OptIn(UnstableApi::class)
internal class CubeLutGlEffect(
    private val lut: ParsedCubeLut,
    private val intensity: Float = 1f,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        CubeLutShaderProgram(lut, intensity.coerceIn(0f, 1f), useHdr)

    private class CubeLutShaderProgram(
        private val lut: ParsedCubeLut,
        private val intensity: Float,
        useHdr: Boolean,
    ) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {

        private val glProgram: GlProgram = try {
            GlProgram(MaskGlEffect.VERTEX_SHADER, LUT_FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }
        } catch (e: Exception) {
            throw VideoFrameProcessingException("Failed to compile CubeLutShaderProgram", e)
        }

        private val lutTexId: Int = uploadAtlasTexture(lut)

        override fun configure(inputWidth: Int, inputHeight: Int): Size =
            Size(inputWidth.coerceAtLeast(1), inputHeight.coerceAtLeast(1))

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                glProgram.setSamplerTexIdUniform("uLutSampler", lutTexId, 1)
                glProgram.setFloatUniform("uLutSize", lut.size.toFloat())
                glProgram.setFloatUniform("uIntensity", intensity)
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: Exception) {
                throw VideoFrameProcessingException("CubeLutShaderProgram drawFrame failed", e)
            }
        }

        override fun release() {
            super.release()
            try {
                if (lutTexId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(lutTexId), 0)
                }
                glProgram.delete()
            } catch (_: Exception) {
            }
        }

        private fun uploadAtlasTexture(parsed: ParsedCubeLut): Int {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            val texId = ids[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val buffer = ByteBuffer.allocateDirect(parsed.rgbaAtlas.size).apply {
                put(parsed.rgbaAtlas)
                position(0)
            }
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                parsed.size * parsed.size,
                parsed.size,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                buffer,
            )
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            return texId
        }
    }

    companion object {
        private const val LUT_FRAGMENT_SHADER = """
            #version 100
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform sampler2D uLutSampler;
            uniform float uLutSize;
            uniform float uIntensity;
            varying vec2 vTexSamplingCoord;

            vec3 sampleLutSlice(vec2 rg, float slice) {
                float atlasW = uLutSize * uLutSize;
                float u = (slice * uLutSize + rg.x * (uLutSize - 1.0) + 0.5) / atlasW;
                float v = (rg.y * (uLutSize - 1.0) + 0.5) / uLutSize;
                return texture2D(uLutSampler, vec2(u, v)).rgb;
            }

            void main() {
                vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
                vec3 c = clamp(src.rgb, 0.0, 1.0);
                float blueScaled = c.b * (uLutSize - 1.0);
                float slice0 = floor(blueScaled);
                float slice1 = min(slice0 + 1.0, uLutSize - 1.0);
                float fracB = blueScaled - slice0;
                vec3 lut0 = sampleLutSlice(c.rg, slice0);
                vec3 lut1 = sampleLutSlice(c.rg, slice1);
                vec3 graded = mix(lut0, lut1, fracB);
                gl_FragColor = vec4(mix(src.rgb, graded, uIntensity), src.a);
            }
        """
    }
}
