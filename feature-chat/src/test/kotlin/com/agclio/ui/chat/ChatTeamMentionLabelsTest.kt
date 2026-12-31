package com.agclio.ui.chat

import com.agclio.data.agent.team.TeamMemberProfile
import com.agclio.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTeamMentionLabelsTest {
    private val missing = "Model name not synced"

    private fun model(id: String, display: String, engine: AgentKind = AgentKind.AGY) =
        TeamMemberProfile(id = "${engine.name}:$id", displayName = display, agentKind = engine, modelId = id)

    @Test fun nativeLabelOwnsNameAndEffortWhileDispatchIdentityIsKept() {
        val native = model("MODEL_PLACEHOLDER_M400", "Gemini Neon (XHigh)")
        assertEquals("Gemini 4 Neon (XHigh)", native.mentionDisplayName(missing))
        assertEquals("Antigravity", native.engineModelBadge())
        assertFalse(native.engineModelBadge().contains(native.modelId))
        val selected = native.copy(displayName = native.mentionDisplayName(missing))
        assertEquals(native.id, selected.id)
        assertEquals(native.modelId, selected.modelId)
        val delegated = buildMentionDelegationMessage(listOf(selected), "Review")
        assertTrue(delegated.startsWith("@Gemini 4 Neon (XHigh) Review"))
        assertTrue(delegated.contains("`${native.id}`"))
    }

    @Test fun newCatalogLabelsDoNotNeedAnApkMappingTable() {
        val newModel = model("MODEL_PLACEHOLDER_M9999", "Future Native Model (Medium)")
        assertEquals("Future Native Model (Medium)", newModel.mentionDisplayName(missing))
        assertEquals(missing, model("MODEL_PLACEHOLDER_M9999", "MODEL_PLACEHOLDER_M9999").mentionDisplayName(missing))
        assertEquals(missing, model("MODEL_PLACEHOLDER_M9999", "").mentionDisplayName(missing))
    }

    @Test fun rolesResolveNamesOnlyFromExactSameNativeProviderAndModel() {
        val native = model("MODEL_PLACEHOLDER_M400", "Gemini Neon (XHigh)")
        val role = native.copy(id = "reviewer", displayName = "Review role", roleInstructions = "Review")
        val foreign = model(native.modelId, "Other engine", AgentKind.CLAUDE)
        val otherModel = model("MODEL_PLACEHOLDER_M401", "Gemini other")
        assertEquals("Review role", role.mentionDisplayName(missing))
        assertEquals("Gemini 4 Neon (XHigh)", role.mentionBoundModelName(listOf(foreign, native, otherModel), missing))
        assertEquals(missing, role.mentionBoundModelName(listOf(foreign, otherModel), missing))
        assertEquals(null, role.copy(modelId = "").mentionBoundModelName(listOf(native), missing))
    }
}
