package ai.antigem.data.agent

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation

/**
 * Outcome of rewinding/editing a sent user message through an [AgentMessageActionsBackend].
 */
sealed interface MessageEditOutcome {
    /** Rewound in place inside the same conversation; restore [text] into the composer. */
    data class RestoredInPlace(val text: String) : MessageEditOutcome

    /** Provider forked a new conversation [conversationId] with editable [text] (e.g., DSH). */
    data class ForkedToConversation(val conversationId: String, val text: String) : MessageEditOutcome

    /** Provider rejected the edit with a user-facing error message. */
    data class Failed(val message: String) : MessageEditOutcome

    /** Provider does not support editing sent user messages. */
    data object Unsupported : MessageEditOutcome
}

/**
 * Provider-agnostic message-level mutations (queue promotion/cancellation, turn retry/regenerate,
 * and rewind-to-edit) so the chat UI dispatches through one contract instead of per-provider
 * `when (agent)` branches.
 */
interface AgentMessageActionsBackend {
    /** Promote a queued message to send immediately. */
    fun sendQueuedNow(conversation: Conversation, queuedMessageId: String) = Unit

    /** Cancel/delete a queued message. */
    fun deleteQueued(conversation: Conversation, queuedMessageId: String) = Unit

    /**
     * Retry/regenerate an assistant turn.
     *
     * @return `true` if dispatched to the provider, `false` if this provider does not support retry.
     */
    fun retryMessage(conversation: Conversation, target: ChatMessage): Boolean = false

    /**
     * Rewind/edit a sent user message and invoke [onOutcome] with the provider's result.
     */
    fun editUserMessage(
        conversation: Conversation,
        target: ChatMessage,
        onOutcome: (MessageEditOutcome) -> Unit,
    ) {
        onOutcome(MessageEditOutcome.Unsupported)
    }
}
