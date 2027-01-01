package com.agclio.data.session

import org.junit.Assert.*
import org.junit.Test

class SessionRuntimePerfSemanticsTest {
    private val key = SessionKey("default", ProviderId.CODEX, "test")
    private fun SessionSnapshot.deliver(delta: SessionDelta): SessionSnapshot =
        applyEnvelope(SessionEventEnvelope(key, revision = revision + 1, tsMs = updatedAtMs + 1, delta = delta))


    // Assert the actual allocation-sharing contract, not only equal list values.
    private fun backingOf(list: List<*>): List<*> =
        SingleRowOverlay::class.java.getDeclaredField("base").let { field ->
            field.isAccessible = true
            field.get(list) as List<*>
        }

    @Test fun consecutiveDeltasShareOneImmutableBackingWithoutHoldingOverlayChains() {
        val untouched = SessionMessage("kept", "user", "stable")
        val duplicate = SessionMessage("duplicate", "assistant", "second")
        val source = mutableListOf(
            untouched, SessionMessage("duplicate", "assistant", "first"), duplicate,
        )
        val start = SessionSnapshot(key = key, messages = source)
        val first = start.deliver(SessionDelta.MessageAppend("duplicate", "assistant", null, "+"))
        assertEquals(1, (first.messages as SingleMessageDeltaList).changedIndex)
        assertTrue((first.messages as SingleMessageDeltaList).follows(start.messages))
        val immutableBase = backingOf(first.messages)
        source[0] = untouched.copy(text = "external change")
        assertSame(untouched, first.messages[0])

        var current = first
        repeat(50) {
            val prior = current
            current = prior.deliver(SessionDelta.MessageAppend("duplicate", "assistant", null, "x"))
            val delta = current.messages as SingleMessageDeltaList
            assertTrue(delta.follows(prior.messages))
            assertEquals(1, delta.changedIndex)
            assertSame(immutableBase, backingOf(delta))
            assertFalse(backingOf(delta) is SingleRowOverlay<*>)
            assertSame(duplicate, delta[2])
        }
        assertFalse((current.messages as SingleMessageDeltaList).follows(first.messages))
        assertEquals("first+", first.messages[1].text)
        assertEquals("first+" + "x".repeat(50), current.messages[1].text)

        // Switching rows materializes the previous replacement just once.
        val switched = current.deliver(SessionDelta.MessageAppend("kept", "user", null, "!"))
        assertNotSame(immutableBase, backingOf(switched.messages))
        assertEquals(current.messages[1].text, switched.messages[1].text)
        assertEquals("stable!", switched.messages[0].text)
        assertSame(untouched, current.messages[0])
        val appended = switched.deliver(SessionDelta.MessageAppend("new", "assistant", null, "new"))
        val appendedAgain = appended.deliver(SessionDelta.MessageAppend("new", "assistant", null, "!"))
        assertSame(backingOf(appended.messages), backingOf(appendedAgain.messages))
        assertEquals(listOf("stable!", current.messages[1].text, "second", "new!"),
            appendedAgain.messages.map { it.text })
        assertEquals("new", appended.messages.last().text)
        assertTrue(runCatching { appendedAgain.messages[appendedAgain.messages.size] }.isFailure)
    }

    @Test fun singleNativeTextOrThoughtTailSharesFullTextButDistinctBlocksKeepTheirOrder() {
        val empty = SessionSnapshot(key = key)
        val text = empty.deliver(SessionDelta.MessageAppend("text", "assistant", null, "start"))
            .deliver(SessionDelta.MessageAppend("text", "assistant", null, " end")).messages.single()
        assertSame(text.text, (text.blocks.single() as MessageBlock.Text).text)
        val thought = empty.deliver(SessionDelta.ThoughtAppend("think", null, "start"))
            .deliver(SessionDelta.ThoughtAppend("think", null, " end")).messages.single()
        assertSame(thought.thought, (thought.blocks.single() as MessageBlock.Reasoning).text)

        val prefix = MessageBlock.Text("older ")
        val multi = SessionSnapshot(key = key, messages = listOf(SessionMessage(
            "multi", "assistant", "older tail", blocks = listOf(prefix, MessageBlock.ToolCall("tool"), MessageBlock.Text("tail")),
        )))
        val changed = multi.deliver(SessionDelta.MessageAppend("multi", "assistant", null, "+")).messages.single()
        assertEquals("older tail+", changed.text)
        assertEquals("tail+", (changed.blocks.last() as MessageBlock.Text).text)
        assertSame(prefix, changed.blocks.first())
    }

