package ai.antigem.data.agent.codex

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
        val old = CodexPlanChoice("A", "first", true)
        assertEquals(true, old.forSession("A", "first"))
        assertNull(old.forSession("A", "new-instance"))
        assertNull(old.forSession("B", "first"))
        assertEquals(true, CodexPlanChoice("draft", null, true).forSession("draft", "first"))
    }

    @Test fun unknownNativeModeIsNotExecute() {
        assertEquals("inherit", codexModeSelection(null))
        assertEquals("plan", codexModeSelection(true))
        assertEquals("build", codexModeSelection(false))
        assertTrue(codexCanStagePlan("codex-new-A", null))
        assertFalse(codexCanStagePlan("thread-B", null))
    }
}
