package ai.antigem.data.agent

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object EmptyAgentTelemetry {
    val runState: StateFlow<AgentRunSnapshot> = MutableStateFlow(AgentRunSnapshot.IDLE).asStateFlow()
    val contextState: StateFlow<ContextWindowState> = MutableStateFlow(ContextWindowState.EMPTY).asStateFlow()
    val sessionUsage: StateFlow<SessionUsageSummary> = MutableStateFlow(SessionUsageSummary.EMPTY).asStateFlow()
}

/** Chat lifecycle every agent backend (Antigravity, Claude Code, Codex, OpenCode) implements. */
interface AgentChatBackend {
    val kind: AgentKind
    val conversations: StateFlow<List<Conversation>>
    val currentConversation: StateFlow<Conversation?>
    val messages: StateFlow<List<ChatMessage>>
    val isStreaming: StateFlow<Boolean>
    val isLoadingConversation: StateFlow<Boolean>
    val conversationError: StateFlow<String?>
    val availableModels: StateFlow<List<AiModel>>
    val selectedModelId: StateFlow<String>
    val isRefreshingModels: StateFlow<Boolean>
    fun selectModel(modelId: String)

    /** Unified real-time execution snapshot for the currently attached conversation. */
    val runState: StateFlow<AgentRunSnapshot> get() = EmptyAgentTelemetry.runState

    /** Current context window occupancy & compaction state for the active conversation. */
    val contextState: StateFlow<ContextWindowState> get() = EmptyAgentTelemetry.contextState

    /** Cumulative session-level token/cost/request telemetry for the active conversation. */
    val sessionUsage: StateFlow<SessionUsageSummary> get() = EmptyAgentTelemetry.sessionUsage

    fun startNewChat()
    fun selectConversation(id: String)
    fun sendMessage(content: String) { sendMessageWithReceipt(content) {} }
    /** True means local submission was retained; false leaves the input untouched.
     * onAccepted means native acceptance. onNotSent means a definitive asynchronous
     * rejection before prompt delivery, never an ambiguous transport result. */
    fun sendMessageWithReceipt(content: String, onNotSent: (String) -> Unit = {}, onAccepted: (String) -> Unit): Boolean
    fun stopStreaming()

    /** The selected Stop target may not be the focused chat. Focus-only backends must not retarget it. */
    fun stopStreaming(conversation: Conversation) {
        if (currentConversation.value?.let {
                it.id == conversation.id && it.agent == kind && it.acpProvider == null &&
                    !it.paseo && it.cloudProjectId == conversation.cloudProjectId
            } == true) stopStreaming()
    }
    fun detach()
    fun deleteConversation(id: String)
    fun forkConversation(id: String)
    fun renameConversation(id: String, title: String)
    fun setArchived(id: String, archived: Boolean)
    fun retryConnections()
    fun onAppForegrounded()

    /**
     * The id a project checkpoint of this user [message] was saved under (see ProjectCheckpoints.beforeTurn), or null
     * when the message has none.
     */
    fun checkpointKey(message: ChatMessage): String? = message.checkpointKey
}
