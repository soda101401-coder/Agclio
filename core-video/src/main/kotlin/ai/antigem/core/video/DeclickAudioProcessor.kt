package ai.antigem.core.video

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Sample-accurate PCM micro-fade processor for Media3 `EditedMediaItem` cut boundaries.
 *
 * Supports both `PCM_16BIT` and `PCM_FLOAT` formats, and buffers the trailing `fadeFrames`
 * so the fade-out ramp always lands cleanly on the true decoded EOS sample inside
 * [onQueueEndOfStream] without drifting on AAC priming or edit-list rounding.
 */
@OptIn(UnstableApi::class)
class DeclickAudioProcessor(
    private val segmentDurationMs: Long,
    private val fadeMs: Int = 24,
    private val fadeIn: Boolean = true,
    private val fadeOut: Boolean = true,
) : BaseAudioProcessor() {

    private var encoding: Int = C.ENCODING_PCM_16BIT
    private var channels: Int = 1
    private var bytesPerSample: Int = 2
    private var bytesPerFrame: Int = 2
    private var fadeFrames: Int = 0
    private var processedFrames: Long = 0L

    // Sliding tail buffer holding the most recent `fadeFrames` frames for exact EOS fade-out.
    private var tailBuffer: ByteArray = ByteArray(0)
    private var tailBytes: Int = 0

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        encoding = enc
        channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        bytesPerSample = if (enc == C.ENCODING_PCM_FLOAT) 4 else 2
        bytesPerFrame = channels * bytesPerSample
        val sampleRate = inputAudioFormat.sampleRate.toLong().coerceAtLeast(1L)
        val clampedFadeMs = min(fadeMs.coerceAtLeast(0).toLong(), (segmentDurationMs / 2L).coerceAtLeast(0L))
        fadeFrames = ((clampedFadeMs * sampleRate) / 1000L).toInt().coerceAtLeast(0)
        processedFrames = 0L
        tailBytes = 0
        tailBuffer = if (fadeOut && fadeFrames > 0) {
            ByteArray(fadeFrames * bytesPerFrame)
        } else {
            ByteArray(0)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val alignedBytes = (remaining / bytesPerFrame) * bytesPerFrame
        if (alignedBytes == 0) return

        val inBytes = ByteArray(alignedBytes)
        inputBuffer.get(inBytes)

        // Apply fade-in directly on incoming frames if still within the opening window.
        val incomingFrames = alignedBytes / bytesPerFrame
        if (fadeIn && fadeFrames > 0 && processedFrames < fadeFrames) {
            val buf = ByteBuffer.wrap(inBytes).order(ByteOrder.LITTLE_ENDIAN)
            val framesToFade = min(incomingFrames.toLong(), fadeFrames - processedFrames).toInt()
            for (f in 0 until framesToFade) {
                val gain = (processedFrames + f + 1).toFloat() / fadeFrames.toFloat()
                scaleFrameInPlace(buf, f * bytesPerFrame, gain)
            }
        }
        processedFrames += incomingFrames

        if (!fadeOut || tailBuffer.isEmpty()) {
            val out = replaceOutputBuffer(alignedBytes)
            out.put(inBytes)
            out.flip()
            return
        }

        val tailCapacity = tailBuffer.size
        val combinedBytes = tailBytes + alignedBytes
        if (combinedBytes <= tailCapacity) {
            System.arraycopy(inBytes, 0, tailBuffer, tailBytes, alignedBytes)
            tailBytes = combinedBytes
            return
        }

        val emitBytes = combinedBytes - tailCapacity
        val out = replaceOutputBuffer(emitBytes)
        if (emitBytes <= tailBytes) {
            out.put(tailBuffer, 0, emitBytes)
            val remainTail = tailBytes - emitBytes
            System.arraycopy(tailBuffer, emitBytes, tailBuffer, 0, remainTail)
            System.arraycopy(inBytes, 0, tailBuffer, remainTail, alignedBytes)
        } else {
            out.put(tailBuffer, 0, tailBytes)
            val fromIn = emitBytes - tailBytes
            out.put(inBytes, 0, fromIn)
            System.arraycopy(inBytes, fromIn, tailBuffer, 0, tailCapacity)
        }
        tailBytes = tailCapacity
        out.flip()
    }

    override fun onQueueEndOfStream() {
        if (tailBytes <= 0) return
        val frameCount = tailBytes / bytesPerFrame
        if (frameCount > 0) {
            val buf = ByteBuffer.wrap(tailBuffer, 0, tailBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (f in 0 until frameCount) {
                val left = (frameCount - f - 1).coerceAtLeast(0)
                val gain = left.toFloat() / frameCount.toFloat()
                scaleFrameInPlace(buf, f * bytesPerFrame, gain)
            }
        }
        val out = replaceOutputBuffer(tailBytes)
        out.put(tailBuffer, 0, tailBytes)
        out.flip()
        tailBytes = 0
    }

    private fun scaleFrameInPlace(buf: ByteBuffer, byteOffset: Int, gain: Float) {
        if (gain >= 0.999f) return
        if (encoding == C.ENCODING_PCM_FLOAT) {
            for (c in 0 until channels) {
                val pos = byteOffset + c * 4
                val sample = buf.getFloat(pos)
                buf.putFloat(pos, (sample * gain).coerceIn(-1f, 1f))
            }
        } else {
            for (c in 0 until channels) {
                val pos = byteOffset + c * 2
                val sample = buf.getShort(pos)
                val scaled = (sample * gain)
                    .toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
                buf.putShort(pos, scaled)
            }
        }
    }

    override fun onFlush() {
        processedFrames = 0L
        tailBytes = 0
    }

    override fun onReset() {
        processedFrames = 0L
        fadeFrames = 0
        tailBytes = 0
        tailBuffer = ByteArray(0)
    }
}
