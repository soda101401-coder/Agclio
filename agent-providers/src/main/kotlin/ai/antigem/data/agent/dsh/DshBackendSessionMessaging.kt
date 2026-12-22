package ai.antigem.data.agent.dsh

import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.FirstPromptHandoff
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelFamily
import ai.antigem.protocol.dsh.DshSessionReadState
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.protocol.dsh.DshActionCardResult
import ai.antigem.protocol.dsh.DshPermissionPreset
import ai.antigem.protocol.dsh.DshQuestionAnswer
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshPromptImage
import ai.antigem.protocol.dsh.DshSessionRefCandidate
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import android.util.Log
import ai.antigem.protocol.dsh.DshModelSelection
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import ai.antigem.data.agent.dsh.DshBackendService.*
import ai.antigem.data.agent.dsh.DshBackendService.Companion.TAG
import ai.antigem.data.agent.dsh.DshBackendService.Companion.DEFAULT_SESSION_TITLE

// Session management, model catalog/presets, messaging, queue, approvals, user questions, optimistic messages, and checkpoints.

internal const val OPTIMISTIC_MESSAGE_TIMEOUT_MS = 30_000L

internal fun DshBackendService.reasoningEffortLabel(effort: String): String = when (effort.lowercase()) {
    "off" -> "关闭"
    "low" -> "低"
    "medium" -> "中"
    "high" -> "高"
    "xhigh", "max" -> "极高"
    else -> effort
}

internal fun DshBackendService.permissionPresetDisplayLabel(id: String): String = when (id.lowercase()) {
    "read-only" -> "只读"
    "workspace-write" -> "工作区可写"
    "auto" -> "自动审查（实验）"
    "danger-full-access" -> "完全访问"
    else -> _permissionPresets.value.firstOrNull { it.id == id }?.label?.takeIf { it.isNotBlank() } ?: id
}

internal fun DshBackendService.resolveValidatedReasoningEffort(
    compositeModelId: String,
    requestedEffort: String?,
    notifyOnAdjust: Boolean,
    draft: Boolean = false,
): String? {
    val candidate = requestedEffort?.trim()?.takeIf { it.isNotEmpty() }
    val catalog = _modelCatalog.value
    val allModels = catalog.providers.asSequence().flatMap { it.models.asSequence() }
    val spec = allModels.firstOrNull { it.compositeId.equals(compositeModelId, ignoreCase = true) }
        ?: allModels.firstOrNull { it.modelId.equals(compositeModelId, ignoreCase = true) }
        ?: return candidate
    val supported = spec.reasoningEfforts
    if (supported.isEmpty()) {
        if (candidate != null) {
            if (notifyOnAdjust) {
                _toasts.tryEmit("当前模型不支持推理档位调节，已按模型默认能力运行")
            }
        }
        return null
    }
    val resolved = spec.dshReasoningEffort(candidate, catalog.defaultSelection.takeIf { draft })
    if (notifyOnAdjust && candidate != null && candidate != resolved) {
        val next = resolved?.let { "「${reasoningEffortLabel(it)}」" } ?: "模型默认档位"
        _toasts.tryEmit("当前模型不支持「${reasoningEffortLabel(candidate)}」推理档位，已切换为$next")
    }
    return resolved
}

private fun DshBackendService.localPermissionPresetOverride(presets: List<DshPermissionPreset>): String? =
    preferences.defaultPermissionPreset.value.trim().takeIf { saved ->
        saved.isNotEmpty() && (presets.isEmpty() || presets.any { it.id == saved })
    }

internal fun DshBackendService.resolvePreferredPermissionPreset(
    presets: List<DshPermissionPreset> = _permissionPresets.value
): String {
    localPermissionPresetOverride(presets)?.let { return it }
    val catalogDefault = catalogDefaultPermissionPreset.value.trim()
    if (catalogDefault.isNotEmpty() && (presets.isEmpty() || presets.any { it.id == catalogDefault })) return catalogDefault
    return presets.firstOrNull { it.id == "workspace-write" }?.id
        ?: presets.firstOrNull()?.id.orEmpty()
}

internal fun DshBackendService.registerPendingCheckpointImpl(
    sessionId: String,
    workspaceUri: String?,
    afterSeq: Int,
    summary: ai.antigem.data.checkpoint.CheckpointSummary
) {
    val queue = pendingCheckpoints.computeIfAbsent(sessionId) { ArrayDeque() }
    synchronized(queue) {
        queue.addLast(PendingCheckpoint(workspaceUri, afterSeq, summary))
        while (queue.size > 16) queue.removeFirst()
    }
}

