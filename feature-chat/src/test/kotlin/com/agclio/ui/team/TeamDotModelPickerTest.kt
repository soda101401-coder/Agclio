package com.agclio.ui.team

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ModelFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TeamDotModelPickerTest {
    @Test fun nativeTiersRemainIndependentlySelectableAndPinned() {
        val low = TeamDotModelOption(AgentKind.AGY, "gemini-low", "Gemini 4 (Low)")
        val high = TeamDotModelOption(AgentKind.AGY, "gemini-high", "Gemini 4 (High)", selected = true)
        val rows = selectableDotModels(listOf(low, high, low)) { it.selected }
        assertEquals(listOf(low, high), rows.map { it.option })
        assertEquals(listOf(high), rows.filter { it.isSelected }.map { it.option })
        assertFalse(low.groupMemberId == high.groupMemberId)
    }

    @Test fun nativeProviderMetadataOverridesCliBrandWithoutChangingIdentity() {
        val claude = AiModel("native-claude", "Claude", family = ModelFamily.CLAUDE)
        val nativeOpenCode = AiModel("anthropic/claude", "Claude", baseName = "Anthropic")
        val nativeDsh = AiModel("provider-x:model-y", "Other", description = "Provider X")
        assertEquals("Anthropic", dotModelManufacturer(AgentKind.AGY, claude))
        assertEquals("Anthropic", dotModelManufacturer(AgentKind.OPENCODE, nativeOpenCode))
        assertEquals("Provider X", dotModelManufacturer(AgentKind.DSH, nativeDsh))
        val a = TeamDotModelOption(AgentKind.AGY, claude.id, claude.displayName, manufacturer = dotModelManufacturer(AgentKind.AGY, claude))
        val b = TeamDotModelOption(AgentKind.OPENCODE, nativeOpenCode.id, nativeOpenCode.displayName, manufacturer = "anthropic")
        val c = TeamDotModelOption(AgentKind.DSH, nativeDsh.id, nativeDsh.displayName, manufacturer = dotModelManufacturer(AgentKind.DSH, nativeDsh))
        val groups = dotManufacturerGroups(listOf(a, b, c))
        assertEquals(listOf(a, b), groups.getValue("Anthropic"))
        assertEquals(listOf(c), groups.getValue("Provider X"))
        assertFalse(a.groupMemberId == b.groupMemberId)
    }
}
