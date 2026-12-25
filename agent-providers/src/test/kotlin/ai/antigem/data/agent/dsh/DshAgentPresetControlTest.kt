package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentControlType
import ai.antigem.protocol.dsh.DshAgentPreset
import org.junit.Assert.*
import org.junit.Test

class DshAgentPresetControlTest {
    private val presets = listOf(DshAgentPreset("standard", "Standard", isDefault = true), DshAgentPreset("chat", "Chat"))

    @Test fun fixedPresetUsesOnlyCurrentSessionAndNeverOffersAWrite() {
        val fixed = DshAgentPresetLock("session", "chat")
        val current = dshAgentPresetControl(presets, "standard", fixed.forSession("session"), draft = false)!!
        assertEquals("agent_preset", current.id)
        assertEquals("chat", current.selectedId)
        assertEquals(AgentControlType.READ_ONLY, current.type)
        assertTrue(current.isChatControl)
        assertTrue(current.choices.isEmpty())
        assertTrue(current.label.contains("Chat"))
        assertNull(fixed.forSession("other"))
        assertNull(fixed.forSession(null))
    }

    @Test fun missingNameNeverUsesDefaultOrPreviousSession() {
        val fixed = DshAgentPresetLock("session", null)
        val row = dshAgentPresetControl(presets, "standard", fixed, draft = false)!!
        assertNull(row.selectedId)
        assertFalse(row.label.contains("标准"))
        assertTrue(row.choices.isEmpty())
    }

    @Test fun defaultSelectionIsNotPresentedAsAnUnknownLivePreset() {
        assertNull(dshAgentPresetControl(presets, "", null, draft = false)?.selectedId)
        assertEquals("standard", dshAgentPresetControl(presets, "", null, draft = true)?.selectedId)
    }

    @Test fun unknownOrSelectableKeepsExistingPicker() {
        val row = dshAgentPresetControl(presets, "chat", null, draft = false)!!
        assertEquals(AgentControlType.SELECT, row.type)
        assertEquals("chat", row.selectedId)
        assertEquals(2, row.choices.size)
        assertNull(dshAgentPresetControl(presets.take(1), "", null, draft = false))
    }
}