    @Test fun streamingTextAndThoughtKeepFirstMatchAndPreviousSnapshotsImmutable() {
        val prefix = MessageBlock.ToolCall("tool")
        val first = SessionMessage("duplicate", "assistant", "one", blocks = listOf(prefix, MessageBlock.Text("one")))
        val second = SessionMessage("duplicate", "assistant", "two")
        val start = SessionSnapshot(key = key, messages = listOf(first, second))
        val text = start.deliver(SessionDelta.MessageAppend("duplicate", "assistant", null, "+"))
        assertEquals("one+", text.messages[0].text)
        assertEquals(listOf(prefix, MessageBlock.Text("one+")), text.messages[0].blocks)
        assertSame(second, text.messages[1])
        assertEquals(listOf(prefix, MessageBlock.Text("one")), start.messages[0].blocks)
        val reasoning = text.deliver(SessionDelta.ThoughtAppend("duplicate", null, "think"))
        val appended = reasoning.deliver(SessionDelta.ThoughtAppend("duplicate", null, " again"))
        assertEquals(listOf(prefix, MessageBlock.Text("one+"), MessageBlock.Reasoning("think again")), appended.messages[0].blocks)
        assertEquals("think", reasoning.messages[0].thought)
        assertSame(second, appended.messages[1])
        val empty = appended.deliver(SessionDelta.ThoughtAppend("duplicate", null, ""))
        assertSame(appended.messages[0].blocks, empty.messages[0].blocks)
        assertEquals(appended.messages[0].contentRev, empty.messages[0].contentRev)
    }

    @Test fun finishKeepsExistingAllMatchingBehaviorAndSharesUntouchedListWhenMissing() {
        val first = SessionMessage("duplicate", "assistant", "one", streaming = true, blocks = listOf(MessageBlock.Text("one")))
        val other = SessionMessage("unrelated", "user", "hello")
        val second = SessionMessage("duplicate", "assistant", "two", streaming = true)
        val start = SessionSnapshot(key = key, messages = listOf(first, other, second))
        val result = start.deliver(SessionDelta.MessageFinish("duplicate", "final"))
        assertEquals(listOf("final", "hello", "final"), result.messages.map { it.text })
        assertFalse(result.messages[0].streaming)
        assertFalse(result.messages[2].streaming)
        assertSame(other, result.messages[1])
        assertTrue(start.messages[0].streaming)
        assertTrue(start.messages[2].streaming)
        val missing = result.deliver(SessionDelta.MessageFinish("missing", "ignored"))
        assertSame(result.messages, missing.messages)
        assertEquals(result.revision + 1L, missing.revision)
    }

    @Test fun toolAppendKeepsAllDuplicateMatchesAndCopiesOnlyListsContainingAMatch() {
        fun tool(id: String, output: String) = ToolRecord(id, "shell", "name", "RUNNING", output = output)
        val other = tool("other", "preserved")
        val first = SessionMessage("duplicate", "assistant", "", toolCalls = listOf(tool("target", "one"), other, tool("target", "two")))
        val second = SessionMessage("duplicate", "assistant", "", toolCalls = listOf(tool("target", "three")))
        val unrelated = SessionMessage("unrelated", "assistant", "", toolCalls = listOf(tool("target", "untouched")))
        val start = SessionSnapshot(key = key, messages = listOf(first, second, unrelated))
        val result = start.deliver(SessionDelta.ToolOutputAppend("duplicate", "target", "+"))
        assertEquals(listOf("one+", "preserved", "two+"), result.messages[0].toolCalls.map { it.output })
        assertEquals("three+", result.messages[1].toolCalls.single().output)
        assertSame(other, result.messages[0].toolCalls[1])
        assertSame(unrelated, result.messages[2])
        assertEquals("one", start.messages[0].toolCalls[0].output)
        val noTool = result.deliver(SessionDelta.ToolOutputAppend("duplicate", "missing", "+"))
        assertSame(result.messages[0].toolCalls, noTool.messages[0].toolCalls)
        assertSame(result.messages[1].toolCalls, noTool.messages[1].toolCalls)
        assertEquals(result.updatedAtMs + 1L, noTool.messages[0].updatedAtMs)
        val noMessage = result.deliver(SessionDelta.ToolOutputAppend("missing", "target", "+"))
        assertSame(result.messages, noMessage.messages)
    }
}
