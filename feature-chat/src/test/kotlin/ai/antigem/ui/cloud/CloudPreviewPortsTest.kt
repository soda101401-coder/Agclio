package ai.antigem.ui.cloud

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Test

class CloudPreviewPortsTest {
    @Test
    fun keepsTransportRecencyRegexOrderAndFirstOccurrence() {
        val older = message(ToolCall(command = "http.server 5000"))
        val latest = message(
            ToolCall(command = "serve -p 3000"),
            ToolCall(command = "http.server 4000; launch --listen 8080",
                output = "localhost:8080\nlocalhost:8000\nPort 3000\nPORT 6000")
        )

        assertEquals(listOf(8080, 8000, 4000, 3000, 6000, 5000), cloudPreviewPorts(listOf(older, latest)))
    }

    @Test
    fun preservesPortBoundsAndOnlyUsesTheLast4000OutputCharacters() {
        val chat = message(
            ToolCall(command = "http.server 79 --port 65536 --port 80",
                output = "localhost:3000\n" + " ".repeat(4000) + "127.0.0.1:65535"),
            ToolCall(command = "serve -p 999999")
        )
        assertEquals(listOf(80, 65535), cloudPreviewPorts(listOf(chat)))
        assertEquals(emptyList<Int>(), cloudPreviewPorts(emptyList()))
    }

    @Test
    fun olderToolsStillSupplyMissingDistinctSuggestions() {
        val older = message(ToolCall(command = "http.server 7001"))
        val latest = message(ToolCall(command = "serve --port 8080", output = "localhost:8080\nPORT 8080"))
        assertEquals(listOf(8080, 7001), cloudPreviewPorts(listOf(older, latest)))
    }

    @Test
    fun doesNotReadOlderToolOutputsAfterFindingSixDistinctPorts() {
        val latest = message(ToolCall(command = "--port 3000 --port 3001 --port 3002 --port 3003 --port 3004 --port 3005"))
        val messages = object : AbstractList<ChatMessage>() {
            override val size: Int = 1_201
            var reads: Int = 0
            override fun get(index: Int): ChatMessage {
                reads++
                return if (index == size - 1) latest else message()
            }
        }
        assertEquals(listOf(3000, 3001, 3002, 3003, 3004, 3005), cloudPreviewPorts(messages))
        assertEquals(1, messages.reads)
    }

    private fun message(vararg tools: ToolCall) = ChatMessage(
        conversationId = "cloud", role = MessageRole.ASSISTANT, content = "", toolCalls = tools.toList()
    )
}
