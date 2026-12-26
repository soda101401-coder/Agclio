package ai.antigem.ui.chat

import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantFileDeliveryTest {
    private val file = ChatAttachment(id = "native-file", name = "report.pdf", path = "", rustResourceId = "a".repeat(64))
    private val unowned = ChatAttachment(id = "descriptor", name = "other.pdf", path = "/workspace/other.pdf")
    private val message = ChatMessage(
        id = "assistant", conversationId = "chat", role = MessageRole.ASSISTANT,
        content = "[ordinary](https://example.com/a.pdf) and `/workspace/other.pdf`",
        attachments = listOf(file, unowned),
    )

    @Test fun receiptIsAnIndependentFeedRowWithoutChangingMarkdown() {
        val items = ChatFeedCache.getOrParse(message)
        val delivery = items.filterIsInstance<ChatFeedItem.Structured>().single()
            .block as StructuredBlock.ArtifactDelivery
        assertEquals("report.pdf", delivery.name)
        assertEquals("", delivery.uri)
        assertSame(file, delivery.nativeAttachment)
        assertTrue(items.any { it is ChatFeedItem.AssistantBlock })
        assertEquals(message.content, items.filterIsInstance<ChatFeedItem.AssistantFooter>().single().message.content)
    }

    @Test fun userAttachmentsStreamingAndBarePathsAreNotDeliveries() {
        for (candidate in listOf(
            message.copy(role = MessageRole.USER),
            message.copy(isStreaming = true),
            message.copy(attachments = listOf(unowned)),
            message.copy(attachments = emptyList()),
        )) {
            assertTrue(ChatFeedCache.getOrParse(candidate).filterIsInstance<ChatFeedItem.Structured>()
                .none { it.block is StructuredBlock.ArtifactDelivery })
        }
    }
}
