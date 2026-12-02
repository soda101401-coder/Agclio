package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        assertTrue(messages.last().structuredBlocks.isEmpty())
    }
}
