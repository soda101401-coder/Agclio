package com.agclio.ui.chat


import com.agclio.data.agent.isAcpDraftId

import com.agclio.core.resources.R
import com.agclio.data.agent.AgentBackendRegistry
import com.agclio.data.agent.MessageEditOutcome
import com.agclio.data.context.DotSessionProfile
import com.agclio.data.context.DotSessionProfileRegistry
import com.agclio.data.local.LocalAgentLifecycleSignal
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.local.promptFacts
import android.app.Application
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.viewModelScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.PromptExpansion
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ChatAttachment
import com.agclio.domain.model.MessageRole
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.agclio.ui.chat.ChatViewModel.*
import com.agclio.domain.util.sha256Hex

private fun pendingScopeDigest(fields: List<String>): String =
    sha256Hex(fields.joinToString("") { "${it.length}:$it" })

internal fun pendingInputScope(origin: SendOrigin, id: String, fallbackAgent: String): String {
    val draft = id.isBlank() || id == "new" || (origin.pendingIsDraft && (origin.conversationId ?: "new") == id)
    return pendingScopeDigest(listOf(origin.hostKey, origin.agent?.name ?: fallbackAgent,
        origin.acpProvider.orEmpty(), if (draft) "draft" else "native", if (draft) origin.pendingDraftWorkspace else id, origin.pendingAuthFence))
}

/** Resolve against the very same owner-checked catalog rendered in the composer. */
private fun ChatViewModel.nativeCommandsForOrigin(origin: SendOrigin): List<com.agclio.data.remote.SlashCommandItem> {
    if (!origin.matchesSendOwner(currentSendOrigin())) return emptyList()
    return focusedSlashCommandsFor(store.currentConversation.value, newChatAgent.value)
}

