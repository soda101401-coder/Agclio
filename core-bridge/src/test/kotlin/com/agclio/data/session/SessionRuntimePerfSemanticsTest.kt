package com.agclio.data.session

import org.junit.Assert.*
import org.junit.Test

class SessionRuntimePerfSemanticsTest {
    private val key = SessionKey("default", ProviderId.CODEX, "test")
    private fun SessionSnapshot.deliver(delta: SessionDelta): SessionSnapshot =
        applyEnvelope(SessionEventEnvelope(key, revision = revision + 1, tsMs = updatedAtMs + 1, delta = delta))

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
