package ai.antigem.data.agent.claude

import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClaudeToolReceiptTest {
    @Test
    fun toolResultKeepsNativeStatusAndOutputWithoutInventingAnExitCode() {
        data class Receipt(val name: String, val toolError: Boolean, val output: String, val status: ExecutionState)
        val cases = listOf(
            Receipt("Bash", true, "line 1\\nExit code 137\\nline 3", ExecutionState.FAILED),
            Receipt("Read", true, "first line\\nFile not found", ExecutionState.FAILED),
            Receipt("Bash", false, "line 1\\nline 2", ExecutionState.SUCCESS),
            Receipt("Read", true, "User rejected the request", ExecutionState.REJECTED),
        )
        for (live in listOf(true, false)) for (receipt in cases) {
            val transcript = ClaudeTranscript()
            fun event(json: String) {
                val payload = Json.parseToJsonElement(json).jsonObject
                if (live) transcript.applyLive(payload) else transcript.applyHistory(payload)
            }
            event("""{"type":"assistant","message":{"id":"msg","role":"assistant","content":[{"type":"tool_use","id":"tool","name":"${receipt.name}","input":{}}]}}""")
            event("""{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tool","content":"${receipt.output}","is_error":${receipt.toolError}}]}}""")
            if (!live) transcript.finishHistory()
            val message = transcript.toChatMessages().single()
            val tool = message.toolCalls.single()
            val block = message.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().single()
            assertEquals(receipt.status.name, tool.status)
            assertEquals(receipt.output.replace("\\n", "\n"), tool.output)
            assertEquals(receipt.status, block.status)
            assertEquals(tool, block.toolCall)
            assertNull("live=$live tool=${receipt.name} status=${receipt.status}", tool.exitCode)
        }
    }
}
