package com.agclio.data.local

import java.io.RandomAccessFile
import kotlin.math.sqrt

/** Half-open 16 kHz PCM sample range `[startSample, endSample)`. */
internal data class SampleRange(
    val startSample: Long,
    val endSample: Long,
) {
    val length: Long get() = (endSample - startSample).coerceAtLeast(0L)
}

/**
 * Pure-Kotlin window planner for offline batch ASR (`transcribeTimed`).
 *
 * Skips extended silence/empty B-roll intervals detected by Silero VAD (or energy fallback),
 * pads and merges nearby speech bursts into natural SenseVoice windows, and bounds every window
 * to `maxWindowSec` using an optional lowest-RMS valley split callback.
 */
internal object VoiceTranscriptionWindowPlanner {
    const val DEFAULT_PAD_MS = 250L
    const val DEFAULT_MERGE_GAP_MS = 1_200L
    const val DEFAULT_TARGET_WINDOW_SEC = 18
    const val DEFAULT_MAX_WINDOW_SEC = 25
    const val DEFAULT_ENERGY_RMS_THRESHOLD = 0.008f
    const val DEFAULT_ENERGY_FRAME_MS = 50

    /**
     * Scans a PCM stream via [readChunk] in [frameMs] steps and returns contiguous intervals whose
     * RMS amplitude exceeds [rmsThreshold]. Used as a zero-model fallback when Silero VAD is not
     * installed on the device.
     */
    fun detectActiveEnergyIntervals(
        totalSamples: Long,
        sampleRate: Int,
        rmsThreshold: Float = DEFAULT_ENERGY_RMS_THRESHOLD,
        frameMs: Int = DEFAULT_ENERGY_FRAME_MS,
        chunkSamples: Int = sampleRate * 4,
        readChunk: (startSample: Long, count: Int) -> FloatArray,
    ): List<SampleRange> {
        if (totalSamples <= 0L || sampleRate <= 0) return emptyList()
        val frameSize = ((sampleRate.toLong() * frameMs) / 1000L).toInt().coerceAtLeast(1)
        val stepChunk = chunkSamples.coerceAtLeast(frameSize)
        val intervals = ArrayList<SampleRange>()

        var activeStart = -1L
        var cursor = 0L
        while (cursor < totalSamples) {
            val count = minOf(stepChunk.toLong(), totalSamples - cursor).toInt()
            val samples = readChunk(cursor, count)
            var local = 0
            while (local < samples.size) {
                val frameEnd = minOf(local + frameSize, samples.size)
                var sumSq = 0.0
                for (i in local until frameEnd) {
                    val s = samples[i].toDouble()
                    sumSq += s * s
                }
                val rms = sqrt(sumSq / (frameEnd - local).coerceAtLeast(1)).toFloat()
                val absStart = cursor + local.toLong()
                if (rms >= rmsThreshold) {
                    if (activeStart < 0L) activeStart = absStart
                } else if (activeStart >= 0L) {
                    intervals.add(SampleRange(activeStart, absStart))
                    activeStart = -1L
                }
                local = frameEnd
            }
            cursor += count.toLong()
        }
        if (activeStart >= 0L) {
            intervals.add(SampleRange(activeStart, totalSamples))
        }
        return intervals
    }

