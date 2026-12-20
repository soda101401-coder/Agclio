package ai.antigem.ui.chat

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class CheckpointUserMessagesTest {
    @Test
    fun preservesInitialEmptyUserEditsOrderAndRemovalAcrossStreamUpdates() = runBlocking {
        val first = ChatMessage("u1", "selected", MessageRole.USER, "Question")
        val second = ChatMessage("u2", "other", MessageRole.USER, "Another question")
        val reply = ChatMessage("a1", "selected", MessageRole.ASSISTANT, "Thinking")
        val edited = first.copy(checkpointKey = "snapshot")
        val frames = listOf(
            emptyList(),
            listOf(reply),
            listOf(first, reply),
            listOf(first, reply.copy(content = "Streaming")),
            listOf(edited, reply, second),
            listOf(second, edited, reply),
            listOf(second, reply),
            listOf(reply),
        )
        val expected = listOf(
            emptyList(), listOf(first), listOf(edited, second),
            listOf(second, edited), listOf(second), emptyList(),
        )
        val projected = frames.asFlow().checkpointUserMessages()
        assertEquals(expected, projected.toList())
        assertEquals(expected, projected.toList())
    }
    @Test
    fun sameSourceReferenceAndCancellationDoNotHideNewCheckpoints() = runBlocking {
        val first = ChatMessage("u", "chat", MessageRole.USER, "Question")
        val reply = ChatMessage("a", "chat", MessageRole.ASSISTANT, "Thinking")
        val edited = first.copy(checkpointKey = "snapshot")
        val frames = flow {
            val reused = mutableListOf(first, reply)
            emit(reused)
            reused[0] = first.copy()
            emit(reused)
            reused[1] = reply.copy(content = "Streaming")
            emit(reused)
            reused[0] = edited
            emit(reused)
        }.checkpointUserMessages()
        assertEquals(listOf(listOf(first)), frames.take(1).toList())
        assertEquals(listOf(listOf(first), listOf(edited)), frames.toList())
    }
}
