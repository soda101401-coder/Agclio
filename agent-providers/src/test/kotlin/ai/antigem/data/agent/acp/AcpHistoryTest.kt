package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Test

class AcpHistoryTest {
    @Test
    fun replayKeepsMeasuredReplyDurationWithoutTokenUsage() {
        val user = message(MessageRole.USER, "question")
        val reply = message(MessageRole.ASSISTANT, "answer").copy(responseDurationMs = 4200L)
        val replay = listOf(user.copy(id = "remote-user"), reply.copy(id = "remote-reply", responseDurationMs = null))
        val restored = reconcileAcpHistory(listOf(user, reply), replay)
        assertEquals(4200L, restored.last().replyDurationMs)
        assertEquals(null, restored.last().tokenUsage)
    }

    @Test
    fun replayExtendsInterruptedMessageAndAddsLaterTurn() {
        val user = message(MessageRole.USER, "first question")
        val partial = message(MessageRole.ASSISTANT, "part")
        val official = listOf(
            user.copy(id = "replayed-user"),
            partial.copy(id = "replayed-assistant", content = "partial completed"),
            message(MessageRole.USER, "second question"),
            message(MessageRole.ASSISTANT, "second answer"),
        )
        val restored = reconcileAcpHistory(listOf(user, partial), official)
        assertEquals(official.map { it.content }, restored.map { it.content })
        assertEquals(partial.id, restored[1].id)
        assertEquals(restored, reconcileAcpHistory(restored, official))
    }

    @Test
    fun replayPreservesLocalSuffixWhenServerHasNotRecordedIt() {
        val recorded = message(MessageRole.USER, "recorded")
        val unsynced = message(MessageRole.ASSISTANT, "local partial")
        assertEquals(listOf(recorded, unsynced), reconcileAcpHistory(listOf(recorded, unsynced), listOf(recorded)))
    }

    @Test
    fun replayedFileReferenceKeepsAttachmentAndDisplayText() {
        val attachment = ChatAttachment(name = "notes.txt", path = "/workspace/notes.txt")
        val user = message(MessageRole.USER, "Read this").copy(attachments = listOf(attachment))
        val answer = message(MessageRole.ASSISTANT, "Done")
        val official = listOf(user.copy(id = "remote-user", attachments = emptyList(),
            content = "Read this附件：notes.txt (/workspace/notes.txt)"), answer.copy(id = "remote-answer"))
        val restored = reconcileAcpHistory(listOf(user, answer), official)
        assertEquals(listOf(user, answer), restored)
        assertEquals(restored, reconcileAcpHistory(restored, official))
    }

    @Test
    fun changedAssistantTextDoesNotLoseLaterMessageIdentity() {
        val question = message(MessageRole.USER, "first")
        val answer = message(MessageRole.ASSISTANT, "old longer answer")
        val later = message(MessageRole.USER, "second")
        val official = listOf(question, answer.copy(id = "remote-answer", content = "correct"), later.copy(id = "remote-user"))
        val restored = reconcileAcpHistory(listOf(question, answer, later), official)
        assertEquals(listOf(question.id, answer.id, later.id), restored.map { it.id })
        assertEquals(listOf("first", "correct", "second"), restored.map { it.content })
    }

    @Test
    fun insertedOfficialTurnDoesNotShiftAttachmentToTheWrongMessage() {
        val first = message(MessageRole.USER, "first")
        val answer = message(MessageRole.ASSISTANT, "reply")
        val image = ChatAttachment(name = "photo.png", path = "/workspace/photo.png", isImage = true)
        val imageOnly = message(MessageRole.USER, "").copy(attachments = listOf(image))
        val later = message(MessageRole.ASSISTANT, "image reply")
        val inserted = message(MessageRole.USER, "inserted")
        val insertedReply = message(MessageRole.ASSISTANT, "inserted reply")
        val official = listOf(first, answer, inserted, insertedReply, imageOnly.copy(id = "remote-image", attachments = emptyList()), later)
        assertEquals(listOf(first, answer, inserted, insertedReply, imageOnly, later),
            reconcileAcpHistory(listOf(first, answer, imageOnly, later), official))
    }

    @Test
    fun rewrittenPromptWithSameFileReferenceKeepsAttachment() {
        val file = ChatAttachment(name = "log.txt", path = "/tmp/log.txt")
        val local = message(MessageRole.USER, "Original prompt").copy(attachments = listOf(file))
        val official = message(MessageRole.USER, "Updated prompt\n附件：log.txt (/tmp/log.txt)")
        val restored = reconcileAcpHistory(listOf(local), listOf(official)).single()
        assertEquals(local.id, restored.id)
        assertEquals(listOf(file), restored.attachments)
        assertEquals("Updated prompt", restored.content)
    }

    @Test
    fun revisedFinalReplyPreservesLocalMessagesAfterIt() {
        val user = message(MessageRole.USER, "question")
        val old = message(MessageRole.ASSISTANT, "obsolete response")
        val pending = message(MessageRole.USER, "pending follow-up")
        val official = listOf(user, old.copy(id = "remote", content = "revised response"))
        val restored = reconcileAcpHistory(listOf(user, old, pending), official)
        assertEquals(listOf(user, old.copy(content = "revised response"), pending), restored)
    }

    @Test
    fun replayPreservesCheckpointKeyForMatchingPromptOnly() {
        val local = message(MessageRole.USER, "original").copy(checkpointKey = "checkpoint-key")
        val same = message(MessageRole.USER, "original")
        val changed = message(MessageRole.USER, "different prompt")
        assertEquals("checkpoint-key", reconcileAcpHistory(listOf(local), listOf(same)).single().checkpointKey)
        assertEquals(null, reconcileAcpHistory(listOf(local), listOf(changed)).single().checkpointKey)
    }

    private fun message(role: MessageRole, content: String) = ChatMessage(conversationId = "session", role = role, content = content)
}
