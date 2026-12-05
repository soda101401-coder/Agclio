package ai.antigem.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConfirmedComposerChoiceTest {
    @Test fun latestReleaseWinsAcrossReopenAndReverseDrag() {
        val first = ConfirmedComposerChoice("left", "left")
        val latest = first.select("right").select("middle").select("right")
        assertEquals("left", latest.inFlight)
        assertEquals("right", latest.target)
        val next = latest.complete("left", true)!!
        assertEquals("right", next.inFlight)
        val reversed = next.select("left").complete("right", true)!!
        assertEquals(ConfirmedComposerChoice("left", "left"), reversed)
    }

    @Test fun returningToInFlightChoiceDoesNotWriteTwice() {
        val roundTrip = ConfirmedComposerChoice("left", "left").select("right").select("left")
        assertEquals(ConfirmedComposerChoice("left", null), roundTrip.complete("left", true))
    }

    @Test fun successfulWriteWaitsForReadbackWithoutTimer() {
        val confirmed = ConfirmedComposerChoice("safe", "safe").complete("safe", true)!!
        assertEquals(confirmed, confirmed.observe("wide"))
        assertNull(confirmed.observe("safe"))
    }

    @Test fun failureRollsBackUnlessNewerIntentExists() {
        val first = ConfirmedComposerChoice("safe", "safe")
        assertNull(first.complete("safe", false))
        assertEquals(ConfirmedComposerChoice("default", "default"),
            first.select("default").complete("safe", false))
    }
}