internal fun DshBackendService.bindPendingCheckpoints(sessionId: String, msgs: List<ChatMessage>) {
    val queue = pendingCheckpoints[sessionId] ?: return
    val toBind = mutableListOf<Pair<PendingCheckpoint, String>>()
    synchronized(queue) {
        while (queue.isNotEmpty()) {
            val head = queue.first()
            val match = msgs.firstOrNull {
                it.role == MessageRole.USER && (it.sequence ?: 0) > head.afterSeq
            } ?: break
            queue.removeFirst()
            toBind += head to match.id
        }
        if (queue.isEmpty()) pendingCheckpoints.remove(sessionId, queue)
    }
    for ((pending, messageId) in toBind) {
        scope.launch {
            ai.antigem.data.checkpoint.ProjectCheckpoints.bind(pending.workspaceUri, pending.summary, messageId)
        }
    }
}

internal fun DshBackendService.stageOptimisticUserMessageImpl(
    sessionId: String,
    text: String,
    attachments: List<ai.antigem.domain.model.ChatAttachment>
): String {
    val requestId = java.util.UUID.randomUUID().toString()
    val id = "dsh-opt-$requestId"
    val now = System.currentTimeMillis()
    val effectiveSessionId = sessionId.ifBlank { _currentConversation.value?.id.orEmpty() }
    val currentMsgs = _messages.value
    val baseUserCount = currentMsgs.count { it.role == MessageRole.USER && !it.id.startsWith("dsh-opt-") }
    val msg = ChatMessage(
        id = id,
        conversationId = effectiveSessionId,
        role = MessageRole.USER,
        content = text,
        attachments = attachments,
        createdAt = now,
        renderClientId = requestId,
    )
    pendingOptimisticMessage = PendingOptimisticMessage(
        id = id,
        sessionId = effectiveSessionId,
        message = msg,
        baseUserCount = baseUserCount
    )
    _messages.value = currentMsgs.filterNot { it.id.startsWith("dsh-opt-") } + msg
    _isStreaming.value = true
    _runState.value = AgentRunSnapshot(
        conversationId = effectiveSessionId,
        agent = AgentKind.DSH,
        phase = AgentRunPhase.WAITING_MODEL,
        startedAtMs = now,
        updatedAtMs = now
    )
    scope.launch(transcriptWorker) {
        delay(OPTIMISTIC_MESSAGE_TIMEOUT_MS)
        if (pendingOptimisticMessage?.id == id) {
            clearOptimisticUserMessageImpl(requestId)
        }
    }
    return requestId
}

internal fun DshBackendService.clearOptimisticUserMessageImpl(requestId: String) {
    val optimisticId = "dsh-opt-$requestId"
    if (pendingOptimisticMessage?.id != optimisticId) return
    pendingOptimisticMessage = null
    _currentConversation.value?.takeIf { it.firstPromptHandoff?.clientId == requestId }?.let {
        _currentConversation.compareAndSet(it, it.copy(firstPromptHandoff = null))
    }
    val filtered = _messages.value.filterNot { it.id == optimisticId }
    if (filtered.size != _messages.value.size) {
        _messages.value = filtered
    }
    if (activeTranscript?.isRunning != true) {
        _isStreaming.value = false
        val sessionId = _currentConversation.value?.id
        if (sessionId.isNullOrBlank()) _runState.value = AgentRunSnapshot.IDLE
        else refreshRunState(sessionId)
    }
}

internal suspend fun DshBackendService.refreshCatalogAndSessionsImpl(coalesce: Boolean = false) {
    val client = rpc ?: return
    if (coalesce) {
        if (!catalogRefreshMutex.tryLock()) return
    } else {
        catalogRefreshMutex.lock()
    }
    try {
        coroutineScope {
            launch {
                runCatching {
                    val sessions = client.listSessions()
                    val dotRegistry = ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(context)
                    val mapped = applySessionBadges(
                        dotRegistry.filterMainBranch(mapSessionSummaries(sessions))
                    )
                    _conversations.value = mapped
                    bootCache.saveConversations(currentCacheOrigin(), mapped)
                }.onFailure { Log.w(TAG, "listSessions failed: ${it.message}") }
            }
            launch {
                runCatching {
                    val catalog = client.listModels()
                    applyModelCatalog(catalog)
                }.onFailure { Log.w(TAG, "listModels failed: ${it.message}") }
            }
            launch {
                refreshPresets()
            }
        }
    } finally {
        catalogRefreshMutex.unlock()
    }
}

