package ai.antigem.core.video

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.min

/**
 * Sample-accurate PCM micro-fade processor for Media3 `EditedMediaItem` cut boundaries.
 *
 * Applies a short linear fade-in at segment start and linear fade-out at segment end
 * (clamped to `min(fadeMs, segmentDurationMs / 2)`) directly in 16-bit PCM space before
 * final AAC encoding, eliminating boundary clicks/pops without AAC priming drift.
 */
@OptIn(UnstableApi::class)
class DeclickAudioProcessor(
    private val segmentDurationMs: Long,
    private val fadeMs: Int = 8,
    private val fadeIn: Boolean = true,
    private val fadeOut: Boolean = true,
) : BaseAudioProcessor() {

    private var totalFrames: Long = 0L
    private var fadeFrames: Long = 0L
    private var processedFrames: Long = 0L
    private var channels: Int = 1

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        val sampleRate = inputAudioFormat.sampleRate.toLong().coerceAtLeast(1L)
        totalFrames = ((segmentDurationMs.coerceAtLeast(0L) * sampleRate) / 1000L)
        val clampedFadeMs = min(fadeMs.coerceAtLeast(0).toLong(), segmentDurationMs / 2L)
        fadeFrames = (clampedFadeMs * sampleRate) / 1000L
        processedFrames = 0L
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val out = replaceOutputBuffer(remaining)
        val bytesPerFrame = channels * 2
        val frameCount = remaining / bytesPerFrame

        for (f in 0 until frameCount) {
            val frameIdx = processedFrames + f
            var gain = 1.0f
            if (fadeFrames > 0L) {
                if (fadeIn && frameIdx < fadeFrames) {
                    gain = min(gain, (frameIdx + 1).toFloat() / fadeFrames.toFloat())
                }
                if (fadeOut && totalFrames > 0L && frameIdx >= totalFrames - fadeFrames) {
                    val left = (totalFrames - frameIdx).coerceAtLeast(0L)
                    gain = min(gain, left.toFloat() / fadeFrames.toFloat())
                }
            }

            for (c in 0 until channels) {
                val sample = inputBuffer.short
                val scaled = if (gain >= 0.999f) {
                    sample
                } else {
                    (sample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                out.putShort(scaled)
            }
        }
        // Copy any trailing partial bytes verbatim.
        while (inputBuffer.hasRemaining()) {
            out.put(inputBuffer.get())
        }

        processedFrames += frameCount
        out.flip()
    }

    override fun onFlush() {
        processedFrames = 0L
    }

    override fun onReset() {
        processedFrames = 0L
        totalFrames = 0L
        fadeFrames = 0L
    }
}
