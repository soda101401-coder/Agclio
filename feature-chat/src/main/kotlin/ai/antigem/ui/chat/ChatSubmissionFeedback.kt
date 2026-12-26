package ai.antigem.ui.chat

import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.ui.chat.ChatViewModel.SendOrigin

internal fun ChatViewModel.composerSendFeedbackBackend(origin: SendOrigin): RustAgentChatBackend =
    when {
        origin.paseo -> backendRegistry.rustBackend(ProviderId.PASEO)
        origin.acpProvider != null -> backendRegistry.rustBackend(ProviderId.ACP)
        else -> backendRegistry.backendOf(origin.agent)
    }

internal fun ChatViewModel.stageComposerSendFeedback(
    origin: SendOrigin,
    txn: String?,
    original: String?,
    content: String,
    offline: Boolean,
    mode: ChatViewModel.ChatContextMode,
): RustAgentChatBackend? {
    if (txn == null || original == null || offline || mode != ChatViewModel.ChatContextMode.STANDARD ||
        content.trimStart().startsWith("/")) return null
    val current = currentSendOrigin()
    if (!origin.snapshot().matchesDestination(current.snapshot()) ||
        origin.pendingAuthFence != current.pendingAuthFence) return null
    val conversation = store.currentConversation.value?.takeIf {
        it.id == origin.conversationId && !it.readOnly && !it.isCloud
    } ?: return null
    return composerSendFeedbackBackend(origin).also {
        it.stageLocalDelivery(conversation, txn, original, _attachments.value.filter { file -> file.id in origin.attachmentIds })
    }
}
