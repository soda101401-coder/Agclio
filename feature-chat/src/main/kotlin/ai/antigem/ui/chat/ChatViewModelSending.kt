package ai.antigem.ui.chat

import ai.antigem.data.session.ProviderId

import ai.antigem.data.agent.isPaseoDraftId

import ai.antigem.data.agent.isAcpDraftId

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.acp.AcpFirstPrompt
import ai.antigem.data.agent.acp.AcpOpeningSession
import ai.antigem.data.context.DotSessionProfile
import ai.antigem.data.context.DotSessionProfileRegistry
import ai.antigem.data.local.LocalAgentLifecycleSignal
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.promptFacts
import android.app.Application
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.CustomSlashCommands
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.MessageRole
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ai.antigem.ui.chat.ChatViewModel.*

private fun pendingScopeDigest(fields: List<String>): String {
    val material = fields.joinToString("") { "${it.length}:$it" }
    return java.security.MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

internal fun pendingInputScope(origin: SendOrigin, id: String, fallbackAgent: String): String {
    val draft = id.isBlank() || id == "new" || (origin.pendingIsDraft && (origin.conversationId ?: "new") == id)
    return pendingScopeDigest(listOf(origin.hostKey, if (origin.paseo) "paseo" else origin.agent?.name ?: fallbackAgent,
        origin.acpProvider.orEmpty(), if (draft) "draft" else "native", if (draft) origin.pendingDraftWorkspace else id, origin.pendingAuthFence))
}

/** Resolve against the very same owner-checked catalog rendered in the composer. */
private fun ChatViewModel.nativeCommandsForOrigin(origin: SendOrigin): List<ai.antigem.data.remote.SlashCommandItem> {
    if (!origin.snapshot().matchesDestination(currentSendOrigin().snapshot())) return emptyList()
    return focusedSlashCommandsFor(store.currentConversation.value, newChatAgent.value)
}

internal fun ChatViewModel.currentSendOrigin(): SendOrigin {
    val conv = store.currentConversation.value
    val paseo = conv?.paseo == true
    val app = getApplication<Application>()
    val localRuntimeId = if (!paseo && !AuthPreferences.isRemoteEndpoint() && conv?.isCloud != true) {
        val bound = conv?.let {
            when {
                it.acpProvider != null -> null
                it.agent == AgentKind.CODEX -> codexBackend.nativeRuntimeId(it.id)
                it.agent == AgentKind.OPENCODE -> openCodeBackend.nativeRuntimeId(it.id)
                it.agent == AgentKind.CLAUDE -> runCatching {
                    ai.antigem.data.local.RustClaudeRuntime.runtimeIdForSession(app, it.id)
                }.getOrElse { "" } // Ambiguous/unavailable ownership must not become the default.
                it.agent == AgentKind.DSH -> dshBackend.nativeRuntimeId(it.id)
                it.agent == AgentKind.AGY -> agyBackend.nativeRuntimeId(it.id)
                else -> null
            }
        }
        bound ?: RuntimeEnvironments.current(app).id
    } else null
    val hostKey = if (paseo) {
        val cfg = paseoBackend.connectionConfig.value
        "${cfg.mode}:${cfg.endpoint}:${cfg.selection.hostId.orEmpty()}"
    } else {
        val runtimeKey = localRuntimeId ?: "external"
        "${AuthPreferences.currentRemoteMode}:${AuthPreferences.currentHubUrl}:${AuthPreferences.currentBridgeHttpUrl}:$runtimeKey"
    }
    val cloudRoute = if (conv?.isCloud == true && conv.agent == AgentKind.AGY) agyCloudExecutionRoute() else ""
    return SendOrigin(
        conversationId = conv?.id,
        agent = conv?.agent,
        acpProvider = conv?.acpProvider,
        paseo = paseo,
        // An upload/connection started in one profile must never dispatch into the next.
        hostKey = hostKey + ":" + ai.antigem.data.local.AgentPersistentStorage.activeProfile(app) + ":" + cloudRoute,
        localRuntimeId = localRuntimeId,
        workspaceUri = conv?.workspaceUri,
        cloud = conv?.isCloud == true,
        terminalBoundary = terminalBoundary,
        attachmentIds = _attachments.value.map { it.id }.toSet(),
        cloudProjectId = conv?.cloudProjectId,
        draftSessionId = conv?.takeIf { it.id.isBlank() }?.sessionId,
        pendingIsDraft = conv == null || conv.id.isBlank() || backendRegistry.rustBackendFor(conv)?.isDraft(conv.id) == true || isPaseoDraftId(conv.id) || isAcpDraftId(conv.id),
        pendingDraftWorkspace = pendingScopeDigest(listOf(conv?.workspaceUri.orEmpty(), conv?.paseoWorkspaceId.orEmpty(), conv?.paseoProvider.orEmpty(), conv?.cloudProjectId.orEmpty())),
        pendingAuthFence = when {
            paseo && paseoBackend.connectionConfig.value.mode == ai.antigem.data.agent.paseo.PaseoConnectionMode.MANUAL -> paseoBackend.connectionConfig.value.let { cfg -> pendingScopeDigest(listOf(cfg.authMode.name, cfg.password.orEmpty(), cfg.localCredential.orEmpty())) }
            AuthPreferences.isRemoteEndpoint() -> pendingScopeDigest(listOf(AuthPreferences.currentSecurityToken, AuthPreferences.edgeHeader()?.first.orEmpty(), AuthPreferences.edgeHeader()?.second.orEmpty()))
            else -> ""
        },
    )
}

/**
 * `/plu:` plugin skills and custom slash commands are expanded here, for every agent. Attached files go along as a
 * hidden list of their paths at the end (the agent opens them in place). Sends once copies still running are done.
 *
 * Returns an explicit [SendMessageResult] and invokes [onOutcome] with the terminal result (synchronously when no
 * attachment uploads are pending, or asynchronously once uploads finish).
 */

internal fun ChatViewModel.sendMessageImpl(
    content: String,
    paseoTurnBehavior: String? = null,
    deliveryMode: String? = null,
    onUndelivered: ((String, String) -> Unit)? = null,
    onOutcome: ((SendMessageResult) -> Unit)? = null,
    allowAcpConnectionWait: Boolean = false,
    voiceTurn: PhoneCallTurn? = null,
    contextMode: ChatContextMode = ChatContextMode.STANDARD,
    dotSystemContext: String? = null,
    dotDisableTools: Boolean = true,
    pendingSubmissionId: String? = null,
    requestOfflineQueue: Boolean = false,
): SendMessageResult {
    if (nativeTerminalOpen) {
        agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_terminal))
        return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
    }
    val origin = currentSendOrigin()
    if (voiceTurn != null) {
        // A phone call owns an immediate turn. Reject instead of submitting after the call ends.
        if (_isUploadingAttachment.value || origin.attachmentIds.isNotEmpty() ||
            pendingAcpFirstSend.value?.conversationId?.let { it == origin.conversationId } == true) {
            return SendMessageResult.REJECTED
        }
        return sendNow(
            content, paseoTurnBehavior, origin, onUndelivered,
            deliveryMode = deliveryMode,
            voiceTurn = voiceTurn, contextMode = contextMode, dotSystemContext = dotSystemContext, dotDisableTools = dotDisableTools,
        )
    }
    val focus = attachmentFocus()
    val app = getApplication<Application>()
    val runtimeIdentity = origin.localRuntimeId?.let { RuntimeEnvironments.current(app).identity }
    // Capture this particular attempt before suspending for uploads; a replacement
    // or a later reconnect must not receive the already-submitted message.
    val opening: AcpOpeningSession? = null
    val pending = origin.attachmentIds.mapNotNull(uploadJobs::get)
    val acpUploadKey = origin.conversationId?.takeIf { origin.acpProvider != null }
    if (acpUploadKey != null && acpUploadKey in pendingAcpUploads) {
        return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
    }
    if (pending.isEmpty() && !_isUploadingAttachment.value) {
        return submitPreparedMessage(
            content, paseoTurnBehavior, deliveryMode, origin, onUndelivered, onOutcome,
            allowAcpConnectionWait, opening, contextMode, dotSystemContext, dotDisableTools, pendingSubmissionId, requestOfflineQueue,
        )
    }
    if (acpUploadKey != null) pendingAcpUploads.add(acpUploadKey)
    viewModelScope.launch {
        try {
            _isUploadingAttachment.first { !it }
            if (attachmentFocus() == focus) {
                for (job in (pending + origin.attachmentIds.mapNotNull(uploadJobs::get)).distinct()) job.join()
            }
            val now = currentSendOrigin()
            if (attachmentFocus() != focus || nativeTerminalOpen ||
                (runtimeIdentity != null && RuntimeEnvironments.current(app).identity != runtimeIdentity) ||
                !origin.snapshot().matchesDestination(now.snapshot())) {
                ai.antigem.ui.components.AppToastHelper.showToast(
                    getApplication<Application>().getString(R.string.chat_send_changed),
                    ai.antigem.ui.components.ChatToastType.INFO
                )
                onOutcome?.invoke(SendMessageResult.CANCELLED_ORIGIN_CHANGED)
                return@launch
            }
            submitPreparedMessage(
                content, paseoTurnBehavior, deliveryMode, origin, onUndelivered, onOutcome,
                allowAcpConnectionWait, opening, contextMode, dotSystemContext, dotDisableTools, pendingSubmissionId, requestOfflineQueue,
            )
        } finally {
            if (acpUploadKey != null) pendingAcpUploads.remove(acpUploadKey)
        }
    }
    return SendMessageResult.QUEUED_FOR_UPLOAD
}


