package ai.antigem.data.agent.paseo

import org.junit.Assert.assertEquals
import org.junit.Test

class PaseoTimelinePositionTest {
    @Test
    fun streamAdvancesWithoutRecoveryAndDropsDuplicates() {
        var cursor = PaseoTimelinePosition("epoch", 0)
        var applied = 0
        var recoveries = 0
        for (seq in 1L..10_000L) {
            val incoming = PaseoTimelinePosition("epoch", seq)
            repeat(2) {
                when (cursor.classify(incoming)) {
                    TimelineDelivery.APPLY -> {
                        cursor = incoming
                        applied++
                    }
                    TimelineDelivery.RECOVER -> recoveries++
                    TimelineDelivery.DUPLICATE -> Unit
                }
            }
        }
        assertEquals(10_000, applied)
        assertEquals(0, recoveries)
        assertEquals(10_000L, cursor.seq)
    }

    @Test
    fun gapAndEpochChangeDoNotAdvanceOldCursor() {
        val cursor = PaseoTimelinePosition("old", 7)
        assertEquals(TimelineDelivery.DUPLICATE, cursor.classify(PaseoTimelinePosition("old", 6)))
        assertEquals(TimelineDelivery.APPLY, cursor.classify(PaseoTimelinePosition("old", 8)))
        assertEquals(TimelineDelivery.RECOVER, cursor.classify(PaseoTimelinePosition("old", 9)))
        assertEquals(TimelineDelivery.RECOVER, cursor.classify(PaseoTimelinePosition("new", 1)))
    }
}
