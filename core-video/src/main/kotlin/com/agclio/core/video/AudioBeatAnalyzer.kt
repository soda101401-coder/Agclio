package com.agclio.core.video

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin, zero-dependency audio rhythm & energy analyzer operating on mono 16-bit PCM WAV
 * files produced by [AudioTrackExtractor] or [VideoVoiceoverSynthesizer].
 *
 * Extracts a compact [AudioProfile]:
 * - [AudioProfile.bpm]: estimated tempo in 60..180 BPM when periodic beats are detected.
 * - [AudioProfile.beatTimesMs]: onset/accent timestamps (capped at 120 points) for rhythm cuts.
 * - [AudioProfile.peakTimesMs]: major energy climax/drop timestamps (>= 1.5s apart, capped at 24).
 * - [AudioProfile.speechSegments]: active non-silent audio intervals (`[startMs, endMs]`).
 * - [AudioProfile.peakDbfs]: peak amplitude in dBFS.
 */
object AudioBeatAnalyzer {

    private const val FRAME_MS = 50L
    private const val MIN_BEAT_GAP_MS = 280L
    private const val MIN_PEAK_GAP_MS = 1_500L
    private const val MAX_BEATS = 120
    private const val MAX_PEAKS = 24
    private const val MAX_SPEECH_SEGMENTS = 80
    private const val ACTIVE_RMS_FLOOR = 0.015f

    /**
     * Streams a RIFF/WAVE mono 16-bit PCM file from disk with O(1) heap usage and returns its
     * [AudioProfile], or `null` if the file is unreadable or too short.
     */
    fun analyzeWav(wavFile: File): AudioProfile? {
        if (!wavFile.isFile || wavFile.length() <= 44L) return null
        return runCatching {
            RandomAccessFile(wavFile, "r").use { raf ->
                val header = ByteArray(44)
                if (raf.read(header) != 44) return null
                val sampleRate = readLeInt(header, 24).coerceIn(8_000, 96_000)
                val channels = readLeShort(header, 22).coerceIn(1, 2)
                val bitsPerSample = readLeShort(header, 34)
                if (bitsPerSample != 16) return null

                val samplesPerFrame = ((sampleRate * FRAME_MS) / 1000L).toInt().coerceAtLeast(1)
                val frameBytes = samplesPerFrame * channels * 2
                val buf = ByteArray(frameBytes)
                val rmsList = ArrayList<Float>(512)
                var globalPeakAbs = 0

                while (true) {
                    val read = raf.read(buf)
                    if (read < 2 * channels) break
                    val frameCount = read / (2 * channels)
                    var sumSq = 0.0
                    var i = 0
                    while (i < frameCount) {
                        val byteIdx = i * channels * 2
                        val lo = buf[byteIdx].toInt() and 0xFF
                        val hi = buf[byteIdx + 1].toInt()
                        val sample = (hi shl 8) or lo
                        val absSample = abs(sample)
                        if (absSample > globalPeakAbs) globalPeakAbs = absSample
                        val norm = sample / 32768.0
                        sumSq += norm * norm
                        i++
                    }
                    rmsList.add(sqrt(sumSq / frameCount).toFloat())
                }
                analyzeRmsEnvelope(rmsList, globalPeakAbs)
            }
        }.getOrNull()
    }

    /** Pure-Kotlin entrypoint for unit tests operating directly on 16-bit mono PCM samples. */
    internal fun analyzeSamples(samples: ShortArray, sampleRate: Int): AudioProfile {
        if (samples.isEmpty() || sampleRate <= 0) return AudioProfile()
        val samplesPerFrame = ((sampleRate * FRAME_MS) / 1000L).toInt().coerceAtLeast(1)
        val rmsList = ArrayList<Float>((samples.size / samplesPerFrame) + 1)
        var globalPeakAbs = 0
        var offset = 0
        while (offset < samples.size) {
            val end = (offset + samplesPerFrame).coerceAtMost(samples.size)
            val count = end - offset
            var sumSq = 0.0
            for (i in offset until end) {
                val s = samples[i].toInt()
                val a = abs(s)
                if (a > globalPeakAbs) globalPeakAbs = a
                val norm = s / 32768.0
                sumSq += norm * norm
            }
            rmsList.add(sqrt(sumSq / count).toFloat())
            offset = end
        }
        return analyzeRmsEnvelope(rmsList, globalPeakAbs)
    }

