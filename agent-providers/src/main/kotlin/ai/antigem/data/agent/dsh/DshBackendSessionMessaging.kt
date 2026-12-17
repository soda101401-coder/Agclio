package ai.antigem.data.agent.dsh

import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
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
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import ai.antigem.data.agent.dsh.DshBackendService.*
import ai.antigem.data.agent.dsh.DshBackendService.Companion.TAG
import ai.antigem.data.agent.dsh.DshBackendService.Companion.DEFAULT_SESSION_TITLE

// Session management, model catalog/presets, messaging, queue, approvals, user questions, optimistic messages, and checkpoints.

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
    notifyOnAdjust: Boolean
): String? {
    val candidate = requestedEffort?.trim()?.takeIf { it.isNotEmpty() }
    val allModels = _modelCatalog.value.providers.asSequence().flatMap { it.models.asSequence() }
    val spec = allModels.firstOrNull { it.compositeId.equals(compositeModelId, ignoreCase = true) }
        ?: allModels.firstOrNull { it.modelId.equals(compositeModelId, ignoreCase = true) }
        ?: return candidate
    val supported = spec.reasoningEfforts
    if (supported.isEmpty()) {
        if (candidate != null) {
            preferences.setReasoningEffort("")
            if (notifyOnAdjust) {
                _toasts.tryEmit("当前模型不支持推理档位调节，已按模型默认能力运行")
            }
        }
        return null
    }
    if (candidate != null && candidate in supported) return candidate
    val fallback = spec.defaultReasoningEffort?.takeIf { it in supported } ?: supported.first()
    preferences.setReasoningEffort(fallback)
    if (notifyOnAdjust && candidate != null && candidate != fallback) {
        _toasts.tryEmit(
            "当前模型不支持「${reasoningEffortLabel(candidate)}」推理档位，已切换为「${reasoningEffortLabel(fallback)}」"
        )
    }
    return fallback
}

internal fun DshBackendService.resolvePreferredPermissionPreset(
    presets: List<DshPermissionPreset> = _permissionPresets.value
): String {
    val saved = preferences.defaultPermissionPreset.value.trim()
    if (saved.isNotEmpty() && (presets.isEmpty() || presets.any { it.id == saved })) return saved
    val catalogDefault = catalogDefaultPermissionPreset.trim()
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
    val id = "dsh-opt-${java.util.UUID.randomUUID()}"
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
        createdAt = now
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
    return id
}

