package com.agclio.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class PcmSegmentFaderTest {
    private fun constantPcm16(samples: Int, value: Short): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            out[i * 2] = value.toInt().toByte()
            out[i * 2 + 1] = (value.toInt() shr 8).toByte()
        }
        return out
    }

    private fun readSample(bytes: ByteArray, index: Int): Short {
        val offset = index * 2
        return ((bytes[offset].toInt() and 0xFF) or (bytes[offset + 1].toInt() shl 8)).toShort()
    }

    @Test fun fadeInAndFadeOutEliminateBoundaryStepsAndPreserveMiddle() {
        val fader = PcmSegmentFader(fadeSamples = 4)
        val input = constantPcm16(samples = 12, value = 10_000)

        val head = fader.write(input)
        val tail = fader.finish()
        val combined = head + tail

        assertEquals(input.size, combined.size)
        // Fade-in ramps from 0 up to full amplitude.
        assertEquals(0, readSample(combined, 0).toInt())
        assertEquals(2500, readSample(combined, 1).toInt())
        assertEquals(5000, readSample(combined, 2).toInt())
        assertEquals(7500, readSample(combined, 3).toInt())
        // Middle samples stay untouched.
        assertEquals(10_000, readSample(combined, 4).toInt())
        assertEquals(10_000, readSample(combined, 7).toInt())
        // Fade-out ramps smoothly down to 0 on the final sample.
        assertEquals(7500, readSample(combined, 8).toInt())
        assertEquals(5000, readSample(combined, 9).toInt())
        assertEquals(2500, readSample(combined, 10).toInt())
        assertEquals(0, readSample(combined, 11).toInt())
    }

    @Test fun streamingOddByteChunksPreserveSampleAlignmentAcrossWrites() {
        val fader = PcmSegmentFader(fadeSamples = 2)
        val full = constantPcm16(samples = 6, value = 8_000)

        val part1 = fader.write(full.copyOfRange(0, 5))
        val part2 = fader.write(full.copyOfRange(5, full.size))
        val end = fader.finish()
        val combined = part1 + part2 + end

        assertEquals(full.size, combined.size)
        assertEquals(0, readSample(combined, 0).toInt())
        assertEquals(4000, readSample(combined, 1).toInt())
        assertEquals(8000, readSample(combined, 2).toInt())
        assertEquals(8000, readSample(combined, 3).toInt())
        assertEquals(4000, readSample(combined, 4).toInt())
        assertEquals(0, readSample(combined, 5).toInt())
    }

    @Test fun resetDropsStaleTailAndRestartsFadeInForNextSegment() {
        val fader = PcmSegmentFader(fadeSamples = 4)
        fader.write(constantPcm16(samples = 6, value = 12_000))
        fader.reset()

        val fresh = fader.write(constantPcm16(samples = 6, value = 4_000)) + fader.finish()
        assertEquals(12, fresh.size)
        // This six-sample segment is shorter than two four-sample fades.
        // Samples 2 and 3 receive both gains; neither stale PCM nor stale counters survive reset.
        assertArrayEquals(
            intArrayOf(0, 1000, 1500, 1500, 1000, 0),
            IntArray(fresh.size / 2) { readSample(fresh, it).toInt() },
        )
    }
}
