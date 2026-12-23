package ai.antigem.data.agent.paseo

import org.junit.Assert.assertEquals
import org.junit.Test

class PaseoProtocolTest {
    @Test
    fun selectionPersistence_roundTrip() {
        val state = PaseoSelectionState(
            hostId = "host-1",
            workspaceId = "ws-2",
            provider = "codex",
            model = "gpt-5.4",
            profileId = "prof-1",
            modeId = "code",
            thinkingOptionId = "high",
        )
        val encoded = PaseoSelectionPersistence.encode(state)
        val decoded = PaseoSelectionPersistence.decode(encoded)
        assertEquals(state.hostId, decoded.hostId)
        assertEquals(state.workspaceId, decoded.workspaceId)
        assertEquals(state.provider, decoded.provider)
        assertEquals(state.model, decoded.model)
        assertEquals(state.profileId, decoded.profileId)
        assertEquals(state.modeId, decoded.modeId)
        assertEquals(state.thinkingOptionId, decoded.thinkingOptionId)
    }

    @Test
    fun profileExpandsIntoOfficialAgentSettingsAndPreservesNotes() {
        val profile = PaseoAgentProfile(
            id = "review",
            name = "Reviewer",
            provider = "opencode",
            model = "kimi-k2",
            modeId = "plan",
            thinkingOptionId = "medium",
            options = mapOf("temperature" to 0.2),
            notes = "Use for independent review",
        )

        val settings = profile.toAgentSettings()

        assertEquals("opencode", settings.provider)
        assertEquals("kimi-k2", settings.model)
        assertEquals("plan", settings.modeId)
        assertEquals(mapOf("temperature" to 0.2), settings.features)
        assertEquals("Use for independent review", profile.notes)
    }
}
