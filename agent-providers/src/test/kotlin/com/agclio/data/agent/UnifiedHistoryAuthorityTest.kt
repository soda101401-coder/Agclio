package com.agclio.data.agent

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.data.remote.SystemConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

class UnifiedHistoryAuthorityTest {
    private val legacy = Conversation(id = "same", agent = AgentKind.AGY, acpProvider = "legacy")

    @Test fun automaticMirrorRequiresPositiveLegacyEvidenceAndRustOwnershipWins() {
        assertTrue(legacyHistorySourceMatches(legacy, legacy, rustOwned = false))
        assertFalse(legacyHistorySourceMatches(legacy, legacy, rustOwned = true))
        assertFalse(legacyHistorySourceMatches(legacy, null, rustOwned = false))
        assertFalse(legacyHistorySourceMatches(legacy, legacy.copy(acpProvider = "different"), rustOwned = false))
        assertFalse(legacyHistorySourceMatches(legacy, legacy.copy(cloudProjectId = "other"), rustOwned = false))
        assertFalse(legacyHistorySourceMatches(legacy, legacy.copy(id = "other"), rustOwned = false))
    }

    @Test fun onlyAProvenLegacyReadProducesImportableMessages() = runBlocking {
        val row = Conversation(id = "cold", agent = AgentKind.OPENCODE)
        val msg = ChatMessage(conversationId = row.id, role = MessageRole.USER, content = "history")
        var legacyOwner = false
        var reads = 0
        val source = object : AgentRuntimeObservation {
            override val allConversations = MutableStateFlow(listOf(row))
            override val currentConversation = MutableStateFlow<Conversation?>(null)
            override val messages = MutableStateFlow(emptyList<ChatMessage>())
            override val systemConnectionState = MutableStateFlow<SystemConnectionState>(SystemConnectionState.Offline)
            override fun ownsLegacyConversationHistory(conversation: Conversation) = legacyOwner
            override suspend fun loadClaudeMessages(conversationId: String) = emptyList<ChatMessage>()
            override suspend fun loadCodexMessages(conversationId: String) = emptyList<ChatMessage>()
            override suspend fun loadOpenCodeMessages(conversationId: String): List<ChatMessage> {
                reads++
                return listOf(msg)
            }
        }
        assertTrue(source.readUnmirroredHistoryForHandoff(row).isEmpty())
        assertEquals(1, reads) // Rust read is still performed.
        legacyOwner = true
        assertEquals(listOf(msg), source.readUnmirroredHistoryForHandoff(row))
        assertEquals(2, reads)
    }

    @Test fun nativeReadWithRustHandoffDoesNotInvokeLegacyWrite() = runBlocking {
        var queried = 0
        assertFalse(historyImportStillNeeded({ true }) { queried++; false })
        assertTrue(historyImportStillNeeded({ true }) { queried++; true })
        assertTrue(queried == 2)
    }

    @Test fun ownerChangeDuringRustHandoffPreventsLegacyWrite() = runBlocking {
        var sameOwner = true
        assertFalse(historyImportStillNeeded({ sameOwner }) { sameOwner = false; true })
        assertFalse(historyImportStillNeeded({ false }) { error("stale owner must not query") })
    }

    @Test fun delayedCompletionOrHandoffCannotWriteIntoDifferentHistoryScope() {
        val original = "shared-local:http://bridge:profile-a"
        assertTrue(historyMirrorAdmission(original, original, false, true, "same"))
        assertFalse(historyMirrorAdmission(original, original, false, false, "same"))
        assertFalse(historyMirrorAdmission(original, "shared-local:http://bridge:profile-b", false, true, "same"))
        assertFalse(historyMirrorAdmission(original, "shared-local:http://new-bridge:profile-a", false, true, "same"))
        assertFalse(historyMirrorAdmission(original, original, true, true, "same"))
        assertFalse(historyMirrorAdmission(original, original, false, true, ""))
    }
}
