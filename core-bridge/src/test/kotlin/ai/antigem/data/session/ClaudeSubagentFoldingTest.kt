package ai.antigem.data.session

import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeSubagentFoldingTest {

    private val wireJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun foldsClaudeChildMessagesIntoOwningParentSubagentCard() {
        val key = SessionKey(ProviderId.CLAUDE, "default", "claude-conv-1")
        val parentMsg = SessionMessage(
            id = "m-parent",
            role = "assistant",
            text = "",
            toolCalls = listOf(
                ToolRecord(
                    id = "agent-tu-1",
                    kind = "subagent",
                    name = "Agent",
                    status = ToolStatus.RUNNING,
                    meta = buildJsonObject {
                        put("subagent_type", "Explore")
                        put("description", "Inspect bridge")
                        put("prompt", "Find all delta handlers")
                    },
                )
            ),
            updatedAtMs = 1000L,
        )
        val childToolMsg = SessionMessage(
            id = "m-child-1",
            role = "assistant",
            text = "Scanning session_runtime",
            toolCalls = listOf(
                ToolRecord(
                    id = "child-grep-1",
                    kind = "search",
                    name = "Grep",
                    status = ToolStatus.COMPLETED,
                    meta = buildJsonObject { put("parent_tool_use_id", "agent-tu-1") },
                )
            ),
            meta = buildJsonObject { put("parent_tool_use_id", "agent-tu-1") },
            updatedAtMs = 1500L,
        )
        val snap = SessionSnapshot(
            key = key,
            messages = listOf(parentMsg, childToolMsg),
            updatedAtMs = 1500L,
        )

        val projected = snap.projectChatMessages()
        assertEquals(1, projected.size)
        assertEquals("m-parent", projected[0].id)
        val card = projected[0].structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>().single()
        assertEquals(1500L, card.timestampMs)
        assertTrue(card.resultSummary.contains("1 次子工具"))
        assertTrue(card.resultSummary.contains("Grep"))
        assertTrue(card.resultSummary.contains("Scanning session_runtime"))
    }

    @Test
    fun preservesOrphanedClaudeChildMessageWhenParentCardMissing() {
        val key = SessionKey(ProviderId.CLAUDE, "default", "claude-conv-2")
        val orphan = SessionMessage(
            id = "m-orphan",
            role = "assistant",
            text = "Orphaned progress",
            meta = buildJsonObject { put("parent_tool_use_id", "missing-parent") },
            updatedAtMs = 2000L,
        )
        val snap = SessionSnapshot(key = key, messages = listOf(orphan), updatedAtMs = 2000L)

        val projected = snap.projectChatMessages()
        assertEquals(1, projected.size)
        assertEquals("m-orphan", projected[0].id)
    }

    @Test
    fun subagentDeltaRoundTripsAndEnforcesMonotonicMergePatch() {
        val key = SessionKey(ProviderId.ACP, "default", "acp-conv-1")
        val initial = SessionSnapshot(key = key, updatedAtMs = 100L)
        val updatedJson = """{"kind":"subagentUpdated","subagent":{"subagentId":"sa-1","childSessionId":"child-1","role":"Explorer","status":"running","taskPrompt":"Audit","updatedAtMs":200,"canCancel":true}}"""
        val delta1 = wireJson.decodeFromString(SessionDeltaSerializer, updatedJson)
        val after1 = initial.applyDelta(
            SessionEventEnvelope(key = key, revision = 1uL, delta = delta1, tsMs = 200L)
        )
        assertEquals(1, after1.subagents.size)
        assertEquals(ExecutionState.RUNNING, after1.subagents[0].toExecutionState())

        val doneDelta = SessionDelta.SubagentUpdated(
            SessionSubagent(
                subagentId = "sa-1",
                status = "completed",
                resultSummary = "All clear",
                updatedAtMs = 300L,
                canCancel = true,
            )
        )
        val afterDone = after1.applyDelta(
            SessionEventEnvelope(key = key, revision = 2uL, delta = doneDelta, tsMs = 300L)
        )
        assertEquals("Explorer", afterDone.subagents[0].role)
        assertEquals("completed", afterDone.subagents[0].status)
        assertEquals("All clear", afterDone.subagents[0].resultSummary)
        assertFalse(afterDone.subagents[0].canCancel)

        // Stale out-of-order running update must not regress terminal completed state
        val staleRunning = SessionDelta.SubagentUpdated(
            SessionSubagent(subagentId = "sa-1", status = "running", updatedAtMs = 250L)
        )
        val afterStale = afterDone.applyDelta(
            SessionEventEnvelope(key = key, revision = 3uL, delta = staleRunning, tsMs = 250L)
        )
        assertEquals("completed", afterStale.subagents[0].status)

        val removedJson = """{"kind":"subagentRemoved","subagent_id":"sa-1"}"""
        val removedDelta = wireJson.decodeFromString(SessionDeltaSerializer, removedJson)
        val afterRemoved = afterStale.applyDelta(
            SessionEventEnvelope(key = key, revision = 4uL, delta = removedDelta, tsMs = 400L)
        )
        assertTrue(afterRemoved.subagents.isEmpty())
    }
}
