package ai.antigem.ui.chat

import ai.antigem.domain.model.ChatDisplayMode
import ai.antigem.domain.model.ChatDisplayPolicy
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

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

    @Test
    fun inFlightAnimationSurvivesDraftToCreatedKeyPromotionWithoutSnapping() {
        val tracker = ChatUserEnterTracker()
        val first = userItem("u1", "你好", createdAt = 20_000L)
        val feed = listOf(first)

        tracker.onFeedUpdated("new", emptyList(), isExistingConversation = false, isLoadingConversation = false, nowMs = 20_000L)
        tracker.onFeedUpdated("new", feed, isExistingConversation = false, isLoadingConversation = false, nowMs = 20_000L)
        assertTrue(tracker.shouldAnimate(first.key))

        // ~40ms later, backend assigns the real conversation ID while the 185ms spring is still running.
        val promotedFeed = listOf(ChatFeedItem.User(first.message.copy(conversationId = "conv-codex-1")))
        tracker.onFeedUpdated("conv-codex-1", promotedFeed, isExistingConversation = true, isLoadingConversation = false, nowMs = 20_040L)
        assertTrue(tracker.shouldAnimate(first.key))

        // Once finished, subsequent recompositions with the same feed reference stay settled.
        tracker.markFinished(first.key)
        tracker.onFeedUpdated("conv-codex-1", promotedFeed, isExistingConversation = true, isLoadingConversation = false, nowMs = 20_250L)
        assertFalse(tracker.shouldAnimate(first.key))
    }

    @Test
    fun onlyProvenPromotionKeepsUserBubbleAndRetargetsIt() {
        val draft = userItem("u1", "draft", createdAt = 1_000L)
        val promoted = draft.message.copy(conversationId = "thread")
        val previous = listOf(draft)
        assertEquals(listOf(ChatFeedItem.User(promoted)),
            retainDraftSendAcrossPromotion("empty", "thread", previous, listOf(promoted)))
        assertTrue(retainDraftSendAcrossPromotion("old-thread", "thread", previous, listOf(promoted)).isEmpty())
        assertTrue(retainDraftSendAcrossPromotion("paseo-draft:previous", "thread", previous,
            listOf(promoted.copy(id = "other"))).isEmpty())
        assertTrue(retainDraftSendAcrossPromotion("empty", "thread", previous,
            listOf(promoted.copy(conversationId = "old-thread"))).isEmpty())
    }

    @Test
    fun liveSendKeepsTheSameWorkingRowRelay() {
        val tracker = ChatUserEnterTracker()
        val u1 = userItem("u1", "hi", createdAt = 10_000L)
        val u2 = userItem("u2", "check animation", createdAt = 20_000L)

        tracker.onFeedUpdated("conv-1", listOf(u1), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)
        assertNull(tracker.workingRowEnterSpec(nowMs = 20_000L))

        tracker.onFeedUpdated("conv-1", listOf(u1, u2), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)
        val atZero = tracker.workingRowEnterSpec(nowMs = 20_000L)
        assertEquals(ChatUserEnterTracker.StatusEnterSpec(u2.key, u2.key), atZero)

        val atForty = tracker.workingRowEnterSpec(nowMs = 20_040L)
        assertEquals(ChatUserEnterTracker.StatusEnterSpec(u2.key, u2.key), atForty)

        tracker.markWorkingRowFinished(u2.key)
        assertNull(tracker.workingRowEnterSpec(nowMs = 20_050L))
    }

    @Test
    fun supplementSendDoesNotRetriggerWorkingRowRelay() {
        val tracker = ChatUserEnterTracker()
        val u1 = userItem("u1", "refactor auth", createdAt = 20_000L)
        val supplement = userItem("s1", "keep legacy adapter", isSupplement = true, createdAt = 20_500L)

        tracker.onFeedUpdated("conv-1", listOf(u1), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)
        tracker.onFeedUpdated("conv-1", listOf(u1, supplement), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_500L)

        assertTrue(tracker.shouldAnimate(supplement.key))
        assertNull(tracker.workingRowEnterSpec(nowMs = 20_500L))
    }

    @Test
    fun draftPromotionPreservesInFlightWorkingRowRelay() {
        val tracker = ChatUserEnterTracker()
        val first = userItem("u1", "你好", createdAt = 20_000L)

        tracker.onFeedUpdated("new", emptyList(), isExistingConversation = false, isLoadingConversation = false, nowMs = 20_000L)
        tracker.onFeedUpdated("new", listOf(first), isExistingConversation = false, isLoadingConversation = false, nowMs = 20_000L)
        assertEquals(first.key, tracker.workingRowEnterSpec(nowMs = 20_000L)?.bubbleKey)

        val promoted = listOf(ChatFeedItem.User(first.message.copy(conversationId = "conv-codex-1")))
        tracker.onFeedUpdated("conv-codex-1", promoted, isExistingConversation = true, isLoadingConversation = false, nowMs = 20_040L)
        val spec = tracker.workingRowEnterSpec(nowMs = 20_040L)
        assertEquals(ChatUserEnterTracker.StatusEnterSpec(first.key, first.key), spec)
    }

    @Test
    fun standardThinkingKeepsTheTimelineKeyAndAnimatesOnlyItsLiveEntrance() {
        // Exercise the same cache, folding and entry tracker that supply the LazyColumn.
        for (structured in listOf(true, false)) {
            val tracker = ChatUserEnterTracker()
            val parser = ChatFeedCache.SessionParser()
            val prompt = userItem("u1", "Explain", createdAt = 20_000L).message
            val block = StructuredBlock.Thinking(
                id = "reasoning", text = "Checking", isStreaming = true, status = ExecutionState.RUNNING
            )
            val reply = ChatMessage(
                id = "a1", conversationId = prompt.conversationId, role = MessageRole.ASSISTANT,
                content = "", isStreaming = true,
                structuredBlocks = if (structured) listOf(block) else emptyList(),
                thoughtText = if (structured) null else block.text
            )
            fun feed(messages: List<ChatMessage>): List<ChatFeedItem> = parser.applyDisplayPolicy(
                items = ChatFeedCache.buildFeedItems(messages, "model", false, { it }, parser),
                policy = ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD), expandedKeys = emptySet(),
                foldMinimum = 1
            )

            tracker.onFeedUpdated("conv-1", emptyList(), false, false, nowMs = 19_900L)
            tracker.onFeedUpdated("conv-1", feed(listOf(prompt)), false, false, nowMs = 20_000L)
            val live = feed(listOf(prompt, reply))
            val liveThought = live.filterIsInstance<ChatFeedItem.AssistantThinking>().single()
            assertTrue(liveThought.isStreaming)
            assertFalse(live.any { it is ChatFeedItem.CompletedTools })
            tracker.onFeedUpdated("conv-1", live, false, false, nowMs = 20_040L)
            assertEquals(ChatUserEnterTracker.StatusEnterSpec(liveThought.key, live.filterIsInstance<ChatFeedItem.User>().single().key),
                tracker.thinkingEnterSpec(liveThought.key))
            tracker.markThinkingFinished(liveThought.key)

            val completedReply = reply.copy(
                content = "Answer", isStreaming = false, thoughtDurationMs = 240L,
                structuredBlocks = if (structured) listOf(
                    block.copy(isStreaming = false, status = ExecutionState.SUCCESS, durationMs = 240L),
                    StructuredBlock.Text("answer", sequence = 1, markdown = "Answer", isFinal = true)
                ) else emptyList()
            )
            val completed = feed(listOf(prompt, completedReply))
            val savedThought = completed.filterIsInstance<ChatFeedItem.AssistantThinking>().single()
            assertFalse(savedThought.isStreaming)
            assertEquals(liveThought.key, savedThought.key)
            assertEquals(liveThought.contentType, savedThought.contentType)
            assertFalse(completed.any { it is ChatFeedItem.CompletedTools })
            tracker.onFeedUpdated("conv-1", completed, false, false, nowMs = 20_240L)
            assertNull(tracker.thinkingEnterSpec(savedThought.key))
            val reopened = ChatUserEnterTracker()
            reopened.onFeedUpdated("conv-1", completed, true, false, nowMs = 40_000L)
            assertNull(reopened.thinkingEnterSpec(savedThought.key))
        }
    }

    @Test
    fun streamingThinkingRelaysTheCorrectUserBubbleWhileHistoricalThinkingNeverAnimates() {
        val tracker = ChatUserEnterTracker()
        val oldUser = userItem("u1", "old", createdAt = 1_000L)
        val oldThought = ChatFeedItem.AssistantThinking(
            messageId = "a1",
            thoughtText = "past reasoning",
            durationMs = 1_200L,
            isStreaming = false
        )
        tracker.onFeedUpdated("conv-1", listOf(oldUser, oldThought), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)
        assertNull(tracker.thinkingEnterSpec(oldThought.key))

        val newUser = userItem("u2", "new question", createdAt = 20_000L)
        tracker.onFeedUpdated("conv-1", listOf(oldUser, oldThought, newUser), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_000L)

        val earlyThought = ChatFeedItem.AssistantThinking(
            messageId = "a2",
            thoughtText = "checking...",
            durationMs = null,
            isStreaming = true
        )
        tracker.onFeedUpdated("conv-1", listOf(oldUser, oldThought, newUser, earlyThought), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_040L)
        assertEquals(ChatUserEnterTracker.StatusEnterSpec(earlyThought.key, newUser.key), tracker.thinkingEnterSpec(earlyThought.key))

        tracker.markFinished(newUser.key)
        tracker.markThinkingFinished(earlyThought.key)
        assertNull(tracker.thinkingEnterSpec(earlyThought.key))

        val lateThought = ChatFeedItem.AssistantThinking(
            messageId = "a2",
            thoughtText = "step 2",
            durationMs = null,
            isStreaming = true,
            blockId = "thought_2"
        )
        tracker.onFeedUpdated("conv-1", listOf(oldUser, oldThought, newUser, earlyThought, lateThought), isExistingConversation = true, isLoadingConversation = false, nowMs = 20_500L)
        assertEquals(ChatUserEnterTracker.StatusEnterSpec(lateThought.key, null), tracker.thinkingEnterSpec(lateThought.key))
    }

    @Test
    fun editedUserFingerprintRemainsCurrentThroughStreamAndAcknowledgement() {
        val tracker = ChatUserEnterTracker()
        val pending = userItem("pending", "draft")
        val edited = userItem("pending", " edited draft ")
        val acknowledged = userItem("canonical", "edited draft")
        val thinking = ChatFeedItem.AssistantThinking("a1", "thinking", null, true)

        tracker.onFeedUpdated("conv-1", listOf(pending), true, false, 20_000L)
        tracker.onFeedUpdated("conv-1", listOf(edited), true, false, 20_010L)
        tracker.onFeedUpdated("conv-1", listOf(edited, thinking), true, false, 20_020L)
        assertEquals(ChatUserEnterTracker.StatusEnterSpec(thinking.key, null), tracker.thinkingEnterSpec(thinking.key))

        tracker.onFeedUpdated("conv-1", listOf(acknowledged, thinking), true, false, 20_030L)
        assertFalse(tracker.shouldAnimate(acknowledged.key))
    }
    @Test fun ordinaryStatusWaitsForTheComposedUserBubbleRatherThanElapsedTime() = runBlocking {
        val tracker = ChatUserEnterTracker()
        val sent = userItem("new-msg", "Hello")
        tracker.onFeedUpdated("chat", emptyList(), false, false, 100L)
        tracker.onFeedUpdated("chat", listOf(sent), false, false, 100L)
        tracker.markBubbleMounted(sent.key)

        val waiting = async(start = CoroutineStart.UNDISPATCHED) { tracker.awaitBubbleEntrance(sent.key) }
        assertFalse(waiting.isCompleted)
        tracker.markFinished("previous-message")
        assertFalse(waiting.isCompleted)
        tracker.markFinished(sent.key)
        waiting.await()
    }

    @Test fun offscreenOrPreviousConversationBubbleNeverHoldsTheStatus() = runBlocking {
        val tracker = ChatUserEnterTracker()
        val sent = userItem("only-msg", "Hello")
        tracker.onFeedUpdated("chat", emptyList(), false, false, 100L)
        tracker.onFeedUpdated("chat", listOf(sent), false, false, 100L)

        assertTrue(async(start = CoroutineStart.UNDISPATCHED) { tracker.awaitBubbleEntrance(sent.key) }.isCompleted)
        tracker.markBubbleMounted(sent.key)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { tracker.awaitBubbleEntrance(sent.key) }
        assertFalse(waiting.isCompleted)
        tracker.onFeedUpdated("other-chat", emptyList(), true, true, 120L)
        waiting.await()
    }
    @Test fun substantiveRunPhasesDoNotStartWorkingRowRelay() {
        for (phase in listOf(AgentRunPhase.WAITING_APPROVAL, AgentRunPhase.WAITING_INPUT, AgentRunPhase.FAILED,
            AgentRunPhase.RUNNING_COMMAND, AgentRunPhase.GENERATING, AgentRunPhase.CANCELED)) {
            val tracker = ChatUserEnterTracker()
            val sent = userItem("new-msg-$phase", "Hello")
            tracker.onFeedUpdated("chat", emptyList(), false, false, 100L)
            tracker.onFeedUpdated("chat", listOf(sent), false, false, 100L)
            tracker.markBubbleMounted(sent.key)
            assertNull(tracker.workingRowEnterSpec(phase, 101L))
        }
    }

    @Test fun inFlightWorkingRowRelaySurvivesActivePhaseTransitions() {
        val tracker = ChatUserEnterTracker()
        val sent = userItem("new-msg", "Hello")
        tracker.onFeedUpdated("chat", emptyList(), false, false, 100L)
        tracker.onFeedUpdated("chat", listOf(sent), false, false, 100L)
        tracker.markBubbleMounted(sent.key)
        assertEquals(sent.key, tracker.workingRowEnterSpec(AgentRunPhase.WAITING_MODEL, 101L)?.bubbleKey)
        assertEquals(sent.key, tracker.workingRowEnterSpec(AgentRunPhase.THINKING, 110L)?.bubbleKey)
        assertEquals(sent.key, tracker.workingRowEnterSpec(AgentRunPhase.RUNNING_COMMAND, 120L)?.bubbleKey)
        assertEquals(sent.key, tracker.workingRowEnterSpec(AgentRunPhase.GENERATING, 130L)?.bubbleKey)
        for (phase in listOf(AgentRunPhase.WAITING_APPROVAL, AgentRunPhase.WAITING_INPUT, AgentRunPhase.FAILED, AgentRunPhase.CANCELED)) {
            assertNull(tracker.workingRowEnterSpec(phase, 140L))
        }
    }
}
