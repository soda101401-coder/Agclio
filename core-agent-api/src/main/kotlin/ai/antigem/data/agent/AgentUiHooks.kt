package ai.antigem.data.agent

import ai.antigem.domain.model.ChatMessage

/**
 * Optional UI presentation callbacks injected by the UI layer into Agent backends so
 * `data.agent.*` never imports `ui.*` caches, views, or toast helpers directly.
 */
interface AgentUiHooks {
    fun onChatFocusChanged(conversationId: String) {}
    fun onPrewarmMessages(messages: List<ChatMessage>) {}
    fun onErrorMessage(message: String) {}

    companion object {
        val NoOp: AgentUiHooks = object : AgentUiHooks {}
    }
}