private fun ChatViewModel.submitPreparedMessage(
    content: String,
    paseoTurnBehavior: String?,
    deliveryMode: String?,
    origin: SendOrigin,
    onUndelivered: ((String, String) -> Unit)?,
    onOutcome: ((SendMessageResult) -> Unit)?,
    allowAcpConnectionWait: Boolean,
    opening: AcpOpeningSession?,
    contextMode: ChatContextMode = ChatContextMode.STANDARD,
    dotSystemContext: String? = null,
    dotDisableTools: Boolean = true,
    pendingSubmissionId: String? = null,
    requestOfflineQueue: Boolean = false,
): SendMessageResult {
    val acpId = origin.conversationId?.takeIf { origin.acpProvider != null }
    if (acpId != null && pendingAcpFirstSend.value?.conversationId == acpId) {
        return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
    }
    // Pace only the first custom shortcut lookup. Existing app/native task
    // routes do not use the Kotlin catalogue and must not depend on its readiness.
    val needsShortcutCatalog = !origin.paseo && PromptExpansion.needsCatalog(content) && run {
        val leading = content.trimStart().takeWhile { !it.isWhitespace() }
        val nativeShortcut = leading.startsWith("/") && (
            UnifiedSlashCommands.nativeName(content, nativeCommandsForOrigin(origin)) != null ||
                when (origin.agent) {
                    AgentKind.CODEX -> leading.equals("/compact", ignoreCase = true)
                    AgentKind.AGY -> leading.equals("/btw", ignoreCase = true) || leading.equals("/side", ignoreCase = true)
                    else -> false
                }
            )
        !nativeShortcut
    }
    if (needsShortcutCatalog) {
        checkSendOrigin(origin)?.let { result -> return result.also { onOutcome?.invoke(it) } }
        viewModelScope.launch {
            val result = CustomSlashCommands.syncFromRust()
            val rejection = checkSendOrigin(origin)
            if (rejection != null) {
                onOutcome?.invoke(rejection)
            } else if (result.isFailure) {
                agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_expand))
                onOutcome?.invoke(SendMessageResult.REJECTED)
            } else if (CustomSlashCommands.catalog == null) {
                onOutcome?.invoke(SendMessageResult.CANCELLED_ORIGIN_CHANGED)
            } else {
                submitPreparedMessage(content, paseoTurnBehavior, deliveryMode, origin, onUndelivered, onOutcome,
                    allowAcpConnectionWait, opening, contextMode, dotSystemContext, dotDisableTools, pendingSubmissionId, requestOfflineQueue)
            }
        }
        return SendMessageResult.QUEUED_FOR_CONNECTION
    }
    val isRustAcpSession = acpId != null && (isAcpDraftId(acpId) || backendRegistry.rustBackend(ProviderId.ACP) != null)
    if (acpId != null && allowAcpConnectionWait && !isRustAcpSession) {
        if (opening != null) {
            val result = checkSendOrigin(origin) ?: deferFirstAcpSend(opening, content, origin, onUndelivered, onOutcome)
            if (result != SendMessageResult.QUEUED_FOR_CONNECTION) onOutcome?.invoke(result)
            return result
        }
        // A stale connecting indicator must not implicitly launch a new connection.
        val live = acpBackend.controls(acpId)
        if (live?.connection != AgentConnection.READY || !live.canSend) {
            agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_acp_wait_draft))
            return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
        }
    }
    return sendNow(
        content, paseoTurnBehavior, origin, onUndelivered,
        deliveryMode = deliveryMode,
        onDeferredOutcome = onOutcome.takeIf { acpId != null || requestOfflineQueue },
        contextMode = contextMode, dotSystemContext = dotSystemContext, dotDisableTools = dotDisableTools, pendingSubmissionId = pendingSubmissionId,
        requestOfflineQueue = requestOfflineQueue,
    ).also { onOutcome?.invoke(it) }
}

