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

    @Test fun slashParsesThePromptWithoutASecondSend() {
        assertEquals("", codexPlanPrompt("/plan"))
        assertEquals("review the hook", codexPlanPrompt("/PLAN  review the hook"))
        assertEquals("first\nsecond", codexPlanPrompt("/plan\nfirst\nsecond"))
        assertNull(codexPlanPrompt("/planner"))
        assertNull(codexPlanPrompt("/model"))
    }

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

    @Test fun coldSendUsesNativeStartedModel() {
        assertEquals("native-default", codexStartedModel("", JsonObject(mapOf("model" to JsonPrimitive("native-default")))))
        assertEquals("native-fallback", codexStartedModel("requested", JsonObject(mapOf("model" to JsonPrimitive("native-fallback")))))
        assertEquals("requested", codexStartedModel("requested", null))
        assertEquals("", codexStartedModel("", null))
    }

    @Test fun draftFollowsNativeModeWithoutConfirmingExecute() {
        val control = projectCodexModeControl("codex-new-draft", null, null, null, Int::toString)
        assertNull(control.selectedId)
        assertEquals(AgentControlTransition("inherit", AgentControlWriteState.PreparedForNextTurn), control.transition)
        assertEquals(listOf("inherit", "build", "plan"), control.choices.map { it.id })
    }

    @Test fun modeReadbackKeepsPreviousModeUntilNativeTurnAppliesChoice() {
        val waiting = projectCodexModeControl("live", false, true, listOf(plan, build), Int::toString)
        assertEquals("build", waiting.selectedId)
        assertEquals(AgentControlTransition("plan", AgentControlWriteState.PreparedForNextTurn), waiting.transition)
        val current = projectCodexModeControl("live", true, true, listOf(plan, build), Int::toString)
        assertEquals("plan", current.selectedId)
        assertNull(current.transition)
    }
}