internal suspend fun DshBackendService.refreshPresetsImpl() {
    val client = rpc ?: return
    coroutineScope {
        launch {
            runCatching {
                val (presets, catalogDefault) = client.listPermissionPresetsWithDefault()
                _permissionPresets.value = presets
                bootCache.savePermissionPresets(currentCacheOrigin(), presets, catalogDefault)
                if (!catalogDefault.isNullOrBlank()) catalogDefaultPermissionPreset.value = catalogDefault
                val current = _activePermissionPreset.value
                if (_currentConversation.value == null && stagedPermissionPreset == null && (current.isBlank() || presets.none { it.id == current })) {
                    val resolved = resolvePreferredPermissionPreset(presets)
                    if (resolved.isNotBlank()) _activePermissionPreset.value = resolved
                }
            }.onFailure { Log.w(TAG, "permissionPresets/catalog failed: ${it.message}") }
        }
        launch {
            runCatching {
                val presets = client.listAgentPresets()
                _agentPresets.value = presets
                bootCache.saveAgentPresets(currentCacheOrigin(), presets)
                if (_activeAgentPreset.value.isBlank()) {
                    presets.firstOrNull { it.isDefault }?.let { _activeAgentPreset.value = it.id }
                }
            }.onFailure { Log.w(TAG, "agentPresets/list failed: ${it.message}") }
        }
    }
}

internal suspend fun DshBackendService.ensureActiveSessionIdImpl(
    dotProfile: ai.antigem.data.context.DotSessionProfile?,
): Result<String> = withRpc(replaySafe = false) {
    _currentConversation.value?.id?.takeIf { it.isNotBlank() }
        ?: createAndSelectSessionImpl(dotProfile = dotProfile).getOrThrow()
}

internal fun DshBackendService.setWorkspaceOfNewChatImpl(path: String): Conversation? {
    val normalized = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(context, path).takeIf { it.isNotBlank() }
    val conv = _currentConversation.value
    if (conv != null && (_messages.value.isNotEmpty() || conv.id.isNotBlank())) return null
    if (pendingWorkspaceCwd != normalized) {
        val hadAgentPreset = stagedAgentPreset != null
        val hadPermissionPreset = stagedPermissionPreset != null
        stagedAgentPreset = null
        stagedPermissionPreset = null
        if (hadAgentPreset) _activeAgentPreset.value = ""
        if (hadPermissionPreset) _activePermissionPreset.value = resolvePreferredPermissionPreset()
    }
    pendingWorkspaceCwd = normalized
    if (conv == null) return null
    val updated = conv.copy(
        workspaceUri = normalized?.let { ai.antigem.data.agent.workspaceUri(it) }.orEmpty(),
        workingDirectory = normalized
    )
    _currentConversation.value = updated
    return updated
}

internal fun DshBackendService.dshDraftWorkspacePath(): String? = pendingWorkspaceCwd
    ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path
        ?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.startsWith("/") }

internal fun DshBackendService.resolveRuntimeCwd(rawPath: String?): String? {
    val cleaned = rawPath?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
    if (DshLocalRuntime.usesRemoteEndpoint(context)) return cleaned
    val runtime = nativeRuntimeId()?.let { ai.antigem.data.local.RuntimeEnvironments.byId(context, it) }
        ?: ai.antigem.data.local.RuntimeEnvironments.current(context)
    return ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(context, runtime, cleaned)
}

