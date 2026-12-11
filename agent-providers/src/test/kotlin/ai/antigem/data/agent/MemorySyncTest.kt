package ai.antigem.data.agent

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Test

class MemorySyncTest {
    @Test fun onlyNewCompletedAssistantRepliesCanBeWritten() {
        fun message(id: String, time: Long, role: MessageRole = MessageRole.ASSISTANT,
            streaming: Boolean = false, chat: String = "chat") =
            ChatMessage(id = id, conversationId = chat, role = role,
                content = "memory", createdAt = time, isStreaming = streaming)
        val messages = listOf(
            message("old", 1_000), message("previous", 11_000),
            message("user", 11_000, MessageRole.USER),
            message("streaming", 11_000, streaming = true),
            message("different-chat", 11_000, chat = "other"),
            message("new", 10_000)
        )
        assertEquals(listOf("new"), completedMemoryReplies(messages, "chat", 10_500,
            setOf("previous")).map { it.id })
    }
}
