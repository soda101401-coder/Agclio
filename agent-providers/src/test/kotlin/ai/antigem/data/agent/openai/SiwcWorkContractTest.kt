package ai.antigem.data.agent.openai

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SiwcWorkContractTest {
    @Test fun processDeathPreservesEvidenceWithoutRestartingTool() {
        val conversation = Conversation(isRunning = true, runPhase = AgentRunPhase.CALLING_MCP)
        val message = ChatMessage(conversationId = conversation.id, role = MessageRole.ASSISTANT,
            content = "partial", isStreaming = true, toolCalls = listOf(ToolCall(name = "remote", command = "remote",
                toolType = ToolType.MCP, status = "RUNNING")))
        val record = SiwcWorkSnapshot(conversation, listOf(message), emptyList(),
            AgentRunSnapshot(conversationId = conversation.id, phase = AgentRunPhase.CALLING_MCP), "model")
        val restored = record.recovered()
        assertEquals(AgentRunPhase.INTERRUPTED, restored.run.phase)
        assertFalse(restored.messages.single().isStreaming)
        assertEquals("TERMINATED", restored.messages.single().toolCalls.single().status)
        assertTrue(restored.completed.isEmpty())
    }
    @Test fun officialSearchOptInAndCitations() {
        val body = SiwcProtocol.requestBody("m", listOf(SiwcMessage("user", "query")), null,
            toolNamespaces = listOf(buildJsonObject { put("type", "web_search") }))
        assertEquals("web_search", body["tools"]!!.jsonArray.single().jsonObject["type"]!!.jsonPrimitive.content)
        assertFalse(body.containsKey("background"))
        assertFalse(body.containsKey("include"))
        val output = Json.parseToJsonElement("""[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"answer","annotations":[{"type":"url_citation","url":"https://example.org"},{"type":"url_citation","url":"file:///etc/passwd"}]}]}]""").jsonArray.map { it.jsonObject }
        assertEquals(listOf("https://example.org"), extractSiwcSources(output))
    }
}
