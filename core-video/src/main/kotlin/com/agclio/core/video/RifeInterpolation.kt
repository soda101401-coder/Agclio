package com.agclio.core.video

import android.content.Context
import android.opengl.GLES20 as GL
import androidx.annotation.Keep
import androidx.annotation.OptIn
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

internal object SlowMotion {
    fun eligible(speed: Float, fps: Float, target: Int, image: Boolean) =
        !image && speed < 1f && fps * speed < target - 0.01f

    // Media3 applies EditedMediaItem speed to video timestamps before item effects.
    class Cadence(private val fps: Int) {
        private var remainder = 0.0
        fun reset() { remainder = 0.0 }

        fun intervals(deltaUs: Long): Int {
            if (deltaUs !in 1L..500_000L) {
                reset()
                return 1
            }
            // Carry fractional demand between pairs so e.g. 0.75x still gets one extra frame per three gaps.
            val expected = (deltaUs * fps / 1_000_000.0).coerceIn(1.0, 4.0) + remainder
            val count = expected.roundToInt().coerceIn(1, 4)
            remainder = expected - count
            return count
        }
    }

    fun needed(plan: EditPlan): Boolean {
        val target = plan.probe.fps.coerceIn(15f, 60f).roundToInt()
        return plan.keptSegments.any { segment ->
            val asset = if (segment.isPrimaryAsset) null else plan.assets.firstOrNull { it.assetId == segment.assetId }
            eligible(segment.minimumSpeed, asset?.probe?.fps ?: plan.probe.fps, target, asset?.kind == AssetKind.IMAGE)
        }
    }
}

@Keep
internal object RifeNative {
    init { System.loadLibrary("agclio_rife") }
    external fun open(directory: String): Long
    external fun interpolate(handle: Long, a: ByteBuffer, b: ByteBuffer, out: ByteBuffer, width: Int, height: Int, t: Float): Boolean
    external fun close(handle: Long)
}

