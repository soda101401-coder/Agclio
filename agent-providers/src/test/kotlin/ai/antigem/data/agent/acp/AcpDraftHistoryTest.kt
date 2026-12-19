package ai.antigem.data.agent.acp

import ai.antigem.data.agent.AgentConnection
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.*
import org.junit.Test

class AcpDraftHistoryTest {
    private val provider = AcpProvider("codex", "Codex", listOf("codex-acp"))
    private val newChat = Conversation(agent = AgentKind.CODEX, acpProvider = provider.id, sessionId = "")
    private val draft = AcpChatBackend.Transcript(newChat, provider, awaitingFirstPrompt = true)
    private val user = ChatMessage(conversationId = newChat.id, role = MessageRole.USER, content = "first")

    @Test fun workspaceChangeDoesNotPublishTheDraft() {
        val edited = draft.copy(conversation = newChat.copy(workspaceUri = "/work"))
        assertFalse(edited.hasHistory)
        assertNull(AcpChatBackend.SessionState(edited).historyConversation)
    }

    @Test fun initializedDraftIsReadyToSendBeforeItHasANativeSession() {
        val prepared = AcpChatBackend.SessionState(draft, connected = true)
        val controls = prepared.mapControls(connected = true).controls
        assertEquals(AgentConnection.READY, controls.connection)
        assertTrue(controls.canSend)
        assertEquals("", prepared.transcript.conversation.sessionId)
        assertNull(prepared.historyConversation)
    }

    @Test fun eagerNativeSessionOnDraftIsReadyWithoutCreatingHistory() {
        val eager = draft.copy(conversation = newChat.copy(sessionId = "native"))
        val connected = AcpChatBackend.SessionState(eager, connected = true)
        val controls = connected.mapControls(connected = true).controls
        assertEquals(AgentConnection.READY, controls.connection)
        assertTrue(controls.canSend)
        assertFalse(eager.hasHistory)
        assertNull(connected.historyConversation)
    }

    @Test fun nativeSetupAndOptimisticMessagesAreStillNotHistory() {
        val prepared = draft.copy(conversation = newChat.copy(sessionId = "native"), messages = listOf(user))
        val pending = AcpChatBackend.SessionState(prepared, busy = true, generating = true)
        assertFalse(prepared.hasHistory)
        assertNull(pending.historyConversation)
        assertNull(pending.copy(busy = false, error = "First send failed").historyConversation)
    }

    @Test fun dispatchedFirstPromptPromotesTheSameConversation() {
        val committed = draft.copy(conversation = newChat.copy(sessionId = "native"), messages = listOf(user),
            awaitingFirstPrompt = false)
        assertTrue(committed.hasHistory)
        assertEquals(newChat.id, AcpChatBackend.SessionState(committed, busy = true).historyConversation?.id)
        assertEquals(true, AcpChatBackend.SessionState(committed, busy = true).historyConversation?.isRunning)
    }

    @Test fun nativeImportsAndForksMayNotHaveLocalMessagesYet() {
        val imported = AcpChatBackend.Transcript(newChat.copy(sessionId = "imported"), provider)
        assertTrue(imported.hasHistory)
        assertEquals("imported", AcpChatBackend.SessionState(imported).historyConversation?.sessionId)
    }

    @Test fun legacyContentIsKeptAndOnlyUnboundEmptyDraftsAreHidden() {
        val old = AcpChatBackend.Transcript(newChat, provider)
        assertNull(AcpChatBackend.SessionState(old).historyConversation)
        assertTrue(old.copy(messages = listOf(user)).hasHistory)
    }
}