internal fun ChatViewModel.checkSendOrigin(origin: SendOrigin): SendMessageResult? {
    if (nativeTerminalOpen || !origin.snapshot().matchesDestination(currentSendOrigin().snapshot())) {
        return SendMessageResult.CANCELLED_ORIGIN_CHANGED
    }
    if (origin.agent == AgentKind.CODEX && origin.cloud && !origin.paseo && origin.acpProvider == null) {
        agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_codex_cloud_unavailable))
        return SendMessageResult.REJECTED
    }
    // A pending native security change must never send with the previous permission.
    val sendBackend = nativeChatOptionsBackend(store.currentConversation.value, newChatAgent.value)
    if (hasPendingControlSecurity(sendBackend, origin.conversationId)) {
        agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_permission))
        return SendMessageResult.REJECTED
    }
    return null
}

internal data class PhoneCallTurn(val directive:String?,val transactionId:String?=null,val onBound:(String)->Unit={})

internal fun ChatViewModel.sendNow(
    content: String,
    paseoTurnBehavior: String? = null,
    origin: SendOrigin = currentSendOrigin(),
    onUndelivered: ((String, String) -> Unit)? = null,
    firstAcpPrompt: AcpFirstPrompt? = null,
    onDeferredOutcome: ((SendMessageResult) -> Unit)? = null,
    deliveryMode: String? = null,
    voiceTurn: PhoneCallTurn? = null,
    contextMode: ChatContextMode = ChatContextMode.STANDARD,
    dotSystemContext: String? = null,
    dotDisableTools: Boolean = true,
    pendingSubmissionId: String? = null,
    requestOfflineQueue: Boolean = false,
): SendMessageResult {
    checkSendOrigin(origin)?.let { return it }
    val isDotMode = contextMode == ChatContextMode.DOT_IM
    val memoryNamespace = if (isDotMode) {
        ai.antigem.data.memory.MemoryBridgeClient.DOT_NAMESPACE
    } else {
        ai.antigem.data.memory.MemoryBridgeClient.DEFAULT_NAMESPACE
    }
    val sendBackend = nativeChatOptionsBackend(store.currentConversation.value, newChatAgent.value)
    val queueOffline = requestOfflineQueue && pendingSubmissionId != null &&
        voiceTurn == null && contextMode == ChatContextMode.STANDARD && !origin.pendingIsDraft &&
        !content.trimStart().startsWith("/") && deliveryMode != "steer" &&
        offlineQueueBackend(store.currentConversation.value)!=null
    if(requestOfflineQueue && !queueOffline) return SendMessageResult.REJECTED
    val batchAttachments = _attachments.value.filter { it.id in origin.attachmentIds }
    val stagedThreadContexts = _pendingThreadContexts.value
    val stagedThreadBlock = stagedThreadContexts
        .map { it.hiddenBlock.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n\n")
        .takeIf { it.isNotEmpty() }
    val voiceBlock = voiceTurn?.directive?.let(PromptExpansion::hidden)
    val dotContextBlock = dotSystemContext?.trim()?.takeIf { isDotMode && it.isNotEmpty() }?.let(PromptExpansion::hidden)
    fun withTurnContext(prompt: String, nativeCommand: Boolean, append: Boolean = false): String {
        if (nativeCommand) return prompt
        val context = listOfNotNull(stagedThreadBlock, voiceBlock, dotContextBlock)
        if (context.isEmpty()) return prompt
        return (if (append) listOf(prompt) + context else context.asReversed() + prompt).joinToString("\n\n")
    }
    fun consumeStagedThreadContexts() {
        if (stagedThreadContexts.isNotEmpty()) {
            val ids = stagedThreadContexts.mapTo(hashSetOf()) { it.threadId }
            _pendingThreadContexts.update { current -> current.filterNot { it.threadId in ids } }
        }
    }
    if (content.isBlank() && batchAttachments.isEmpty()) {
        return SendMessageResult.REJECTED
    }
    val memoryAgent = origin.agent ?: newChatAgent.value
    val memoryStartedAt = System.currentTimeMillis()
    val memoryScope = if (voiceTurn != null || !ai.antigem.data.memory.AgentMemory.enabled.value ||
        !ai.antigem.data.memory.AgentMemory.canRecall(memoryAgent)) null
    else ai.antigem.data.memory.MemoryBridgeClient.storageScope()
    val memoryPreviousIds = if (memoryScope == null) emptySet() else messages.value
        .filter { it.role == MessageRole.ASSISTANT && it.conversationId == origin.conversationId }
        .map { it.id }.toSet()
    val openCodeMemoryScope = memoryScope
        ?.takeIf { ai.antigem.data.memory.AgentMemory.extractMode.value == "opencode" }
        ?.let { ai.antigem.data.memory.MemoryAutoExtractor.captureOpenCodeScope(it) }
        ?.takeIf { origin.snapshot().matchesDestination(currentSendOrigin().snapshot()) }
    val rustMemoryExtraction = openCodeMemoryScope?.let {
        ai.antigem.data.memory.MemoryAutoExtractor.rustIntent(it, memoryNamespace, memoryAgent)
    }
    fun armMemory(id: String) {
        if (memoryScope != null && !content.trimStart().startsWith("/")) {
            ai.antigem.data.agent.MemorySync.arm(
                id, memoryAgent, memoryScope, memoryStartedAt, memoryPreviousIds,
                namespace = memoryNamespace,
                openCodeScope = openCodeMemoryScope,
            )
        }
    }
    val recovered = java.util.concurrent.atomic.AtomicBoolean(false)
    val sourceAgent = (origin.agent ?: newChatAgent.value).name
    val boundInputId = java.util.concurrent.atomic.AtomicReference(origin.conversationId)
    fun nativeBound(id: String) { boundInputId.set(id); draftStore.bindPending(pendingSubmissionId, pendingInputScope(origin.copy(draftSessionId = null, pendingIsDraft = false), id, sourceAgent)) }
    fun nativeAccepted() { draftStore.confirmPending(pendingSubmissionId) }
    // Explicit durable queue handoff, not a native acceptance receipt.
    fun queuedLocally(id:String):Boolean {
        if(id!=pendingSubmissionId) return false
        val scope=pendingInputScope(origin,origin.conversationId.orEmpty(),sourceAgent)
        if(!transferOfflineDraft(id,scope)) return false
        viewModelScope.launch(Dispatchers.Main) {
            // Attachment ids may belong to a different focused conversation now.
            val now=currentSendOrigin()
            if(now.hostKey==origin.hostKey && now.pendingAuthFence==origin.pendingAuthFence &&
                now.conversationId==origin.conversationId && now.agent==origin.agent &&
                now.paseo==origin.paseo && now.acpProvider==origin.acpProvider) {
                consumeStagedThreadContexts()
                uploadFolders.keys.removeAll(origin.attachmentIds)
                finishDirectSubmission(origin.attachmentIds)
            }
            onDeferredOutcome?.invoke(SendMessageResult.SUBMITTED)
        }
        return true
    }
    fun nativeUnsettled() { draftStore.releasePending(pendingSubmissionId) }
    fun recoverDraft(failedId: String, notify: Boolean) {
        nativeUnsettled()
        val recoveryId = boundInputId.get()?.takeIf { it.isNotBlank() } ?: failedId.ifBlank { "new" }
        if (recovered.compareAndSet(false, true)) viewModelScope.launch(Dispatchers.Main) {
            val now = currentSendOrigin()
            if (now.hostKey != origin.hostKey || now.pendingAuthFence != origin.pendingAuthFence || now.paseo != origin.paseo || now.acpProvider != origin.acpProvider || (now.agent ?: newChatAgent.value).name != sourceAgent) return@launch
            draftStore.markPendingPresented(pendingSubmissionId)
            ai.antigem.data.agent.MemorySync.disarm(recoveryId, memoryStartedAt)
            val focused = store.currentConversation.value?.id == recoveryId
            if (focused) {
                _attachments.update { current -> (batchAttachments + current).distinctBy { it.id } }
            } else if (batchAttachments.isNotEmpty()) {
                _conversationAttachments.compute(recoveryId) { _, current ->
                    (batchAttachments + current.orEmpty()).distinctBy { it.id }
                }
            }
            if (focused && stagedThreadContexts.isNotEmpty()) {
                _pendingThreadContexts.update { current -> (stagedThreadContexts + current).distinctBy { it.threadId } }
            }
            val raw = draftStore.pendingOriginal(pendingSubmissionId) ?: content
            if (onUndelivered != null) onUndelivered(recoveryId, raw)
            else restoreFailedDraft(recoveryId, raw, null)
            if (notify) agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_draft))
        }
    }
    val recoverUnsent: (String) -> Unit = { recoverDraft(it, true) }
    fun recoverUnconfirmed(id: String) {
        recoverDraft(id, false)
        if (currentSendOrigin().hostKey == origin.hostKey) viewModelScope.launch(Dispatchers.Main) {
            agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_pending_unknown))
        }
    }
    if (origin.agent == AgentKind.CODEX && !origin.paseo && origin.acpProvider == null &&
        batchAttachments.isEmpty() && content.trim().equals("/compact", ignoreCase = true) &&
        backendRegistry.backendOf(AgentKind.CODEX) is ai.antigem.data.session.RustAgentChatBackend) {
        return if (requestContextCompact(currentCompact())) SendMessageResult.SUBMITTED else SendMessageResult.REJECTED
    }
    if (origin.agent == AgentKind.AGY && !origin.paseo && origin.acpProvider == null &&
        batchAttachments.isEmpty()) {
        val trimmed = content.trim()
        val btwQuestion = when {
            trimmed.startsWith("/btw ", ignoreCase = true) -> trimmed.substring(5).trim()
            trimmed.startsWith("/side ", ignoreCase = true) -> trimmed.substring(6).trim()
            else -> ""
        }
        val parentId = origin.conversationId ?: store.currentConversation.value?.id
        if (btwQuestion.isNotBlank() && !parentId.isNullOrBlank()) {
            val activeConv = store.currentConversation.value
            agyBackend.askSideQuestion(
                parentConversationId = parentId,
                question = btwQuestion,
                workspaceUri = activeConv?.workspaceUri,
                cloudProjectId = activeConv?.cloudProjectId,
            )
            return SendMessageResult.SUBMITTED
        }
    }
    if (origin.acpProvider != null) {
        val id = origin.conversationId ?: return SendMessageResult.REJECTED
        val rustAcp = backendRegistry.rustBackend(ProviderId.ACP)
        if (rustAcp != null) {
            if (store.currentConversation.value?.acpProvider != origin.acpProvider) {
                agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_acp_owner))
                return SendMessageResult.REJECTED
            }
            val nativeCommand = UnifiedSlashCommands.nativeName(content, nativeCommandsForOrigin(origin))
            val basePrompt = if (nativeCommand != null || origin.acpProvider == "agy") content else PromptExpansion.expand(content, emptyList())
            val prompt = withTurnContext(basePrompt, nativeCommand = nativeCommand != null || content.trimStart().startsWith("/"))
            val ok = runCatching {
                rustAcp.sendMessageWithAttachments(
                    content = prompt,
                    attachments = batchAttachments,
                    nativeSlashName = nativeCommand,
                    voiceTxnId = voiceTurn?.transactionId,
                    onVoiceBound = voiceTurn?.onBound ?: {},
                    submissionTxnId = pendingSubmissionId,
                    queueOffline = queueOffline,
                    queueDisplayText = draftStore.pendingOriginal(pendingSubmissionId) ?: content,
                    onQueued = ::queuedLocally,
                    memoryExtraction = rustMemoryExtraction,
                    onNativeBound = ::nativeBound,
                    onNativeAccepted = ::nativeAccepted,
                    onNativeUnsettled = ::nativeUnsettled,
                    onUnconfirmed = { recoverUnconfirmed(id) },
                    onNotSent = {
                        recoverDraft(id, true)
                        onDeferredOutcome?.invoke(SendMessageResult.REJECTED)
                    },
                    onAccepted = { acceptedId ->
                        if (nativeCommand == null && !content.trimStart().startsWith("/") && store.currentConversation.value?.id == acceptedId) consumeStagedThreadContexts()
                        armMemory(acceptedId)
                        uploadFolders.keys.removeAll(origin.attachmentIds)
                        finishDirectSubmission(origin.attachmentIds)
                        onDeferredOutcome?.invoke(SendMessageResult.SUBMITTED)
                    },
                )
            }.getOrDefault(false)
            if (!ok) return SendMessageResult.REJECTED
            return if (onDeferredOutcome != null) SendMessageResult.QUEUED_FOR_CONNECTION else SendMessageResult.SUBMITTED
        }
        agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_acp_owner))
        return SendMessageResult.REJECTED
    }
    if (origin.paseo) {
        val conv = store.currentConversation.value
        val localPaseo = !AuthPreferences.isRemoteEndpoint() &&
            paseoBackend.connectionConfig.value.mode == ai.antigem.data.agent.paseo.PaseoConnectionMode.AUTO
        if (!localPaseo && isPaseoDraftId(conv?.id) && conv?.modelId.isNullOrBlank()) {
            agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_paseo_model))
            return SendMessageResult.REJECTED
        }
        val rustPaseo = backendRegistry.rustBackend(ProviderId.PASEO) ?: return SendMessageResult.REJECTED
        val nativeCommand = UnifiedSlashCommands.nativeName(content, nativeCommandsForOrigin(origin))
        val prompt = withTurnContext(content, nativeCommand = nativeCommand != null || content.trimStart().startsWith("/"))
        val dispatched = runCatching {
            rustPaseo.sendMessageWithAttachments(
                content = prompt,
                attachments = batchAttachments,
                paseoTurnBehavior = paseoTurnBehavior,
                deliveryMode = deliveryMode,
                nativeSlashName = nativeCommand,
                voiceTxnId = voiceTurn?.transactionId,
                onVoiceBound = voiceTurn?.onBound ?: {},
                submissionTxnId = pendingSubmissionId,
                    queueOffline = queueOffline,
                    queueDisplayText = draftStore.pendingOriginal(pendingSubmissionId) ?: content,
                    onQueued = ::queuedLocally,
                memoryExtraction = rustMemoryExtraction,
                onNativeBound = ::nativeBound,
                onNativeAccepted = ::nativeAccepted,
                onNativeUnsettled = ::nativeUnsettled,
                onUnconfirmed = { recoverUnconfirmed(origin.conversationId.orEmpty()) },
                onNotSent = { recoverDraft(origin.conversationId.orEmpty(), true); if(queueOffline) onDeferredOutcome?.invoke(SendMessageResult.REJECTED) },
                onAccepted = { acceptedId -> uploadFolders.keys.removeAll(origin.attachmentIds); armMemory(acceptedId) },
            )
        }.getOrDefault(false)
        if (!dispatched) return SendMessageResult.REJECTED
        if(queueOffline) return SendMessageResult.QUEUED_FOR_CONNECTION
        if (nativeCommand == null && !content.trimStart().startsWith("/")) consumeStagedThreadContexts()
        return finishDirectSubmission(origin.attachmentIds)
    }
    val refs = ai.antigem.data.files.AttachedFiles.refsOf(batchAttachments)
    val targetRuntime = origin.localRuntimeId?.let { RuntimeEnvironments.byId(getApplication<Application>(), it) }
    if (origin.localRuntimeId != null && targetRuntime == null) {
        agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_runtime))
        return SendMessageResult.REJECTED
    }
    // The shared project tree is mounted in both Termux and independent Linux.
    // Use the receiving Agent's path in the prompt, not the upload-time default.
    val wireRefs = if (targetRuntime == null) refs else refs.map { ref ->
        ai.antigem.data.files.AttachedFiles.Ref(
            RuntimeEnvironments.projectPathForRuntime(getApplication<Application>(), targetRuntime, ref.path),
            ref.mimeType, ref.size, ref.originalOfImage
        )
    }
    val chatId = origin.conversationId ?: currentConversation.value?.id
    // The native command catalog owns its argument text. App-defined
    // prompt shortcuts are expanded only outside this native namespace.
    val nativeItems = nativeCommandsForOrigin(origin)
    val explicitlyNative = UnifiedSlashCommands.nativeName(content, nativeItems)
    val nativeCommands = nativeItems.map { it.command }
    val typed = runCatching {
        if (explicitlyNative != null) content
        else if (origin.agent == AgentKind.CODEX)
            PromptExpansion.expand(content, nativeCommands) { command ->
                ai.antigem.data.agent.codex.CodexExtensionSelection.promptBinding(command, codexBackend.slashCommands.value)
            }
        else if (origin.agent == AgentKind.AGY)
            ai.antigem.data.agent.agy.AgyPromptExpansion.expand(content, nativeItems)
        else PromptExpansion.expand(content, nativeCommands)
    }.getOrElse {
        ai.antigem.ui.components.AppToastHelper.showNotice(
            message = getApplication<Application>().getString(R.string.chat_send_expand),
            type = ai.antigem.ui.components.ChatToastType.ERROR,
            detail = it.message
        )
        return SendMessageResult.REJECTED
    }
    val nativeName = UnifiedSlashCommands.nativeName(typed, nativeItems)
    val expanded = if (wireRefs.isEmpty() || (nativeName != null && backendRegistry.backendOf(origin.agent) is ai.antigem.data.session.RustAgentChatBackend)) typed
        else listOf(typed, ai.antigem.data.files.AttachedFiles.block(wireRefs)).filter { it.isNotBlank() }.joinToString("\n\n")
    if (expanded.isBlank() && batchAttachments.isEmpty()) return SendMessageResult.REJECTED
    val gc = ai.antigem.data.context.GlobalContext
    val facts = targetRuntime?.promptFacts
    val localFacts = facts != null
    // Expanded custom prompts are model input, not a CLI slash operation.
    val nativeSlash = nativeName != null
    val ctxAgent = (origin.agent ?: newChatAgent.value).name
    val ctxModel = backendRegistry.backendOf(origin.agent).selectedModelId.value.takeIf { it.isNotBlank() }
    val ctxWorkspace = currentConversation.value?.workspaceUri
    val allowMemoryWrite = memoryScope != null && ai.antigem.data.memory.AgentMemory.canWrite(memoryAgent)
    val (basePrompt, fp) = if (nativeSlash || voiceTurn != null || isDotMode) expanded to null else
        gc.prepare(
            chatId, messages.value.any { it.role == MessageRole.USER }, expanded,
            includeBuiltIn = localFacts, facts = facts,
            agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
            includeMemoryWrite = allowMemoryWrite,
        )
    val prompt = withTurnContext(basePrompt, nativeSlash, append = origin.agent == AgentKind.DSH)
    fun ai.antigem.data.agent.AgentChatBackend.submitChat(prompt: String, accepted: (String) -> Unit): Boolean {
        if (isDotMode) {
            store.currentConversation.value?.let { conversation ->
                DotSessionProfileRegistry.set(
                    conversation,
                    if (dotDisableTools) DotSessionProfile(systemPrompt = dotSystemContext) else null,
                )
            }
        }
        if(!queueOffline) markExplicitNativeUse(origin, memoryAgent)
        val receipt: (String) -> Unit = { acceptedId ->
            nativeAccepted()
            // A native first send without an App ID gets its owner only from the dispatch receipt.
            uploadFolders.keys.removeAll(origin.attachmentIds)
            accepted(acceptedId)
        }
        return if (this is ai.antigem.data.session.RustAgentChatBackend) {
            sendMessageWithAttachments(
                content = prompt,
                attachments = batchAttachments,
                deliveryMode = deliveryMode,
                nativeSlashName = nativeName,
                voiceTxnId = voiceTurn?.transactionId,
                onVoiceBound = voiceTurn?.onBound ?: {},
                submissionTxnId = pendingSubmissionId,
                    queueOffline = queueOffline,
                    queueDisplayText = draftStore.pendingOriginal(pendingSubmissionId) ?: content,
                    onQueued = ::queuedLocally,
                memoryExtraction = rustMemoryExtraction,
                onNativeBound = ::nativeBound,
                onNativeAccepted = ::nativeAccepted,
                onNativeUnsettled = ::nativeUnsettled,
                onUnconfirmed = { recoverUnconfirmed(origin.conversationId.orEmpty()) },
                onNotSent = { recoverDraft(chatId ?: origin.conversationId.orEmpty(), true); if(queueOffline) onDeferredOutcome?.invoke(SendMessageResult.REJECTED) },
                onAccepted = receipt,
            )
        } else if (this is ai.antigem.data.agent.AgentRuntimeFailureBackend) {
            sendWithDiagnostics(prompt, { recoverDraft(it, false) }, receipt)
        } else sendMessageWithReceipt(prompt, recoverUnsent, receipt)
    }
    val attemptEpoch = sendEpoch.incrementAndGet()
    if (!nativeSlash && !queueOffline) consumeStagedThreadContexts()
    val localRecall = !queueOffline && !nativeSlash && !AuthPreferences.isRemoteEndpoint() && !isCurrentChatActivelyRunning.value &&
        content.isNotBlank() && memoryScope != null &&
        (memoryScope.startsWith("shared-local:") || memoryScope.startsWith("session:local:"))
    if (localRecall && memoryScope != null) {
        val backend = backendRegistry.backendOf(origin.agent)
        viewModelScope.launch(Dispatchers.Default) {
            recallSendGate.withLock {
                // Recall must never retarget an already composed message or delay native steering.
                fun sameDestination() = sendEpoch.get() == attemptEpoch &&
                    !nativeTerminalOpen && origin.snapshot().matchesDestination(currentSendOrigin().snapshot())
                if (!sameDestination()) {
                    recoverUnsent(chatId.orEmpty())
                    return@withLock
                }
                val recall = if (!isCurrentChatActivelyRunning.value &&
                    ai.antigem.data.memory.AgentMemory.canRecall(memoryAgent)) {
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                            ai.antigem.data.memory.MemoryBridgeClient.recall(
                                project = if (isDotMode) null else ctxWorkspace,
                                message = content,
                                scope = memoryScope,
                                limit = ai.antigem.data.memory.AgentMemory.listLimit.value,
                                namespace = memoryNamespace,
                            )
                        }
                    }
                } else null
                if (!sameDestination()) {
                    recoverUnsent(chatId.orEmpty())
                    return@withLock
                }
                if (hasPendingControlSecurity(sendBackend, origin.conversationId)) {
                    recoverUnsent(chatId.orEmpty())
                    return@withLock
                }
                val scopedRecallStorage = ai.antigem.data.memory.AgentMemory.scopedKey(memoryScope, memoryNamespace)
                val memText = ai.antigem.data.memory.AgentMemory.recallText(chatId, scopedRecallStorage, recall)
                    .takeIf { !isCurrentChatActivelyRunning.value && ai.antigem.data.memory.AgentMemory.canRecall(memoryAgent) }
                val finalPrompt = if (memText != null) {
                    val hidden = PromptExpansion.hidden(memText)
                    if (memoryAgent == AgentKind.DSH) "$prompt\n\n$hidden" else "$hidden\n\n$prompt"
                } else prompt
                val ok = runCatching {
                    backend.submitChat(finalPrompt) { acceptedId ->
                        armMemory(acceptedId)
                        if (fp != null && currentSendOrigin().hostKey == origin.hostKey)
                            gc.markAccepted(acceptedId, fp, includeBuiltIn = localFacts, facts = facts,
                                agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                                includeMemoryWrite = allowMemoryWrite)
                        ai.antigem.data.memory.AgentMemory.markRecall(acceptedId, scopedRecallStorage, memText)
                    }
                }.getOrDefault(false)
                if (!ok) recoverUnsent(chatId.orEmpty())
            }
        }
        return SendMessageResult.SUBMITTED
    }
    val scopedSentChatId = chatId?.let { ai.antigem.data.memory.AgentMemory.scopedKey(it, memoryNamespace) }
    val wantsMemory = voiceTurn == null && AuthPreferences.isRemoteEndpoint() && !nativeSlash && origin.agent != null &&
        ai.antigem.data.memory.AgentMemory.wants(scopedSentChatId, origin.agent)
    if (wantsMemory) {
        val agent = origin.agent!!
        viewModelScope.launch(Dispatchers.Default) {
            recallSendGate.withLock {
                fun sameDestination() = sendEpoch.get() == attemptEpoch &&
                    !nativeTerminalOpen && origin.snapshot().matchesDestination(currentSendOrigin().snapshot())
                if (!sameDestination()) {
                    recoverUnsent(chatId.orEmpty())
                    return@withLock
                }
                val memText = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                        ai.antigem.data.memory.MemoryBridgeClient.context(
                            project = if (isDotMode) null else ctxWorkspace,
                            agent = agent.name.lowercase(),
                            message = content,
                            limit = ai.antigem.data.memory.AgentMemory.listLimit.value,
                            namespace = memoryNamespace,
                        ).getOrNull()?.text?.takeIf { it.isNotBlank() }
                    }
                }
                if (!sameDestination()) {
                    recoverUnsent(chatId.orEmpty())
                    return@withLock
                }
                if (hasPendingControlSecurity(sendBackend, origin.conversationId)) {
                    recoverUnsent(chatId.orEmpty())
                    return@withLock
                }
                val finalPrompt = if (memText != null) {
                    val hiddenMem = PromptExpansion.hidden(memText)
                    if (agent == AgentKind.DSH) "$prompt\n\n$hiddenMem" else "$hiddenMem\n\n$prompt"
                } else prompt
                val ok = runCatching {
                    backendRegistry.backendOf(agent).submitChat(finalPrompt) { acceptedId ->
                        armMemory(acceptedId)
                        if (fp != null && currentSendOrigin().hostKey == origin.hostKey)
                            gc.markAccepted(
                                acceptedId, fp, includeBuiltIn = localFacts, facts = facts,
                                agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                                includeMemoryWrite = allowMemoryWrite,
                            )
                        if (memText != null) {
                            ai.antigem.data.memory.AgentMemory.markSent(
                                ai.antigem.data.memory.AgentMemory.scopedKey(acceptedId, memoryNamespace)
                            )
                        }
                    }
                }.getOrDefault(false)
                if (!ok) recoverUnsent(chatId.orEmpty())
            }
        }
        return SendMessageResult.SUBMITTED
    }
    val dispatched = runCatching {
        backendRegistry.backendOf(origin.agent).submitChat(prompt) { acceptedId ->
            armMemory(acceptedId)
            if (fp != null && currentSendOrigin().hostKey == origin.hostKey)
                gc.markAccepted(
                    acceptedId, fp, includeBuiltIn = localFacts, facts = facts,
                    agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                    includeMemoryWrite = allowMemoryWrite,
                )
        }
    }.getOrDefault(false)
    if (!dispatched) return SendMessageResult.REJECTED
    return if(queueOffline) SendMessageResult.QUEUED_FOR_CONNECTION else SendMessageResult.SUBMITTED
}

