package ai.antigem.data.agent

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedHistoryAuthorityTest {
    private val legacy = Conversation(id = "same", agent = AgentKind.AGY, acpProvider = "legacy")

    @Test fun automaticMirrorRequiresPositiveLegacyEvidenceAndRustOwnershipWins() {
        assertTrue(legacyHistorySourceMatches(legacy, legacy, rustOwned = false))
        assertFalse(legacyHistorySourceMatches(legacy, legacy, rustOwned = true))
        assertFalse(legacyHistorySourceMatches(legacy, null, rustOwned = false))
        assertFalse(legacyHistorySourceMatches(legacy, legacy.copy(acpProvider = "different"), rustOwned = false))
        assertFalse(legacyHistorySourceMatches(legacy, legacy.copy(paseo = true), rustOwned = false))
        assertFalse(legacyHistorySourceMatches(legacy, legacy.copy(cloudProjectId = "other"), rustOwned = false))
        assertFalse(legacyHistorySourceMatches(legacy, legacy.copy(id = "other"), rustOwned = false))
    }

    @Test fun delayedCompletionOrHandoffCannotWriteIntoDifferentHistoryScope() {
        val original = "shared-local:http://bridge:profile-a"
        assertTrue(historyMirrorAdmission(original, original, false, true, "same"))
        assertFalse(historyMirrorAdmission(original, original, false, false, "same"))
        assertFalse(historyMirrorAdmission(original, "shared-local:http://bridge:profile-b", false, true, "same"))
        assertFalse(historyMirrorAdmission(original, "shared-local:http://new-bridge:profile-a", false, true, "same"))
        assertFalse(historyMirrorAdmission(original, original, true, true, "same"))
        assertFalse(historyMirrorAdmission(original, original, false, true, ""))
    }
}
