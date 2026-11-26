package ai.antigem.data.agent

import ai.antigem.data.remote.SystemConnectionState
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val EmptyRunStates: StateFlow<Map<String, AgentRunSnapshot>> =
    MutableStateFlow<Map<String, AgentRunSnapshot>>(emptyMap()).asStateFlow()

/**
 * Minimal read-only runtime observation contract consumed by background observers
 * ([ChatCompletionMonitor], [ai.antigem.data.memory.MemorySync]) so `data.agent` and `data.memory`
 * never depend on `ui.chat.ChatViewModel`.
 */
interface AgentRuntimeObservation {
    val allConversations: StateFlow<List<Conversation>>
    val currentConversation: StateFlow<Conversation?>
    val messages: StateFlow<List<ChatMessage>>
    val systemConnectionState: StateFlow<SystemConnectionState>
    /** Unified real-time run snapshots keyed by conversationId for monitor & Live Updates. */
    val activeRunStates: StateFlow<Map<String, AgentRunSnapshot>> get() = EmptyRunStates
    suspend fun loadClaudeMessages(conversationId: String): List<ChatMessage>
    suspend fun loadOpenCodeMessages(conversationId: String): List<ChatMessage>
    suspend fun loadCodexMessages(conversationId: String): List<ChatMessage>
}