/** Negotiated backends accept explicit attachments; native backends consume the shared store. */

internal fun ChatViewModel.finishDirectSubmission(sentIds: Set<String>): SendMessageResult {
    _attachments.update { list -> list.filterNot { it.id in sentIds } }
    return SendMessageResult.SUBMITTED
}

private fun ChatViewModel.markExplicitNativeUse(origin: SendOrigin, agent: AgentKind) {
    if (origin.acpProvider != null || origin.paseo || origin.cloud) return
    val runtime = origin.localRuntimeId?.takeIf(String::isNotBlank) ?: return
    LocalAgentLifecycleSignal.userStart(getApplication<Application>(), agent, runtime)
}

internal fun ChatViewModel.retryMessageImpl(target: ChatMessage) {
    val conversation = store.currentConversation.value?.takeIf { it.id == target.conversationId } ?: return
    when (backendRegistry.ownerOf(conversation)) {
        AgentBackendRegistry.Owner.ACP -> agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_acp_retry))
        AgentBackendRegistry.Owner.PASEO -> ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.chat_send_paseo_continue), ai.antigem.ui.components.ChatToastType.INFO)
        AgentBackendRegistry.Owner.NATIVE -> {
            val agent = nativeAgentForMessage(target.id) ?: return
            val origin = currentSendOrigin()
            if (origin.conversationId != conversation.id || origin.agent != agent || checkSendOrigin(origin) != null) return
            markExplicitNativeUse(origin, agent)
            when (agent) {
                AgentKind.CLAUDE -> ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.chat_send_claude_retry_unsupported), ai.antigem.ui.components.ChatToastType.INFO)
                AgentKind.OPENCODE -> openCodeBackend.regenerate(target.id)
                AgentKind.CODEX -> codexBackend.regenerate(target.id)
                AgentKind.AGY -> agyBackend.retryMessage(target.id)
                AgentKind.DSH -> dshBackend.regenerate(target.id)
            }
        }
    }
}

