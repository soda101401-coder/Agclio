package com.agclio.data.session

import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.StructuredBlock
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
        val key = SessionKey(profile = "default", provider = ProviderId.CLAUDE, conversationId = "claude-conv-1")
        val parentMsg = SessionMessage(
            id = "m-parent",
            role = "assistant",
            text = "",
            toolCalls = listOf(
                ToolRecord(
                    id = "agent-tu-1",
                    kind = "subagent",
                    name = "Agent",
                    status = "running",
                    meta = buildJsonObject {
                        put("subagent_type", "Explore")
                        put("description", "Inspect bridge")
                        put("prompt", "Find all delta handlers")
                    },
                )
            ),
            blocks = listOf(MessageBlock.ToolCall("agent-tu-1")),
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
                    status = "completed",
                    meta = buildJsonObject { put("parent_tool_use_id", "agent-tu-1") },
                )
            ),
            meta = buildJsonObject { put("parent_tool_use_id", "agent-tu-1") },
            blocks = listOf(MessageBlock.ToolCall("child-grep-1"), MessageBlock.Text("Scanning session_runtime")),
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
        val key = SessionKey(profile = "default", provider = ProviderId.CLAUDE, conversationId = "claude-conv-2")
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
        val key = SessionKey(profile = "default", provider = ProviderId.ACP, conversationId = "acp-conv-1")
        val initial = SessionSnapshot(key = key, updatedAtMs = 100L)
        val updatedJson = """{"kind":"subagentUpdated","subagent":{"subagentId":"sa-1","childSessionId":"child-1","role":"Explorer","status":"running","taskPrompt":"Audit","updatedAtMs":200,"canCancel":true}}"""
        val delta1 = wireJson.decodeFromString(SessionDeltaSerializer, updatedJson)
        val after1 = initial.applyEnvelope(
            SessionEventEnvelope(key = key, revision = 1L, delta = delta1, tsMs = 200L)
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
        val afterDone = after1.applyEnvelope(
            SessionEventEnvelope(key = key, revision = 2L, delta = doneDelta, tsMs = 300L)
        )
        assertEquals("Explorer", afterDone.subagents[0].role)
        assertEquals("completed", afterDone.subagents[0].status)
        assertEquals("All clear", afterDone.subagents[0].resultSummary)
        assertFalse(afterDone.subagents[0].canCancel)

        // Stale out-of-order running update must not regress terminal completed state
        val staleRunning = SessionDelta.SubagentUpdated(
            SessionSubagent(subagentId = "sa-1", status = "running", updatedAtMs = 250L)
        )
        val afterStale = afterDone.applyEnvelope(
            SessionEventEnvelope(key = key, revision = 3L, delta = staleRunning, tsMs = 250L)
        )
        assertEquals("completed", afterStale.subagents[0].status)

        val removedJson = """{"kind":"subagentRemoved","subagent_id":"sa-1"}"""
        val removedDelta = wireJson.decodeFromString(SessionDeltaSerializer, removedJson)
        val afterRemoved = afterStale.applyEnvelope(
            SessionEventEnvelope(key = key, revision = 4L, delta = removedDelta, tsMs = 400L)
        )
        assertTrue(afterRemoved.subagents.isEmpty())
    }

    @Test
    fun consumesRustCanonicalChildActivityDigestAndFoldedTagDirectly() {
        val key = SessionKey(profile = "default", provider = ProviderId.CLAUDE, conversationId = "claude-rust-fold")
        val parentMsg = SessionMessage(
            id = "m-parent",
            role = "assistant",
            text = "",
            toolCalls = listOf(
                ToolRecord(
                    id = "agent-tu-1",
                    kind = "subagent",
                    name = "Agent",
                    status = "running",
                    meta = buildJsonObject {
                        put("subagent_type", "Explore")
                        put("prompt", "Audit")
                        put("childActivity", buildJsonObject {
                            put("toolCount", 2)
                            put("lastToolName", "Read")
                            put("lastTextSnippet", "Checking store.rs")
                            put("latestTimestampMs", 2500L)
                        })
                    },
                )
            ),
            blocks = listOf(MessageBlock.ToolCall("agent-tu-1")),
            updatedAtMs = 1000L,
        )
        val foldedChild = SessionMessage(
            id = "m-child-folded",
            role = "assistant",
            text = "Checking store.rs",
            meta = buildJsonObject {
                put("parent_tool_use_id", "agent-tu-1")
                put("foldedIntoParentToolId", "agent-tu-1")
            },
            updatedAtMs = 2500L,
        )
        val snap = SessionSnapshot(key = key, messages = listOf(parentMsg, foldedChild), updatedAtMs = 2500L)
        val projected = snap.projectChatMessages()
        assertEquals(1, projected.size)
        val card = projected.single().structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>().single()
        assertEquals(2500L, card.timestampMs)
        assertTrue(card.resultSummary.contains("2 次子工具"))
        assertTrue(card.resultSummary.contains("Read"))
        assertTrue(card.resultSummary.contains("Checking store.rs"))
    }
}
