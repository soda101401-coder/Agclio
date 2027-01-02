package com.agclio.ui.chat

import com.agclio.domain.model.FirstPromptHandoff
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.MessageRole
import com.agclio.data.remote.PromptExpansion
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

    @Test fun streamingTailReusesExactUserRowsAndRechecksAmbiguity() {
        val projection = UserRenderIdentityProjection()
        val history = (0 until 600).map { row("native-$it", clientId = "client-$it") }
        val initial = projection.project(history)
        repeat(47) { update ->
            val tail = ChatFeedItem.AssistantTyping("live-$update", "model")
            val updated = projection.project(history + tail)
            assertEquals(withExactUserRenderIdentity(history + tail), updated)
            history.indices.forEach { i -> org.junit.Assert.assertSame(initial[i], updated[i]) }
        }
        // A later duplicated client ID must remove the stable key from BOTH rows.
        val duplicate = row("late-native", clientId = "client-0")
        val ambiguous = projection.project(history + duplicate)
        assertEquals("user_native-0", ambiguous.first().key)
        assertEquals("user_late-native", ambiguous.last().key)
        assertEquals(withExactUserRenderIdentity(history + duplicate), ambiguous)

        val resolved = projection.project(history)
        assertEquals("user-client_client-0", resolved.first().key)
        assertEquals(withExactUserRenderIdentity(history), resolved)
        val replaced = history.toMutableList().apply {
            this[0] = row("different-native", clientId = "client-0")
        }
        val corrected = projection.project(replaced)
        assertEquals("different-native", (corrected.first() as ChatFeedItem.User).message.id)
        assertEquals(withExactUserRenderIdentity(replaced), corrected)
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

    @Test fun visibleCompactionReceiptPreventsTheProvisionalUserOnlyFeed() {
        val user = row("first").message
        val system = user.copy(id = "system", role = MessageRole.SYSTEM, content = "hidden")
        assertEquals(firstUserFeed("session", listOf(user)), firstUserFeed("session", listOf(user, system)))
        val compaction = system.copy(structuredBlocks = listOf(
            com.agclio.domain.model.StructuredBlock.CompactionEvent(id = "compaction",
                status = com.agclio.domain.model.ExecutionState.CANCELED, summary = ""),
        ))
        assertEquals(emptyList<ChatFeedItem>(), firstUserFeed("session", listOf(user, compaction)))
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

    @Test fun codexFirstPromptStaysVisibleWhenTheNativeThreadArrivesBeforeItsMessages() {
        val draftId = "codex-new-85c07cb9-073b-4412-a927-5092a177cf00"
        val threadId = "59cddaf2-9e22-4192-b956-0d5f611d57a0"
        val optimistic = row("local", draftId, "agm-first").message
        val draft = firstUserFeed(draftId, listOf(optimistic))
        val handoff = FirstPromptHandoff(draftId, threadId, "agm-first")
        val native = row("wire", threadId, "agm-first").message

        val late = feedForSelection(draftId, draft, threadId, emptyList(), handoff)
        assertEquals(draft.map { it.key }, late.map { it.key })
        assertEquals(threadId, late.filterIsInstance<ChatFeedItem.User>().single().message.conversationId)
        assertEquals(late, feedForSelection(draftId, draft, threadId, listOf(optimistic), handoff))
        val projected = feedForSelection(draftId, draft, threadId, listOf(native), handoff)
        val completedProjection = feedForSelection(threadId, firstUserFeed(threadId, listOf(native)),
            threadId, listOf(native), handoff)
        assertEquals(projected, completedProjection)
        assertEquals(draft.map { it.key }, projected.map { it.key })
        assertEquals("wire", projected.filterIsInstance<ChatFeedItem.User>().single().message.id)
    }

    @Test fun everyFirstPromptHandoffUsesTheNormalDisplayProjection() {
        for (draftId in listOf("codex-new-local", "", "empty")) {
            val optimistic = row("local", draftId, "request").message
            val wireText = PromptExpansion.hidden("internal context") + optimistic.content
            val echoed = optimistic.copy(id = "wire", conversationId = "native", content = wireText)
            val draftFeed = firstUserFeed(draftId, listOf(optimistic))
            val handoff = FirstPromptHandoff(draftId, "native", "request")
            val transitions = listOf(listOf(optimistic), emptyList(), listOf(echoed))
            for (messages in transitions) {
                val displayed = feedForSelection(draftId, draftFeed, "native", messages, handoff)
                    .filterIsInstance<ChatFeedItem.User>().single()
                assertEquals(draftFeed.last().key, displayed.key)
                assertEquals("native", displayed.message.conversationId)
                assertEquals(optimistic.content, displayed.message.content)
                if (messages == listOf(echoed)) {
                    assertEquals("wire", displayed.message.id)
                    assertEquals(wireText, displayed.message.sentContent)
                }
            }
        }
    }

    @Test fun codexHandoffDoesNotExposeAnUnrelatedOrRejectedPrompt() {
        val draftId = "codex-new-draft-a"
        val optimistic = row("local", draftId, "agm-first").message
        val draft = firstUserFeed(draftId, listOf(optimistic))
        val handoff = FirstPromptHandoff(draftId, "thread", "agm-first")
        assertEquals(emptyList<ChatFeedItem>(), feedForSelection(draftId, draft, "another", emptyList(), handoff))
        assertEquals(emptyList<ChatFeedItem>(), feedForSelection(draftId, draft, "thread", emptyList(),
            FirstPromptHandoff("codex-new-draft-b", "thread", "agm-first")))
        assertEquals(emptyList<ChatFeedItem>(), feedForSelection(draftId, draft, "thread", emptyList(),
            FirstPromptHandoff(draftId, "thread", "agm-other")))
        val failed = optimistic.copy(id = "failure", conversationId = "thread", role = MessageRole.ASSISTANT,
            renderClientId = null)
        assertEquals(emptyList<ChatFeedItem>(), feedForSelection(draftId, draft, "thread", listOf(failed), handoff))
    }
    @Test fun codexPendingStatusRemainsUnderTheSamePromptDuringHandoffAndStopsOnFailure() {
        val draftId = "codex-new-during-first-send"
        val optimistic = row("local", draftId, "agm-first").message
        val handoff = FirstPromptHandoff(draftId, "thread", "agm-first")
        val thread = Conversation(id = "thread", agent = AgentKind.CODEX, firstPromptHandoff = handoff)
        val pending = AgentRunSnapshot(conversationId = draftId, agent = AgentKind.CODEX,
            phase = AgentRunPhase.WAITING_MODEL)
        val feed = feedForSelection(draftId, firstUserFeed(draftId, listOf(optimistic)), "thread",
            listOf(optimistic), handoff)
        val displayed = focusedChatRunSnapshot(thread, com.agclio.ui.drawer.fixtureRunDirectory(thread.copy(id = draftId) to pending))
        assertEquals(pending.copy(conversationId = "thread"), displayed)
        assertEquals(displayed, chatTailWorkingSnapshot(listOf(optimistic), displayed, true, feed, false, handoff))
        assertEquals(AgentRunSnapshot.IDLE, focusedChatRunSnapshot(thread.copy(id = "other"), com.agclio.ui.drawer.fixtureRunDirectory(thread.copy(id = draftId) to pending)))
        val failed = displayed.copy(phase = AgentRunPhase.FAILED)
        assertEquals(failed, focusedChatRunSnapshot(thread, com.agclio.ui.drawer.fixtureRunDirectory(thread.copy(id = draftId) to pending, thread to failed)))
        assertEquals(null, chatTailWorkingSnapshot(listOf(optimistic), failed, false, feed, false, handoff))
    }
}
