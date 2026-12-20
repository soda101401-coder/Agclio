package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.protocol.dsh.DshProtocol
import ai.antigem.protocol.dsh.DshTrajectoryKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DshToolReceiptTest {
    private fun DshTranscript.frame(event: String) =
        applyFollowFrame(DshProtocol.json.parseToJsonElement("""{"type":"event","event":$event}"""))

    private fun openTool() = DshTranscript("s", null).apply {
        frame("""{"seq":1,"time":1000,"type":"turn/start","data":{"turn":1}}""")
        frame("""{"seq":2,"time":1100,"type":"assistant/message","data":{"turn":1,"step":1,"message":{"id":"assistant","role":"assistant","content":[{"type":"tool-call","id":"c1","name":"bash","arguments":"{}"}]}}}""")
    }

    private val failedResult = """{"seq":3,"time":1300,"type":"tool/result","data":{"turn":1,"step":1,"message":{"id":"result","role":"tool","source":{"kind":"tool","callId":"c1"},"toolCallId":"c1","isError":true,"content":[{"type":"text","text":"first\n"},{"type":"text","text":"second"}]},"error":{"name":"ToolFailure","code":"E_TEST","reason":"fallback"}}}"""

    @Test fun officialNestedResultKeepsFailureAndToolOutputInChat() {
        val t = openTool().apply {
            frame(failedResult)
            frame("""{"seq":4,"time":1400,"type":"turn/end","data":{"turn":1,"reason":{"kind":"completed"}}}""")
        }
        val reply = t.toChatMessages().single()
        val tool = reply.toolCalls.single()
        val block = reply.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().single()
        assertEquals("c1", tool.id)
        assertEquals("FAILED", tool.status)
        assertEquals("first\nsecond", tool.output)
        assertEquals(ExecutionState.FAILED, block.status)
        assertEquals(tool, block.toolCall)
    }

    @Test fun officialNestedResultSettlesTheToolInLiveRunState() {
        val t = openTool()
        assertEquals("bash", t.runSnapshot(false, false).targetObject)
        t.frame(failedResult)
        assertEquals(AgentRunPhase.WAITING_MODEL, t.runSnapshot(false, false).phase)
        assertEquals(null, t.runSnapshot(false, false).targetObject)
    }

    @Test fun trajectoryUsesNativeFailureAndFallbackReason() {
        val t = openTool().apply {
            frame(failedResult.replace("""[{"type":"text","text":"first\n"},{"type":"text","text":"second"}]""", "[]"))
        }
        val row = t.buildTrajectorySnapshot().records.single { it.kind == DshTrajectoryKind.TOOL }
        assertTrue(row.isError)
        assertTrue(row.detail.contains("fallback"))
    }

    @Test fun officialAndLegacySuccessfulReceiptsKeepTheirOutput() {
        val records = listOf(
            """{"turn":1,"step":1,"message":{"id":"result","role":"tool","source":{"kind":"tool","callId":"c1"},"toolCallId":"c1","content":[{"type":"text","text":"ok"}]}}""",
            """{"callId":"c1","parts":[{"type":"text","text":"ok"}]}""",
        )
        for (data in records) {
            val t = openTool().apply { frame("""{"seq":3,"type":"tool/result","data":$data}""") }
            val call = t.toChatMessages().single().toolCalls.single()
            assertEquals("SUCCESS", call.status)
            assertEquals("ok", call.output)
        }
    }
}