    private fun analyzeRmsEnvelope(rms: List<Float>, globalPeakAbs: Int): AudioProfile {
        if (rms.isEmpty()) return AudioProfile()

        val peakDbfs = if (globalPeakAbs <= 0) {
            -96.0f
        } else {
            (20.0 * log10(globalPeakAbs / 32768.0)).toFloat().coerceIn(-96.0f, 0.0f)
        }

        // 1. Positive energy-flux onset detection against a local sliding mean
        val flux = FloatArray(rms.size)
        for (i in 1 until rms.size) {
            flux[i] = (rms[i] - rms[i - 1]).coerceAtLeast(0f)
        }
        val windowRadius = 8 // +/- 400ms local context
        val beatTimes = ArrayList<Long>()
        var lastBeatMs = -MIN_BEAT_GAP_MS
        for (i in 1 until flux.size - 1) {
            val f = flux[i]
            if (f <= 0.012f) continue
            if (f < flux[i - 1] || f < flux[i + 1]) continue
            var localSum = 0f
            var localCount = 0
            val lo = (i - windowRadius).coerceAtLeast(0)
            val hi = (i + windowRadius).coerceAtMost(flux.size - 1)
            for (j in lo..hi) {
                localSum += flux[j]
                localCount++
            }
            val localMean = if (localCount > 0) localSum / localCount else 0f
            val timeMs = i * FRAME_MS
            if (f > localMean * 1.65f + 0.008f && timeMs - lastBeatMs >= MIN_BEAT_GAP_MS) {
                beatTimes.add(timeMs)
                lastBeatMs = timeMs
                if (beatTimes.size >= MAX_BEATS) break
            }
        }

        // 2. Estimate BPM from median inter-onset interval (folded into 60..180 BPM)
        val bpm: Float? = if (beatTimes.size >= 4) {
            val intervals = ArrayList<Long>(beatTimes.size - 1)
            for (i in 1 until beatTimes.size) {
                val dt = beatTimes[i] - beatTimes[i - 1]
                if (dt in 250L..2_000L) intervals.add(dt)
            }
            if (intervals.size >= 3) {
                intervals.sort()
                val medianMs = intervals[intervals.size / 2].toDouble()
                var est = 60_000.0 / medianMs
                while (est < 60.0) est *= 2.0
                while (est > 180.0) est /= 2.0
                ((est * 10.0).roundToInt() / 10.0).toFloat()
            } else {
                null
            }
        } else {
            null
        }

        // 3. Major energy climax/drop peaks (>= 1.5s apart)
        val sortedIndices = rms.indices.sortedByDescending { rms[it] }
        val peakTimes = ArrayList<Long>()
        val peakThreshold = (rms.maxOrNull() ?: 0f) * 0.55f
        for (idx in sortedIndices) {
            if (rms[idx] < peakThreshold.coerceAtLeast(ACTIVE_RMS_FLOOR * 2f)) break
            val t = idx * FRAME_MS
            if (peakTimes.none { abs(it - t) < MIN_PEAK_GAP_MS }) {
                peakTimes.add(t)
                if (peakTimes.size >= MAX_PEAKS) break
            }
        }
        peakTimes.sort()

        // 4. Active speech / non-silent intervals (merge gaps <= 250ms, drop blips < 120ms)
        val rawSegments = ArrayList<Pair<Long, Long>>()
        var segStart: Long? = null
        val adaptiveFloor = ((rms.maxOrNull() ?: 0f) * 0.12f).coerceAtLeast(ACTIVE_RMS_FLOOR)
        for (i in rms.indices) {
            val active = rms[i] >= adaptiveFloor
            val t = i * FRAME_MS
            if (active && segStart == null) {
                segStart = t
            } else if (!active && segStart != null) {
                rawSegments.add(segStart to t)
                segStart = null
            }
        }
        if (segStart != null) {
            rawSegments.add(segStart to (rms.size * FRAME_MS))
        }
        val mergedSegments = ArrayList<List<Long>>()
        for ((s, e) in rawSegments) {
            if (mergedSegments.isNotEmpty() && s - mergedSegments.last()[1] <= 250L) {
                val prev = mergedSegments.removeAt(mergedSegments.lastIndex)
                mergedSegments.add(listOf(prev[0], e))
            } else {
                mergedSegments.add(listOf(s, e))
            }
        }
        val speechSegments = mergedSegments
            .filter { it[1] - it[0] >= 120L }
            .take(MAX_SPEECH_SEGMENTS)

        return AudioProfile(
            bpm = bpm,
            beatTimesMs = beatTimes,
            peakTimesMs = peakTimes,
            speechSegments = speechSegments,
            peakDbfs = ((peakDbfs * 10f).roundToInt() / 10f),
        )
    }

    private fun readLeInt(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)

    private fun readLeShort(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8)
}