/** Rewind through the owning agent and restore the original prompt in the same chat. */

internal fun ChatViewModel.revertAndEditLastUserMessageImpl(targetMsg: ChatMessage, onRestored: (String) -> Unit) {
    val conversation = store.currentConversation.value?.takeIf { it.id == targetMsg.conversationId } ?: return
    when (backendRegistry.ownerOf(conversation)) {
        AgentBackendRegistry.Owner.ACP -> {
            agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_acp_revert))
            return
        }
        AgentBackendRegistry.Owner.PASEO -> {
            ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.chat_send_paseo_revert), ai.antigem.ui.components.ChatToastType.INFO)
            return
        }
        AgentBackendRegistry.Owner.NATIVE -> Unit
    }
    val agent = nativeAgentForMessage(targetMsg.id) ?: return
    val direct = targetMsg.attachments.filter { !it.reference }
    fun cleanPrompt(text: String) =
        ai.antigem.data.files.AttachedFiles.stripInlineText(text, direct, first = agent == AgentKind.CLAUDE)
    fun recoverDirectAttachments() {
        if (direct.isNotEmpty()) {
            val focus = attachmentFocus()
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                prepareAttachments(focus) {
                    val ready = withContext(Dispatchers.IO) {
                        direct.mapNotNull { ai.antigem.data.files.AttachedFiles.prepareForSend(getApplication(), it) }
                    }
                    if (attachmentFocus() == focus) {
                        val ids = direct.map { it.id }.toSet()
                        _attachments.update { current -> current.filterNot { it.id in ids } + ready }
                        if (ready.size != direct.size)
                            agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_unavailable))
                    }
                }
            }
        }
    }
    val firstUser = backendRegistry.backendOf(agent).messages.value.firstOrNull { it.role == MessageRole.USER }?.id == targetMsg.id
    val restored: (String) -> Unit = { text ->
        if (firstUser) ai.antigem.data.context.GlobalContext.forget(conversation.id)
        if (firstUser) ai.antigem.data.memory.AgentMemory.resendAfterCompaction(conversation.id)
        if (store.currentConversation.value?.id == conversation.id) {
            // Keep every direct attachment in the recovery accounting, even when its
            // payload or local original was lost. Missing files must not disappear silently.
            val cleaned = cleanPrompt(text)
            restoreAttachedFiles(cleaned)
            onRestored(editableText(cleaned))
            recoverDirectAttachments()
        }
    }
    when (agent) {
        AgentKind.CODEX -> editCodexUserMessage(conversation, targetMsg.id, restored)
        AgentKind.OPENCODE -> openCodeBackend.editMessage(targetMsg.id, restoreFiles = false, restored)
        AgentKind.CLAUDE -> ai.antigem.ui.components.AppToastHelper.showToast(getApplication<Application>().getString(R.string.chat_send_claude_edit_unsupported), ai.antigem.ui.components.ChatToastType.INFO)
        AgentKind.AGY -> agyBackend.revertAndEditLastUserMessage(targetMsg, restored)
        AgentKind.DSH -> {
            val editFocus = attachmentFocus()
            dshBackend.editMessage(conversation.id, targetMsg.id) { fork ->
                val current = store.currentConversation.value
                if (current == null || current.agent != AgentKind.DSH ||
                    backendRegistry.ownerOf(current) != AgentBackendRegistry.Owner.NATIVE ||
                    attachmentFocus() != editFocus) return@editMessage
                val cleaned = cleanPrompt(fork.text)
                val draft = editableText(cleaned)
                // The composer saves the source and loads the target on navigation.
                setDraft(fork.conversationId, TextFieldValue(draft, TextRange(draft.length)))
                saveCurrentAttachments()
                dshBackend.selectConversation(fork.conversationId)
                if (store.currentConversation.value?.id == fork.conversationId) {
                    restoreAttachmentsFor(fork.conversationId)
                    clearPendingThreadContexts()
                    restoreAttachedFiles(cleaned)
                    recoverDirectAttachments()
                }
            }
        }
    }
}


