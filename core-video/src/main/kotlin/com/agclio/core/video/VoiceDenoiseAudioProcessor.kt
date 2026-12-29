package com.agclio.core.video

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.agclio.data.local.AndroidVoiceInference
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * On-device AI voice denoiser for Media3 talking-head and detached-voice audio tracks.
 *
 * Uses the bundled 524 KB MIT-licensed GTCRN neural speech enhancement model through the
 * existing `sherpa-onnx` runtime (`AndroidVoiceInference.denoiseSpeechSync`), processing
 * audio in 1.5-second chunks with sample-accurate resampling and dry/wet parallel blending
 * controlled by [strength] (`0.0..1.0`) so original high-frequency vocal air is preserved
 * and A/V sync stays exact to the sample.
 */
@OptIn(UnstableApi::class)
class VoiceDenoiseAudioProcessor(
    context: Context,
    private val strength: Float = 0.85f,
) : BaseAudioProcessor() {

    private val appContext: Context = context.applicationContext
    private var encoding: Int = C.ENCODING_PCM_16BIT
    private var channels: Int = 1
    private var sampleRate: Int = 48_000
    private var bytesPerSample: Int = 2
    private var bytesPerFrame: Int = 2

    private var chunkTargetFrames: Int = 72_000
    private var pendingBytes: ByteArray = ByteArray(0)
    private var pendingSize: Int = 0

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        encoding = enc
        channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(1)
        bytesPerSample = if (enc == C.ENCODING_PCM_FLOAT) 4 else 2
        bytesPerFrame = channels * bytesPerSample

        // 1.5 seconds per GTCRN inference window balances neural context with low memory footprint.
        chunkTargetFrames = (sampleRate * 3) / 2
        pendingBytes = ByteArray(chunkTargetFrames * bytesPerFrame * 2)
        pendingSize = 0
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val alignedBytes = (remaining / bytesPerFrame) * bytesPerFrame
        if (alignedBytes == 0) return

        ensurePendingCapacity(pendingSize + alignedBytes)
        inputBuffer.get(pendingBytes, pendingSize, alignedBytes)
        pendingSize += alignedBytes

        val chunkBytes = chunkTargetFrames * bytesPerFrame
        if (pendingSize < chunkBytes) {
            return
        }

        val processBytes = (pendingSize / chunkBytes) * chunkBytes
        val out = replaceOutputBuffer(processBytes)
        processBlockInto(pendingBytes, processBytes, out)
        out.flip()

        val leftover = pendingSize - processBytes
        if (leftover > 0) {
            System.arraycopy(pendingBytes, processBytes, pendingBytes, 0, leftover)
        }
        pendingSize = leftover
    }

    override fun onQueueEndOfStream() {
        if (pendingSize <= 0) return
        val alignedBytes = (pendingSize / bytesPerFrame) * bytesPerFrame
        if (alignedBytes > 0) {
            val out = replaceOutputBuffer(alignedBytes)
            processBlockInto(pendingBytes, alignedBytes, out)
            out.flip()
        }
        pendingSize = 0
    }

    private fun processBlockInto(rawBytes: ByteArray, byteCount: Int, out: ByteBuffer) {
        val wetMix = strength.coerceIn(0f, 1f)
        if (wetMix <= 0.01f) {
            out.put(rawBytes, 0, byteCount)
            return
        }

        val frameCount = byteCount / bytesPerFrame
        val buf = ByteBuffer.wrap(rawBytes, 0, byteCount).order(ByteOrder.LITTLE_ENDIAN)
        val mono = FloatArray(frameCount)
        val invChannels = 1f / channels.toFloat()

        for (f in 0 until frameCount) {
            val frameOffset = f * bytesPerFrame
            var sum = 0f
            for (c in 0 until channels) {
                sum += readSample(buf, frameOffset, c)
            }
            mono[f] = sum * invChannels
        }

        val denoised = AndroidVoiceInference.denoiseSpeechSync(appContext, mono, sampleRate)
        if (denoised == null || denoised.size != frameCount) {
            out.put(rawBytes, 0, byteCount)
            return
        }

        val dryMix = 1f - wetMix
        for (f in 0 until frameCount) {
            val frameOffset = f * bytesPerFrame
            val wet = denoised[f]
            for (c in 0 until channels) {
                val dry = readSample(buf, frameOffset, c)
                val blended = (dry * dryMix + wet * wetMix).coerceIn(-1f, 1f)
                writeSample(buf, frameOffset, c, blended)
            }
        }
        out.put(rawBytes, 0, byteCount)
    }

    private fun ensurePendingCapacity(required: Int) {
        if (required <= pendingBytes.size) return
        val nextSize = maxOf(required, pendingBytes.size * 2)
        pendingBytes = pendingBytes.copyOf(nextSize)
    }

    private fun readSample(buf: ByteBuffer, frameOffset: Int, channel: Int): Float =
        if (encoding == C.ENCODING_PCM_FLOAT) {
            buf.getFloat(frameOffset + channel * 4)
        } else {
            buf.getShort(frameOffset + channel * 2).toFloat() / 32768f
        }

    private fun writeSample(buf: ByteBuffer, frameOffset: Int, channel: Int, sample: Float) {
        if (encoding == C.ENCODING_PCM_FLOAT) {
            buf.putFloat(frameOffset + channel * 4, sample.coerceIn(-1f, 1f))
        } else {
            val pcm16 = (sample * 32767f)
                .toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            buf.putShort(frameOffset + channel * 2, pcm16)
        }
    }

    override fun onFlush() {
        pendingSize = 0
    }

    override fun onReset() {
        pendingSize = 0
        pendingBytes = ByteArray(0)
    }
}
