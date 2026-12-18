package ai.antigem.ui.chat

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class ChatFeedPrefixTest {
    private val modelName: (String) -> String = { it }

    private fun prompt(id: String, text: String = id, supplement: Boolean = false) = ChatMessage(
        id = id, conversationId = "chat", role = MessageRole.USER, content = text,
        isSupplement = supplement
    )

    private fun reply(id: String, text: String, streaming: Boolean = true) = ChatMessage(
        id = id, conversationId = "chat", role = MessageRole.ASSISTANT, content = "",
        isStreaming = streaming, structuredBlocks = listOf(StructuredBlock.Thinking(id = "thought", text = text))
    )

    private fun build(parser: ChatFeedCache.SessionParser, messages: List<ChatMessage>): List<ChatFeedItem> {
        val cached = ChatFeedCache.buildFeedItems(messages, "model", false, modelName, parser)
        assertEquals(ChatFeedCache.buildFeedItems(messages, "model", false, modelName), cached)
        return cached
    }

    @Test
    fun streamKeepsPrefixAndDeduplicatesPromptReplaysAcrossTheBoundary() {
        val parser = ChatFeedCache.SessionParser()
        val history = listOf(prompt("earlier"), reply("previous", "completed", streaming = false), prompt("latest"))
        build(parser, history + reply("live", "start"))
        val prefix = checkNotNull(parser.prefix)

        val replayed = history + listOf(prompt("earlier", "replayed", supplement = true), reply("live", "more"))
        val rendered = build(parser, replayed)

        assertSame(prefix, parser.prefix)
        assertEquals(listOf("earlier", "latest"), rendered.filterIsInstance<ChatFeedItem.User>().map { it.message.id })
    }

    @Test
    fun extendingPrefixKeepsOlderAndNewlyPromotedKeysAndResetDropsBoth() {
        val parser = ChatFeedCache.SessionParser()
        val history = listOf(prompt("older"), prompt("second"), reply("completed", "a", streaming = false))
        build(parser, history)
        val oldPrefix = checkNotNull(parser.prefix)
        val nextTurn = history + prompt("third")
        build(parser, nextTurn + reply("live", "start"))
        val newPrefix = checkNotNull(parser.prefix)
        assertNotSame(oldPrefix, newPrefix)

        val replayed = nextTurn + listOf(
            prompt("older", "replay 1", supplement = true),
            prompt("second", "replay 2", supplement = true),
            reply("live", "more")
        )
        val rendered = build(parser, replayed)
        assertSame(newPrefix, parser.prefix)
        assertEquals(listOf("older", "second", "third"), rendered.filterIsInstance<ChatFeedItem.User>().map { it.message.id })

        build(parser, emptyList())
        val reloaded = build(parser, listOf(prompt("second"), reply("live", "new transcript")))
        assertEquals(listOf("second"), reloaded.filterIsInstance<ChatFeedItem.User>().map { it.message.id })
    }
}
