package ai.antigem.data.agent.codex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexPersistentModeOptionsTest {
    @Test fun persistentIsNotAReasoningTier() {
        val options = CodexPersistentModeOptions(listOf("low", "medium", "ultra", "persistent"))
        assertEquals(listOf("low", "medium", "ultra"), options.regularEfforts)
        assertEquals("persistent", options.persistentEffort)
        assertTrue(isCodexPersistentEffort("Persistent"))
        assertFalse(isCodexPersistentEffort("ultra"))
    }

    @Test fun doesNotInventCapabilityOrOfferAnIrreversibleToggle() {
        assertNull(CodexPersistentModeOptions(listOf("medium", "max")).persistentEffort)
        assertNull(CodexPersistentModeOptions(listOf("persistent")).persistentEffort)
        assertNull(CodexPersistentModeOptions(emptyList()).persistentEffort)
    }

    @Test fun disablingRestoresOnlyAnAdvertisedRegularEffort() {
        val options = CodexPersistentModeOptions(listOf("low", "medium", "high", "persistent"))
        assertEquals("high", options.regularEffort("high", "low", "medium"))
        assertEquals("low", options.regularEffort("persistent", "low", "medium"))
        assertEquals("medium", options.regularEffort("max", "persistent", "medium"))
        assertEquals("low", options.regularEffort("persistent", null))
    }
}