internal suspend fun DshBackendService.createAndSelectSessionImpl(
    cwd: String? = null,
    dotProfile: ai.antigem.data.context.DotSessionProfile? = null,
): Result<String> = withRpc(replaySafe = false) { client ->
    val draftPrompt = pendingOptimisticMessage?.takeIf { it.sessionId.isBlank() }
    val effectiveCwd = resolveRuntimeCwd(
        cwd?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }
            ?: dshDraftWorkspacePath()
    )
    val permission = stagedPermissionPreset
    val agent = stagedAgentPreset
    if (permission != null || agent != null) {
        val draftBinding = dshControlBinding(_currentConversation.value?.id, "", ai.antigem.data.agent.AgentControlScope.SESSION)
        val actualWorkspace = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(context, effectiveCwd)
            .removePrefix("file://").trimEnd('/').takeIf { it.isNotBlank() }
        check(permission?.isFor(draftBinding, actualWorkspace) != false && agent?.isFor(draftBinding, actualWorkspace) != false) {
            "SESSION_CHANGED"
        }
    }
    val dotMinimalPreset = if (dotProfile?.disableTools == true && _agentPresets.value.any { it.id == "minimal" }) "minimal" else null
    val draftPermission = permission?.id
    val staged = dotMinimalPreset ?: agent?.id
    val created = client.createSession(cwd = effectiveCwd, agentPreset = staged)
    suspend fun discardUnconfirmed(failure: Exception): Nothing {
        withContext(NonCancellable) {
            runCatching { client.archiveSession(created.sessionId) }.exceptionOrNull()?.let(failure::addSuppressed)
        }
        throw failure
    }
    if (staged != null && created.agentPreset != staged) {
        discardUnconfirmed(IllegalStateException("DSH did not confirm agent preset $staged."))
    }
    val desiredModel = _selectedModelId.value
    if (desiredModel.contains(':')) {
        val (provider, model) = desiredModel.split(':', limit = 2)
        val effort = resolveValidatedReasoningEffort(
            compositeModelId = desiredModel,
            requestedEffort = preferences.reasoningEffort.value.takeIf { it.isNotBlank() },
            notifyOnAdjust = true,
            draft = true,
        )
        try {
            val selected = client.selectConfirmedModel(created.sessionId, provider, model, effort)
            check(selected.compositeId == desiredModel && (effort == null || selected.reasoningEffort == effort)) {
                "DSH 未确认所选模型或推理档位，请重新选择后重试。"
            }
        } catch (failure: Exception) {
            discardUnconfirmed(failure)
        }
    }
    // With no explicit app override, session/create already applies the host's default.
    val desiredPerm = if (dotProfile?.disableTools == true) "read-only"
        else draftPermission ?: localPermissionPresetOverride(_permissionPresets.value).orEmpty()
    val confirmed = if (draftPermission != null || dotProfile?.disableTools == true) {
        try {
            client.setTypedPermissionPreset(created.sessionId, desiredPerm).also {
                check(it == desiredPerm) { "DSH did not confirm the requested permission preset." }
            }
        } catch (failure: Exception) {
            discardUnconfirmed(failure)
        }
    } else if (desiredPerm.isNotEmpty()) {
        runCatching { client.setPermissionPreset(created.sessionId, desiredPerm) }
            .onFailure { if (it is CancellationException) throw it; Log.w(TAG, "apply default permission preset failed: ${it.message}") }
            .getOrNull()
    } else null
    if (draftPrompt != null && draftPrompt !== pendingOptimisticMessage) {
        discardUnconfirmed(IllegalStateException("SESSION_CHANGED"))
    }
    selectSessionImpl(created.sessionId,
        initialCwd = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(context, effectiveCwd).takeIf { it.isNotBlank() },
        confirmedPermission = confirmed,
        firstPromptHandoff = draftPrompt?.message?.renderClientId?.let {
            FirstPromptHandoff("", created.sessionId, it)
        })
    created.agentPreset?.let { _activeAgentPreset.value = it }
    if (confirmed != null && confirmed != desiredPerm) showAdjustedPermission(confirmed)
    DshChatBackend.activeInstance?.takeIf { it.service === this && dotProfile?.disableTools != true }?.localTeam?.onSessionCreated(
        sessionId = created.sessionId,
        rpc = client,
        cwd = effectiveCwd,
        modelId = desiredModel,
        title = DEFAULT_SESSION_TITLE,
    )
    scope.launch { refreshCatalogAndSessions() }
    created.sessionId
}

internal fun DshBackendService.nativeRuntimeIdImpl(): String? {
    if (preferences.remoteBaseUrl.value.isNotBlank()) return null
    return DshLocalRuntime.selectedSession(context)?.runtimeId
}

internal suspend fun DshBackendService.loadSessionMessagesImpl(sessionId: String): List<ChatMessage> {
    if (_currentConversation.value?.id == sessionId && _messages.value.isNotEmpty()) {
        return _messages.value
    }
    val client = rpc ?: return emptyList()
    val sessionCwd = _conversations.value.firstOrNull { it.id == sessionId }?.workingDirectory
    val transcript = DshTranscript(
        conversationId = sessionId,
        sessionCwd = sessionCwd,
        resolveCachedImagePath = { attId -> resolveHydratedImagePath(sessionId, attId) }
    )
    val handle = runCatching { client.openSessionFollow(sessionId, assistantStream = false, activate = false) }.getOrNull()
        ?: return emptyList()
    try {
        kotlinx.coroutines.withTimeoutOrNull(10_000L) {
            handle.asFlow().collect { frame ->
                transcript.applyFollowFrame(frame)
                val frameType = (frame as? kotlinx.serialization.json.JsonObject)?.get("type") as? kotlinx.serialization.json.JsonPrimitive
                if (frameType?.isString == true && frameType.content == "snapshot") {
                    throw kotlinx.coroutines.CancellationException("snapshot_loaded")
                }
            }
        }
    } catch (_: kotlinx.coroutines.CancellationException) {
        // Expected once initial snapshot frame is applied
    } catch (e: Exception) {
        Log.w(TAG, "loadSessionMessages($sessionId) failed: ${e.message}")
    } finally {
        handle.cancel()
    }
    return pricedTranscriptMessages(transcript)
}

