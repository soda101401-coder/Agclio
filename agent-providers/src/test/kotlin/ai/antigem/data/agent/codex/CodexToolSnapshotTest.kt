package ai.antigem.data.agent.codex

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.ToolSemanticCategory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexToolSnapshotTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private val transcript = CodexTranscript("chat").also {
        it.apply("turn/started", obj("""{"turn":{"id":"live"}}"""))
    }

    private fun item(method: String, body: String) =
        transcript.apply(method, obj("""{"turnId":"live","item":$body}"""))

    private fun assertPayload(id: String, output: String, arguments: String?, status: String) {
        val turn = transcript.turns.getValue("live")
        val item = turn.items.getValue(id)
        val nativeActivityKinds = turn.projectSubagents().nativeActivityKinds
        val full = requireNotNull(transcript.toolCall(item, turn, emptySet(), true, nativeActivityKinds))
        val light = requireNotNull(transcript.toolCall(
            item, turn, emptySet(), true, nativeActivityKinds, includeBulkOutput = false,
        ))
        assertEquals(status, full.status)
        assertEquals(output, full.output)
        assertEquals(arguments, full.inputRaw)
        assertEquals(full.copy(output = "", inputRaw = null), light)
        assertEquals(full, transcript.toChatMessages("chat", emptySet(), null).single().toolCalls.single())
    }

    @Test
    fun mcpProgressStaysTheLiveTargetAndStillAppearsInDetails() {
        item("item/started", """{"id":"m","type":"mcpToolCall","server":"files","tool":"lookup","status":"inProgress",
            "arguments":{"q":"abc"}}""")
        transcript.apply("item/mcpToolCall/progress", obj("""{"turnId":"live","itemId":"m","message":"Searching…"}"""))
        transcript.apply("item/mcpToolCall/progress", obj("""{"turnId":"live","itemId":"m","message":"Reading…"}"""))
        val running = transcript.buildRunSnapshot("chat")
        assertEquals(AgentRunPhase.CALLING_MCP, running.phase)
        assertEquals("Reading…", running.targetObject)
        assertEquals(listOf(OperationSummaryCount(ToolSemanticCategory.MCP, 1)), running.operationCounts)
        assertPayload("m", "Searching…\nReading…", """{"q":"abc"}""", "RUNNING")
    }

    @Test
    fun mcpResultsAndErrorsRemainInDetailsWithoutChangingStatus() {
        item("item/completed", """{"id":"m","type":"mcpToolCall","server":"files","tool":"lookup","status":"completed",
            "arguments":{"q":"abc"},"result":{"content":[{"type":"text","text":"Found"},{"type":"image","data":"ignored"}]}}""")
        assertPayload("m", "Found", """{"q":"abc"}""", "SUCCESS")
        item("item/completed", """{"id":"m","type":"mcpToolCall","server":"files","tool":"lookup","status":"completed",
            "arguments":{"q":"abc"},"error":{"message":"Not found"}}""")
        val failed = transcript.buildRunSnapshot("chat")
        assertEquals(AgentRunPhase.WAITING_MODEL, failed.phase)
        assertNull(failed.targetObject)
        assertEquals(listOf(OperationSummaryCount(ToolSemanticCategory.MCP, 1)), failed.operationCounts)
        assertPayload("m", "Not found", """{"q":"abc"}""", "FAILED")
    }

    @Test
    fun dynamicToolMediaAndArgumentsRemainInDetails() {
        item("item/completed", """{"id":"d","type":"dynamicToolCall","tool":"lookup","status":"completed","success":false,
            "arguments":{"q":"abc"},"contentItems":[{"type":"inputText","text":"No matches"},
            {"type":"inputImage","imageUrl":"data:image/png;base64,example"},{"type":"inputAudio","audioUrl":"audio:example"}]}""")
        assertPayload("d", "No matches\n[image: data:image/png;base64,example]\n[audio: audio:example]",
            """{"q":"abc"}""", "FAILED")
    }

    @Test
    fun collabStateStillDrivesSubagentCountAndIsVisibleInDetails() {
        item("item/started", """{"id":"c","type":"collabAgentToolCall","tool":"spawnAgent","status":"inProgress",
            "receiverThreadIds":["worker"],"agentsStates":{"worker":{"status":"running","message":"Working"}}}""")
        val running = transcript.buildRunSnapshot("chat")
        assertEquals(AgentRunPhase.DELEGATING, running.phase)
        assertEquals(1, running.activeSubagentCount)
        assertEquals(listOf(OperationSummaryCount(ToolSemanticCategory.SUBAGENT, 1)), running.operationCounts)
        assertPayload("c", """{"worker":{"status":"running","message":"Working"}}""", null, "RUNNING")
    }

    @Test
    fun nativeToolStatusKeepsTranscriptOrderWhileChildStateKeepsEventOrder() {
        item("item/completed", """{"id":"before","type":"subAgentActivity","kind":"started","agentThreadId":"worker","completedAtMs":100}""")
        item("item/completed", """{"id":"after","type":"subAgentActivity","kind":"completed","agentThreadId":"worker","completedAtMs":50}""")
        // A delayed event is last in the transcript, but earlier in the child's event timeline.
        fun statuses() = transcript.toChatMessages("chat", emptySet(), null).single().toolCalls.map { it.status }
        assertEquals(listOf("SUCCESS", "SUCCESS"), statuses())
        assertEquals(1, transcript.buildRunSnapshot("chat").activeSubagentCount)

        // If the last raw record has no kind, each tool row still falls back to its own kind.
        item("item/completed", """{"id":"unknown","type":"subAgentActivity","agentThreadId":"worker","completedAtMs":150}""")
        assertEquals(listOf("RUNNING", "SUCCESS", "UNKNOWN"), statuses())
        assertEquals(1, transcript.buildRunSnapshot("chat").activeSubagentCount)
    }
}