internal fun ChatViewModel.currentSendOrigin(conv: Conversation? = store.currentConversation.value): SendOrigin {
    val app = getApplication<Application>()
    val localRuntimeId = if (!AuthPreferences.isRemoteEndpoint() && conv?.isCloud != true) {
        val bound = conv?.let {
            when {
                it.acpProvider != null -> null
                it.agent == AgentKind.CLAUDE -> backendRegistry.sessionRuntimeId(it) ?: runCatching {
                    com.agclio.data.local.RustClaudeRuntime.runtimeIdForSession(app, it.id)
                }.getOrElse { "" } // Ambiguous/unavailable ownership must not become the default.
                else -> backendRegistry.sessionRuntimeId(it)
            }
        }
        bound ?: RuntimeEnvironments.current(app).id
    } else null
    val agyCloud = conv?.takeIf { it.isCloud && it.agent == AgentKind.AGY && it.acpProvider == null }
    val hostKey = if (agyCloud != null) {
        "agy-cloud:${com.agclio.data.local.RustPublicServices.sharedBridgeScope()}"
    } else {
        val runtimeKey = localRuntimeId ?: "external"
        "${AuthPreferences.currentRemoteMode}:${AuthPreferences.currentHubUrl}:${AuthPreferences.currentBridgeHttpUrl}:$runtimeKey"
    }
    val cloudRoute = agyCloud?.let { agyCloudExecutionRoute(it) }.orEmpty()
    return SendOrigin(
        conversationId = conv?.id,
        agent = conv?.agent,
        acpProvider = conv?.acpProvider,
        // An upload/connection started in one profile must never dispatch into the next.
        hostKey = hostKey + ":" + com.agclio.data.local.AgentPersistentStorage.activeProfile(app) + ":" + cloudRoute,
        localRuntimeId = localRuntimeId,
        workspaceUri = conv?.workspaceUri,
        cloud = conv?.isCloud == true,
        terminalBoundary = terminalBoundary,
        attachmentIds = editableAttachments().map { it.id }.toSet(),
        workingDirectory = conv?.workingDirectory,
        cloudProjectId = conv?.cloudProjectId,
        draftSessionId = conv?.takeIf { it.id.isBlank() }?.sessionId,
        pendingIsDraft = conv == null || conv.id.isBlank() || backendRegistry.rustBackendFor(conv)?.isDraft(conv.id) == true || isAcpDraftId(conv.id),
        // Keep the persisted draft digest layout stable for supported providers.
        nativeTurnId = focusedRustSnapshots.replayCache.lastOrNull()
            ?.takeIf { it.key == chatSessionKeyFor(conv) }?.runState?.activeTurnId,
        pendingDraftWorkspace = pendingScopeDigest(listOf(conv?.workspaceUri.orEmpty(), "", "", conv?.cloudProjectId.orEmpty())),
        pendingAuthFence = when {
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
    deliveryMode: String? = null,
    onUndelivered: ((String, String) -> Unit)? = null,
    onOutcome: ((SendMessageResult) -> Unit)? = null,
    voiceTurn: PhoneCallTurn? = null,
    contextMode: ChatContextMode = ChatContextMode.STANDARD,
    dotSystemContext: String? = null,
    dotDisableTools: Boolean = true,
    pendingSubmissionId: String? = null,
    requestOfflineQueue: Boolean = false,
    origin: SendOrigin = currentSendOrigin(),
): SendMessageResult {
    if (voiceTurn != null) {
        // A phone call owns an immediate turn. Reject instead of submitting after the call ends.
        if (_isUploadingAttachment.value || origin.attachmentIds.isNotEmpty()) {
            return SendMessageResult.REJECTED
        }
        return sendNow(
            content, origin, onUndelivered,
            deliveryMode = deliveryMode,
            voiceTurn = voiceTurn, contextMode = contextMode, dotSystemContext = dotSystemContext, dotDisableTools = dotDisableTools,
        )
    }
    val focus = attachmentFocus()
    val app = getApplication<Application>()
    val runtimeIdentity = origin.localRuntimeId?.let { RuntimeEnvironments.current(app).identity }
    val pending = origin.attachmentIds.mapNotNull(uploadJobs::get)
    val acpUploadKey = origin.conversationId?.takeIf { origin.acpProvider != null }
    if (acpUploadKey != null && acpUploadKey in pendingAcpUploads) {
        return SendMessageResult.REJECTED.also { onOutcome?.invoke(it) }
    }
    if (pending.isEmpty() && !_isUploadingAttachment.value) {
        return submitPreparedMessage(
            content, deliveryMode, origin, onUndelivered, onOutcome,
            contextMode, dotSystemContext, dotDisableTools, pendingSubmissionId, requestOfflineQueue,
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
            if (attachmentFocus() != focus ||
                (runtimeIdentity != null && RuntimeEnvironments.current(app).identity != runtimeIdentity) ||
                !origin.matchesSendOwner(now)) {
                com.agclio.ui.components.AppToastHelper.showToast(
                    getApplication<Application>().getString(R.string.chat_send_changed),
                    com.agclio.ui.components.ChatToastType.INFO
                )
                onOutcome?.invoke(SendMessageResult.CANCELLED_ORIGIN_CHANGED)
                return@launch
            }
            if (origin.attachmentIds.isNotEmpty()) {
                val ready = _attachments.value.filter { it.id in origin.attachmentIds }
                val allReady = ready.size == origin.attachmentIds.size && ready.all { !it.reference || it.path.isNotBlank() }
                if (!allReady) {
                    agentUiHooks.onErrorMessage("部分附件上传失败，消息未发送，请检查附件后重试。")
                    onOutcome?.invoke(SendMessageResult.REJECTED)
                    return@launch
                }
            }
            submitPreparedMessage(
                content, deliveryMode, origin, onUndelivered, onOutcome,
                contextMode, dotSystemContext, dotDisableTools, pendingSubmissionId, requestOfflineQueue,
            )
        } finally {
            if (acpUploadKey != null) pendingAcpUploads.remove(acpUploadKey)
        }
    }
    return SendMessageResult.QUEUED_FOR_UPLOAD
}


private fun ChatViewModel.submitPreparedMessage(
    content: String,
    deliveryMode: String?,
    origin: SendOrigin,
    onUndelivered: ((String, String) -> Unit)?,
    onOutcome: ((SendMessageResult) -> Unit)?,
    contextMode: ChatContextMode = ChatContextMode.STANDARD,
    dotSystemContext: String? = null,
    dotDisableTools: Boolean = true,
    pendingSubmissionId: String? = null,
    requestOfflineQueue: Boolean = false,
): SendMessageResult {
    val acpId = origin.conversationId?.takeIf { origin.acpProvider != null }
    return sendNow(
        content, origin, onUndelivered,
        deliveryMode = deliveryMode,
        onDeferredOutcome = onOutcome.takeIf { acpId != null || requestOfflineQueue },
        contextMode = contextMode, dotSystemContext = dotSystemContext, dotDisableTools = dotDisableTools, pendingSubmissionId = pendingSubmissionId,
        requestOfflineQueue = requestOfflineQueue,
    ).also { onOutcome?.invoke(it) }
}

internal fun ChatViewModel.checkSendOrigin(origin: SendOrigin): SendMessageResult? {
    if (!origin.matchesSendOwner(currentSendOrigin())) {
        return SendMessageResult.CANCELLED_ORIGIN_CHANGED
    }
    if (!com.agclio.data.agent.ProviderUiPolicy.forAgent(origin.agent).allowsCloudSend && origin.cloud && origin.acpProvider == null) {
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
    origin: SendOrigin = currentSendOrigin(),
    onUndelivered: ((String, String) -> Unit)? = null,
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
        com.agclio.data.memory.MemoryBridgeClient.DOT_NAMESPACE
    } else {
        com.agclio.data.memory.MemoryBridgeClient.DEFAULT_NAMESPACE
    }
    val sendBackend = nativeChatOptionsBackend(store.currentConversation.value, newChatAgent.value)
    val queueOffline = requestOfflineQueue && pendingSubmissionId != null &&
        voiceTurn == null && contextMode == ChatContextMode.STANDARD && !origin.pendingIsDraft &&
        !content.trimStart().startsWith("/") && deliveryMode != "steer" &&
        offlineQueueBackend(store.currentConversation.value)!=null
    val batchAttachments = _attachments.value.filter { it.id in origin.attachmentIds }
    if (batchAttachments.map { it.id }.toSet() != origin.attachmentIds) {
        agentUiHooks.onErrorMessage("部分附件已失效或被移除，请重新添加后再发送。")
        return SendMessageResult.REJECTED
    }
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
    if (!isDotMode && !content.trimStart().startsWith("/")) {
        val currentConv = store.currentConversation.value
        val browserKey = chatSessionKeyFor(currentConv)
        val browserRuntime = focusedBrowserRuntime.value?.takeIf { it.first == browserKey }?.second
        com.agclio.ui.components.NativeBrowserSessions.onUserTurnStarted(
            ownerMatches = { owner ->
                browserKey != null && owner.profile == browserKey.profile && (
                    (owner.provider == browserKey.provider.wire && owner.conversationId == browserKey.conversationId &&
                        owner.runtimeId == browserRuntime) || teamRuntime.ownsBrowserChild(
                        browserKey.provider.wire, browserKey.conversationId, owner)
                )
            },
            includeSharedPreview = true,
        )
    }
    val memoryAgent = origin.agent ?: newChatAgent.value
    val memoryStartedAt = System.currentTimeMillis()
    val memoryScope = if (voiceTurn != null || !com.agclio.data.memory.AgentMemory.enabled.value ||
        !com.agclio.data.memory.AgentMemory.canRecall(memoryAgent)) null
    else com.agclio.data.memory.MemoryBridgeClient.storageScope()
    val memoryPreviousIds = if (memoryScope == null) emptySet() else messages.value
        .filter { it.role == MessageRole.ASSISTANT && it.conversationId == origin.conversationId }
        .map { it.id }.toSet()
    val openCodeMemoryScope = memoryScope
        ?.takeIf { com.agclio.data.memory.AgentMemory.extractMode.value == "opencode" }
        ?.let { com.agclio.data.memory.MemoryAutoExtractor.captureOpenCodeScope(it) }
        ?.takeIf { origin.matchesSendOwner(currentSendOrigin()) }
    val nativeMemoryRuntime = origin.localRuntimeId?.takeIf { memoryScope != null && !origin.cloud }
    val rustMemoryExtraction = if (nativeMemoryRuntime != null) {
        com.agclio.data.memory.MemoryAutoExtractor.rustTurnIntent(nativeMemoryRuntime, memoryNamespace, memoryAgent, openCodeMemoryScope)
    } else openCodeMemoryScope?.let {
        com.agclio.data.memory.MemoryAutoExtractor.rustIntent(it, memoryNamespace, memoryAgent)
    }
    val nativeExplicitMemory = nativeMemoryRuntime != null && rustMemoryExtraction != null
    fun armMemory(id: String) {
        if (memoryScope != null && !content.trimStart().startsWith("/")) {
            com.agclio.data.agent.MemorySync.arm(
                id, memoryAgent, memoryScope, memoryStartedAt, memoryPreviousIds,
                namespace = memoryNamespace,
                openCodeScope = openCodeMemoryScope,
                nativeExplicit = nativeExplicitMemory,
            )
        }
    }
    val recovered = java.util.concurrent.atomic.AtomicBoolean(false)
    val sourceAgent = (origin.agent ?: newChatAgent.value).name
    val boundInputId = java.util.concurrent.atomic.AtomicReference(origin.conversationId)
    fun nativeBound(id: String) { boundInputId.set(id); draftStore.bindPending(pendingSubmissionId, pendingInputScope(origin.copy(draftSessionId = null, pendingIsDraft = false), id, sourceAgent)) }
    fun nativeAccepted() {
        draftStore.confirmPending(pendingSubmissionId)
        viewModelScope.launch(Dispatchers.Main.immediate) {
            finishDirectSubmission(origin, boundInputId.get(), sourceAgent)
        }
    }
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
                now.acpProvider==origin.acpProvider) {
                consumeStagedThreadContexts()
            }
            finishDirectSubmission(origin, origin.conversationId, sourceAgent)
            onDeferredOutcome?.invoke(SendMessageResult.SUBMITTED)
        }
        return true
    }
    val unknownReported = java.util.concurrent.atomic.AtomicBoolean(false)
    fun nativeUnsettled(reason: String? = null) {
        draftStore.unsettlePending(pendingSubmissionId)
        if (draftStore.isUnconfirmed(pendingSubmissionId)) {
            if (unknownReported.compareAndSet(false, true)) {
                onDeferredOutcome?.invoke(SendMessageResult.UNCONFIRMED)
                if (currentSendOrigin().hostKey == origin.hostKey) viewModelScope.launch(Dispatchers.Main) {
                    val summary = getApplication<Application>().getString(R.string.chat_send_pending_unknown)
                    val detail = reason?.trim()?.take(240)?.takeIf { it.isNotBlank() }
                    agentUiHooks.onErrorMessage(if (detail == null) summary else "$summary\n$detail")
                }
            }
        } else releaseAttachments(origin.attachmentIds)
    }
    fun recoverDraft(failedId: String, notify: Boolean, reason: String? = null) {
        draftStore.releasePending(pendingSubmissionId)
        val recoveryId = boundInputId.get()?.takeIf { it.isNotBlank() } ?: failedId.ifBlank { "new" }
        if (recovered.compareAndSet(false, true)) viewModelScope.launch(Dispatchers.Main) {
            if (notify) releaseAttachments(origin.attachmentIds)
            val now = currentSendOrigin()
            if (now.hostKey != origin.hostKey || now.pendingAuthFence != origin.pendingAuthFence || now.acpProvider != origin.acpProvider || (now.agent ?: newChatAgent.value).name != sourceAgent) return@launch
            draftStore.markPendingPresented(pendingSubmissionId)
            com.agclio.data.agent.MemorySync.disarm(recoveryId, memoryStartedAt)
            val focused = store.currentConversation.value?.id == recoveryId
            if (focused) {
                _attachments.update { current -> (batchAttachments + current).distinctBy { it.id } }
            } else if (batchAttachments.isNotEmpty()) {
                val recoveryKey = attachmentScopeKey(recoveryId) ?: recoveryId
                _conversationAttachments.compute(recoveryKey) { _, current ->
                    (batchAttachments + current.orEmpty()).distinctBy { it.id }
                }
            }
            if (focused && stagedThreadContexts.isNotEmpty()) {
                _pendingThreadContexts.update { current -> (stagedThreadContexts + current).distinctBy { it.threadId } }
            }
            val raw = draftStore.pendingOriginal(pendingSubmissionId) ?: content
            if (onUndelivered != null) onUndelivered(recoveryId, raw)
            else restoreFailedDraft(recoveryId, raw, null)
            if (notify) {
                val app = getApplication<Application>()
                val failure = describeDraftRecoveryFailure(reason)
                com.agclio.ui.components.AppToastHelper.showNotice(
                    message = app.getString(R.string.chat_send_draft),
                    type = com.agclio.ui.components.ChatToastType.ERROR,
                    subtitle = failure?.hintResource?.let(app::getString),
                    detail = failure?.detail,
                )
            }
        }
    }
    val recoverUnsent: (String) -> Unit = { id ->
        pendingSubmissionId?.let { composerSendFeedbackBackend(origin)?.rejectLocalDelivery(it) }
        recoverDraft(id, true)
    }
    if (origin.acpProvider == null && content.trim().equals("/compact", ignoreCase = true) &&
        (origin.agent == AgentKind.AGY || origin.agent == AgentKind.DSH ||
            (origin.agent == AgentKind.CODEX && batchAttachments.isEmpty()))) {
        return if (requestContextCompact(currentCompact(), explicitNative = true)) SendMessageResult.SUBMITTED else SendMessageResult.REJECTED
    }
    val turnBackend = (if (origin.acpProvider != null) rustAcpBackend else composerSendFeedbackBackend(origin)) ?: return SendMessageResult.REJECTED
    val composerProfile = rustSessionHub.chatStorageProfile()
    val remoteComposer = AuthPreferences.isRemoteEndpoint()
    val omitOrdinaryCatalog = voiceTurn != null || isDotMode
    val gc = com.agclio.data.context.GlobalContext
    val omittedContext = if (omitOrdinaryCatalog) gc.bypassComposerCatalog(composerProfile,
        com.agclio.data.context.GlobalContext.CatalogBypass.OMIT) else null
    fun submitRustTurn(
        prompt: String,
        nativeName: String?,
        recoveryId: String = origin.conversationId.orEmpty(),
        deferredRejection: Boolean = queueOffline,
        memoryRecall: kotlinx.serialization.json.JsonObject? = null,
        globalContext: kotlinx.serialization.json.JsonObject? = null,
        onAccepted: (String) -> Unit,
    ): Boolean = turnBackend.sendMessageWithAttachments(
        content = prompt,
        attachments = batchAttachments,
        deliveryMode = nativeComposerDeliveryMode(origin.acpProvider != null, deliveryMode),
        expectedTurnId = if (origin.agent == AgentKind.CODEX && origin.acpProvider == null && deliveryMode == "steer")
            origin.nativeTurnId.orEmpty() else null,
        nativeSlashName = nativeName,
        voiceTxnId = voiceTurn?.transactionId,
        onVoiceBound = voiceTurn?.onBound ?: {},
        submissionTxnId = pendingSubmissionId,
        queueOffline = queueOffline,
        queueDisplayText = draftStore.pendingOriginal(pendingSubmissionId) ?: content,
        onQueued = ::queuedLocally,
        memoryExtraction = rustMemoryExtraction,
        memoryRecall = memoryRecall,
        globalContext = globalContext,
        onNativeDispatch = { draftStore.markDispatching(pendingSubmissionId, batchAttachments) },
        onNativeBound = ::nativeBound,
        onNativeAccepted = ::nativeAccepted,
        onNativeUnsettled = { nativeUnsettled() },
        onUnconfirmed = { reason -> nativeUnsettled(reason) },
        onNotSent = { reason ->
            // A second generic toast hid the real rejection. Publish once,
            // after recovery, with the same original failure reason.
            recoverDraft(recoveryId, true, reason)
            if (deferredRejection) onDeferredOutcome?.invoke(SendMessageResult.REJECTED)
        },
        onAccepted = onAccepted,
    )
    if (origin.acpProvider != null) {
        val id = origin.conversationId ?: return SendMessageResult.REJECTED
        if (store.currentConversation.value?.acpProvider != origin.acpProvider) {
            agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_acp_owner))
            return SendMessageResult.REJECTED
        }
        val nativeCommand = UnifiedSlashCommands.nativeName(content, nativeCommandsForOrigin(origin))
        val isCommand = nativeCommand != null || content.trimStart().startsWith("/")
        val basePrompt = content
        val prompt = withTurnContext(basePrompt, nativeCommand = isCommand)
        // Only an actually bound local ACP runtime can supply local host facts or private recall.
        val acpRuntime = if (!AuthPreferences.isRemoteEndpoint() && !origin.cloud && !isCommand && voiceTurn == null && !isDotMode)
            backendRegistry.sessionRuntimeId(store.currentConversation.value)?.let { RuntimeEnvironments.byId(getApplication<Application>(), it) }
        else null
        val acpFacts = acpRuntime?.promptFacts
        val acpMemoryWrite = acpRuntime != null && memoryScope != null && com.agclio.data.memory.AgentMemory.canWrite(memoryAgent)
        val remoteAcpComposer = remoteComposer && !origin.cloud && !isCommand && !omitOrdinaryCatalog
        val acpContext = if (acpRuntime != null || remoteAcpComposer) gc.prepareNative(
            id, messages.value.any { it.role == MessageRole.USER && it.conversationId == id },
            includeBuiltIn = acpFacts != null, facts = acpFacts, agent = memoryAgent.name,
            includeMemoryWrite = acpMemoryWrite, freezeCatalog = queueOffline,
            remoteRequestProfile = composerProfile.takeIf { remoteComposer },
        ) else null
        val acpRecall = if (acpRuntime != null && !queueOffline && !isCurrentChatActivelyRunning.value &&
            deliveryMode != "steer" && memoryScope != null && content.isNotBlank() &&
            (memoryScope.startsWith("shared-local:") || memoryScope.startsWith("session:local:")))
            com.agclio.data.memory.AgentMemory.nativeRecallIntent(memoryAgent, memoryScope,
                memoryNamespace, origin.workspaceUri, content, append = false)
        else null
        val dispatched = runCatching {
            submitRustTurn(prompt, nativeCommand, id, deferredRejection = true,
                memoryRecall = acpRecall, globalContext = acpContext?.intent ?: omittedContext) { acceptedId ->
                if (!isCommand && store.currentConversation.value?.id == acceptedId) consumeStagedThreadContexts()
                if (currentSendOrigin().hostKey == origin.hostKey) acpContext?.fingerprint?.let { fp ->
                    com.agclio.data.context.GlobalContext.markAccepted(acceptedId, fp,
                        includeBuiltIn = acpFacts != null, facts = acpFacts, agent = memoryAgent.name,
                        includeMemoryWrite = acpMemoryWrite)
                }
                armMemory(acceptedId)
                onDeferredOutcome?.invoke(SendMessageResult.SUBMITTED)
            }
        }.onFailure { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            agentUiHooks.onErrorMessage(err.message?.takeIf { it.isNotBlank() } ?: "消息发送失败，请重试。")
        }.getOrDefault(false)
        if (!dispatched) return SendMessageResult.REJECTED
        return if (onDeferredOutcome != null) SendMessageResult.QUEUED_FOR_CONNECTION else SendMessageResult.SUBMITTED
    }
    val refs = com.agclio.data.files.AttachedFiles.refsOf(batchAttachments)
    val targetRuntime = origin.localRuntimeId?.let { RuntimeEnvironments.byId(getApplication<Application>(), it) }
    if (refs.isNotEmpty() && origin.localRuntimeId != null && targetRuntime == null) {
        agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_runtime))
        return SendMessageResult.REJECTED
    }
    // The shared project tree is mounted in both Termux and independent Linux.
    // Use the receiving Agent's path in the prompt, not the upload-time default.
    val wireRefs = if (targetRuntime == null) refs else refs.map { ref ->
        com.agclio.data.files.AttachedFiles.Ref(
            RuntimeEnvironments.projectPathForRuntime(getApplication<Application>(), targetRuntime, ref.path),
            ref.mimeType, ref.size, ref.originalOfImage
        )
    }
    val chatId = origin.conversationId ?: currentConversation.value?.id
    // The native command catalog owns its argument text. App-defined
    // prompt shortcuts are expanded only outside this native namespace.
    val nativeItems = nativeCommandsForOrigin(origin)
    val nativeName = UnifiedSlashCommands.nativeName(content, nativeItems)
    val typed = content
    val expanded = if (wireRefs.isEmpty() || nativeName != null) typed
        else listOf(typed, com.agclio.data.files.AttachedFiles.block(wireRefs)).filter { it.isNotBlank() }.joinToString("\n\n")
    if (expanded.isBlank() && batchAttachments.isEmpty()) return SendMessageResult.REJECTED
    val facts = targetRuntime?.promptFacts.takeUnless { remoteComposer }
    val localFacts = facts != null
    // Expanded custom prompts are model input, not a CLI slash operation.
    val nativeSlash = nativeName != null
    val ctxAgent = (origin.agent ?: newChatAgent.value).name
    val ctxModel = backendRegistry.backendOf(origin.agent).selectedModelId.value.takeIf { it.isNotBlank() }
    val ctxWorkspace = currentConversation.value?.workspaceUri
    val allowMemoryWrite = memoryScope != null && com.agclio.data.memory.AgentMemory.canWrite(memoryAgent)
    val nativeContext = if (!nativeSlash && !omitOrdinaryCatalog)
        gc.prepareNative(chatId, messages.value.any { it.role == MessageRole.USER },
            includeBuiltIn = localFacts, facts = facts, agent = ctxAgent,
            includeMemoryWrite = allowMemoryWrite, freezeCatalog = queueOffline,
            remoteRequestProfile = composerProfile.takeIf { remoteComposer })
    else null
    val legacyRemoteRenderer = remoteComposer && nativeContext == null &&
        !nativeSlash && !omitOrdinaryCatalog && gc.ownsLegacyRemoteCatalog(composerProfile)
    val (basePrompt, fp) = when {
        nativeSlash || omitOrdinaryCatalog -> expanded to null
        nativeContext != null -> expanded to nativeContext.fingerprint
        remoteComposer && !legacyRemoteRenderer -> expanded to null
        else -> gc.prepare(
            chatId, messages.value.any { it.role == MessageRole.USER }, expanded,
            includeBuiltIn = localFacts, facts = facts,
            agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
            includeMemoryWrite = allowMemoryWrite,
        )
    }
    val composerContext = nativeContext?.intent ?: omittedContext ?:
        if (legacyRemoteRenderer && basePrompt != expanded) gc.bypassComposerCatalog(composerProfile,
            com.agclio.data.context.GlobalContext.CatalogBypass.ALREADY_RENDERED) else null
    val prompt = withTurnContext(basePrompt, nativeSlash, append = com.agclio.data.agent.ProviderUiPolicy.forAgent(origin.agent).appendTurnContext)
    val localRecall = !queueOffline && !nativeSlash && !AuthPreferences.isRemoteEndpoint() &&
        !isCurrentChatActivelyRunning.value && deliveryMode != "steer" &&
        content.isNotBlank() && memoryScope != null &&
        (memoryScope.startsWith("shared-local:") || memoryScope.startsWith("session:local:"))
    // Only local native turns use the scoped Rust recall transaction. Official
    // cloud and old independent remote services retain their own wire contracts.
    val nativeRecall = if (localRecall && !origin.cloud) {
        com.agclio.data.memory.AgentMemory.nativeRecallIntent(
            memoryAgent, memoryScope!!, memoryNamespace, if (isDotMode) null else ctxWorkspace,
            content, com.agclio.data.agent.ProviderUiPolicy.forAgent(memoryAgent).appendTurnContext,
        )
    } else null
    fun submitNativeChat(prompt: String, onAccepted: (String) -> Unit): Boolean {
        if (isDotMode) {
            store.currentConversation.value?.let { conversation ->
                DotSessionProfileRegistry.set(
                    conversation,
                    if (dotDisableTools) DotSessionProfile(systemPrompt = dotSystemContext) else null,
                )
            }
        }
        if(!queueOffline) markExplicitNativeUse(origin, memoryAgent)
        return submitRustTurn(prompt, nativeName, chatId ?: origin.conversationId.orEmpty(),
            memoryRecall = nativeRecall, globalContext = composerContext, onAccepted = onAccepted)
    }
    if (!nativeSlash && !queueOffline) consumeStagedThreadContexts()
    val legacyCloudRecall = localRecall && origin.cloud && memoryScope != null
    val scopedSentChatId = chatId?.let { com.agclio.data.memory.AgentMemory.scopedKey(it, memoryNamespace) }
    val wantsMemory = voiceTurn == null && AuthPreferences.isRemoteEndpoint() && !nativeSlash && origin.agent != null &&
        com.agclio.data.memory.AgentMemory.wants(scopedSentChatId, origin.agent)
    // Cloud/native remote services retain the previous optional context contract.
    if (legacyCloudRecall || wantsMemory) {
        val agent = origin.agent ?: memoryAgent
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            remoteRecallSendGate.withLock {
                fun sameDestination() = origin.matchesSendOwner(currentSendOrigin())
                if (!sameDestination()) {
                    recoverUnsent(chatId.orEmpty())
                    return@withLock
                }
                val recallStorage = if (legacyCloudRecall && memoryScope != null)
                    com.agclio.data.memory.AgentMemory.scopedKey(memoryScope, memoryNamespace) else null
                val recalled = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                        if (legacyCloudRecall && memoryScope != null) {
                            if (isCurrentChatActivelyRunning.value || !com.agclio.data.memory.AgentMemory.canRecall(agent)) null
                            else com.agclio.data.memory.MemoryBridgeClient.recall(
                                project = if (isDotMode) null else ctxWorkspace,
                                message = content, scope = memoryScope,
                                limit = com.agclio.data.memory.AgentMemory.listLimit.value, namespace = memoryNamespace,
                            )
                        } else com.agclio.data.memory.MemoryBridgeClient.context(
                            project = if (isDotMode) null else ctxWorkspace,
                            agent = agent.name.lowercase(), message = content,
                            limit = com.agclio.data.memory.AgentMemory.listLimit.value, namespace = memoryNamespace,
                        ).getOrNull()?.text?.takeIf { it.isNotBlank() }
                    }
                }
                if (!sameDestination() || hasPendingControlSecurity(sendBackend, origin.conversationId)) {
                    recoverUnsent(chatId.orEmpty())
                    return@withLock
                }
                val memText = if (recallStorage != null) {
                    com.agclio.data.memory.AgentMemory.recallText(chatId, recallStorage, recalled)
                        .takeIf { !isCurrentChatActivelyRunning.value && com.agclio.data.memory.AgentMemory.canRecall(agent) }
                } else recalled
                val finalPrompt = if (memText != null) {
                    val hidden = PromptExpansion.hidden(memText)
                    if (com.agclio.data.agent.ProviderUiPolicy.forAgent(agent).appendTurnContext) "$prompt\n\n$hidden" else "$hidden\n\n$prompt"
                } else prompt
                val ok = runCatching {
                    submitNativeChat(finalPrompt) { acceptedId ->
                        armMemory(acceptedId)
                        if (fp != null && currentSendOrigin().hostKey == origin.hostKey)
                            gc.markAccepted(
                                acceptedId, fp, includeBuiltIn = localFacts, facts = facts,
                                agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                                includeMemoryWrite = allowMemoryWrite,
                            )
                        if (recallStorage != null) {
                            com.agclio.data.memory.AgentMemory.markRecall(acceptedId, recallStorage, memText)
                        } else if (memText != null) {
                            com.agclio.data.memory.AgentMemory.markSent(
                                com.agclio.data.memory.AgentMemory.scopedKey(acceptedId, memoryNamespace)
                            )
                        }
                    }
                }.onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    agentUiHooks.onErrorMessage(err.message?.takeIf { it.isNotBlank() } ?: "消息发送失败，请重试。")
                }.getOrDefault(false)
                if (!ok) recoverUnsent(chatId.orEmpty())
            }
        }
        return SendMessageResult.SUBMITTED
    }
    fun dispatchPreparedNative() = runCatching {
        submitNativeChat(prompt) { acceptedId ->
            armMemory(acceptedId)
            if (fp != null && currentSendOrigin().hostKey == origin.hostKey)
                gc.markAccepted(
                    acceptedId, fp, includeBuiltIn = localFacts, facts = facts,
                    agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                    includeMemoryWrite = allowMemoryWrite,
                )
        }
    }.onFailure { err ->
        if (err is kotlinx.coroutines.CancellationException) throw err
        agentUiHooks.onErrorMessage(err.message?.takeIf { it.isNotBlank() } ?: "消息发送失败，请重试。")
    }.getOrDefault(false)
    // Old remote/cloud recall retains its own ordering. Local native submissions
    // are ordered by SessionRuntime; unrelated conversations never wait on this UI mutex.
    if ((origin.cloud || AuthPreferences.isRemoteEndpoint()) &&
        !nativeSlash && !queueOffline && deliveryMode != "steer" && remoteRecallSendGate.isLocked) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            remoteRecallSendGate.withLock {
                if (checkSendOrigin(origin) != null || !dispatchPreparedNative()) recoverUnsent(chatId.orEmpty())
            }
        }
        return SendMessageResult.SUBMITTED
    }
    if (!dispatchPreparedNative()) return SendMessageResult.REJECTED
    return if(queueOffline) SendMessageResult.QUEUED_FOR_CONNECTION else SendMessageResult.SUBMITTED
}

