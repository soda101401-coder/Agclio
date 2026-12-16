package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpOpeningSession
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.QueuedMessageDelivery
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal data class PendingAcpFirstSend(
    val conversationId: String,
    val message: QueuedMessage,
    val attachmentIds: Set<String>,
    val send: AcpFirstSend,
    val completed: CompletableDeferred<Unit>,
    var waiter: Job? = null,
)

internal fun ChatViewModel.cancelPendingAcpFirstSend(conversationId: String? = null, id: String? = null) {
    val current = pendingAcpFirstSend.value ?: return
    if ((conversationId == null || conversationId == current.conversationId) &&
        (id == null || id == current.message.id) && current.send.cancel()) {
        pendingAcpFirstSend.value = null
        current.completed.complete(Unit)
        current.waiter?.cancel()
    }
}

internal fun ChatViewModel.deferFirstAcpSend(
    opening: AcpOpeningSession,
    content: String,
    origin: ChatViewModel.SendOrigin,
    onUndelivered: ((String, String) -> Unit)?,
    onOutcome: ((SendMessageResult) -> Unit)?,
): SendMessageResult {
    val id = origin.conversationId ?: return SendMessageResult.REJECTED
    if (pendingAcpFirstSend.value != null || (content.isBlank() && origin.attachmentIds.isEmpty())) {
        return SendMessageResult.REJECTED
    }
    val focus = attachmentFocus()
    val stagedContexts = _pendingThreadContexts.value
    val app = getApplication<android.app.Application>()
    val selectedRuntime = ai.antigem.data.local.RuntimeEnvironments.current(app).identity
    val send = AcpFirstSend {
        attachmentFocus() == focus && checkSendOrigin(origin) == null &&
            !_isUploadingAttachment.value && origin.attachmentIds.none { uploadJobs[it]?.isActive == true } &&
            _pendingThreadContexts.value == stagedContexts &&
            ai.antigem.data.local.RuntimeEnvironments.current(app).identity == selectedRuntime
    }
    val message = QueuedMessage(
        id = UUID.randomUUID().toString(), text = content,
        attachmentCount = origin.attachmentIds.size, canSendNow = false,
        isPending = true, delivery = QueuedMessageDelivery.WAITING,
    )
    val pending = PendingAcpFirstSend(id, message, origin.attachmentIds, send, CompletableDeferred())
    pendingAcpFirstSend.value = pending
    fun finish(result: SendMessageResult) {
        if (pendingAcpFirstSend.value?.message?.id != message.id) return
        pendingAcpFirstSend.value = null
        pending.completed.complete(Unit)
        if (result != SendMessageResult.SUBMITTED) {
            // Reuse normal draft recovery if the user has edited while waiting.
            if (onUndelivered != null) onUndelivered(id, content) else restoreFailedDraft(id, content, null)
            if (store.currentConversation.value?.id == id) {
                agentUiHooks.onErrorMessage(app.getString(R.string.chat_send_acp_wait_draft))
            }
        }
        onOutcome?.invoke(result)
    }
    pending.waiter = viewModelScope.launch {
        val finished = withTimeoutOrNull(30_000) {
            val ready = opening.awaitPrompt(
                beginWire = {
                    if (pendingAcpFirstSend.value?.message?.id == message.id && send.beginWire()) {
                        pendingAcpFirstSend.value = pending.copy(message = message.copy(
                            canDelete = false, delivery = QueuedMessageDelivery.SUBMITTING))
                        true
                    } else false
                },
            )
            if (pendingAcpFirstSend.value?.message?.id == message.id) {
                if (ready == null || attachmentFocus() != focus || checkSendOrigin(origin) != null ||
                    sendNow(content, origin = origin, firstAcpPrompt = ready,
                        onDeferredOutcome = { result ->
                            if (result != SendMessageResult.SUBMITTED || send.confirmWire()) finish(result)
                        }) != SendMessageResult.QUEUED_FOR_CONNECTION) {
                    finish(SendMessageResult.REJECTED)
                }
            }
            pending.completed.await()
            true
        }
        // Do not cancel a wire write once it starts; only an actual write
        // receipt (or its failure) can then retire the pending item.
        if (finished == null && send.cancel()) finish(SendMessageResult.REJECTED)
    }
    return SendMessageResult.QUEUED_FOR_CONNECTION
}
