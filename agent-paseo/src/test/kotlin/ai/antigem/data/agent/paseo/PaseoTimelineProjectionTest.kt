package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test

class PaseoTimelineProjectionTest {
    @Test
    fun shellResultRetainsOutputExitCodeAndTypeAcrossUpdates() {
        val running = projectPaseoTool(JSONObject("""{"name":"bash","status":"running","detail":{"type":"shell","command":"pwd"}}"""), "a", null)
        val completed = projectPaseoTool(JSONObject("""{"status":"completed","detail":{"type":"shell","output":"/workspace","exitCode":0}}"""), "a", running)
        assertEquals(ToolType.BASH, completed.toolType)
        assertEquals("pwd", completed.command)
        assertEquals("/workspace", completed.output)
        assertEquals(0, completed.exitCode)
        assertEquals("SUCCESS", completed.status)
    }

    @Test
    fun fileContentAndDiffAreNotLost() {
        val read = projectPaseoTool(JSONObject("""{"name":"read","status":"completed","detail":{"type":"read","filePath":"src/a.kt","content":"old"}}"""), "read", null)
        assertEquals(ToolType.VIEW_FILE, read.toolType)
        assertEquals(listOf("src/a.kt"), read.filePaths)
        assertEquals("old", read.output)
        val edit = projectPaseoTool(JSONObject("""{"name":"edit","status":"completed","detail":{"type":"edit","filePath":"src/a.kt","unifiedDiff":"-old\n+new"}}"""), "edit", null)
        assertEquals(ToolType.EDIT_FILE, edit.toolType)
        assertEquals("-old\n+new", edit.output)
    }

    @Test
    fun nativeTextToolAndResultPreserveOrderAndIntermediateFlag() {
        val messages = mutableListOf<ChatMessage>()
        fun row(seq: Long, payload: String) = projectPaseoRow(messages, "session",
            PaseoTimelineRow(PaseoTimelinePosition("epoch", seq), JSONObject(payload), "2026-01-01T00:00:00Z"), live = true)
        row(1, """{"type":"assistant_message","messageId":"reply","text":"Checking"}""")
        row(2, """{"type":"tool_call","callId":"a","status":"running","detail":{"type":"shell","command":"pwd"}}""")
        row(3, """{"type":"tool_call","callId":"a","status":"completed","detail":{"type":"shell","output":"/workspace","exitCode":0}}""")
        row(4, """{"type":"assistant_message","messageId":"reply","text":"Done"}""")
        val blocks = messages.single().structuredBlocks
        assertTrue((blocks[0] as StructuredBlock.Text).isIntermediate)
        assertEquals("/workspace", (blocks[1] as StructuredBlock.ToolExecution).toolCall.output)
        assertEquals("Done", (blocks[2] as StructuredBlock.Text).markdown)
        assertTrue(!(blocks[2] as StructuredBlock.Text).isIntermediate)
    }

    @Test
    fun finishClosesNarrationWithoutChangingNativeToolState() {
        val messages = mutableListOf<ChatMessage>()
        fun row(seq: Long, payload: String) = projectPaseoRow(messages, "session",
            PaseoTimelineRow(PaseoTimelinePosition("epoch", seq), JSONObject(payload), ""), live = true)
        row(1, """{"type":"assistant_message","messageId":"reply","text":"Checking"}""")
        row(2, """{"type":"tool_call","callId":"a","status":"running","detail":{"type":"shell","command":"pwd"}}""")
        row(3, """{"type":"assistant_message","messageId":"reply","text":"Done"}""")
        val before = messages.single()
        val closed = finishPaseoNarration(before)
        assertEquals(false, closed.isStreaming)
        assertTrue(closed.structuredBlocks.filterIsInstance<StructuredBlock.Text>().none { it.isStreaming })
        assertEquals(before.toolCalls, closed.toolCalls)
        assertEquals(before.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>(),
            closed.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>())
        assertSame(closed, finishPaseoNarration(closed))
    }

    @Test
    fun historicalReasoningAndNativeNoticesAreRetained() {
        val messages = mutableListOf<ChatMessage>()
        fun row(seq: Long, payload: String) = projectPaseoRow(messages, "session",
            PaseoTimelineRow(PaseoTimelinePosition("epoch", seq), JSONObject(payload), "2026-01-01T00:00:00Z"), live = false)
        row(1, """{"type":"reasoning","text":"inspect"}""")
        row(2, """{"type":"todo","items":[{"text":"inspect","status":"in_progress","completed":false}]}""")
        row(3, """{"type":"error","message":"command failed"}""")
        row(4, """{"type":"assistant_message","text":"result"}""")
        assertEquals("inspect", messages.first().thoughtText)
        val plan = messages[1].structuredBlocks.single() as StructuredBlock.PlanProgress
        assertEquals("in_progress", plan.steps.single().status)
        val error = messages[2].structuredBlocks.single() as StructuredBlock.ErrorDetail
        assertEquals(ExecutionState.FAILED, error.status)
        assertEquals("command failed", error.userMessage)
        assertEquals("result", messages.last().content)
        assertEquals("result", (messages.last().structuredBlocks.single() as StructuredBlock.Text).markdown)
    }
}
