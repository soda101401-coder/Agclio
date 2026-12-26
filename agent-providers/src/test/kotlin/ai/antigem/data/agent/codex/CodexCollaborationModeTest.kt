package ai.antigem.data.agent.codex

import ai.antigem.data.agent.AgentControlTransition
import ai.antigem.data.agent.AgentControlWriteState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexCollaborationModeTest {
    private val plan = JsonObject(mapOf("mode" to JsonPrimitive("plan")))
    private val build = JsonObject(mapOf("mode" to JsonPrimitive("default")))

    @Test fun knownAndUndiscoveredCapabilitiesStayDistinct() {
        assertFalse(codexCanStagePlan("history", null))
        assertFalse(codexCanStagePlan("codex-new-draft", emptyList()))
        assertTrue(codexCanStagePlan("codex-new-draft", null))
        assertTrue(codexCanStagePlan("live", listOf(plan, build)))
        assertEquals(listOf("build", "plan"), codexModeChoices("codex-new-draft", null, null))
    }

    @Test fun mayReturnToExecutionWhenPlanWasAlreadySelected() {
        assertEquals(listOf("build", "plan"), codexModeChoices("live", true, null))
        assertEquals(listOf("build"), codexModeChoices("live", false, listOf(build)))
        assertTrue(codexModeChoices("live", null, null).isEmpty())
    }

    @Test fun draftFollowsNativeModeWithoutConfirmingExecute() {
        val control = projectCodexModeControl("codex-new-draft", null, null, null, { it.name })
        assertNull(control.selectedId)
        assertEquals(AgentControlTransition("inherit", AgentControlWriteState.PreparedForNextTurn), control.transition)
        assertEquals(listOf("inherit", "build", "plan"), control.choices.map { it.id })
        assertEquals("MODE", control.label)
        assertEquals(listOf("INHERIT", "BUILD", "PLAN"), control.choices.map { it.label })
        assertEquals("APPLIES_ON_SEND", control.choices.last().description)
    }

    @Test fun modeReadbackKeepsPreviousModeUntilNativeTurnAppliesChoice() {
        val waiting = projectCodexModeControl("live", false, true, listOf(plan, build), { it.name })
        assertEquals("build", waiting.selectedId)
        assertEquals(AgentControlTransition("plan", AgentControlWriteState.PreparedForNextTurn), waiting.transition)
        val current = projectCodexModeControl("live", true, true, listOf(plan, build), { it.name })
        assertEquals("plan", current.selectedId)
        assertNull(current.transition)
    }
}