private fun ChatViewModel.markExplicitNativeUse(origin: SendOrigin, agent: AgentKind) {
    if (origin.acpProvider != null || origin.cloud) return
    val runtime = origin.localRuntimeId?.takeIf(String::isNotBlank) ?: return
    LocalAgentLifecycleSignal.userStart(getApplication<Application>(), agent, runtime)
}

internal fun ChatViewModel.retryMessageImpl(target: ChatMessage) {
    val conversation = store.currentConversation.value?.takeIf { it.id == target.conversationId } ?: return
    val historyBackend = backendRegistry.rustBackendFor(conversation)
    if (historyBackend?.hasOmittedHistory(conversation.id) == true) {
        val origin = currentSendOrigin()
        viewModelScope.launch {
            if (historyBackend.restoreCurrentHistory(conversation.id) &&
                origin.matchesSendOwner(currentSendOrigin()) && !historyBackend.hasOmittedHistory(conversation.id)) {
                retryMessageImpl(target)
            } else if (origin.matchesSendOwner(currentSendOrigin())) {
                agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_unavailable))
            }
        }
        return
    }
    when (backendRegistry.ownerOf(conversation)) {
        AgentBackendRegistry.Owner.ACP -> agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_acp_retry))
        AgentBackendRegistry.Owner.NATIVE -> {
            val agent = nativeAgentForMessage(target.id) ?: return
            val origin = currentSendOrigin()
            if (origin.conversationId != conversation.id || origin.agent != agent || checkSendOrigin(origin) != null) return
            markExplicitNativeUse(origin, agent)
            if (!messageActionsRouter.retryMessage(conversation, target)) {
                com.agclio.ui.components.AppToastHelper.showToast(
                    getApplication<Application>().getString(R.string.chat_send_claude_retry_unsupported),
                    com.agclio.ui.components.ChatToastType.INFO,
                )
            }
        }
    }
}

