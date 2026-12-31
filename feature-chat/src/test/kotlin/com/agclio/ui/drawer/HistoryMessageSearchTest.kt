package com.agclio.ui.drawer

import com.agclio.data.history.UnifiedConversationStore
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.MessageRole
import com.agclio.ui.chat.ChatFeedItem
import com.agclio.ui.chat.historyMessageFeedIndex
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
