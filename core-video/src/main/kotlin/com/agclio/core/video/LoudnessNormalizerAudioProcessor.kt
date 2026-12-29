package com.agclio.core.video

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Broadcast-safe master loudness leveler and transparent soft-knee peak limiter for Media3.
 *
 * Targets [targetLufs] (default `-14 LUFS`, matching Douyin / TikTok / YouTube short-form
 * loudness) using a 400 ms momentary RMS envelope with a `-50 dBFS` silence gate (so quiet room
 * noise during pauses is never boosted), smooth attack/release leveling (`-6 dB .. +12 dB`),
 * and a `-1.0 dBFS` hyperbolic-tangent soft-clipper so mixed multi-track audio never clips.
 */
@OptIn(UnstableApi::class)
class LoudnessNormalizerAudioProcessor(
    private val targetLufs: Float = -14f,
    private val maxBoostDb: Float = 12f,
    private val maxCutDb: Float = -6f,
    private val silenceGateDbfs: Float = -50f,
) : BaseAudioProcessor() {

    private var encoding: Int = C.ENCODING_PCM_16BIT
    private var channels: Int = 1
    private var sampleRate: Int = 48_000
    private var bytesPerSample: Int = 2
    private var bytesPerFrame: Int = 2

    private var rmsCoeff: Float = 0.001f
    private var attackCoeff: Float = 0.001f
    private var releaseCoeff: Float = 0.0001f

    // Running mean-square energy (initialized near target loudness to avoid startup surge).
    private var runningMeanSquare: Float = 0.04f
    private var currentGain: Float = 1f

    private val targetRmsLinear: Float = dbToLinear(targetLufs.coerceIn(-30f, -6f))
    private val silenceGateRmsLinear: Float = dbToLinear(silenceGateDbfs.coerceIn(-70f, -30f))
    private val minGainLinear: Float = dbToLinear(maxCutDb.coerceIn(-18f, 0f))
    private val maxGainLinear: Float = dbToLinear(maxBoostDb.coerceIn(0f, 18f))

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

        // 400 ms momentary RMS window, 80 ms gain attack (attenuation), 450 ms release (recovery).
        rmsCoeff = timeConstantCoeff(0.400, sampleRate)
        attackCoeff = timeConstantCoeff(0.080, sampleRate)
        releaseCoeff = timeConstantCoeff(0.450, sampleRate)

        resetEnvelope()
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val alignedBytes = (remaining / bytesPerFrame) * bytesPerFrame
        if (alignedBytes == 0) return

        val out = replaceOutputBuffer(alignedBytes)
        val inBytes = ByteArray(alignedBytes)
        inputBuffer.get(inBytes)

        val buf = ByteBuffer.wrap(inBytes).order(ByteOrder.LITTLE_ENDIAN)
        val frameCount = alignedBytes / bytesPerFrame
        val invChannels = 1f / channels.toFloat()

        for (f in 0 until frameCount) {
            val frameOffset = f * bytesPerFrame
            var frameEnergy = 0f
            for (c in 0 until channels) {
                val sample = readNormalizedSample(buf, frameOffset, c)
                frameEnergy += sample * sample
            }
            frameEnergy *= invChannels

            // Update 400 ms momentary mean-square estimate.
            runningMeanSquare += (frameEnergy - runningMeanSquare) * rmsCoeff
            val rms = sqrt(runningMeanSquare.coerceAtLeast(1e-12f))

            // Only level when signal is above the silence gate; otherwise hold current gain gently.
            val desiredGain = if (rms >= silenceGateRmsLinear) {
                (targetRmsLinear / rms).coerceIn(minGainLinear, maxGainLinear)
            } else {
                currentGain
            }

            val envCoeff = if (desiredGain < currentGain) attackCoeff else releaseCoeff
            currentGain += (desiredGain - currentGain) * envCoeff

            for (c in 0 until channels) {
                val sample = readNormalizedSample(buf, frameOffset, c)
                val leveled = softLimit(sample * currentGain)
                writeNormalizedSample(buf, frameOffset, c, leveled)
            }
        }

        out.put(inBytes)
        out.flip()
    }

    private fun readNormalizedSample(buf: ByteBuffer, frameOffset: Int, channel: Int): Float =
        if (encoding == C.ENCODING_PCM_FLOAT) {
            buf.getFloat(frameOffset + channel * 4)
        } else {
            buf.getShort(frameOffset + channel * 2).toFloat() / 32768f
        }

    private fun writeNormalizedSample(buf: ByteBuffer, frameOffset: Int, channel: Int, sample: Float) {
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

    private fun resetEnvelope() {
        runningMeanSquare = targetRmsLinear * targetRmsLinear
        currentGain = 1f
    }

    override fun onFlush() {
        resetEnvelope()
    }

    override fun onReset() {
        resetEnvelope()
    }

    companion object {
        // -1.0 dBFS knee threshold and -0.1 dBFS ceiling.
        private const val LIMITER_KNEE = 0.89125f
        private const val LIMITER_CEILING = 0.98855f
        private const val LIMITER_HEADROOM = LIMITER_CEILING - LIMITER_KNEE

        fun dbToLinear(db: Float): Float = 10.0.pow(db.toDouble() / 20.0).toFloat()

        fun linearToDb(linear: Float): Float = (20.0 * log10(linear.coerceAtLeast(1e-6f).toDouble())).toFloat()

        private fun timeConstantCoeff(seconds: Double, sampleRate: Int): Float {
            val samples = (seconds * sampleRate.coerceAtLeast(1)).coerceAtLeast(1.0)
            return (1.0 - exp(-1.0 / samples)).toFloat().coerceIn(0f, 1f)
        }

        /**
         * Transparent soft-knee peak limiter: linear below `-1.0 dBFS`, smooth `tanh`
         * saturation asymptotically bounded by `-0.1 dBFS` above the knee.
         */
        fun softLimit(sample: Float): Float {
            val mag = kotlin.math.abs(sample)
            if (mag <= LIMITER_KNEE) return sample
            val excess = mag - LIMITER_KNEE
            val compressed = LIMITER_KNEE + LIMITER_HEADROOM * tanh((excess / LIMITER_HEADROOM).toDouble()).toFloat()
            return if (sample >= 0f) compressed else -compressed
        }
    }
}