internal fun ChatViewModel.sendQueuedNowImpl(conversationId: String?, id: String) {
    val conversation = store.currentConversation.value?.takeIf { it.id == conversationId } ?: return
    if (backendRegistry.ownerOf(conversation) == AgentBackendRegistry.Owner.PASEO) {
        if(rustPaseoBackend.queuedMessages.value.any{it.id==id&&it.canSendNow})rustPaseoBackend.dispatchNativeAction(conversation.id,"promoteQueueItem",buildJsonObject{put("messageId",id)})
        return
    }
    if (backendRegistry.ownerOf(conversation) != AgentBackendRegistry.Owner.NATIVE) return
    when (conversation.agent) {
        AgentKind.CODEX -> codexBackend.sendQueuedNow(id)
        AgentKind.CLAUDE -> claudeBackend.sendQueuedNow(id)
        AgentKind.AGY -> agyBackend.sendQueuedNow(id)
        AgentKind.DSH -> dshBackend.sendQueuedNow(id)
        AgentKind.OPENCODE -> openCodeBackend.sendQueuedNow(id)
    }
}


internal fun ChatViewModel.deleteQueuedImpl(conversationId: String?, id: String) {
    if (conversationId != null && pendingAcpFirstSend.value?.message?.id == id) {
        cancelPendingAcpFirstSend(conversationId, id)
        return
    }
    val conversation = store.currentConversation.value?.takeIf { it.id == conversationId } ?: return
    if (backendRegistry.ownerOf(conversation) == AgentBackendRegistry.Owner.PASEO) {
        if(rustPaseoBackend.queuedMessages.value.any{it.id==id&&it.canDelete})rustPaseoBackend.dispatchNativeAction(conversation.id,"withdrawQueueItem",buildJsonObject{put("messageId",id)})
        return
    }
    if (backendRegistry.ownerOf(conversation) != AgentBackendRegistry.Owner.NATIVE) return
    when (conversation.agent) {
        AgentKind.CODEX -> codexBackend.deleteQueued(id)
        AgentKind.AGY -> agyBackend.deleteQueued(id)
        AgentKind.DSH -> dshBackend.deleteQueued(id)
        AgentKind.CLAUDE -> claudeBackend.deleteQueued(id)
        AgentKind.OPENCODE -> openCodeBackend.deleteQueued(id)
    }
}
