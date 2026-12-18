package ai.antigem.data.agent.paseo

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlScope
import okhttp3.WebSocket

private data class PaseoControlOwner(val provider: String, val server: String, val socket: WebSocket)
private data class PaseoDraftControlOwner(val provider: String, val server: String?, val socket: WebSocket?)

internal fun PaseoChatBackend.paseoControlBinding(
    conversationId: String?, modelId: String, scope: AgentControlScope,
): AgentControlBinding? {
    val conversation = store.currentConversation.value?.takeIf { it.paseo && it.id == conversationId } ?: return null
    val draft = conversation.id.startsWith("paseo-draft:")
    val model = if (draft) conversation.modelId.orEmpty() else sessionControls.value[conversation.id]?.model.orEmpty()
    if (model != modelId) return null
    val provider = conversation.paseoProvider ?: return null
    val socket = client.captureConnectedSocket()
    val owner: Any = if (draft) PaseoDraftControlOwner(provider, client.serverId, socket)
    else PaseoControlOwner(provider, client.serverId ?: return null, socket ?: return null)
    return AgentControlBinding(owner, scope, conversation.id, conversation.sessionId.takeUnless { draft },
        conversation.workspaceUri, model)
}

internal fun PaseoChatBackend.selectBoundPaseoControl(request: AgentControlRequest) {
    val binding = request.binding
    if (paseoControlBinding(binding.conversationId, binding.modelId, binding.scope) == binding) {
        selectChatOptionImpl(binding.conversationId, binding.modelId, request.optionId, request.choiceId)
    }
}
