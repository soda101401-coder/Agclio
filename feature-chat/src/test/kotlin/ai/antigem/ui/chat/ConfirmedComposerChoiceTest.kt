package ai.antigem.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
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

    @Test fun securityScopeSurvivesQueuedChoiceAndConfirmation() {
        val scope = ai.antigem.data.agent.AgentControlScope.WORKSPACE
        val first = ConfirmedComposerChoice("wide", "wide", scope)
        val next = first.select("manual").complete("wide", true)!!
        assertEquals(scope, next.securityScope)
        assertEquals("manual", next.inFlight)
        assertEquals(scope, next.complete("manual", true)?.securityScope)
        assertNull(ConfirmedComposerChoice("model", "model").securityScope)
    }

    @Test fun successfulWriteWaitsForReadbackWithoutTimer() {
        val confirmed = ConfirmedComposerChoice("safe", "safe").complete("safe", true)!!
        assertEquals(confirmed, confirmed.observe("wide"))
        assertNull(confirmed.observe("safe"))
    }

    @Test fun replacedNativeControlDropsOnlyTheSettledRequest() {
        val pending = ConfirmedComposerChoice("safe", "safe")
        assertNotNull(pending.observe(null, stillOffered = false))
        val accepted = pending.complete("safe", true)!!
        assertNull(accepted.observe(null, stillOffered = false))
        assertEquals(accepted, accepted.observe("manual", stillOffered = true))
    }

    @Test fun failureRollsBackUnlessNewerIntentExists() {
        val first = ConfirmedComposerChoice("safe", "safe")
        assertNull(first.complete("safe", false))
        assertEquals(ConfirmedComposerChoice("default", "default"),
            first.select("default").complete("safe", false))
    }
}
