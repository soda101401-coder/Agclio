package com.agclio.core.video

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class CanvasLayout {
    @SerialName("single") SINGLE,
    @SerialName("repeat_vertical") REPEAT_VERTICAL,
    @SerialName("repeat_horizontal") REPEAT_HORIZONTAL,
    @SerialName("center_band") CENTER_BAND,
}

/** Input already has the cell aspect. Sample the same decoded texture before adding titles. */
@OptIn(UnstableApi::class)
internal class CanvasLayoutEffect(
    private val layout: CanvasLayout,
    private val width: Int,
    private val height: Int,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : BaseGlShaderProgram(useHdr, 1) {
            private val program = GlProgram(MaskGlEffect.VERTEX_SHADER, FRAGMENT).apply {
                setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
            }

            override fun configure(inputWidth: Int, inputHeight: Int) = Size(width, height)

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                program.setIntUniform("mode", when (layout) {
                    CanvasLayout.REPEAT_HORIZONTAL -> 1
                    CanvasLayout.CENTER_BAND -> 2
                    else -> 0
                })
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            }

            override fun release() {
                try { super.release() } finally { program.delete() }
            }
        }

    companion object {
        private const val FRAGMENT = """
            #version 100
            precision highp float;
            varying vec2 vTexSamplingCoord;
            uniform sampler2D uTexSampler;
            uniform int mode;
            void main() {
                vec2 uv = vTexSamplingCoord;
                if (mode == 0) uv.y = fract(uv.y * 2.0);
                if (mode == 1) uv.x = fract(uv.x * 2.0);
                if (mode == 2) {
                    uv.y = uv.y * 2.0 - 0.5;
                    if (uv.y < 0.0 || uv.y > 1.0) {
                        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                        return;
                    }
                }
                gl_FragColor = texture2D(uTexSampler, uv);
            }
        """
    }
}
