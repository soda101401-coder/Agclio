package com.agclio.core.voice

/**
 * Applies a short linear fade-in and fade-out to independently synthesized 16-bit
 * little-endian mono PCM segments so adjacent sentences stitch without step clicks.
 *
 * Because the end of a streaming segment is unknown until [finish], up to [fadeSamples]
 * trailing samples (plus any odd byte boundary remainder) are buffered until the next
 * [write] or [finish].
 */
internal class PcmSegmentFader(
    private val fadeSamples: Int = DEFAULT_FADE_SAMPLES,
) {
    private val lock = Any()
    private var tail = ByteArray(0)
    private var emittedSamples = 0L

    init {
        require(fadeSamples >= 0) { "fadeSamples must be non-negative" }
    }

    /** Returns the faded PCM bytes ready to write immediately (always an even byte count). */
    fun write(bytes: ByteArray): ByteArray = synchronized(lock) {
        if (bytes.isEmpty()) return ByteArray(0)
        if (fadeSamples == 0) {
            return emitAlignedNoFade(bytes)
        }
        val joined = concat(tail, bytes)
        val completeBytes = joined.size and 1.inv()
        val maxKeepBytes = fadeSamples * BYTES_PER_SAMPLE
        val keepCompleteBytes = minOf(completeBytes, maxKeepBytes)
        val emitBytes = completeBytes - keepCompleteBytes
        tail = joined.copyOfRange(emitBytes, joined.size)
        if (emitBytes == 0) return ByteArray(0)
        val out = joined.copyOfRange(0, emitBytes)
        applyFadeIn(out)
        out
    }

    /** Completes the current segment, fades out the buffered tail, and resets for the next segment. */
    fun finish(): ByteArray = synchronized(lock) {
        val raw = tail
        tail = ByteArray(0)
        val completeBytes = raw.size and 1.inv()
        if (completeBytes == 0) {
            emittedSamples = 0L
            return ByteArray(0)
        }
        val out = if (completeBytes == raw.size) raw else raw.copyOfRange(0, completeBytes)
        if (fadeSamples > 0) {
            applyFadeIn(out)
            val samples = out.size / BYTES_PER_SAMPLE
            val ramp = minOf(samples, fadeSamples)
            for (index in samples - ramp until samples) {
                val gain = (samples - 1 - index).toFloat() / ramp.toFloat()
                scaleSample(out, index, gain)
            }
        }
        emittedSamples = 0L
        out
    }

    /** Discards buffered tail state on barge-in, flush, or close. */
    fun reset() = synchronized(lock) {
        tail = ByteArray(0)
        emittedSamples = 0L
    }

    private fun emitAlignedNoFade(bytes: ByteArray): ByteArray {
        val joined = concat(tail, bytes)
        val completeBytes = joined.size and 1.inv()
        tail = if (completeBytes < joined.size) joined.copyOfRange(completeBytes, joined.size) else ByteArray(0)
        return if (completeBytes == joined.size) joined else joined.copyOfRange(0, completeBytes)
    }

    private fun applyFadeIn(bytes: ByteArray) {
        val samples = bytes.size / BYTES_PER_SAMPLE
        var index = 0
        while (index < samples && emittedSamples + index < fadeSamples) {
            val gain = (emittedSamples + index).toFloat() / fadeSamples.toFloat()
            scaleSample(bytes, index, gain)
            index++
        }
        emittedSamples += samples
    }

    private fun scaleSample(bytes: ByteArray, sampleIndex: Int, gain: Float) {
        val offset = sampleIndex * BYTES_PER_SAMPLE
        val sample = ((bytes[offset].toInt() and 0xFF) or (bytes[offset + 1].toInt() shl 8)).toShort()
        val scaled = (sample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        bytes[offset] = scaled.toByte()
        bytes[offset + 1] = (scaled shr 8).toByte()
    }

    private fun concat(a: ByteArray, b: ByteArray): ByteArray {
        if (a.isEmpty()) return b.copyOf()
        val out = ByteArray(a.size + b.size)
        a.copyInto(out, destinationOffset = 0)
        b.copyInto(out, destinationOffset = a.size)
        return out
    }

    companion object {
        const val BYTES_PER_SAMPLE = 2
        /** 5 ms at 24 kHz: inaudible as a volume dip, enough to remove boundary step clicks. */
        const val DEFAULT_FADE_SAMPLES = 120
    }
}
