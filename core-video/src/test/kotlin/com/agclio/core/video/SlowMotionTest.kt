package com.agclio.core.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SlowMotionTest {
    @Test
    fun onlyVideoWithInsufficientFramesNeedsInference() {
        assertFalse(SlowMotion.eligible(1f, 24f, 30, false))
        assertFalse(SlowMotion.eligible(0.5f, 60f, 30, false))
        assertFalse(SlowMotion.eligible(0.5f, 30f, 30, true))
        assertTrue(SlowMotion.eligible(0.5f, 30f, 30, false))
    }

    @Test
    fun fractionalRatesAccumulateAndDiscontinuitiesReset() {
        val cadence = SlowMotion.Cadence(30)
        assertEquals(2, cadence.intervals(66_667L))
        assertEquals(4, cadence.intervals(133_333L))
        assertEquals(1, cadence.intervals(0L))
        assertEquals(4, (1..3).sumOf { cadence.intervals(44_444L) })
        assertEquals(1, cadence.intervals(600_000L))
        assertEquals(1, cadence.intervals(-1L))
    }
}