internal fun DshBackendService.resetForNewChatImpl() {
    runtimeFailures.entries.value[""]?.let { runtimeFailures.dismiss("", it) }
    followJob?.cancel()
    followJob = null
    activeTranscript = null
    draftControlIdentity = Any()
    pendingWorkspaceCwd = null
    stagedPermissionPreset = null
    stagedAgentPreset = null
    _activeAgentPreset.value = ""
    pendingOptimisticMessage = null
    _currentConversation.value = null
    _error.value = null
    _messages.value = emptyList()
    _queuedMessages.value = emptyList()
    _isStreaming.value = false
    _sessionControls.value = null
    _actionCards.value = emptyList()
    _goalState.value = null
    _agentTeamState.value = null
    localCompactingSessionId = null
    _runState.value = AgentRunSnapshot.IDLE
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY
    _trajectory.value = DshTrajectorySnapshot()
    _activePermissionPreset.value = resolvePreferredPermissionPreset()
}

internal fun DshBackendService.reportErrorImpl(message: String?) {
    _error.value = message?.let(::dshDisplayError)
}

internal fun DshBackendService.selectSessionImpl(
    sessionId: String, initialCwd: String? = null, confirmedPermission: String? = null,
    firstPromptHandoff: FirstPromptHandoff? = null,
) {
    val conv = _conversations.value.firstOrNull { it.id == sessionId }
        ?: Conversation(
            id = sessionId, title = DEFAULT_SESSION_TITLE, sessionId = sessionId, agent = AgentKind.DSH,
            workspaceUri = initialCwd?.let { ai.antigem.data.agent.workspaceUri(it) }.orEmpty(),
            workingDirectory = initialCwd
        )
    if (_currentConversation.value?.id != sessionId) {
        stagedAgentPreset = null
        stagedPermissionPreset = null
        _activeAgentPreset.value = ""
        _activePermissionPreset.value = confirmedPermission.orEmpty()
    }
    _currentConversation.value = conv.copy(hasUnread = false, firstPromptHandoff = firstPromptHandoff)
    _error.value = null
    val draftRun = _runState.value
    _runState.value = if (firstPromptHandoff != null && draftRun.conversationId == firstPromptHandoff.draftId &&
        draftRun.phase == AgentRunPhase.WAITING_MODEL
    ) draftRun.copy(conversationId = sessionId) else AgentRunSnapshot.IDLE
    val readState = sessionReadStates[sessionId]
    if (readState != null && readState.isUnread) {
        sessionReadStates[sessionId] = readState.copy(readTurn = readState.completedTurn, manualUnread = false)
        refreshConversationBadges()
        scope.launch {
            runCatching { rpc?.markSessionRead(sessionId, readState.completedTurn) }
        }
    }
    startFollowingSession(sessionId)
}

internal suspend fun DshBackendService.uploadFileImpl(sessionId: String, bytes: ByteArray, name: String? = null): Result<String> = withRpc { client ->
    client.uploadFile(sessionId = sessionId, bytes = bytes, name = name)
}

internal suspend fun DshBackendService.sendMessageImpl(
    text: String,
    images: List<DshPromptImage> = emptyList(),
    fileReceiptIds: List<String> = emptyList(),
    mode: String = "queue",
    expectedSession: String? = null,
    optimisticRequestId: String? = null,
): Result<String> = withRpc(replaySafe = false) { client ->
    check(expectedSession == null || _currentConversation.value?.id == expectedSession) { "SESSION_CHANGED" }
    _error.value = null
    val sessionId = expectedSession ?: _currentConversation.value?.id ?: createAndSelectSession().getOrThrow()
    if (images.isNotEmpty()) {
        val queue = pendingLocalSentImages.getOrPut(sessionId) { ArrayDeque() }
        synchronized(queue) { queue.addLast(images) }
    }
    val requestId = optimisticRequestId ?: java.util.UUID.randomUUID().toString()
    val transcript = activeTranscript?.takeIf { it.conversationId == sessionId }
    val origins = transcript?.fileLinks
    fileLinkRuntimeId(client)?.let { origins?.sent(requestId, it, client) }
    val reqId = try {
        client.prompt(
            sessionId = sessionId,
            text = text,
            mode = mode,
            images = images,
            fileReceiptIds = fileReceiptIds,
            requestId = requestId,
        )
    } catch (e: Exception) {
        origins?.rejected(requestId)
        if (images.isNotEmpty()) {
            pendingLocalSentImages[sessionId]?.let { q -> synchronized(q) { if (q.isNotEmpty()) q.removeLast() } }
        }
        throw e
    }
    seedLocalizedTitleFromPrompt(sessionId, text)
    // A prompt receipt confirms enqueueing, not the phase of the native turn.
    // A followed session already gets its run state from the transcript.
    if (transcript != null || activeTranscript?.conversationId == sessionId ||
        rpc !== client || sessionId != _currentConversation.value?.id
    ) return@withRpc reqId
    val now = System.currentTimeMillis()
    _isStreaming.value = true
    _runState.value = AgentRunSnapshot(
        conversationId = sessionId,
        agent = AgentKind.DSH,
        phase = AgentRunPhase.WAITING_MODEL,
        startedAtMs = now,
        updatedAtMs = now
    )
    reqId
}.onFailure { e ->
    optimisticRequestId?.let(::clearOptimisticUserMessageImpl)
    if (expectedSession == null) reportError(e.message)
}

