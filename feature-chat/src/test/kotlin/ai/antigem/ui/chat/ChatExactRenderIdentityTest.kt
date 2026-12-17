package ai.antigem.ui.chat

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ChatExactRenderIdentityTest {
    private fun row(id: String, conversation: String = "session", clientId: String? = null) =
        ChatFeedItem.User(ChatMessage(id = id, conversationId = conversation, role = MessageRole.USER,
            content = "same text", renderClientId = clientId))

    @Test fun exactIdRetainsAUserBubbleWithoutChangingItsActionId() {
        val optimistic = withExactUserRenderIdentity(listOf(row("local", clientId = "confirmed-id"))).single()
        val native = withExactUserRenderIdentity(listOf(row("remote", clientId = "confirmed-id"))).single()
        assertEquals(optimistic.key, native.key)
        assertEquals("remote", (native as ChatFeedItem.User).message.id)
    }

    @Test fun duplicateOrMissingProviderIdentityNeverCollapsesRows() {
        val simultaneous = withExactUserRenderIdentity(listOf(
            row("local", clientId = "duplicate"), row("wire", clientId = "duplicate"),
            row("other"), row("unbound")
        ))
        assertEquals(listOf("user_local", "user_wire", "user_other", "user_unbound"), simultaneous.map { it.key })
        assertNotEquals(withExactUserRenderIdentity(listOf(row("local"))).single().key,
            withExactUserRenderIdentity(listOf(row("wire"))).single().key)
    }

    @Test fun promotionRequiresExactIdInTheSelectedConversation() {
        val draft = withExactUserRenderIdentity(listOf(row("local", "new", "c1")))
        val remote = row("wire", "session", "c1")
        val promoted = retainDraftSendAcrossPromotion("new", "session", draft, listOf(remote.message))
        assertEquals(draft.single().key, promoted.single().key)
        assertEquals("wire", (promoted.single() as ChatFeedItem.User).message.id)
        assertEquals(emptyList<ChatFeedItem>(), retainDraftSendAcrossPromotion("new", "session",
            draft, listOf(row("other", "foreign", "c1").message, row("wrong", "session").message)))
    }

    @Test fun firstBubbleUsesTheSameRowsBeforeTheAsyncFeedArrives() {
        val user = row("local", clientId = "c1").message
        val reply = user.copy(id = "reply", role = MessageRole.ASSISTANT, isStreaming = true)
        val messages = listOf(user, reply)
        val immediate = firstUserFeed("session", messages)
        val full = withExactUserRenderIdentity(ChatFeedCache.buildFeedItems(messages, "", dividers = true))
        assertEquals(full.take(2), immediate)
        assertEquals(emptyList<ChatFeedItem>(), firstUserFeed("other", messages))
        assertEquals(emptyList<ChatFeedItem>(), firstUserFeed("session", messages + user.copy(id = "second")))
    }

    @Test fun aFinishedOneTurnHistoryIsNotMountedAsAProvisionalShortList() {
        val user = row("past", conversation = "history").message
        val reply = user.copy(id = "reply", role = MessageRole.ASSISTANT, content = "A completed answer")
        assertEquals(emptyList<ChatFeedItem>(), firstUserFeed("history", listOf(user, reply)))
    }

    @Test fun aSavedViewportIsNotClampedByTheProvisionalList() {
        val user = row("past", conversation = "restored").message
        val reply = user.copy(id = "reply", role = MessageRole.ASSISTANT, isStreaming = true)
        ConversationScrollCache.save("restored", index = 8, offset = 40, isNearBottom = false)
        try {
            assertEquals(emptyList<ChatFeedItem>(), firstUserFeed("restored", listOf(user, reply)))
        } finally {
            ConversationScrollCache.clear("restored")
        }
    }
}
