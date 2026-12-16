package ai.antigem.ui.chat

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatUserEnterTrackerTest {
    private fun userItem(
        id: String,
        content: String,
        isSupplement: Boolean = false,
        createdAt: Long = 10_000L
    ) = ChatFeedItem.User(
        ChatMessage(
            id = id,
            conversationId = "conv-1",
            role = MessageRole.USER,
            content = content,
            isSupplement = isSupplement,
            createdAt = createdAt
        )
    )

    @Test
    fun existingCachedHistoryDoesNotAnimate() {
        val tracker = ChatUserEnterTracker()
        val u1 = userItem("u1", "hi")
        val u2 = userItem("u2", "follow up")

        tracker.onFeedUpdated("conv-1", listOf(u1, u2), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)

        assertFalse(tracker.shouldAnimate(u1.key))
        assertFalse(tracker.shouldAnimate(u2.key))
    }

    @Test
    fun asyncHistoryLoadDoesNotAnimateButSubsequentSendDoes() {
        val tracker = ChatUserEnterTracker()
        val oldMsg = userItem("u1", "old question", createdAt = 1_000L)
        val newMsg = userItem("u2", "new question", createdAt = 20_000L)

        tracker.onFeedUpdated("conv-1", emptyList(), isExistingConversation = true, isLoadingConversation = true, nowMs = 20_000L)
        tracker.onFeedUpdated("conv-1", listOf(oldMsg), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)
        assertFalse(tracker.shouldAnimate(oldMsg.key))

        tracker.onFeedUpdated("conv-1", listOf(oldMsg, newMsg), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)
        assertTrue(tracker.shouldAnimate(newMsg.key))

        tracker.markFinished(newMsg.key)
        assertFalse(tracker.shouldAnimate(newMsg.key))
    }

    @Test
    fun brandNewEmptyChatAnimatesFirstSentMessage() {
        val tracker = ChatUserEnterTracker()
        val first = userItem("u1", "你好", createdAt = 20_000L)

        tracker.onFeedUpdated("new", emptyList(), isExistingConversation = false, isLoadingConversation = false, nowMs = 20_000L)
        tracker.onFeedUpdated("new", listOf(first), isExistingConversation = false, isLoadingConversation = false, nowMs = 20_000L)

        assertTrue(tracker.shouldAnimate(first.key))
    }

    @Test
    fun newDraftPromotedToCreatedConversationAnimatesFreshFirstMessage() {
        val tracker = ChatUserEnterTracker()
        val first = userItem("u1", "你好", createdAt = 19_800L)

        tracker.onFeedUpdated("new", emptyList(), isExistingConversation = false, isLoadingConversation = false, nowMs = 20_000L)
        tracker.onFeedUpdated("conv-created-1", listOf(first), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)

        assertTrue(tracker.shouldAnimate(first.key))
    }

    @Test
    fun switchingFromEmptyDraftToExistingChatWithOldMessageDoesNotAnimate() {
        val tracker = ChatUserEnterTracker()
        val oldSingle = userItem("u-old", "yesterday question", createdAt = 1_000L)

        tracker.onFeedUpdated("new", emptyList(), isExistingConversation = false, isLoadingConversation = false, nowMs = 100_000L)
        tracker.onFeedUpdated("conv-old-1", listOf(oldSingle), isExistingConversation = true, isLoadingConversation = false, nowMs = 100_000L)

        assertFalse(tracker.shouldAnimate(oldSingle.key))
    }

    @Test
    fun switchingToAnotherExistingConversationNeverAnimatesHistory() {
        val tracker = ChatUserEnterTracker()
        val conv1Msg = userItem("u1", "first chat")
        val conv2Msg = userItem("u2", "second chat history")

        tracker.onFeedUpdated("conv-1", listOf(conv1Msg), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)
        tracker.onFeedUpdated("conv-2", listOf(conv2Msg), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)

        assertFalse(tracker.shouldAnimate(conv2Msg.key))
    }

    @Test
    fun supplementMessageAppendedInActiveTurnAnimatesOnce() {
        val tracker = ChatUserEnterTracker()
        val first = userItem("u1", "refactor auth")
        val supplement = userItem("s1", "keep legacy adapter", isSupplement = true)

        tracker.onFeedUpdated("conv-1", listOf(first), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)
        tracker.onFeedUpdated("conv-1", listOf(first, supplement), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)

        assertTrue(tracker.shouldAnimate(supplement.key))
        tracker.markFinished(supplement.key)
        assertFalse(tracker.shouldAnimate(supplement.key))
    }

    @Test
    fun paseoPendingToCanonicalIdSwapDoesNotReplayAnimation() {
        val tracker = ChatUserEnterTracker()
        val pending = userItem("paseo-pending-1", "check status", createdAt = 20_000L)
        val canonical = userItem("canonical-99", "check status", createdAt = 20_000L)

        tracker.onFeedUpdated("paseo-draft:1", emptyList(), isExistingConversation = false, isLoadingConversation = false, nowMs = 20_000L)
        tracker.onFeedUpdated("paseo-conv-1", listOf(pending), isExistingConversation = false, isLoadingConversation = false, nowMs = 20_000L)
        assertTrue(tracker.shouldAnimate(pending.key))
        tracker.markFinished(pending.key)

        tracker.onFeedUpdated("paseo-conv-1", listOf(canonical), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_200L)
        assertFalse(tracker.shouldAnimate(canonical.key))
    }

    @Test
    fun prependedOlderHistoryAndBulkSyncDoNotAnimate() {
        val tracker = ChatUserEnterTracker()
        val older = userItem("u0", "older")
        val existing = userItem("u1", "existing")

        tracker.onFeedUpdated("conv-1", listOf(existing), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)
        tracker.onFeedUpdated("conv-1", listOf(older, existing), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)
        assertFalse(tracker.shouldAnimate(older.key))

        val bulk = listOf(older, existing, userItem("u2", "a"), userItem("u3", "b"), userItem("u4", "c"))
        tracker.onFeedUpdated("conv-1", bulk, isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)
        assertFalse(tracker.shouldAnimate("user_u2"))
        assertFalse(tracker.shouldAnimate("user_u3"))
        assertFalse(tracker.shouldAnimate("user_u4"))
    }
}