internal suspend fun DshBackendService.sendQueuedNowImpl(itemId: String): Result<Unit> =
    updateQueueOnce(itemId, remove = false)

internal suspend fun DshBackendService.deleteQueuedImpl(itemId: String): Result<Unit> =
    updateQueueOnce(itemId, remove = true)

// A dropped reply does not prove the server rejected this non-idempotent mutation.
private suspend fun DshBackendService.updateQueueOnce(itemId: String, remove: Boolean): Result<Unit> {
    val session = _currentConversation.value?.id ?: return Result.failure(IllegalStateException("无活动 DSH 会话"))
    return try {
        val client = ensureLocalRpcReady() ?: error("DSH 尚未连接")
        check(_currentConversation.value?.id == session && _queuedMessages.value.any {
            it.id == itemId && (if (remove) it.canDelete else it.canSendNow)
        }) { "待处理消息已变化" }
        client.updateQueue(sessionId = session, itemId = itemId, steer = !remove, remove = remove)
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (_currentConversation.value?.id == session) reportError("未确认待处理消息变更，请核对队列")
        Result.failure(failure)
    }
}

/** Executes an action card verb (`enable`, `approve`, `dismiss`) and updates local state. */
internal suspend fun DshBackendService.actOnActionCardImpl(
    cardId: String,
    verb: String,
    payload: JsonObject? = null
): Result<DshActionCardResult> = withRpc { client ->
    val sessionId = _currentConversation.value?.id ?: throw IllegalStateException("无活动 DSH 会话")
    val res = client.actOnActionCard(sessionId, cardId, verb, payload)
    if (verb == "dismiss" || res.status == "settled") {
        _actionCards.value = _actionCards.value.filterNot { it.cardId == cardId }
    }
    if (verb == "enable" || verb == "approve") {
        refreshSlashCommandsAndSkills(sessionId)
    }
    res
}.onFailure { err ->
    _error.value = err.message
}

/**
 * Regenerates from [messageId] by forking the session right before the corresponding
 * user turn (`session/fork(sessionId, atSeq)`) and re-sending that prompt.
 */
internal suspend fun DshBackendService.regenerateMessageImpl(messageId: String): Result<Unit> = withRpc { client ->
    val sessionId = _currentConversation.value?.id ?: throw IllegalStateException("无活动 DSH 会话")
    val msgs = _messages.value
    val targetIdx = msgs.indexOfFirst { it.id == messageId }
    if (targetIdx < 0) throw IllegalStateException("未找到目标消息")
    val userMsg = if (msgs[targetIdx].role == MessageRole.USER) {
        msgs[targetIdx]
    } else {
        msgs.subList(0, targetIdx).lastOrNull { it.role == MessageRole.USER }
            ?: throw IllegalStateException("未找到对应的用户消息")
    }
    val atSeq = ((userMsg.sequence ?: 1) - 1).coerceAtLeast(0)
    val forkedId = client.forkSession(sessionId = sessionId, atSeq = atSeq)
    if (forkedId.isBlank()) throw IllegalStateException("DSH 分叉会话失败")
    refreshCatalogAndSessions()
    selectSession(forkedId)
    client.prompt(sessionId = forkedId, text = userMsg.content)
    _isStreaming.value = true
    _runState.value = AgentRunSnapshot(phase = AgentRunPhase.WAITING_MODEL)
}.onFailure { e ->
    _error.value = e.message
}

data class DshMessageEditFork(val conversationId: String, val text: String)

/** Rewinds on a new native branch; its draft must be staged before the branch is selected. */
internal suspend fun DshBackendService.editMessageImpl(sessionId: String, messageId: String): Result<DshMessageEditFork> = withRpc { client ->
    check(_currentConversation.value?.id == sessionId) { "SESSION_CHANGED" }
    val userMsg = _messages.value.firstOrNull {
        it.conversationId == sessionId && it.id == messageId && it.role == MessageRole.USER
    } ?: throw IllegalStateException("未找到可编辑的用户消息")
    val atSeq = ((userMsg.sequence ?: 1) - 1).coerceAtLeast(0)
    val forkedId = client.forkSession(sessionId = sessionId, atSeq = atSeq)
    check(forkedId.isNotBlank() && forkedId != sessionId) { "DSH 回退分叉失败" }
    refreshCatalogAndSessions()
    check(rpc === client) { "SESSION_CHANGED" }
    DshMessageEditFork(forkedId, userMsg.content)
}.onFailure { e ->
    if (_currentConversation.value?.id == sessionId) _error.value = e.message
}