@OptIn(UnstableApi::class)
internal class RifeInterpolation(
    private val directory: File,
    private val fps: Int,
    private val generated: AtomicInteger,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        if (useHdr) throw VideoFrameProcessingException("AI 补帧当前支持 SDR，请关闭补帧以保留 HDR")
        return Program(directory, fps, generated)
    }

    private class Program(
        val directory: File,
        val fps: Int,
        val generated: AtomicInteger,
    ) : GlShaderProgram {
        private lateinit var input: GlShaderProgram.InputListener
        private lateinit var output: GlShaderProgram.OutputListener
        private lateinit var executor: Executor
        private lateinit var errors: GlShaderProgram.ErrorListener
        private val cadence = SlowMotion.Cadence(fps)
        private var handle = 0L
        private var previous: ByteBuffer? = null
        private var spare: ByteBuffer? = null
        private var result: ByteBuffer? = null
        private var previousUs = Long.MIN_VALUE
        private var width = 0
        private var height = 0
        private var original: GlTextureInfo? = null
        private val available = ArrayDeque<GlTextureInfo>()
        private val pending = mutableMapOf<Int, GlTextureInfo>()
        private var submitting = false

        override fun setInputListener(listener: GlShaderProgram.InputListener) {
            input = listener
            ready()
        }
        override fun setOutputListener(listener: GlShaderProgram.OutputListener) { output = listener }
        override fun setErrorListener(executor: Executor, listener: GlShaderProgram.ErrorListener) {
            this.executor = executor
            errors = listener
        }

        private fun ready() {
            if (!submitting && original == null && pending.isEmpty()) input.onReadyToAcceptInputFrame()
        }

        override fun queueInputFrame(provider: GlObjectsProvider, frame: GlTextureInfo, timeUs: Long) {
            submitting = true
            original = frame
            try {
                if (width != frame.width || height != frame.height) {
                    clearTextures()
                    width = frame.width
                    height = frame.height
                    previous = null
                    spare = null
                    result = null
                }
                val bytes = Math.multiplyExact(Math.multiplyExact(width, height), 4)
                val current = spare ?: ByteBuffer.allocateDirect(bytes)
                read(frame, current)
                val last = previous
                val gap = timeUs - previousUs
                val count = if (last == null || sceneCut(last, current)) {
                    cadence.reset()
                    1
                } else cadence.intervals(gap)
                if (last != null && count > 1) {
                    if (handle == 0L) handle = RifeNative.open(directory.absolutePath)
                    check(handle != 0L) { "无法加载 RIFE 模型" }
                    val pixels = result ?: ByteBuffer.allocateDirect(bytes).also { result = it }
                    for (i in 1 until count) {
                        check(RifeNative.interpolate(handle, last, current, pixels, width, height, i.toFloat() / count)) {
                            "本地 RIFE 推理失败，请降低导出分辨率或关闭补帧"
                        }
                        val texture = available.removeFirstOrNull() ?: provider.createBuffersForTexture(
                            GlUtil.createTexture(width, height, false), width, height,
                        )
                        pending[texture.texId] = texture
                        GL.glBindTexture(GL.GL_TEXTURE_2D, texture.texId)
                        GL.glTexSubImage2D(GL.GL_TEXTURE_2D, 0, 0, 0, width, height, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, pixels)
                        GlUtil.checkGlError()
                        output.onOutputFrameAvailable(texture, previousUs + gap * i / count)
                        generated.incrementAndGet()
                    }
                }
                spare = last
                previous = current
                previousUs = timeUs
                output.onOutputFrameAvailable(frame, timeUs)
            } catch (error: Throwable) {
                val failure = VideoFrameProcessingException("AI 补帧失败 · " + error.message, error, timeUs)
                executor.execute { errors.onError(failure) }
                return
            } finally {
                submitting = false
            }
            ready()
        }

        private fun read(frame: GlTextureInfo, buffer: ByteBuffer) {
            val saved = IntArray(1)
            GL.glGetIntegerv(GL.GL_FRAMEBUFFER_BINDING, saved, 0)
            val ids = IntArray(1)
            GL.glGenFramebuffers(1, ids, 0)
            try {
                GL.glBindFramebuffer(GL.GL_FRAMEBUFFER, ids[0])
                GL.glFramebufferTexture2D(GL.GL_FRAMEBUFFER, GL.GL_COLOR_ATTACHMENT0, GL.GL_TEXTURE_2D, frame.texId, 0)
                GL.glReadPixels(0, 0, width, height, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, buffer)
                GlUtil.checkGlError()
            } finally {
                GL.glBindFramebuffer(GL.GL_FRAMEBUFFER, saved[0])
                GL.glDeleteFramebuffers(1, ids, 0)
            }
        }

        private fun sceneCut(a: ByteBuffer, b: ByteBuffer): Boolean {
            var difference = 0L
            var samples = 0
            for (y in 0 until height step (height / 24).coerceAtLeast(1)) {
                for (x in 0 until width step (width / 32).coerceAtLeast(1)) {
                    val p = (y * width + x) * 4
                    for (c in p..p + 2) {
                        difference += kotlin.math.abs((a[c].toInt() and 255) - (b[c].toInt() and 255))
                        samples++
                    }
                }
            }
            return difference > samples * 48L
        }

        override fun releaseOutputFrame(texture: GlTextureInfo) {
            if (texture.texId == original?.texId) {
                original = null
                input.onInputFrameProcessed(texture)
            } else {
                available.addLast(pending.remove(texture.texId) ?: return)
            }
            ready()
        }

        override fun signalEndOfCurrentInputStream() {
            previous = null
            output.onCurrentOutputStreamEnded()
        }

        override fun flush() {
            previous = null
            original = null
            available.addAll(pending.values)
            pending.clear()
            input.onFlush()
            ready()
        }

        private fun clearTextures() {
            (available + pending.values).forEach { it.release() }
            pending.clear()
            available.clear()
        }

        override fun release() {
            if (handle != 0L) RifeNative.close(handle)
            handle = 0L
            clearTextures()
        }
    }
}
