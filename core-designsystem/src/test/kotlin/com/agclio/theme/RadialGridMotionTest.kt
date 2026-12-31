package com.agclio.theme

import com.agclio.ui.designsystem.radialGridDelay
import org.junit.Assert.*
import org.junit.Test

class RadialGridMotionTest {
    @Test fun centerPrecedesOuterRingAndBoundsWork() {
        assertEquals(0, radialGridDelay(4, 3, 9))
        assertTrue(radialGridDelay(0, 3, 9)!! > radialGridDelay(4, 3, 9)!!)
        assertNull(radialGridDelay(16, 4, 1000))
        assertTrue((0 until 16).mapNotNull { radialGridDelay(it, 1, 1000) }.all { it <= AppMotion.Durations.RADIAL_MAX_STAGGER_MS })
    }
    @Test fun actualColumnsAndInvalidInputs() {
        assertEquals(0, radialGridDelay(0, 6, 1))
        assertNull(radialGridDelay(-1, 4, 8))
        assertNull(radialGridDelay(0, 0, 8))
        assertNull(radialGridDelay(0, 4, 0))
        assertEquals(radialGridDelay(0, 4, 16), radialGridDelay(15, 4, 16))
    }
}
