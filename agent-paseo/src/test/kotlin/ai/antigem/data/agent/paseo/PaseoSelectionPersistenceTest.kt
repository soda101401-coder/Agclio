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
    fun nativeOptionsShareProjectionWithoutChangingNativeValueTypes() {
        val toggle = PaseoOptionControl("fast", "Fast", null, "toggle", false, emptyList())
        val setting = checkNotNull(toggle.toAgentControl(ai.antigem.data.agent.AgentControlScope.GLOBAL))
        assertEquals(ai.antigem.data.agent.AgentControlType.TOGGLE, setting.type)
        assertEquals("false", setting.selectedId)
        assertEquals(true, toggle.nativeChoiceValue("true"))
        assertNull(toggle.nativeChoiceValue("other"))
        val unknown = checkNotNull(toggle.copy(value = "false").toAgentControl(ai.antigem.data.agent.AgentControlScope.SESSION))
        assertNull(unknown.selectedId)
        assertEquals(listOf("true", "false"), unknown.choices.map { it.id })
        assertEquals(false, toggle.copy(value = null).nativeChoiceValue("false"))
        val select = PaseoOptionControl("mode", "Mode", "Native choice", "select", "true",
            listOf(PaseoOptionChoice("true", "Named option")))
        assertEquals("true", select.nativeChoiceValue("true"))
        assertEquals("true", select.toAgentControl(ai.antigem.data.agent.AgentControlScope.SESSION)?.selectedId)
    }

    @Test
    fun sessionModeChoicesPreserveNativeOrderLabelsAndIds() {
        val native = listOf(
            ai.antigem.data.agent.AgentControlChoice("custom-mode", "Custom mode", "Native description"),
            ai.antigem.data.agent.AgentControlChoice("plan", "Plan")
        )
        val state = PaseoChatBackend.SessionControls(null, "custom-mode", null, native)
        assertEquals(native, state.modeChoices)
        assertEquals(setOf("custom-mode", "plan"), state.availableModes)
        assertEquals("custom-mode", state.modeId)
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
