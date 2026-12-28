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
import kotlin.math.pow

/**
 * Sample-accurate PCM gain, fade-in/fade-out, and deterministic speech-window sidechain
 * ducking processor for Media3 `EditedMediaItem` audio tracks (BGM, voiceover, SFX, or
 * volume-adjusted primary clips).
 *
 * Uses smooth exponential attack/release envelopes (default 20 ms attack / 250 ms release,
 * -12 dB reduction) over speech windows derived from the compiled [EditPlan] timeline.
 */
@OptIn(UnstableApi::class)
class GainAndDuckingAudioProcessor(
    private val baseGain: Float = 1f,
    private val clipDurationMs: Long = 0L,
    private val clipOutputStartMs: Long = 0L,
    private val fadeInMs: Int = 0,
    private val fadeOutMs: Int = 0,
    private val speechWindowsMs: List<LongRange> = emptyList(),
    private val ducking: AudioDuckingConfig = AudioDuckingConfig(enabled = false),
) : BaseAudioProcessor() {

    private var encoding: Int = C.ENCODING_PCM_16BIT
    private var channels: Int = 1
    private var sampleRate: Int = 48_000
    private var bytesPerSample: Int = 2
    private var bytesPerFrame: Int = 2
    private var processedFrames: Long = 0L
    private var currentDuckGain: Float = 1f

    private var attackCoeff: Float = 1f
    private var releaseCoeff: Float = 1f
    private val targetDuckGain: Float = dbToLinear(ducking.duckDb.coerceIn(-30f, 0f))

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
        processedFrames = 0L
        currentDuckGain = 1f

        val attackSec = ducking.attackMs.coerceIn(5, 200) / 1000.0
        val releaseSec = ducking.releaseMs.coerceIn(50, 1500) / 1000.0
        attackCoeff = (1.0 - exp(-1.0 / (attackSec * sampleRate))).toFloat().coerceIn(0f, 1f)
        releaseCoeff = (1.0 - exp(-1.0 / (releaseSec * sampleRate))).toFloat().coerceIn(0f, 1f)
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
        val clampedBase = baseGain.coerceIn(0f, 2f)
        val duckActive = ducking.enabled && speechWindowsMs.isNotEmpty() && targetDuckGain < 0.999f

        for (f in 0 until frameCount) {
            val frameIdx = processedFrames + f
            val localMs = (frameIdx * 1000L) / sampleRate.toLong()
            val outTimelineMs = clipOutputStartMs + localMs

            val fadeGain = computeFadeGain(localMs, clipDurationMs, fadeInMs, fadeOutMs)
            val duckGain = if (duckActive) {
                val target = if (isInsideSpeech(outTimelineMs, speechWindowsMs)) targetDuckGain else 1f
                val coeff = if (target < currentDuckGain) attackCoeff else releaseCoeff
                currentDuckGain += (target - currentDuckGain) * coeff
                currentDuckGain
            } else {
                1f
            }

            val totalGain = clampedBase * fadeGain * duckGain
            if (kotlin.math.abs(totalGain - 1f) > 1e-3f) {
                scaleFrameInPlace(buf, f * bytesPerFrame, totalGain)
            }
        }
        processedFrames += frameCount

        out.put(inBytes)
        out.flip()
    }

    private fun scaleFrameInPlace(buf: ByteBuffer, byteOffset: Int, gain: Float) {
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
        currentDuckGain = 1f
    }

    override fun onReset() {
        processedFrames = 0L
        currentDuckGain = 1f
    }

    companion object {
        fun dbToLinear(db: Float): Float = 10.0.pow(db.toDouble() / 20.0).toFloat()

        fun computeFadeGain(localMs: Long, totalDurationMs: Long, fadeInMs: Int, fadeOutMs: Int): Float {
            var g = 1f
            if (fadeInMs > 0 && localMs < fadeInMs) {
                g = minOf(g, (localMs.toFloat() / fadeInMs.toFloat()).coerceIn(0f, 1f))
            }
            if (fadeOutMs > 0 && totalDurationMs > 0L) {
                val remaining = totalDurationMs - localMs
                if (remaining < fadeOutMs) {
                    g = minOf(g, (remaining.toFloat() / fadeOutMs.toFloat()).coerceIn(0f, 1f))
                }
            }
            return g
        }

        fun isInsideSpeech(timeMs: Long, windows: List<LongRange>): Boolean {
            for (w in windows) {
                if (timeMs < w.first) return false
                if (timeMs in w) return true
            }
            return false
        }

        /**
         * Derives sorted, merged output-timeline speech windows from an [EditPlan]:
         * all unmuted primary/talking-head segments, detached primary voice clips, and voiceover clips.
         */
        fun speechWindowsForPlan(plan: EditPlan): List<LongRange> {
            val raw = mutableListOf<LongRange>()
            if (plan.probe.hasAudio) {
                for (seg in plan.keptSegments) {
                    if (!seg.muted && !seg.audioDetached && seg.volume > 0.01f && seg.outEndMs > seg.outStartMs) {
                        raw += seg.outStartMs until seg.outEndMs
                    }
                }
            }
            for (track in plan.audioTracks) {
                if ((track.role == AudioTrackRole.DETACHED_VOICE || track.role == AudioTrackRole.VOICEOVER) &&
                    track.volume > 0.01f
                ) {
                    val end = track.outEndMs ?: plan.stats.outputDurationMs
                    if (end > track.outStartMs) {
                        raw += track.outStartMs until end
                    }
                }
            }
            if (raw.isEmpty()) return emptyList()
            raw.sortBy { it.first }
            val merged = mutableListOf(raw.first())
            for (i in 1 until raw.size) {
                val next = raw[i]
                val last = merged.last()
                if (next.first <= last.last + 1L) {
                    merged[merged.lastIndex] = last.first..maxOf(last.last, next.last)
                } else {
                    merged += next
                }
            }
            return merged
        }
    }
}
