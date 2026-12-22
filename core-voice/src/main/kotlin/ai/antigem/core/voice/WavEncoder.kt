package ai.antigem.core.voice

import java.io.ByteArrayOutputStream
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin PCM16 audio helpers: RIFF/WAVE header encoding, RMS amplitude metering,
 * and mono linear resampling.
 */
object WavEncoder {
    private const val BITS_PER_SAMPLE = 16

    fun encodePcm16ToWav(
        pcmBytes: ByteArray,
        sampleRate: Int,
        channels: Int = 1
    ): ByteArray {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(channels == 1 || channels == 2) { "channels must be 1 or 2" }

        val dataSize = pcmBytes.size
        val byteRate = sampleRate * channels * (BITS_PER_SAMPLE / 8)
        val blockAlign = channels * (BITS_PER_SAMPLE / 8)
        val chunkSize = 36 + dataSize

        val out = ByteArrayOutputStream(44 + dataSize)
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        writeIntLE(out, chunkSize)
        out.write("WAVE".toByteArray(Charsets.US_ASCII))

        // fmt subchunk
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        writeIntLE(out, 16) // PCM subchunk size
        writeShortLE(out, 1) // AudioFormat = PCM
        writeShortLE(out, channels)
        writeIntLE(out, sampleRate)
        writeIntLE(out, byteRate)
        writeShortLE(out, blockAlign)
        writeShortLE(out, BITS_PER_SAMPLE)

        // data subchunk
        out.write("data".toByteArray(Charsets.US_ASCII))
        writeIntLE(out, dataSize)
        out.write(pcmBytes)
        return out.toByteArray()
    }

    /**
     * Computes normalized RMS amplitude in [0f, 1f] for little-endian signed 16-bit PCM.
     */
    fun computeRmsAmplitude(pcm16: ByteArray, length: Int = pcm16.size): Float {
        val usableBytes = min(length, pcm16.size) and 1.inv()
        if (usableBytes <= 0) return 0f
        var sumSquares = 0.0
        var i = 0
        while (i < usableBytes) {
            val lo = pcm16[i].toInt() and 0xFF
            val hi = pcm16[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val normalized = sample / 32768.0
            sumSquares += normalized * normalized
            i += 2
        }
        val sampleCount = usableBytes / 2
        return sqrt(sumSquares / sampleCount).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Resamples mono 16-bit little-endian PCM using linear interpolation.
     */
    fun resamplePcm16Mono(pcm16: ByteArray, fromRate: Int, toRate: Int): ByteArray =
        resamplePcm16Mono(pcm16, pcm16.size, fromRate, toRate)

    /**
     * Resamples mono 16-bit little-endian PCM using linear interpolation from a slice of [pcm16].
     */
    fun resamplePcm16Mono(pcm16: ByteArray, length: Int, fromRate: Int, toRate: Int): ByteArray {
        val usableBytes = min(length, pcm16.size) and 1.inv()
        if (fromRate == toRate || usableBytes < 2) {
            return if (usableBytes == pcm16.size) pcm16 else pcm16.copyOf(usableBytes)
        }
        val inSamples = usableBytes / 2
        val outSamples = ((inSamples.toLong() * toRate) / fromRate).toInt().coerceAtLeast(1)
        val out = ByteArray(outSamples * 2)
        val ratio = fromRate.toDouble() / toRate.toDouble()

        for (i in 0 until outSamples) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, inSamples - 1)
            val idx1 = (idx0 + 1).coerceIn(0, inSamples - 1)
            val frac = srcPos - idx0
            val s0 = readSampleLE(pcm16, idx0)
            val s1 = readSampleLE(pcm16, idx1)
            val interpolated = (s0 + (s1 - s0) * frac).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (interpolated and 0xFF).toByte()
            out[i * 2 + 1] = ((interpolated shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun readSampleLE(bytes: ByteArray, sampleIndex: Int): Int {
        val offset = sampleIndex * 2
        val lo = bytes[offset].toInt() and 0xFF
        val hi = bytes[offset + 1].toInt()
        return (hi shl 8) or lo
    }

    private fun writeIntLE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeShortLE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }
}
