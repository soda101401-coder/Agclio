package ai.antigem.data.agent.opencode

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageDeliveryFeedback
import ai.antigem.domain.model.QueuedMessageDelivery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

internal class OpenCodePromptHttpError(val status: Int, message: String) : IllegalStateException(message)

/** Only decisive request rejection is retryable. Transport loss can happen after native admission. */
internal fun isDecisiveOpenCodePromptRejection(error: Throwable): Boolean = when (error) {
    is OpenCodePromptHttpError -> error.status in setOf(400, 401, 403, 404, 405, 413, 415, 422)
    is OpenCodeUnavailableException -> error.disabled || error.outdated
    else -> false
}

internal data class OpenCodeRetryPrompt(
    val message: ChatMessage,
    val workspaceUri: String?,
    val body: JsonObject,
    val location: OpenCodeBridgeClient.McpLocation?,
    val onAccepted: (String) -> Unit,
)

/** Local, in-memory retry records. Request bodies and endpoints are never sent to the UI or persisted. */
internal class OpenCodePromptRetries {
    private val records = linkedMapOf<Pair<String, String>, OpenCodeRetryPrompt>()
    private val visible = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages = visible.asStateFlow()

    fun remember(prompt: OpenCodeRetryPrompt) {
        val message = prompt.message
        val key = message.conversationId to message.id
        records[key] = prompt
        publish()
    }

    fun get(conversationId: String, messageId: String) = records[conversationId to messageId]

    fun remove(conversationId: String, messageId: String) {
        if (records.remove(conversationId to messageId) != null) publish()
    }

    fun removeConversation(conversationId: String) {
        if (records.keys.removeAll { it.first == conversationId }) publish()
    }

    private fun publish() {
        visible.value = records.values.map { prompt ->
            prompt.message.copy(
                attachments = prompt.message.attachments.map {
                    if (it.path.isBlank()) it else it.copy(base64 = null)
                },
                deliveryFeedback = MessageDeliveryFeedback.NotSent(canRetry = true),
            )
        }
    }
}

internal fun OpenCodeChatBackend.discardRejectedOpenCodePrompt(conversationId: String, messageId: String) {
    if (attachedId != conversationId) return
    if (transcript.discardRejectedPrompt(messageId)) {
        running.remove(conversationId)
        conversationCatalog.publish()
    }
    emitNow()
}

internal suspend fun OpenCodeChatBackend.postOpenCodePrompt(
    prompt: OpenCodeRetryPrompt,
    busy: Boolean,
    onNotSent: ((String) -> Unit)? = null,
) {
    val id = prompt.message.conversationId
    val msgId = prompt.message.id
    val result = client.post("/session/$id/prompt", prompt.body, prompt.location)
    val error = result.exceptionOrNull()
    if (error == null) {
        if (busy) {
            if (attachedId == id) scheduleInboxRefresh(id, prompt.location)
            removePendingQueued(id, msgId)
        } else prompt.onAccepted(id)
        return
    }
    val echoed = hasOpenCodePromptEcho(id, msgId)
    if (isDecisiveOpenCodePromptRejection(error) && !echoed) {
        if (prompt.location?.isNativeConnected == true) promptRetries.remember(prompt)
        else {
            onNotSent?.invoke(id)
            if (!busy) {
                fail(id, msgId, application.getString(R.string.chat_message_not_sent), error)
                return
            }
            _toasts.tryEmit(application.getString(R.string.chat_message_not_sent))
        }
        if (busy) removePendingQueued(id, msgId)
        else discardRejectedOpenCodePrompt(id, msgId)
        return
    }
    if (echoed) {
        if (busy) removePendingQueued(id, msgId)
        else prompt.onAccepted(id)
        return
    }
    // A timeout, EOF or bridge error does not authorize resending this message.
    if (busy) {
        val current = _pendingQueued.value
        if (current?.first == id) {
            _pendingQueued.value = id to current.second.map {
                if (it.id == msgId) it.copy(isPending = false, delivery = QueuedMessageDelivery.SYNC_PENDING) else it
            }
            publishQueuedMessages()
        }
        if (attachedId == id) scheduleInboxRefresh(id, prompt.location)
    }
    val unconfirmed = application.getString(R.string.open_code_prompt_delivery_unknown)
    if (attachedId == id) {
        transcript.setNotice(unconfirmed)
        emitNow()
    }
    _toasts.tryEmit(unconfirmed)
}

private fun OpenCodeChatBackend.hasOpenCodePromptEcho(conversationId: String, messageId: String): Boolean =
    (attachedId == conversationId && (transcript.inboxTracker.isDelivered(messageId) ||
        transcript.userMessage(messageId)?.let { !it.local } == true)) ||
        _nativeInbox.value.let { it.sessionId == conversationId && it.items.any { entry -> entry.id == messageId } }

internal fun OpenCodeChatBackend.clearPromptRejectionsWithNativeEcho(conversationId: String) {
    for (message in rejectedPromptMessages.value) {
        if (message.conversationId == conversationId && hasOpenCodePromptEcho(conversationId, message.id)) {
            promptRetries.remove(conversationId, message.id)
        }
    }
}

internal fun OpenCodeChatBackend.retryRejectedPromptImpl(conversationId: String, messageId: String) {
    backendScope.launch(worker) {
        val prompt = promptRetries.get(conversationId, messageId) ?: return@launch
        val scope = prompt.location?.takeIf { it.isNativeConnected } ?: return@launch
        fun ownsDestination() = store.currentConversation.value?.let {
            it.id == conversationId && it.agent == AgentKind.OPENCODE && it.acpProvider == null &&
                !it.readOnly && it.workspaceUri == prompt.workspaceUri && attachedId == conversationId &&
                !AuthPreferences.isRemoteEndpoint() && client.sessionRuntimeId(conversationId) == scope.runtimeId
        } == true
        if (!ownsDestination()) return@launch
        try {
            client.verifyLocation(scope)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            _toasts.tryEmit(application.getString(R.string.open_code_prompt_retry_location_changed))
            return@launch
        }
        if (!ownsDestination() || promptRetries.get(conversationId, messageId) !== prompt) return@launch
        if (hasOpenCodePromptEcho(conversationId, messageId)) {
            promptRetries.remove(conversationId, messageId)
            return@launch
        }
        val message = prompt.message
        val busy = transcript.isTurnActive
        if (busy) addPendingQueued(conversationId, messageId, message.content, message.attachments.size)
        else {
            val inline = message.attachments.filter { !it.base64.isNullOrBlank() }
            transcript.addLocalPrompt(message.id, message.content,
                message.attachments.filter { !it.reference && it !in inline }.map { it.name }, inline)
            turnStartedAt = System.nanoTime()
            lastActivityAt = System.currentTimeMillis()
            running.add(conversationId)
            conversationCatalog.publish()
            startWatchdog()
            emitNow()
        }
        // Consume before any suspend: rapid taps cannot submit two requests.
        promptRetries.remove(conversationId, messageId)
        postOpenCodePrompt(prompt, busy)
    }
}
