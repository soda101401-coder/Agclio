package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpEventProjectionTest {
    private fun event(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun message() = ChatMessage(conversationId = "session", role = MessageRole.ASSISTANT, content = "", isStreaming = true)

    @Test
    fun textToolAndFinalTextPreserveNativeOrder() {
        var m = message()
        m = projectAcpBlocks(m, m.copy(content = "checking"), event("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"checking"}}"""))
        val tool = ToolCall(id = "t", command = "ls")
        m = projectAcpBlocks(m, m.copy(toolCalls = listOf(tool)), event("""{"sessionUpdate":"tool_call","toolCallId":"t"}"""))
        m = projectAcpBlocks(m, m.copy(content = "checkingdone"), event("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"done"}}"""))
        assertEquals(3, m.structuredBlocks.size)
        assertTrue((m.structuredBlocks[0] as StructuredBlock.Text).isIntermediate)
        assertEquals("t", (m.structuredBlocks[1] as StructuredBlock.ToolExecution).toolCallId)
        assertEquals("done", (m.structuredBlocks[2] as StructuredBlock.Text).markdown)
        assertEquals("TERMINATED", finishAcpMessage(m).toolCalls.single().status)
    }

    @Test
    fun planUpdatesReplaceSnapshotAndDiffPreservesReportedText() {
        var m = message()
        m = projectAcpBlocks(m, m, event("""{"sessionUpdate":"plan","entries":[{"content":"edit","status":"in_progress","priority":"high"}]}"""))
        m = projectAcpBlocks(m, m, event("""{"sessionUpdate":"plan","entries":[{"content":"edit","status":"completed","priority":"high"}]}"""))
        val plan = m.structuredBlocks.single() as StructuredBlock.PlanProgress
        assertEquals(ExecutionState.SUCCESS, plan.status)
        assertEquals(1, plan.completedCount)
        val tool = ToolCall(id = "edit", command = "edit", status = "SUCCESS")
        m = projectAcpBlocks(m, m.copy(toolCalls = listOf(tool)), event("""{"sessionUpdate":"tool_call_update","toolCallId":"edit","content":[{"type":"diff","path":"/a","oldText":"old","newText":"new"}]}"""))
        val diff = m.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().single().entries.single()
        assertEquals("/a", diff.path)
        assertEquals("-old\n+new", diff.diffPreview)
    }
}
