package ai.antigem.ui.designsystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DsBlockScanLoadingTest {
    @Test
    fun activeBlockLiftsExpandsAndBrightensComparedToRestingBlocks() {
        val active = dsBlockScanFrame(phase = 0f, blockCount = 6, index = 0)
        val resting = dsBlockScanFrame(phase = 0f, blockCount = 6, index = 5)

        assertTrue("Active block should lift significantly (got ${active.liftFraction})", active.liftFraction > 0.95f)
        assertTrue("Far resting block should stay at baseline (got ${resting.liftFraction})", resting.liftFraction < 0.05f)
        assertTrue("Active block should scale taller than resting block", active.scaleY > resting.scaleY + 0.35f)
        assertTrue("Active block should scale wider than resting block", active.scaleX > resting.scaleX + 0.15f)
        assertTrue("Active block should be brighter than resting block", active.alpha > resting.alpha + 0.70f)
    }

    @Test
    fun pingPongWaveReachesOppositeEndAtMidCycleAndIsSymmetric() {
        val atEnd = dsBlockScanFrame(phase = 0.5f, blockCount = 6, index = 5)
        assertTrue("Last block should peak at phase 0.5 (got ${atEnd.liftFraction})", atEnd.liftFraction > 0.95f)

        val forward = dsBlockScanFrame(phase = 0.25f, blockCount = 6, index = 2)
        val backward = dsBlockScanFrame(phase = 0.75f, blockCount = 6, index = 2)
        assertEquals(forward.liftFraction, backward.liftFraction, 0.0001f)
        assertEquals(forward.scaleY, backward.scaleY, 0.0001f)
        assertEquals(forward.alpha, backward.alpha, 0.0001f)
    }

    @Test
    fun singleBlockFallbackRemainsBounded() {
        val m = dsBlockScanFrame(phase = 0.3f, blockCount = 1, index = 0)
        assertTrue(m.alpha in 0f..1f)
        assertTrue(m.scaleX > 0f && m.scaleY > 0f)
    }
}