/** Rewind through the owning agent and restore the original prompt in the same chat. */

internal fun ChatViewModel.revertAndEditLastUserMessageImpl(targetMsg: ChatMessage, onRestored: (String) -> Unit) {
    val conversation = store.currentConversation.value?.takeIf { it.id == targetMsg.conversationId } ?: return
    val historyBackend = backendRegistry.rustBackendFor(conversation)
    if (historyBackend?.hasOmittedHistory(conversation.id) == true) {
        val origin = currentSendOrigin()
        viewModelScope.launch {
            if (historyBackend.restoreCurrentHistory(conversation.id) &&
                origin.matchesSendOwner(currentSendOrigin()) && !historyBackend.hasOmittedHistory(conversation.id)) {
                revertAndEditLastUserMessageImpl(targetMsg, onRestored)
            } else if (origin.matchesSendOwner(currentSendOrigin())) {
                agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_unavailable))
            }
        }
        return
    }
    when (backendRegistry.ownerOf(conversation)) {
        AgentBackendRegistry.Owner.ACP -> {
            agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.chat_send_acp_revert))
            return
        }
        AgentBackendRegistry.Owner.NATIVE -> Unit
    }
    val agent = nativeAgentForMessage(targetMsg.id) ?: return
    val direct = targetMsg.attachments.filter { !it.reference }
    fun cleanPrompt(text: String) =
        com.agclio.data.files.AttachedFiles.stripInlineText(text, direct, first = agent == AgentKind.CLAUDE)
    fun recoverDirectAttachments() {
        if (direct.isNotEmpty()) {
            val focus = attachmentFocus()
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                prepareAttachments(focus) {
                    val ready = withContext(Dispatchers.IO) {
                        direct.mapNotNull { com.agclio.data.files.AttachedFiles.prepareForSend(getApplication(), it) }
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
    val firstUser = backendRegistry.rustBackendFor(conversation)?.hasOmittedHistory(conversation.id) != true &&
        backendRegistry.backendOf(agent).messages.value.firstOrNull { it.role == MessageRole.USER }?.id == targetMsg.id
    val restored: (String) -> Unit = { text ->
        if (firstUser) com.agclio.data.context.GlobalContext.forget(conversation.id)
        if (firstUser) com.agclio.data.memory.AgentMemory.resendAfterCompaction(conversation.id)
        if (store.currentConversation.value?.id == conversation.id) {
            // Keep every direct attachment in the recovery accounting, even when its
            // payload or local original was lost. Missing files must not disappear silently.
            val cleaned = cleanPrompt(text)
            restoreAttachedFiles(cleaned)
            onRestored(editableText(cleaned))
            recoverDirectAttachments()
        }
    }
    val editFocus = attachmentFocus()
    messageActionsRouter.editUserMessage(conversation, targetMsg) { outcome ->
        viewModelScope.launch {
            when (outcome) {
                is MessageEditOutcome.RestoredInPlace -> {
                    if (attachmentFocus() != editFocus) return@launch
                    restored(outcome.text)
                }
                is MessageEditOutcome.ForkedToConversation -> {
                    val current = store.currentConversation.value
                    if (current == null || current.agent != agent ||
                        backendRegistry.ownerOf(current) != AgentBackendRegistry.Owner.NATIVE ||
                        attachmentFocus() != editFocus) return@launch
                    val cleaned = cleanPrompt(outcome.text)
                    val draft = editableText(cleaned)
                    // The composer saves the source and loads the target on navigation.
                    setDraft(outcome.conversationId, TextFieldValue(draft, TextRange(draft.length)))
                    saveCurrentAttachments()
                    backendRegistry.backendOf(agent).selectConversation(outcome.conversationId)
                    if (store.currentConversation.value?.id == outcome.conversationId) {
                        restoreAttachmentsFor(outcome.conversationId)
                        clearPendingThreadContexts()
                        restoreAttachedFiles(cleaned)
                        recoverDirectAttachments()
                    }
                }
                is MessageEditOutcome.Failed -> {
                    if (attachmentFocus() != editFocus) return@launch
                    agentUiHooks.onErrorMessage(outcome.message)
                }
                MessageEditOutcome.Unsupported -> {
                    com.agclio.ui.components.AppToastHelper.showToast(
                        getApplication<Application>().getString(R.string.chat_send_claude_edit_unsupported),
                        com.agclio.ui.components.ChatToastType.INFO,
                    )
                }
            }
        }
    }
}


internal fun ChatViewModel.sendQueuedNowImpl(conversationId: String?, id: String) {
    val conversation = store.currentConversation.value?.takeIf { it.id == conversationId } ?: return
    messageActionsRouter.sendQueuedNow(conversation, id)
}


internal fun ChatViewModel.deleteQueuedImpl(conversationId: String?, id: String) {
    val conversation = store.currentConversation.value?.takeIf { it.id == conversationId } ?: return
    messageActionsRouter.deleteQueued(conversation, id)
}