internal fun DshBackendService.stopStreamingImpl(conversationId: String?) {
    val target = dshSessionTarget(conversationId) ?: return
    val transcript = activeTranscript?.takeIf { it.conversationId == target.id }
    fun stillCurrent() = dshSessionTarget(target.id) == target && activeTranscript === transcript
    scope.launch {
        if (!stillCurrent()) return@launch
        try {
            // The native response acknowledges the request, not the turn outcome.
            // Session follow also owns the inbox, which native cancellation can preserve.
            target.client.cancelSession(target.nativeId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (stillCurrent()) reportError(failure.message ?: "DSH 停止请求未确认")
        }
    }
}

private fun DshBackendService.removePendingInteraction(eventId: String) {
    _pendingInteractions.update { state ->
        state.copy(
            approvals = state.approvals.filterNot { it.eventId == eventId },
            questions = state.questions.filterNot { it.eventId == eventId },
        )
    }
    refreshConversationBadges()
    refreshRunState(_currentConversation.value?.id)
}

internal suspend fun DshBackendService.respondApprovalImpl(eventId: String, allow: Boolean, reason: String? = null): Result<Unit> = withRpc { client ->
    client.respondApproval(
        eventId = eventId,
        decision = if (allow) "allowed-once" else "rejected"
    )
    if (rpc === client) removePendingInteraction(eventId)
}

/** Approves the current call once and switches the session permission preset (e.g. `auto`). */
internal suspend fun DshBackendService.approveAndSwitchPermissionPresetImpl(
    eventId: String,
    sessionId: String,
    preset: String = "auto"
): Result<Unit> = withRpc { client ->
    client.respondApproval(eventId = eventId, decision = "allowed-once")
    if (rpc === client) removePendingInteraction(eventId)
    val sid = sessionId.ifBlank { _currentConversation.value?.id.orEmpty() }
    if (sid.isNotBlank()) {
        runCatching {
            val target = dshSessionTarget(sid)
            if (target != null && target.client === client) executeDshSessionControl(target, "/permission $preset")
            else client.setPermissionPreset(sid, preset) // approval may belong to a background session
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "setPermissionPreset($preset) failed: ${it.message}")
        }
    }
}

internal suspend fun DshBackendService.answerQuestionImpl(
    request: DshUserQuestionRequest,
    answers: List<DshQuestionAnswer>
): Result<Unit> = withRpc { client ->
    try {
        client.answerUserQuestionWaterfall(eventId = request.eventId, answers = answers)
    } catch (e: Exception) {
        val sid = request.sessionId.ifBlank { _currentConversation.value?.id.orEmpty() }
        val callId = request.waitCallId?.takeIf { it.isNotBlank() } ?: request.callId
        if (sid.isNotBlank() && callId.isNotBlank()) {
            client.answerContinuedUserQuestion(sessionId = sid, callId = callId, answers = answers)
        } else {
            throw e
        }
    }
    if (rpc === client) removePendingInteraction(request.eventId)
}

internal suspend fun DshBackendService.rejectQuestionImpl(request: DshUserQuestionRequest): Result<Unit> = withRpc { client ->
    runCatching { client.rejectUserQuestionWaterfall(eventId = request.eventId) }
    if (rpc === client) removePendingInteraction(request.eventId)
}

internal fun isDshPlaceholderTitle(title: String?): Boolean {
    val trimmed = title?.trim()
    return trimmed.isNullOrEmpty() ||
        trimmed.equals(DEFAULT_SESSION_TITLE, ignoreCase = true) ||
        trimmed.equals("New Chat", ignoreCase = true)
}

internal fun DshBackendService.seedLocalizedTitleFromPrompt(sessionId: String, promptText: String) {
    if (ai.antigem.data.agent.resolveAppTitleLanguage(context) != ai.antigem.data.agent.AppTitleLanguage.ZH_HANS) return
    val existingTitle = _currentConversation.value?.takeIf { it.id == sessionId }?.title
        ?: _conversations.value.firstOrNull { it.id == sessionId }?.title
    if (!isDshPlaceholderTitle(existingTitle)) return
    val candidate = ai.antigem.data.agent.fallbackFirstMessageTitle(promptText)
        ?.takeIf { ai.antigem.data.agent.containsCjk(it) }
        ?: return
    preferredLocalizedTitles[sessionId] = candidate
    _currentConversation.value?.takeIf { it.id == sessionId && isDshPlaceholderTitle(it.title) }?.let { cur ->
        _currentConversation.value = cur.copy(title = candidate)
    }
    val list = _conversations.value
    val idx = list.indexOfFirst { it.id == sessionId }
    if (idx >= 0 && isDshPlaceholderTitle(list[idx].title)) {
        _conversations.value = list.toMutableList().also {
            it[idx] = list[idx].copy(title = candidate)
        }
    }
}

