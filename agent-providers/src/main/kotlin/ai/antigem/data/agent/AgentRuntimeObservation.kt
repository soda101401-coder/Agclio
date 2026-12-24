package ai.antigem.data.agent

import ai.antigem.data.remote.SystemConnectionState
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val EmptyRunStates: StateFlow<Map<String, AgentRunSnapshot>> =
    MutableStateFlow<Map<String, AgentRunSnapshot>>(emptyMap()).asStateFlow()
private val EmptyDisplayName: StateFlow<String> = MutableStateFlow("").asStateFlow()
private val NotStreaming: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

/**
 * Minimal read-only runtime observation contract consumed by background observers
 * ([ChatCompletionMonitor]) so `data.agent` never depends on `ui.chat.ChatViewModel`.
 */
interface AgentRuntimeObservation {
    val allConversations: StateFlow<List<Conversation>>
    val currentConversation: StateFlow<Conversation?>
    val messages: StateFlow<List<ChatMessage>>
    val systemConnectionState: StateFlow<SystemConnectionState>
    /** Unified real-time run snapshots keyed by conversationId for monitor & Live Updates. */
    val activeRunStates: StateFlow<Map<String, AgentRunSnapshot>> get() = EmptyRunStates
    /** Human-readable model or provider name currently shown in the foreground chat screen. */
    val currentModelDisplayName: StateFlow<String> get() = EmptyDisplayName
    /** Whether the foreground chat screen is currently streaming a turn. */
    val isCurrentChatStreaming: StateFlow<Boolean> get() = NotStreaming
    /** Only an observed execution path outside Rust SessionRuntime may write the legacy history mirror. */
    fun ownsLegacyConversationHistory(conversation: Conversation): Boolean = false

    suspend fun loadClaudeMessages(conversationId: String): List<ChatMessage>
    suspend fun loadOpenCodeMessages(conversationId: String): List<ChatMessage>
    suspend fun loadCodexMessages(conversationId: String): List<ChatMessage>
    suspend fun loadMemoryMessages(conversation: Conversation): List<ChatMessage> = when (conversation.agent) {
        AgentKind.CLAUDE -> loadClaudeMessages(conversation.id)
        AgentKind.OPENCODE -> loadOpenCodeMessages(conversation.id)
        AgentKind.CODEX -> loadCodexMessages(conversation.id)
        else -> emptyList()
    }
    /** Stops an actively running conversation from a live-update notification action. */
    fun stopConversationFromNotification(conversationId: String) = Unit
    /** Approves (once) or rejects the pending tool approval of a conversation from a live-update notification action. */
    fun respondApprovalFromNotification(conversationId: String, approve: Boolean) = Unit
}

/** A positive legacy source must match the precise conversation identity; Rust ownership wins. */
fun legacyHistorySourceMatches(conversation: Conversation, legacy: Conversation?, rustOwned: Boolean): Boolean =
    !rustOwned && conversation.id.isNotBlank() && legacy != null &&
        legacy.id == conversation.id && legacy.agent == conversation.agent &&
        legacy.acpProvider == conversation.acpProvider && legacy.paseo == conversation.paseo &&
        legacy.cloudProjectId == conversation.cloudProjectId
