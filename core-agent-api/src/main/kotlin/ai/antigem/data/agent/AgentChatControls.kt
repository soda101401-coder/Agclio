package ai.antigem.data.agent

import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment

enum class AgentConnection { DISCONNECTED, CONNECTING, READY }

data class AgentControlChoice(
    val id: String, val label: String,
    val description: String = "", val argumentHint: String = ""
)

data class AgentControl(
    val id: String,
    val label: String,
    val selectedId: String?,
    val choices: List<AgentControlChoice>,
)

data class AgentContextUsage(val used: Long, val limit: Long)

data class AgentApproval(
    val id: String,
    val title: String,
    val preview: String?,
    val choices: List<AgentControlChoice>,
    val denyId: String?,
)

data class AgentQuotaWindow(val label: String, val remaining: Float, val resetIso: String?)
data class AgentQuotaGroup(val label: String, val windows: List<AgentQuotaWindow>)
data class AgentQuotaStatus(val loading: Boolean = false, val error: String? = null, val groups: List<AgentQuotaGroup> = emptyList())

data class AgentChatControls(
    val conversationId: String,
    val connection: AgentConnection = AgentConnection.DISCONNECTED,
    val models: List<AiModel> = emptyList(),
    val modelId: String = "",
    val options: List<AgentControl> = emptyList(),
    val context: AgentContextUsage? = null,
    val commands: List<AgentControlChoice> = emptyList(),
    val approval: AgentApproval? = null,
    val canSteer: Boolean = false,
    val canSend: Boolean = false,
)

/** Chat controls negotiated by a backend for a specific conversation. */
interface AgentChatControlBackend {
    fun controls(conversationId: String): AgentChatControls?
    fun connect(conversationId: String)
    fun sendPrompt(conversationId: String, content: String, attachments: List<ChatAttachment>): Boolean
    fun quotas(conversationId: String): kotlinx.coroutines.flow.Flow<AgentQuotaStatus?> = kotlinx.coroutines.flow.flowOf(null)
    fun refreshQuotas(conversationId: String) = Unit
    fun selectModel(conversationId: String, modelId: String)
    fun selectOption(conversationId: String, optionId: String, choiceId: String)
    fun answerApproval(conversationId: String, requestId: String, choiceId: String?)
}