internal fun DshBackendService.scheduleAutoRenameLocalizedTitle(
    sessionId: String,
    targetTitle: String,
    rejectedRemoteTitle: String,
) {
    val dedupeKey = "$rejectedRemoteTitle->$targetTitle"
    if (autoRenamedRemoteTitles.put(sessionId, dedupeKey) == dedupeKey) return
    scope.launch {
        runCatching {
            rpc?.renameSession(sessionId, targetTitle)
        }.onFailure { err ->
            if (err is CancellationException) throw err
            autoRenamedRemoteTitles.remove(sessionId, dedupeKey)
            Log.w(TAG, "auto-rename DSH session($sessionId) to localized title failed: ${err.message}")
        }
    }
}

internal suspend fun DshBackendService.renameSessionImpl(sessionId: String, title: String): Result<String> = withRpc { client ->
    val updated = client.renameSession(sessionId, title)
    if (ai.antigem.data.agent.containsCjk(updated)) {
        preferredLocalizedTitles[sessionId] = updated
    } else {
        preferredLocalizedTitles.remove(sessionId)
    }
    autoRenamedRemoteTitles.remove(sessionId)
    manuallyRenamedSessions.add(sessionId)
    refreshCatalogAndSessions()
    updated
}

internal suspend fun DshBackendService.setSessionArchivedImpl(sessionId: String, archived: Boolean): Result<Unit> = withRpc { client ->
    if (archived) {
        DshChatBackend.activeInstance?.takeIf { it.service === this }?.localTeam?.onSessionClosed(sessionId, client)
        client.archiveSession(sessionId, stopActivity = true)
    } else {
        client.unarchiveSession(sessionId)
    }
    refreshCatalogAndSessions()
}

internal suspend fun DshBackendService.forkSessionImpl(sessionId: String): Result<String> = withRpc { client ->
    val forkedId = client.forkSession(sessionId)
    refreshCatalogAndSessions()
    if (forkedId.isNotBlank()) selectSession(forkedId)
    forkedId
}

internal suspend fun DshBackendService.sessionRefCandidatesImpl(query: String): Result<List<DshSessionRefCandidate>> = withRpc { client ->
    val sid = _currentConversation.value?.id ?: return@withRpc emptyList()
    client.sessionRefCandidates(sid, query)
}

internal suspend fun DshBackendService.refreshModelCatalogImpl(): Result<DshModelCatalog> = withRpc { client ->
    val catalog = client.listModels()
    applyModelCatalog(catalog)
    catalog
}

internal suspend fun DshBackendService.markSessionUnreadImpl(sessionId: String): Result<Unit> = withRpc { client ->
    client.markSessionUnread(sessionId)
    val existing = sessionReadStates[sessionId]
    sessionReadStates[sessionId] = (existing ?: DshSessionReadState(sessionId = sessionId)).copy(manualUnread = true)
    refreshConversationBadges()
}

internal fun DshBackendService.applyModelCatalog(catalog: DshModelCatalog, persist: Boolean = true) {
    _modelCatalog.value = catalog
    if (persist && catalog.providers.isNotEmpty()) {
        bootCache.saveModelCatalog(currentCacheOrigin(), catalog)
    }
    val models = catalog.providers
        .filter { it.available }
        .flatMap { p ->
            p.models.map { m ->
                AiModel(
                    id = m.compositeId,
                    displayName = m.displayName,
                    family = ModelFamily.OTHER,
                    supportsThinking = m.reasoningEfforts.any { it != "off" },
                    description = p.name,
                    isDefault = catalog.defaultSelection?.compositeId == m.compositeId,
                    supportsImages = m.supportsImages,
                    nativeMaxTokens = m.contextWindow,
                    nativeMaxOutputTokens = m.maxOutputTokens
                )
            }
        }
    _availableModels.value = models
    val currentSelected = _selectedModelId.value
    if (currentSelected.isBlank()) {
        catalog.defaultSelection?.let { _selectedModelId.value = it.compositeId }
    } else if (!currentSelected.contains(':')) {
        models.firstOrNull {
            it.id.substringAfter(':', it.id).equals(currentSelected, ignoreCase = true)
        }?.let { matched ->
            _selectedModelId.value = matched.id
        }
    }

}
