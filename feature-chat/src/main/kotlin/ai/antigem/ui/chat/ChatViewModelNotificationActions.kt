package ai.antigem.ui.chat

import ai.antigem.domain.model.MessageRole
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles quick actions dispatched from the live-update / island notification bar
 * (Stop, Allow Once, Reject) uniformly across Native, ACP, and Paseo conversations.
 */
internal fun ChatViewModel.stopConversationFromNotificationImpl(conversationId: String) {
    viewModelScope.launch(Dispatchers.Main) {
        if (dotIsolatedRegistry.contains(conversationId)) return@launch
        val focused = store.currentConversation.value
        if (focused?.id != conversationId && conversations.value.none { it.id == conversationId }) return@launch
        val target = backendRegistry.findConversation(conversationId, focused) ?: return@launch
        if (dotIsolatedRegistry.isIsolated(target)) return@launch
        cancelPendingAcpFirstSend(conversationId = target.id)
        backendRegistry.stopStreaming(target)
    }
}
