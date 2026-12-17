package ai.antigem.ui.chat

import ai.antigem.data.agent.paseo.PaseoProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaseoDraftSwitchTargetTest {
    private val agy = PaseoProvider("antigravity", available = true, error = null)
    private val codex = PaseoProvider("codex", available = true, error = null)

    @Test fun disabledPaseoDoesNotOfferEvenAnOldKnownProvider() {
        assertNull(paseoDraftSwitchTarget(agy.id, false, false, listOf(agy)))
    }

    @Test fun undiscoveredProviderMayConnectOnDemand() {
        assertEquals(agy.id, paseoDraftSwitchTarget(agy.id, true, false, emptyList()))
    }

    @Test fun knownMissingOrUnavailableProviderDoesNotFallBackToAnotherAgent() {
        assertNull(paseoDraftSwitchTarget(agy.id, true, true, listOf(codex)))
        assertNull(paseoDraftSwitchTarget(agy.id, true, true, listOf(agy.copy(available = false))))
    }

    @Test fun knownAvailableProviderKeepsTheExactTargetAndDoesNotRequireModelsYet() {
        assertEquals(agy.id, paseoDraftSwitchTarget(agy.id, true, true, listOf(codex, agy)))
    }
}
