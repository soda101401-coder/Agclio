package com.agclio.core.video

import kotlin.math.roundToLong

/** Maps actual decoder PTS to the video-origin 16 kHz sample timeline. */
internal class AudioPtsTimeline(sourceDurationMs: Long?) {
    private val maximumFrames = (Int.MAX_VALUE.toLong() - 36) / 2
    val limit = sourceDurationMs?.let {
        require(it > 0 && it <= maximumFrames / 16) { "Unsupported WAV duration" }
        it * 16
    } ?: maximumFrames
    var cursor: Long = 0
        private set
    private val rate = 16_000.0
    data class Span(val rawStart: Double, val start: Long, val end: Long, val gap: Long) {
        fun sourceIndex(target: Long, inputRate: Int): Double =
            (target - rawStart) * inputRate / 16_000.0
    }

    fun append(ptsUs: Long, inputFrames: Int, inputRate: Int): Span {
        require(inputRate > 0 && inputFrames >= 0)
        val rawStart = ptsUs / 1_000_000.0 * rate
        val rawEnd = rawStart + inputFrames / inputRate.toDouble() * rate
        val start = rawStart.roundToLong().coerceIn(0, limit)
        val end = rawEnd.roundToLong().coerceIn(0, limit)
        if (end <= cursor || end <= start) return Span(rawStart, cursor, cursor, 0)
        val gap = (start - cursor).coerceAtLeast(0)
        val emitStart = maxOf(cursor, start)
        cursor = end
        return Span(rawStart, emitStart, end, gap)
    }

    fun trailingFrames(): Long = (limit - cursor).coerceAtLeast(0)
}

