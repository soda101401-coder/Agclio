package com.agclio.ui.chat

import com.agclio.domain.model.ChatDisplayPolicy
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.StructuredBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class ChatFeedPrefixTest {
    @Test
    fun explicitCompactionReceiptsStayInSummaryPositionButOrdinarySystemRowsStayHidden() {
        val messages = listOf(
            ChatMessage(id = "system", conversationId = "c", role = MessageRole.SYSTEM, content = "private"),
            ChatMessage(id = "acp", conversationId = "c", role = MessageRole.SYSTEM, content = "private partial",
                structuredBlocks = listOf(StructuredBlock.CompactionEvent(id = "acp:compaction",
                    status = com.agclio.domain.model.ExecutionState.CANCELED, summary = ""))),
            ChatMessage(id = "dsh", conversationId = "c", role = MessageRole.SUMMARY, content = "Context compacted",
                structuredBlocks = listOf(StructuredBlock.CompactionEvent(id = "dsh:compaction",
                    status = com.agclio.domain.model.ExecutionState.FAILED, summary = "native failure"))),
            ChatMessage(id = "legacy", conversationId = "c", role = MessageRole.SUMMARY, content = "historic summary"),
        )
        val rows = messages.flatMap(ChatFeedCache::getOrParse)
        assertEquals(messages.drop(1).map { "summary_${it.id}" }, rows.map { it.key })
        assertEquals(messages.drop(1), rows.map { (it as ChatFeedItem.Summary).message })
        assertEquals(rows, messages.flatMap(ChatFeedCache.SessionParser()::getOrParse))
    }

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

    private fun streamingProse(room: String, id: String, content: String) = ChatMessage(
        id = id, conversationId = room, role = MessageRole.ASSISTANT,
        content = content, isStreaming = true,
    )

    @Test
    fun streamingParserOwnerSurvivesRebaseAndFinalizationOnlyEvictsThatMessage() {
        val parser = ChatFeedCache.SessionParser()
        // These first two distinct native keys previously had exactly the same
        // data-class toString once interpolated; '#' also occurred in native IDs.
        val a = streamingProse("a, id=b#x", "c#y", "first")
        val b = streamingProse("a", "b#x, id=c#y", "second")
        val c = streamingProse("third", "c#y", "third")
        parser.retain(listOf(a, b, c))
        listOf(a, b, c).forEach { parser.getOrParse(it) }
        assertEquals(3, parser.activeStreamingParserCount())

        // A history prepend/reorder invalidates the old prefix but not the
        // surviving native message keys; only a's parser should be retired.
        parser.retain(listOf(prompt("restored"), c, b))
        assertEquals(2, parser.activeStreamingParserCount())
        parser.getOrParse(b.copy(isStreaming = false))
        assertEquals(1, parser.activeStreamingParserCount())
        val next = c.copy(content = "third appended")
        assertEquals(ChatFeedCache.SessionParser().getOrParse(next), parser.getOrParse(next))
        assertEquals(1, parser.activeStreamingParserCount())
        parser.retain(emptyList())
        assertEquals(0, parser.activeStreamingParserCount())
    }

    @Test
    fun structuredAndLegacyStreamingBlocksAreDistinctWithinOneNativeMessage() {
        val parser = ChatFeedCache.SessionParser()
        val msg = streamingProse("room#name", "message#id", "body")
        parser.parseStreamingMarkdown(msg, null, "legacy tail")
        parser.parseStreamingMarkdown(msg, "legacy#block", "native text tail")
        parser.parseStreamingMarkdown(msg, "legacy#block", "native text tail appended")
        assertEquals(2, parser.activeStreamingParserCount())
        parser.retain(listOf(msg))
        assertEquals(2, parser.activeStreamingParserCount())
        parser.getOrParse(msg.copy(isStreaming = false))
        assertEquals(0, parser.activeStreamingParserCount())
    }

    // This is the actual internal finalized overlay produced by SessionTranscriptProjection.
    // Its creation guards (owner/revision/exact predecessor) are exercised by the core-bridge test.
    @Suppress("UNCHECKED_CAST")
    private fun exactChange(previous: List<ChatMessage>, index: Int, row: ChatMessage): List<ChatMessage> =
        Class.forName("com.agclio.data.session.RenderedTranscriptDeltaList")
            .getDeclaredConstructor(List::class.java, Integer.TYPE, ChatMessage::class.java)
            .apply { isAccessible = true }
            .newInstance(previous, index, row) as List<ChatMessage>

    @Test
    fun exactTailEvidenceKeepsPrefixButHistoricalChangesAndSkippedProofRevalidate() {
        val parser = ChatFeedCache.SessionParser()
        val policy = ChatDisplayPolicy()
        var messages = listOf(prompt("earlier"), reply("completed", "done", streaming = false),
            prompt("latest"), reply("live", "first"))
        fun display(): List<ChatFeedItem> {
            val raw = build(parser, messages)
            val actual = parser.applyDisplayPolicy(raw, policy, emptySet(), 1)
            assertEquals(applyDisplayPolicyAndFolding(raw, policy, emptySet(), 1), actual)
            return actual
        }
        display()
        val initial = checkNotNull(parser.prefix)
        messages = exactChange(messages, messages.lastIndex, reply("live", "second"))
        display()
        assertSame(initial, parser.prefix)

        // Even an exact delta must revalidate a changed historical prefix.
        messages = exactChange(messages, 0, prompt("earlier", "corrected"))
        val corrected = display()
        assertNotSame(initial, parser.prefix)
        assertEquals("corrected", corrected.filterIsInstance<ChatFeedItem.User>().first().message.content)

        val previous = checkNotNull(parser.prefix)
        val skipped = exactChange(messages, 0, prompt("earlier", "after skipped frame"))
        messages = exactChange(skipped, skipped.lastIndex, reply("live", "third"))
        val caughtUp = display()
        assertNotSame(previous, parser.prefix)
        assertEquals("after skipped frame", caughtUp.filterIsInstance<ChatFeedItem.User>().first().message.content)
    }

    @Test
    fun displayPrefixProofIsOnlyForTheActualFeedBuiltByThisParser() {
        val parser = ChatFeedCache.SessionParser()
        val policy = ChatDisplayPolicy()
        val messages = listOf(prompt("earlier"), reply("completed", "done", streaming = false),
            prompt("latest"), reply("live", "first"))
        val raw = build(parser, messages)
        parser.applyDisplayPolicy(raw, policy, emptySet(), 1)
        // A copied/replaced caller list may not borrow the builder's proof.
        val corrected = raw.map {
            if (it is ChatFeedItem.User && it.message.id == "earlier")
                it.copy(message = it.message.copy(content = "corrected")) else it
        }
        val actual = parser.applyDisplayPolicy(corrected, policy, emptySet(), 1)
        assertEquals(applyDisplayPolicyAndFolding(corrected, policy, emptySet(), 1), actual)
        assertEquals("corrected", actual.filterIsInstance<ChatFeedItem.User>().first().message.content)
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

    @Test
    fun replacedHistoryPrefixDoesNotReuseStaleRowsOnReplayAndNextTurn() {
        val parser = ChatFeedCache.SessionParser()
        val policy = ChatDisplayPolicy()
        fun display(messages: List<ChatMessage>): List<ChatFeedItem> {
            val raw = build(parser, messages)
            val projected = parser.applyDisplayPolicy(raw, policy, emptySet(), 1)
            val fresh = applyDisplayPolicyAndFolding(raw, policy, emptySet(), 1)
            assertEquals(fresh, projected)
            assertEquals(projected.size, projected.map { it.key }.toSet().size)
            return projected
        }
        val first = prompt("first", "same text")
        val second = prompt("second", "same text")
        val third = prompt("third")
        display(listOf(first, second, third))
        // Reconnect may restore older history before the live turn, growing but replacing the prefix.
        val restored = listOf(prompt("restored"), first, second, third)
        val rows = display(restored)
        assertEquals(listOf("restored", "first", "second", "third"), rows.filterIsInstance<ChatFeedItem.User>().map { it.message.id })
        display(restored + prompt("fourth"))
        display(restored + prompt("fourth") + prompt("second", supplement = true))
        display(restored.map { if (it.id == "first") it.copy(content = "native receipt") else it } + prompt("fourth"))
    }
}
