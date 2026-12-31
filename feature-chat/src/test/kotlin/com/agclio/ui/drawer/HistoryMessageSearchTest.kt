package com.agclio.ui.drawer

import com.agclio.data.history.UnifiedConversationStore
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.SessionMessage
import com.agclio.data.session.HistoryWindow
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.MessageRole
import com.agclio.ui.chat.ChatFeedItem
import com.agclio.ui.chat.historyMessageFeedIndex
import com.agclio.ui.chat.historyMessageNeedsRestore
import com.agclio.ui.chat.historyMessageSelectionAbandoned
import com.agclio.ui.chat.HistoryMessageTarget
import com.agclio.ui.components.MarkdownBlock
import org.junit.Assert.*
import org.junit.Test

class HistoryMessageSearchTest {
    private val owner = HistoryDrawerOwner("work", emptyMap())
    private val scope = "shared-local:http://localhost:4321:work"
    private val codex = Conversation(id = "same", agent = AgentKind.CODEX)
    private val claude = Conversation(id = "same", agent = AgentKind.CLAUDE)

    @Test fun visibleDirectoryIsProviderAndProfileScopedWithoutASecondHistory() {
        val inputs = listOf(codex, claude, codex.copy(hideFromConversationList = true),
            Conversation(id = "cloud", cloudProjectId = "c"),
            Conversation(id = "hidden", hideFromConversationList = true))
        assertEquals(listOf(SessionKey("work", ProviderId.CODEX, "same"),
            SessionKey("work", ProviderId.CLAUDE, "same")), historyMessageCandidates(scope, owner, inputs))
        assertTrue(historyMessageCandidates(scope, owner.copy(profile = "other"), inputs).isEmpty())
        assertTrue(historyMessageCandidates("remote:http://example.test", owner, inputs).isEmpty())
        val dsh = Conversation(id = "same", agent = AgentKind.DSH)
        assertTrue(historyMessageCandidates(scope, owner.copy(hostScopes = mapOf(ProviderId.DSH to "dsh-direct:https://different.test")), listOf(dsh)).isEmpty())
        assertEquals(listOf(SessionKey("work", ProviderId.DSH, "same")),
            historyMessageCandidates(scope, owner.copy(hostScopes = mapOf(ProviderId.DSH to scope)), listOf(dsh)))
    }

    @Test fun resultsRetainRealOwnedIdsAndIncompleteReadsNeverPretendComplete() {
        val keys = historyMessageCandidates(scope, owner, listOf(codex, claude))
        val found = UnifiedConversationStore.MessageSearchResult(keys[0], true, false,
            UnifiedConversationStore.MessageSearchHit("native-old-message", "旧正文"))
        val unavailable = UnifiedConversationStore.MessageSearchResult(keys[1], false, false)
        val state = HistoryMessageSearchState(scope, 3, 2, listOf(found, unavailable))
        assertEquals("native-old-message", state.hit("work", codex)?.messageId)
        assertNull(state.hit("work", claude))
        assertNull(state.hit("other", codex))
        assertEquals(2, state.incomplete)
        assertFalse(state.complete)
        assertFalse(HistoryMessageSearchState(scope, 2, 2, listOf(found)).complete)
        assertTrue(HistoryMessageSearchState(scope, 1, 1, listOf(found)).complete)
    }

    @Test fun truncatedPrivateMetadataIsNeverAResult() {
        assertEquals("普通消息", historySearchPublicSummary("普通消息"))
        assertNull(historySearchPublicSummary("<!-- thought --> private"))
        assertNull(historySearchPublicSummary("<antigem-expansion command=\"\"> private"))
        assertNull(historySearchPublicSummary("```agclio-memory\nprivate"))
    }

    @Test fun returningToOriginOrChangingAccountCancelsThePendingAnchor() {
        val key = SessionKey("work", ProviderId.CODEX, "same")
        val origin = key.copy(conversationId = "previous")
        val target = HistoryMessageTarget(key, "old", scope, origin)
        assertFalse(historyMessageSelectionAbandoned(target, origin, scope, scope, true, false))
        assertFalse(historyMessageSelectionAbandoned(target, key, scope, scope, true, true))
        assertTrue(historyMessageSelectionAbandoned(target, origin, scope, scope, true, true))
        assertTrue(historyMessageSelectionAbandoned(target, key, "dsh-direct:foreign", scope, true, false))
        assertTrue(historyMessageSelectionAbandoned(target, key, scope, scope.replace("work", "other"), true, true))
        assertTrue(historyMessageSelectionAbandoned(target, key, scope, scope, false, true))
    }

    @Test fun explicitOmittedSearchAnchorHydratesOnceInsteadOfClampingToTail() {
        val key = SessionKey("work", ProviderId.CODEX, "same")
        val target = HistoryMessageTarget(key, "old", scope, null)
        val tail = SessionSnapshot(
            key = key, bridgeEpoch = 1, revision = 7,
            messages = listOf(SessionMessage("recent", "assistant", "current window")),
            historyWindow = HistoryWindow(80, "recent"),
        )
        assertTrue(historyMessageNeedsRestore(target, tail, key, scope, false, false))
        assertFalse(historyMessageNeedsRestore(target, tail, key, scope, false, true))
        assertFalse(historyMessageNeedsRestore(target, tail, key, scope, true, false))
        assertFalse(historyMessageNeedsRestore(target, tail, key.copy(provider = ProviderId.CLAUDE), scope, false, false))
        assertFalse(historyMessageNeedsRestore(target, tail, key, "dsh-direct:foreign", false, false))
        assertFalse(historyMessageNeedsRestore(target, tail.copy(key = key.copy(profile = "other")), key, scope, false, false))
        assertFalse(historyMessageNeedsRestore(target, tail.copy(historyWindow = null), key, scope, false, false))
        assertFalse(historyMessageNeedsRestore(target.copy(messageId = "recent"), tail, key, scope, false, false))
        val hydrated = tail.copy(
            messages = listOf(SessionMessage("old", "user", "older match")) + tail.messages,
            historyWindow = null,
        )
        assertFalse(historyMessageNeedsRestore(target, hydrated, key, scope, false, true))
        val visible = listOf(
            ChatFeedItem.User(ChatMessage(id = "old", conversationId = key.conversationId, role = MessageRole.USER, content = "older match")),
            ChatFeedItem.AssistantBlock("recent", 0, MarkdownBlock.Paragraph("current window"), true, true),
        )
        assertEquals(0, historyMessageFeedIndex(visible, target.messageId))
    }

    @Test fun locationTargetsActualVisibleRowNotReasoningOrSimilarIds() {
        val feed = listOf(
            ChatFeedItem.User(ChatMessage(id = "other", conversationId = "same", role = MessageRole.USER, content = "previous")),
            ChatFeedItem.AssistantThinking("reply-id", "hidden", null, false),
            ChatFeedItem.AssistantBlock("reply-id", 0, MarkdownBlock.AgentThought("thought"), true, false),
            ChatFeedItem.AssistantBlock("reply-id", 1, MarkdownBlock.Paragraph("匹配正文"), false, true),
            ChatFeedItem.AssistantBlock("reply-id-other", 2, MarkdownBlock.Paragraph("other"), true, true),
        )
        assertEquals(3, historyMessageFeedIndex(feed, "reply-id"))
        assertEquals(0, historyMessageFeedIndex(feed, "other"))
        assertEquals(-1, historyMessageFeedIndex(feed, "reply"))
        assertEquals(-1, historyMessageFeedIndex(feed.take(3), "reply-id"))
    }
}
