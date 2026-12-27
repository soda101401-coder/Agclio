package ai.antigem.ui.chat

import android.app.Application
import androidx.lifecycle.viewModelScope
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.ui.chat.ChatViewModel.SendOrigin

internal fun ChatViewModel.composerSendFeedbackBackend(origin: SendOrigin): RustAgentChatBackend? =
    when {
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
    deliveryMode: String? = null,
): RustAgentChatBackend? {
    if (txn == null || original == null || offline || mode != ChatViewModel.ChatContextMode.STANDARD ||
        content.trimStart().startsWith("/") || deliveryMode == "followUp") return null
    val current = currentSendOrigin()
    if (!origin.matchesSendOwner(current)) return null
    val conversation = store.currentConversation.value?.takeIf {
        it.id == origin.conversationId && !it.readOnly && !it.isCloud
    } ?: return null
    return composerSendFeedbackBackend(origin)?.also {
        it.stageLocalDelivery(
            conversation,
            txn,
            original,
            _attachments.value.filter { file -> file.id in origin.attachmentIds },
            isSupplement = deliveryMode == "steer",
        )
    }
}


/** Exact native echo proves this original transaction reached its owner. Retire only its staged hold. */
internal fun ChatViewModel.settleEchoedComposerIntent(conv: Conversation, backend: RustAgentChatBackend, transaction: String) {
    viewModelScope.launch(Dispatchers.Main.immediate) {
        val current = store.currentConversation.value ?: return@launch
        if (current.id != conv.id || backendRegistry.rustBackendFor(current) !== backend) return@launch
        val origin = currentSendOrigin()
        val agent = (origin.agent ?: newChatAgent.value).name
        val scope = pendingInputScope(origin, current.id.ifBlank { "new" }, agent)
        val pending = draftStore.echoedPending(transaction, scope) ?: return@launch
        if (pending.attachments.isNotEmpty()) {
            val released = withContext(Dispatchers.IO) {
                runCatching {
                    ai.antigem.data.files.AttachedFiles.releaseOutboxCopies(getApplication<Application>(), "composer-$transaction")
                }.isSuccess
            }
            if (!released) return@launch
        }
        if (draftStore.confirmEchoed(transaction, scope)) {
            finishDirectSubmission(origin.copy(attachmentIds = pending.attachments.map { it.id }.toSet()), current.id, agent)
        }
    }
}
