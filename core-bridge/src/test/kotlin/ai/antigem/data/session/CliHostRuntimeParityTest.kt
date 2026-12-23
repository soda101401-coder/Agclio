package ai.antigem.data.session

import ai.antigem.domain.model.AgentRunPhase
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CliHostRuntimeParityTest {

    @Test
    fun staleApprovalFilteredWhenToolAlreadyTerminal() {
        val snap = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.ACP, conversationId = "acp-hygiene"),
            messages = listOf(
                SessionMessage(
                    id = "m1",
                    role = "assistant",
                    toolCalls = listOf(
                        ToolRecord(id = "tc-done", kind = "command", name = "bash", status = "SUCCESS"),
                        ToolRecord(id = "tc-live", kind = "command", name = "bash", status = "RUNNING"),
                    ),
                )
            ),
            pendingApprovals = listOf(
                ApprovalItem(
                    requestId = "req-stale",
                    kind = "permission",
                    title = "Run bash",
                    payload = buildJsonObject { put("toolCallId", JsonPrimitive("tc-done")) },
                ),
                ApprovalItem(
                    requestId = "req-live",
                    kind = "permission",
                    title = "Run bash",
                    payload = buildJsonObject { put("toolCallId", JsonPrimitive("tc-live")) },
                ),
            ),
        )
        val live = snap.activePendingApprovals()
        assertEquals(listOf("req-live"), live.map(ApprovalItem::requestId))
        assertEquals(1, snap.toAgentRunSnapshot().pendingApprovalCount)
    }

    @Test
    fun acpCompactionPromptSuggestionsAndPaseoTimelineSyncProjected() {
        val acpSnap = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.ACP, conversationId = "acp-29"),
            runState = RunState(phase = RunPhase.RUNNING),
            nativeExt = buildJsonObject {
                put("compaction", buildJsonObject { put("status", JsonPrimitive("in_progress")) })
                put("promptSuggestions", buildJsonArray {
                    add(JsonPrimitive("Run unit tests"))
                    add(buildJsonObject { put("prompt", JsonPrimitive("Summarize diff")) })
                    add(JsonPrimitive("Run unit tests"))
                })
            },
        )
        assertTrue(acpSnap.isCompacting())
        assertTrue(acpSnap.toContextWindowState().isCompacting)
        assertEquals(AgentRunPhase.COMPACTING, acpSnap.toAgentRunSnapshot().phase)
        assertEquals(listOf("Run unit tests", "Summarize diff"), acpSnap.acpPromptSuggestions())

        val paseoRewind = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.PASEO, conversationId = "paseo-sync"),
            nativeExt = buildJsonObject {
                put("timelineNeedsRefresh", JsonPrimitive(true))
                put("lastTimelineSyncEvent", buildJsonObject {
                    put("type", JsonPrimitive("agent.timeline.rewind"))
                    put("epoch", JsonPrimitive(42))
                })
            },
        )
        assertEquals("agent.timeline.rewind:42", paseoRewind.paseoTimelineSyncToken())
    }
}