    /**
     * Pads [rawIntervals], merges adjacent intervals separated by at most [mergeGapMs] while
     * keeping merged windows within [targetWindowSec], and splits any interval exceeding
     * [maxWindowSec] using [valleyFinder] (or a deterministic [targetWindowSec] cut).
     */
    fun mergeAndBoundIntervals(
        rawIntervals: List<SampleRange>,
        totalSamples: Long,
        sampleRate: Int,
        padMs: Long = DEFAULT_PAD_MS,
        mergeGapMs: Long = DEFAULT_MERGE_GAP_MS,
        targetWindowSec: Int = DEFAULT_TARGET_WINDOW_SEC,
        maxWindowSec: Int = DEFAULT_MAX_WINDOW_SEC,
        valleyFinder: ((windowStart: Long, windowEnd: Long) -> Long)? = null,
    ): List<SampleRange> {
        if (rawIntervals.isEmpty() || totalSamples <= 0L || sampleRate <= 0) return emptyList()

        val padSamples = (sampleRate.toLong() * padMs) / 1000L
        val mergeGapSamples = (sampleRate.toLong() * mergeGapMs) / 1000L
        val targetSamples = (sampleRate.toLong() * targetWindowSec).coerceAtLeast(sampleRate.toLong())
        val maxSamples = (sampleRate.toLong() * maxWindowSec).coerceAtLeast(targetSamples)

        // 1. Clamp, pad, and sort intervals.
        val padded = rawIntervals
            .mapNotNull { seg ->
                val start = (seg.startSample - padSamples).coerceIn(0L, totalSamples)
                val end = (seg.endSample + padSamples).coerceIn(0L, totalSamples)
                if (end > start) SampleRange(start, end) else null
            }
            .sortedBy { it.startSample }

        if (padded.isEmpty()) return emptyList()

        // 2. Coalesce overlapping intervals and merge close speech bursts up to targetSamples.
        val merged = ArrayList<SampleRange>(padded.size)
        var curStart = padded[0].startSample
        var curEnd = padded[0].endSample
        for (i in 1 until padded.size) {
            val next = padded[i]
            val gap = next.startSample - curEnd
            val combinedSpan = maxOf(curEnd, next.endSample) - curStart
            if (gap <= 0L || (gap <= mergeGapSamples && combinedSpan <= targetSamples)) {
                curEnd = maxOf(curEnd, next.endSample)
            } else {
                merged.add(SampleRange(curStart, curEnd))
                curStart = next.startSample
                curEnd = next.endSample
            }
        }
        merged.add(SampleRange(curStart, curEnd))

        // 3. Bound every window strictly to <= maxSamples, splitting long runs at valleys.
        val bounded = ArrayList<SampleRange>(merged.size)
        for (seg in merged) {
            var cursor = seg.startSample
            while (cursor < seg.endSample) {
                val remaining = seg.endSample - cursor
                if (remaining <= maxSamples) {
                    bounded.add(SampleRange(cursor, seg.endSample))
                    break
                }
                val probeEnd = cursor + maxSamples
                val splitAt = valleyFinder?.invoke(cursor, probeEnd)
                    ?.coerceIn(cursor + 1L, probeEnd)
                    ?: (cursor + targetSamples).coerceIn(cursor + 1L, probeEnd)
                bounded.add(SampleRange(cursor, splitAt))
                cursor = splitAt
            }
        }
        return bounded
    }

    /** Locates the PCM `data` chunk `(offsetBytes, totalSamples)` in a RIFF/WAVE file. */
    fun findWavDataSpan(raf: RandomAccessFile): Pair<Long, Long> {
        val fileLen = raf.length()
        if (fileLen <= 44L) return 44L to 0L
        var dataOffset = 44L
        var dataSize = (fileLen - 44L).coerceAtLeast(0L)

        val header = ByteArray(12)
        raf.seek(0L)
        raf.readFully(header)
        val isRiff = header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte()
        if (isRiff) {
            var pos = 12L
            val chunkHeader = ByteArray(8)
            while (pos + 8L <= fileLen) {
                raf.seek(pos)
                raf.readFully(chunkHeader)
                val chunkLen = ((chunkHeader[4].toInt() and 0xff) or
                    ((chunkHeader[5].toInt() and 0xff) shl 8) or
                    ((chunkHeader[6].toInt() and 0xff) shl 16) or
                    ((chunkHeader[7].toInt() and 0xff) shl 24)).toLong() and 0xffffffffL
                val isData = chunkHeader[0] == 'd'.code.toByte() && chunkHeader[1] == 'a'.code.toByte() &&
                    chunkHeader[2] == 't'.code.toByte() && chunkHeader[3] == 'a'.code.toByte()
                if (isData) {
                    dataOffset = pos + 8L
                    dataSize = minOf(chunkLen, (fileLen - dataOffset).coerceAtLeast(0L))
                    break
                }
                val nextPos = pos + 8L + chunkLen + (chunkLen and 1L)
                if (nextPos <= pos) break
                pos = nextPos
            }
        }
        return dataOffset to (dataSize / 2L).coerceAtLeast(0L)
    }
}
