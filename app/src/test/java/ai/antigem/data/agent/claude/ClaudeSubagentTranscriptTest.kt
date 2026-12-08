package ai.antigem.data.agent.claude

import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeSubagentTranscriptTest {
    private val entries = listOf(
        """{"type":"user","uuid":"s1","parentUuid":null,"isSidechain":true,"message":{"role":"user","content":"find the files"}}""",
        """{"type":"assistant","uuid":"s2","parentUuid":"s1","isSidechain":true,"message":{"id":"m1","role":"assistant","content":[{"type":"text","text":"found them"}]}}"""
    ).map { Json.parseToJsonElement(it).jsonObject }

    @Test
    fun nativeBackgroundTaskStatusOutlivesTheLaunchResult() {
        val t = ClaudeTranscript().apply { reset("root") }
        fun live(text: String) = t.applyLive(Json.parseToJsonElement(text).jsonObject)
        fun child() = t.toChatMessages().flatMap { it.structuredBlocks }
            .filterIsInstance<StructuredBlock.SubagentActivity>().single()
        live("""{"type":"assistant","message":{"id":"m1","role":"assistant","content":[{"type":"tool_use","id":"tool","name":"Agent","input":{"description":"Check fixture","subagent_type":"Explore"}}]}}""")
        live("""{"type":"system","subtype":"task_started","task_id":"child","run_id":"run","tool_use_id":"tool","description":"Check fixture"}""")
        live("""{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tool","content":"Started"}]}}""")
        assertEquals(ExecutionState.RUNNING, child().status)
        live("""{"type":"system","subtype":"task_progress","task_id":"child","run_id":"run","description":"Check fixture","summary":"Read line two"}""")
        assertEquals("Read line two", child().resultSummary)
        live("""{"type":"system","subtype":"task_notification","task_id":"child","run_id":"older","status":"failed","summary":"Old run"}""")
        assertEquals(ExecutionState.RUNNING, child().status)
        live("""{"type":"system","subtype":"task_notification","task_id":"child","run_id":"run","status":"completed","summary":"Confirmed beta"}""")
        assertEquals(ExecutionState.SUCCESS, child().status)
        assertEquals("Confirmed beta", child().resultSummary)
    }

    @Test
    fun subagentTranscriptShowsItsSidechain() {
        assertTrue(ClaudeTranscript.isSubagentId("agent-abc"))
        assertFalse(ClaudeTranscript.isSubagentId("11111111-2222-3333-4444-555555555555"))
        val t = ClaudeTranscript().apply { reset("agent-abc") }
        entries.forEach { t.applyHistory(it) }
        t.finishHistory()
        val msgs = t.toChatMessages()
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), msgs.map { it.role })
        assertTrue(msgs.last().content.contains("found them"))
    }

    @Test
    fun normalChatStillSkipsSidechains() {
        val t = ClaudeTranscript().apply { reset("11111111-2222-3333-4444-555555555555") }
        entries.forEach { t.applyHistory(it) }
        t.finishHistory()
        assertTrue(t.toChatMessages().isEmpty())
    }
    @Test
    fun nativeMessagePartsKeepTheirOrderAndToolIdentity() {
        val t = ClaudeTranscript().apply { reset("11111111-2222-3333-4444-555555555555") }
        val entries = listOf(
            """{"type":"user","uuid":"u1","message":{"role":"user","content":"read"}}""",
            """{"type":"assistant","uuid":"a1","message":{"id":"m1","role":"assistant","content":[{"type":"thinking","thinking":"inspect first"},{"type":"text","text":"Reading"},{"type":"tool_use","id":"tool_1","name":"Read","input":{"file_path":"src/a.kt"}}]}}""",
            """{"type":"user","uuid":"u2","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tool_1","content":"file contents"}]}}""",
            """{"type":"assistant","uuid":"a2","message":{"id":"m2","role":"assistant","content":[{"type":"text","text":"Done"}]}}"""
        )
        entries.forEach { t.applyHistory(Json.parseToJsonElement(it).jsonObject) }
        t.finishHistory()
        val blocks = t.toChatMessages().flatMap { it.structuredBlocks }
        val tool = blocks.filterIsInstance<StructuredBlock.ToolExecution>().single()
        assertEquals("tool_1", tool.toolCallId)
        assertEquals(ToolType.VIEW_FILE, tool.toolCall.toolType)
        assertTrue(tool.toolCall.output.contains("file contents"))
        assertTrue(blocks.filterIsInstance<StructuredBlock.Thinking>().any { it.text.contains("inspect first") })
        assertTrue(blocks.filterIsInstance<StructuredBlock.Text>().any { it.markdown == "Done" })
    }
}