internal fun DshBackendService.clearOptimisticUserMessageImpl(optimisticId: String) {
    val current = pendingOptimisticMessage
    if (current != null && current.id == optimisticId) {
        pendingOptimisticMessage = null
    }
    val filtered = _messages.value.filterNot { it.id == optimisticId }
    if (filtered.size != _messages.value.size) {
        _messages.value = filtered
    }
    if (activeTranscript?.isRunning != true) {
        _isStreaming.value = false
        refreshRunState(_currentConversation.value?.id)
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
                    val mapped = applySessionBadges(sessions.map { it.toConversation() })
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
                if (!catalogDefault.isNullOrBlank()) catalogDefaultPermissionPreset = catalogDefault
                val current = _activePermissionPreset.value
                if (current.isBlank() || presets.none { it.id == current }) {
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

internal suspend fun DshBackendService.ensureActiveSessionIdImpl(): Result<String> = withRpc {
    _currentConversation.value?.id?.takeIf { it.isNotBlank() }
        ?: createAndSelectSession().getOrThrow()
}

internal fun DshBackendService.setWorkspaceOfNewChatImpl(path: String): Conversation? {
    val normalized = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(context, path).takeIf { it.isNotBlank() }
    val conv = _currentConversation.value
    if (conv != null && (_messages.value.isNotEmpty() || conv.id.isNotBlank())) return null
    pendingWorkspaceCwd = normalized
    if (conv == null) return null
    val updated = conv.copy(
        workspaceUri = normalized?.let { ai.antigem.data.agent.workspaceUri(it) }.orEmpty(),
        workingDirectory = normalized
    )
    _currentConversation.value = updated
    return updated
}

internal fun DshBackendService.resolveRuntimeCwd(rawPath: String?): String? {
    val cleaned = rawPath?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
    if (DshLocalRuntime.usesRemoteEndpoint(context)) return cleaned
    val runtime = nativeRuntimeId()?.let { ai.antigem.data.local.RuntimeEnvironments.byId(context, it) }
        ?: ai.antigem.data.local.RuntimeEnvironments.current(context)
    return ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(context, runtime, cleaned)
}

internal suspend fun DshBackendService.createAndSelectSessionImpl(cwd: String? = null): Result<String> = withRpc { client ->
    val effectiveCwd = resolveRuntimeCwd(
        cwd?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }
            ?: pendingWorkspaceCwd
            ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path
                ?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.startsWith("/") }
    )
    val created = client.createSession(cwd = effectiveCwd)
    val desiredModel = _selectedModelId.value
    if (desiredModel.contains(':')) {
        val (provider, model) = desiredModel.split(':', limit = 2)
        val effort = resolveValidatedReasoningEffort(
            compositeModelId = desiredModel,
            requestedEffort = preferences.reasoningEffort.value.takeIf { it.isNotBlank() },
            notifyOnAdjust = true
        )
        runCatching {
            client.selectModel(created.sessionId, provider = provider, model = model, reasoningEffort = effort)
        }.onFailure { Log.w(TAG, "apply initial model $desiredModel failed: ${it.message}") }
    }
    val desiredPerm = _activePermissionPreset.value.trim()
        .ifEmpty { preferences.defaultPermissionPreset.value.trim() }
    if (desiredPerm.isNotEmpty()) {
        runCatching {
            val effective = client.setPermissionPreset(created.sessionId, desiredPerm)
            _activePermissionPreset.value = effective
            if (effective != desiredPerm) {
                _toasts.tryEmit("受当前项目或宿主策略限制，当前会话权限已调整为「${permissionPresetDisplayLabel(effective)}」")
            }
        }.onFailure { Log.w(TAG, "apply default permission preset $desiredPerm failed: ${it.message}") }
    }
    selectSession(created.sessionId, initialCwd = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(context, effectiveCwd).takeIf { it.isNotBlank() })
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
    return enrichMessagesWithTurnCosts(transcript.toChatMessages())
}

internal fun DshBackendService.resetForNewChatImpl() {
    runtimeFailures.entries.value[""]?.let { runtimeFailures.dismiss("", it) }
    followJob?.cancel()
    followJob = null
    activeTranscript = null
    pendingWorkspaceCwd = null
    pendingOptimisticMessage = null
    _currentConversation.value = null
    _error.value = null
    _messages.value = emptyList()
    _queuedMessages.value = emptyList()
    _isStreaming.value = false
    _planModeActive.value = false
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

internal fun DshBackendService.selectSessionImpl(sessionId: String, initialCwd: String? = null) {
    val conv = _conversations.value.firstOrNull { it.id == sessionId }
        ?: Conversation(
            id = sessionId, title = DEFAULT_SESSION_TITLE, sessionId = sessionId, agent = AgentKind.DSH,
            workspaceUri = initialCwd?.let { ai.antigem.data.agent.workspaceUri(it) }.orEmpty(),
            workingDirectory = initialCwd
        )
    _currentConversation.value = conv.copy(hasUnread = false)
    _error.value = null
    _runState.value = AgentRunSnapshot.IDLE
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
): Result<String> = withRpc(replaySafe = false) { client ->
    check(expectedSession == null || _currentConversation.value?.id == expectedSession) { "SESSION_CHANGED" }
    _error.value = null
    val sessionId = expectedSession ?: _currentConversation.value?.id ?: createAndSelectSession().getOrThrow()
    if (images.isNotEmpty()) {
        val queue = pendingLocalSentImages.getOrPut(sessionId) { ArrayDeque() }
        synchronized(queue) { queue.addLast(images) }
    }
    val requestId = java.util.UUID.randomUUID().toString()
    val origins = activeTranscript?.takeIf { it.conversationId == sessionId }?.fileLinks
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
    if (sessionId != _currentConversation.value?.id) return@withRpc reqId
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

/**
 * Permanently saves the default DSH permission preset in local preferences, syncs it to
 * DSH's official `permission.defaultPreset` host setting when connected, and immediately
 * switches the currently open live session (if any) so the change takes effect right away.
 */
internal suspend fun DshBackendService.syncHostDefaultPermissionPreset(client: DshRpcClient, preset: String) {
    if (preset.isBlank()) return
    runCatching {
        val permNs = client.describeSettings().firstOrNull { it.ns == "permission" }
        if (permNs != null) {
            client.mutateSettings(
                ns = "permission",
                ops = listOf(DshSettingsOp.Set(listOf("defaultPreset"), JsonPrimitive(preset))),
                expectedRevision = permNs.revision
            )
        }
    }.onFailure { Log.w(TAG, "sync permission.defaultPreset=$preset failed: ${it.message}") }
}

internal suspend fun DshBackendService.setDefaultPermissionPresetImpl(preset: String): Result<Unit> {
    val trimmed = preset.trim()
    preferences.setDefaultPermissionPreset(trimmed)
    val activeSid = _currentConversation.value?.id?.takeIf { it.isNotBlank() }
    if (trimmed.isNotEmpty()) {
        _activePermissionPreset.value = trimmed
    } else if (activeSid == null) {
        _activePermissionPreset.value = resolvePreferredPermissionPreset()
    }
    val client = rpc ?: return Result.success(Unit)
    return runCatching {
        if (trimmed.isNotEmpty()) {
            syncHostDefaultPermissionPreset(client, trimmed)
            if (activeSid != null) {
                val effective = client.setPermissionPreset(activeSid, trimmed)
                _activePermissionPreset.value = effective
                activeTranscript?.setLocalPermissionPreset(effective)
                if (effective != trimmed) {
                    preferences.setDefaultPermissionPreset(effective)
                    _toasts.tryEmit("受当前项目或宿主策略限制，权限已调整为「${permissionPresetDisplayLabel(effective)}」")
                }
            }
        }
        Unit
    }.onFailure { err ->
        _toasts.tryEmit("更新默认权限失败：${err.message ?: "未知错误"}")
    }
}

internal suspend fun DshBackendService.setPermissionPresetImpl(preset: String): Result<Unit> {
    val trimmed = preset.trim()
    if (trimmed.isEmpty()) return Result.success(Unit)
    preferences.setDefaultPermissionPreset(trimmed)
    _activePermissionPreset.value = trimmed
    val client = rpc ?: return Result.success(Unit)
    val sessionId = _currentConversation.value?.id?.takeIf { it.isNotBlank() }
    if (sessionId == null) {
        // Draft chat: keep local selection without spawning an empty ghost session.
        syncHostDefaultPermissionPreset(client, trimmed)
        return Result.success(Unit)
    }
    return runCatching {
        val effective = client.setPermissionPreset(sessionId = sessionId, preset = trimmed)
        _activePermissionPreset.value = effective
        if (effective != trimmed) {
            preferences.setDefaultPermissionPreset(effective)
            _toasts.tryEmit("受当前项目或宿主策略限制，权限已调整为「${permissionPresetDisplayLabel(effective)}」")
        }
        if (_currentConversation.value?.id == sessionId) {
            activeTranscript?.setLocalPermissionPreset(effective)
        }
        syncHostDefaultPermissionPreset(client, effective)
        Unit
    }.onFailure { err ->
        _toasts.tryEmit("切换权限失败：${err.message ?: "未知错误"}")
    }
}

internal suspend fun DshBackendService.selectAgentPresetImpl(presetId: String, sessionId: String?): Result<Unit> = withRpc { client ->
    val trimmed = presetId.trim()
    if (trimmed.isEmpty()) return@withRpc
    if (!canSelectAgentPreset(sessionId)) return@withRpc
    client.selectAgentPreset(trimmed)
    if (!canSelectAgentPreset(sessionId)) return@withRpc
    _activeAgentPreset.value = trimmed
    refreshPresets()
}.onFailure { err ->
    _toasts.tryEmit("切换预设失败：${err.message ?: "未知错误"}")
}

internal suspend fun DshBackendService.changeComposerPlanMode(conversationId: String, planning: Boolean) {
    val chat = _currentConversation.value?.takeIf { it.id == conversationId && !it.readOnly } ?: return
    val nativeId = chat.sessionId.takeIf { it.isNotBlank() } ?: return
    if (!connected.value || isStreaming.value || planModeActive.value == planning) return
    withRpc(replaySafe = false) { client ->
        if (client.listCommands(nativeId).none { it.name.equals("plan", ignoreCase = true) }) return@withRpc
        val current = _currentConversation.value ?: return@withRpc
        if (rpc !== client || current.id != chat.id || current.sessionId != nativeId ||
            current.readOnly || isStreaming.value || planModeActive.value == planning
        ) return@withRpc
        client.executeCommand(nativeId, if (planning) "/plan" else "/plan off")
    }.onFailure {
        if (_currentConversation.value?.id == conversationId) {
            _toasts.tryEmit(it.message ?: context.getString(ai.antigem.core.resources.R.string.dsh_plan_switch_failed))
        }
    }
}

/** Leaves DSH plan mode via the official `/plan off` host command. */
internal suspend fun DshBackendService.exitPlanModeImpl(): Result<Unit> = withRpc { client ->
    val sessionId = _currentConversation.value?.id ?: return@withRpc
    client.executeCommand(sessionId, "/plan off")
    _planModeActive.value = false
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

/**
 * Rewinds to right before [messageId] by forking the session at `seq - 1` and returns
 * the original user text for restoration into the composer.
 */
internal suspend fun DshBackendService.editMessageImpl(messageId: String): Result<String> = withRpc { client ->
    val sessionId = _currentConversation.value?.id ?: throw IllegalStateException("无活动 DSH 会话")
    val userMsg = _messages.value.firstOrNull { it.id == messageId && it.role == MessageRole.USER }
        ?: throw IllegalStateException("未找到可编辑的用户消息")
    val atSeq = ((userMsg.sequence ?: 1) - 1).coerceAtLeast(0)
    val forkedId = client.forkSession(sessionId = sessionId, atSeq = atSeq)
    if (forkedId.isBlank()) throw IllegalStateException("DSH 回退分叉失败")
    refreshCatalogAndSessions()
    selectSession(forkedId)
    userMsg.content
}.onFailure { e ->
    _error.value = e.message
}

internal suspend fun DshBackendService.stopStreamingImpl() {
    val client = rpc ?: return
    val sessionId = _currentConversation.value?.id ?: return
    runCatching { client.cancelSession(sessionId) }
    activeTranscript?.markInterrupted()
    _isStreaming.value = false
    refreshRunState(sessionId)
}

internal suspend fun DshBackendService.selectModelImpl(compositeModelId: String, reasoningEffort: String? = null): Result<Unit> = withRpc { client ->
    val parts = compositeModelId.split(':', limit = 2)
    require(parts.size == 2) { "模型 ID 格式应为 provider:model" }
    val (provider, model) = parts
    val requestedEffort = reasoningEffort ?: preferences.reasoningEffort.value.takeIf { it.isNotBlank() }
    val effectiveEffort = resolveValidatedReasoningEffort(
        compositeModelId = compositeModelId,
        requestedEffort = requestedEffort,
        notifyOnAdjust = true
    )
    preferences.setSelectedModel(compositeModelId)
    if (effectiveEffort != null) {
        preferences.setReasoningEffort(effectiveEffort)
    }
    _selectedModelId.value = compositeModelId

    val sessionId = _currentConversation.value?.id ?: return@withRpc
    client.selectModel(sessionId, provider = provider, model = model, reasoningEffort = effectiveEffort)
}.onFailure { err ->
    _toasts.tryEmit("切换模型或推理档位失败：${err.message ?: "未知错误"}")
}

internal suspend fun DshBackendService.setReasoningEffortImpl(effort: String): Result<Unit> {
    val activeModel = _selectedModelId.value.takeIf { it.contains(':') }
    if (activeModel == null) {
        preferences.setReasoningEffort(effort)
        return Result.success(Unit)
    }
    return selectModel(activeModel, reasoningEffort = effort)
}

internal suspend fun DshBackendService.respondApprovalImpl(eventId: String, allow: Boolean, reason: String? = null): Result<Unit> = withRpc { client ->
    client.respondApproval(
        eventId = eventId,
        decision = if (allow) "allowed-once" else "rejected"
    )
    _pendingApprovals.value = _pendingApprovals.value.filterNot { it.eventId == eventId }
    refreshConversationBadges()
}

/** Approves the current call once and switches the session permission preset (e.g. `auto`). */
internal suspend fun DshBackendService.approveAndSwitchPermissionPresetImpl(
    eventId: String,
    sessionId: String,
    preset: String = "auto"
): Result<Unit> = withRpc { client ->
    client.respondApproval(eventId = eventId, decision = "allowed-once")
    _pendingApprovals.value = _pendingApprovals.value.filterNot { it.eventId == eventId }
    refreshConversationBadges()
    val sid = sessionId.ifBlank { _currentConversation.value?.id.orEmpty() }
    if (sid.isNotBlank()) {
        runCatching {
            val effective = client.setPermissionPreset(sid, preset)
            _activePermissionPreset.value = effective
            if (_currentConversation.value?.id == sid) {
                activeTranscript?.setLocalPermissionPreset(effective)
            }
        }.onFailure { Log.w(TAG, "setPermissionPreset($preset) failed: ${it.message}") }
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
    _pendingQuestions.value = _pendingQuestions.value.filterNot { it.eventId == request.eventId }
    refreshConversationBadges()
}

internal suspend fun DshBackendService.rejectQuestionImpl(request: DshUserQuestionRequest): Result<Unit> = withRpc { client ->
    runCatching { client.rejectUserQuestionWaterfall(eventId = request.eventId) }
    _pendingQuestions.value = _pendingQuestions.value.filterNot { it.eventId == request.eventId }
    refreshConversationBadges()
}

internal suspend fun DshBackendService.renameSessionImpl(sessionId: String, title: String): Result<String> = withRpc { client ->
    val updated = client.renameSession(sessionId, title)
    refreshCatalogAndSessions()
    updated
}

internal suspend fun DshBackendService.setSessionArchivedImpl(sessionId: String, archived: Boolean): Result<Unit> = withRpc { client ->
    if (archived) client.archiveSession(sessionId, stopActivity = true)
    else client.unarchiveSession(sessionId)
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
        val def = catalog.defaultSelection?.compositeId ?: models.firstOrNull()?.id.orEmpty()
        if (def.isNotBlank()) _selectedModelId.value = def
    } else if (!currentSelected.contains(':')) {
        models.firstOrNull {
            it.id.substringAfter(':', it.id).equals(currentSelected, ignoreCase = true)
        }?.let { matched ->
            _selectedModelId.value = matched.id
        }
    }
    if (preferences.reasoningEffort.value.isBlank()) {
        catalog.defaultSelection?.reasoningEffort?.takeIf { it.isNotBlank() }?.let {
            preferences.setReasoningEffort(it)
        }
    }
    if (_selectedModelId.value.isNotBlank()) {
        resolveValidatedReasoningEffort(
            compositeModelId = _selectedModelId.value,
            requestedEffort = preferences.reasoningEffort.value.takeIf { it.isNotBlank() },
            notifyOnAdjust = false
        )
    }
}
