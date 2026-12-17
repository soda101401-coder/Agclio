package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatHistoryPresentationTest {
    @Test fun codexHistoryNeverShowsSkeletonOrNewChatWelcomeWhileMessagesCatchUp() {
        val thread = Conversation(id = "c038e2bb-9749-462d-909e-8c2a02090172", agent = AgentKind.CODEX)
        for (listed in listOf(false, true)) {
            for (loading in listOf(false, true)) {
                assertEquals(ChatHistoryPlaceholder.QUIET, chatHistoryPlaceholder(thread, listed, loading, false, false))
                assertEquals(ChatHistoryPlaceholder.QUIET, chatHistoryPlaceholder(thread, listed, loading, true, false))
            }
        }
    }

    @Test fun codexNewDraftAndRealBlockingFeedbackKeepTheirExistingPresentation() {
        val draft = Conversation(id = "codex-new-4b584d5a-d022-4a91-a48a-21018afc6862", agent = AgentKind.CODEX)
        assertEquals(ChatHistoryPlaceholder.DEFAULT, chatHistoryPlaceholder(draft, false, false, false, false))
        assertEquals(ChatHistoryPlaceholder.QUIET, chatHistoryPlaceholder(draft, true, false, true, false))
        assertEquals(ChatHistoryPlaceholder.DEFAULT,
            chatHistoryPlaceholder(draft.copy(id = "thread"), true, true, false, true))
    }

    @Test fun localAcpHistoryWaitsForItsRenderingWithoutWelcomeOrSkeleton() {
        val thread = Conversation(id = "local-acp", agent = AgentKind.CODEX, acpProvider = "custom")
        for (loading in listOf(false, true)) {
            for (hasUserMessages in listOf(false, true)) {
                assertEquals(ChatHistoryPlaceholder.QUIET,
                    chatHistoryPlaceholder(thread, true, loading, hasUserMessages, false,
                        hasLocalAcpHistoryMessages = true))
            }
        }
        assertEquals(ChatHistoryPlaceholder.DEFAULT,
            chatHistoryPlaceholder(thread, true, true, true, true, hasLocalAcpHistoryMessages = true))
    }

    @Test fun otherProvidersAndAcpWithoutLocalHistoryKeepTheirExistingPlaceholder() {
        val agy = Conversation(id = "thread", agent = AgentKind.AGY)
        val externalAcp = agy.copy(agent = AgentKind.CODEX, acpProvider = "custom")
        for (conversation in listOf(agy, externalAcp)) {
            assertEquals(ChatHistoryPlaceholder.SKELETON, chatHistoryPlaceholder(conversation, true, true, false, false))
            assertEquals(ChatHistoryPlaceholder.SKELETON, chatHistoryPlaceholder(conversation, true, false, true, false))
            assertEquals(ChatHistoryPlaceholder.DEFAULT, chatHistoryPlaceholder(conversation, true, false, false, false))
            assertEquals(ChatHistoryPlaceholder.DEFAULT, chatHistoryPlaceholder(conversation, true, true, false, true))
        }
    }
}
