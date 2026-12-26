package ai.antigem.data.agent

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation

/**
 * Single provider-agnostic dispatch point for message-level actions (queue promotion/deletion,
 * turn retry/regenerate, and rewind-to-edit) across all native CLIs, Paseo, and ACP.
 */
class AgentMessageActionsRouter(
    private val nativeBackends: Map<AgentKind, AgentMessageActionsBackend>,
    private val paseoBackend: AgentMessageActionsBackend,
    private val acpBackend: AgentMessageActionsBackend? = null,
) {
    fun resolve(conversation: Conversation): AgentMessageActionsBackend? =
        when (AgentBackendRegistry.classifyOwner(conversation)) {
            AgentBackendRegistry.Owner.NATIVE -> nativeBackends[conversation.agent]
            AgentBackendRegistry.Owner.PASEO -> paseoBackend
            AgentBackendRegistry.Owner.ACP -> acpBackend
        }

    fun sendQueuedNow(conversation: Conversation, queuedMessageId: String) {
        resolve(conversation)?.sendQueuedNow(conversation, queuedMessageId)
    }

    fun deleteQueued(conversation: Conversation, queuedMessageId: String) {
        resolve(conversation)?.deleteQueued(conversation, queuedMessageId)
    }

    fun retryMessage(conversation: Conversation, target: ChatMessage): Boolean =
        resolve(conversation)?.retryMessage(conversation, target) == true

    fun editUserMessage(
        conversation: Conversation,
        target: ChatMessage,
        onOutcome: (MessageEditOutcome) -> Unit,
    ) {
        val backend = resolve(conversation)
        if (backend == null) {
            onOutcome(MessageEditOutcome.Unsupported)
            return
        }
        backend.editUserMessage(conversation, target, onOutcome)
    }
}
