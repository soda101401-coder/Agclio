package ai.antigem.data.agent.paseo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaseoSelectionPersistenceTest {
    @Test
    fun selectionRoundTripPreservesHostWorkspaceProfileAndProviderSettings() {
        val selection = PaseoSelectionState(
            hostId = "host-cn",
            workspaceId = "wks_123",
            provider = "opencode",
            model = "kimi-k2",
            profileId = "reviewer",
            modeId = "plan",
            thinkingOptionId = "high",
            featuresJson = "{\"fast_mode\":true,\"nested\":{\"budget\":42}}"
        )

        val restored = PaseoSelectionPersistence.decode(PaseoSelectionPersistence.encode(selection))

        assertEquals(selection, restored)
        assertEquals("opencode", restored.provider)
        assertTrue(restored.featuresJson.contains("nested"))
    }

    @Test
    fun emptyPersistenceHasNoHardcodedProviderOrProfile() {
        val restored = PaseoSelectionPersistence.decode(emptyMap())

        assertNull(restored.provider)
        assertNull(restored.model)
        assertNull(restored.profileId)
        assertEquals("{}", restored.featuresJson)
    }

    @Test
    fun startupPolicyDefaultsToDiscoveryOnlyAndRoundTripsManagedChoice() {
        assertEquals(PaseoStartupPolicy.DISCOVERY_ONLY, PaseoStartupPolicy.fromStored(null))
        assertEquals(PaseoStartupPolicy.MANAGED, PaseoStartupPolicy.fromStored("MANAGED"))
        assertEquals(PaseoStartupPolicy.DISCOVERY_ONLY, PaseoStartupPolicy.fromStored("invalid"))
    }
}
