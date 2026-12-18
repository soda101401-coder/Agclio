package ai.antigem.data.agent.codex

import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlTransition
import ai.antigem.data.agent.AgentControlWriteState
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexSessionControlsTest {
    @Test fun missingReadbackDoesNotEraseConfirmedSessionFields() {
        val previous = CodexSessionControls(true, JsonPrimitive("priority"))
        assertEquals(previous, mergeCodexSessionControls(previous, JsonObject(emptyMap())))
        assertNull(mergeCodexSessionControls(null, JsonObject(emptyMap())))
        assertEquals(CodexSessionControls(true, JsonNull),
            mergeCodexSessionControls(previous, buildJsonObject { put("serviceTier", JsonNull) }))
        assertEquals(CodexSessionControls(false, JsonPrimitive("priority")),
            mergeCodexSessionControls(previous, buildJsonObject {
                put("collaborationMode", buildJsonObject { put("mode", "default") })
            }))
    }

    @Test fun nativeDefaultMaskNullRetainsNextTurnEffort() {
        val officialDefault = buildJsonObject { put("mode", "default"); put("reasoning_effort", JsonNull) }
        val officialPlan = buildJsonObject { put("mode", "plan"); put("reasoning_effort", "medium") }
        assertNull(codexPresetEffort(officialDefault, "luna", listOf("medium", "high")))
        assertEquals("medium", codexPresetEffort(officialPlan, "luna", listOf("medium", "high")))
        assertNull(codexPresetEffort(officialPlan, "luna", listOf("high")))
    }

    @Test fun visibleAndSentEffortUseOneResolver() {
        val supported = listOf("low", "medium", "high", "persistent")
        assertEquals("high", effectiveCodexEffort("high", "medium", "low", supported, useDraftDefault = false))
        assertEquals("medium", effectiveCodexEffort("", "medium", "low", supported, useDraftDefault = true))
        assertEquals("low", effectiveCodexEffort("", "legacy", "low", supported, useDraftDefault = true))
        assertEquals("persistent", effectiveCodexEffort("persistent", "medium", "low", supported, useDraftDefault = false))
        assertEquals("medium", effectiveCodexEffort("medium", "", null, emptyList(), useDraftDefault = false))
        assertNull(effectiveCodexEffort("", "", null, emptyList(), useDraftDefault = false))
    }

    @Test fun historyNeverInventsAnUnreportedNextEffort() {
        val supported = listOf("low", "medium", "high")
        assertNull(effectiveCodexEffort("", "high", "medium", supported, useDraftDefault = false))
        assertNull(effectiveCodexEffort("", "", null, supported, useDraftDefault = false))
        val previous = CodexSessionControls(null, null, "medium")
        assertEquals("medium", mergeCodexSessionControls(previous, JsonObject(emptyMap()))?.effort)
        assertNull(mergeCodexSessionControls(previous, buildJsonObject { put("effort", JsonNull) })?.effort)
        assertEquals("high", mergeCodexSessionControls(null, buildJsonObject { put("reasoningEffort", "high") })?.effort)
    }

    @Test fun aStagedModeCannotCrossConversationOrBinding() {
        val old = CodexPlanChoice(CodexPreparedScope("A", "first", "project", "/scope"), true)
        assertEquals(true, old.forSession("A", "first", "project", "/scope"))
        assertNull(old.forSession("A", "new-instance", "project", "/scope"))
        assertNull(old.forSession("B", "first", "project", "/scope"))
        assertNull(old.forSession("A", "first", "project", "/other"))
        assertEquals(true, CodexPlanChoice(CodexPreparedScope("codex-new-draft", null, "project", null), true).forSession("codex-new-draft", "first", "project", null))
    }

    @Test fun onlyAnUnboundDraftEffortMayFollowTheFirstResolvedModel() {
        val draft = CodexPreparedScope("codex-new-A", null, "project", null)
        val live = draft.copy(thread = "live", owner = "first")
        assertTrue(CodexEffortChoice(draft, "", "medium").matchesModel("native-default"))
        assertFalse(CodexEffortChoice(live, "", "medium").matchesModel("native-default"))
        assertFalse(CodexEffortChoice(draft, "previous", "medium").matchesModel("native-default"))
        assertEquals(ai.antigem.data.agent.AgentControlWriteState.PreparedForNextTurn, codexPreparedTransition("medium")?.state)
    }

    @Test fun unknownNativeModeIsNotExecute() {
        assertEquals("inherit", codexModeSelection(null))
        assertEquals("plan", codexModeSelection(true))
        assertEquals("build", codexModeSelection(false))
        assertTrue(codexCanStagePlan("codex-new-A", null))
        assertFalse(codexCanStagePlan("thread-B", null))
    }

    @Test fun followsPermissionDefaultWithoutInventingNativeProfile() {
        val choices = listOf(AgentControlChoice("inherit", "Default"), AgentControlChoice(":read-only", "Read only"))
        val draft = projectCodexPermissionControl("permission-profile", "Permission", choices, null, true, null)
        assertNull(draft.selectedId)
        assertEquals(AgentControlTransition("inherit", AgentControlWriteState.PreparedForNextTurn), draft.transition)
        val inherited = projectCodexPermissionControl("permission-profile", "Permission", choices, ":read-only", true, null)
        assertEquals(":read-only", inherited.selectedId)
        assertEquals(draft.transition, inherited.transition)
    }

    @Test fun rawPermissionReadbackIsDistinctFromAValidatedNextChoice() {
        val options = listOf(AgentControlChoice("inherit", "Default"), AgentControlChoice(":read-only", "Read only"))
        val waiting = projectCodexPermissionControl("permission-profile", "Permission", options, "workspace-custom", false, ":read-only")
        assertEquals("workspace-custom", waiting.selectedId)
        assertEquals(AgentControlTransition(":read-only", AgentControlWriteState.PreparedForNextTurn), waiting.transition)
        val confirmed = projectCodexPermissionControl("permission-profile", "Permission", options, ":read-only", false, ":read-only")
        assertEquals(":read-only", confirmed.selectedId)
        assertNull(confirmed.transition)
        val legacy = projectCodexPermissionControl("permission", "Permission", options, ":read-only", false, null)
        assertNull(legacy.selectedId)
        assertNull(legacy.transition)
    }
}
