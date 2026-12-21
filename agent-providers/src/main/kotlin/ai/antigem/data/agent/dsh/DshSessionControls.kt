package ai.antigem.data.agent.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.dsh.DshBackendService.Companion.TAG
import ai.antigem.protocol.dsh.DshRemoteException
import ai.antigem.protocol.dsh.DshModelSelection
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

internal data class DshSessionCommandTarget(val id: String, val nativeId: String, val client: DshRpcClient)

internal fun DshBackendService.dshSessionTarget(conversationId: String? = _currentConversation.value?.id): DshSessionCommandTarget? {
    val chat = _currentConversation.value?.takeIf { it.id == conversationId && !it.readOnly } ?: return null
    val nativeId = chat.sessionId.takeIf { it.isNotBlank() } ?: return null
    return DshSessionCommandTarget(chat.id, nativeId, rpc ?: return null)
}

private data class DshLiveControlOwner(
    val target: DshSessionCommandTarget, val generation: DshMuxClient.Generation, val accountId: String?,
)

/** Read-only capture: neither choosing a draft nor asking who owns a control starts the CLI. */
internal fun DshBackendService.dshControlBinding(
    conversationId: String?, modelId: String, scope: AgentControlScope,
): AgentControlBinding? {
    val chat = _currentConversation.value
    if (chat?.readOnly == true || chat?.id.orEmpty() != conversationId.orEmpty()) return null
    val accountId = accountState.value.profile?.id
    val catalogDefault = modelCatalog.value.defaultSelection
    val draft = conversationId.isNullOrBlank()
    val currentModel = if (draft) {
        _selectedModelId.value.ifBlank { catalogDefault?.compositeId.orEmpty() }
    } else _sessionControls.value?.displayedModel(conversationId.orEmpty(), catalogDefault)?.compositeId.orEmpty()
    if (currentModel.isNotBlank() && modelId.isNotBlank() && currentModel != modelId) return null
    val target = if (draft) null else dshSessionTarget(conversationId) ?: return null
    val owner = if (target == null) {
        DshDraftControlOwner(currentCacheOrigin(), draftControlIdentity, accountId)
    } else {
        DshLiveControlOwner(target, target.client.mux.generation.value ?: return null, accountId)
    }
    val path = if (draft) dshDraftWorkspacePath() else chat?.workingDirectory ?: chat?.workspaceUri
    val workspace = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(context, path).takeIf { it.isNotBlank() }
    return AgentControlBinding(owner, scope, conversationId, target?.nativeId, workspace, modelId.ifBlank { currentModel })
}

internal fun DshBackendService.checkDshControlBinding(binding: AgentControlBinding?, matchModel: Boolean = true) {
    if (binding == null) return
    val current = dshControlBinding(binding.conversationId, if (matchModel) binding.modelId else "", binding.scope)
    check(current?.let { if (matchModel) it else it.copy(modelId = binding.modelId) } == binding) { "SESSION_CHANGED" }
}

/** All live plan and permission controls submit one bound native command, without an optimistic write. */
internal suspend fun DshBackendService.executeDshSessionControl(
    target: DshSessionCommandTarget, commandLine: String, binding: AgentControlBinding? = null,
): JsonElement = sessionControlMutex.withLock {
    val reply = executeDshBound(target, { dshSessionTarget(target.id) }) {
        checkDshControlBinding(binding)
        it.client.executeCommand(it.nativeId, commandLine)
    }
    val result = dshCommandWriteState(reply)
    if (result is AgentControlWriteState.Rejected) {
        throw DshRemoteException("commands/rejected", result.reason ?: "DSH command rejected")
    }
    reply
}

internal suspend fun DshBackendService.changeComposerPlanMode(
    conversationId: String, planning: Boolean, binding: AgentControlBinding? = null,
): Result<Unit> {
    val target = dshSessionTarget(conversationId) ?: return Result.failure(IllegalStateException("SESSION_CHANGED"))
    return runCatching {
        executeDshSessionControl(target, if (planning) "/plan" else "/plan off", binding)
        Unit
    }.onFailure {
        if (it is CancellationException) throw it
        if (dshSessionTarget(conversationId) == target) {
            _toasts.tryEmit(it.message ?: context.getString(R.string.dsh_plan_switch_failed))
        }
    }
}

internal suspend fun DshBackendService.observeDshSessionControls(sessionId: String, transcript: DshTranscript) {
    val target = dshSessionTarget(sessionId) ?: return
    val client = target.client
    val args = client.requestArgs { put("sessionId", target.nativeId) }
    try {
        client.watchStream("session/observeProjections", args) { it as? JsonObject }.collect { frame ->
            if (dshSessionTarget(sessionId) != target || activeTranscript !== transcript) return@collect
            val projection = transcript.controlProjection
            val changed = when (frame.str("type")) {
                "ready" -> {
                    // Subscribe first; updates queued during the read carry their own sequence.
                    val baseline = client.call("session/projections", args) as? JsonObject
                    if (dshSessionTarget(sessionId) != target || activeTranscript !== transcript) return@collect
                    baseline?.let(projection::acceptBaseline) == true
                }
                "projection" -> projection.acceptChange(frame)
                else -> false
            }
            if (changed) publishDshSessionControls(sessionId, transcript)
        }
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: DshRemoteException) {
        if (failure.code != "gateway/invocation-unavailable") {
            Log.w(TAG, "DSH session projection failed: ${failure.message}")
        }
        // Only an unimplemented endpoint uses the original follow baseline/events without a retry.
    } catch (failure: Exception) {
        Log.w(TAG, "DSH session projection interrupted: ${failure.message}")
    }
}

internal fun DshBackendService.publishDshSessionControls(sessionId: String, transcript: DshTranscript) {
    if (_currentConversation.value?.id != sessionId || activeTranscript !== transcript) return
    val projection = transcript.controlProjection
    _sessionControls.value = DshSessionControlState(sessionId, projection.plan, projection.model, projection.modelKnown)
    _activePermissionPreset.value = transcript.currentPermissionPreset.orEmpty()
    _activeAgentPreset.value = projection.agentPreset.orEmpty()
    agentPresetLock.value = transcript.agentPresetLock
}

internal suspend fun DshBackendService.selectModelImpl(
    compositeModelId: String, reasoningEffort: String?, conversationId: String?, binding: AgentControlBinding?,
): Result<Unit> = changeDshModelSelection(conversationId, compositeModelId, reasoningEffort, expectedModel = null, binding = binding)

internal suspend fun DshBackendService.setReasoningEffortImpl(
    effort: String, conversationId: String?, expectedModel: String, binding: AgentControlBinding?,
): Result<Unit> = changeDshModelSelection(conversationId, expectedModel, effort, expectedModel = expectedModel, binding = binding)

private suspend fun DshBackendService.changeDshModelSelection(
    conversationId: String?, model: String, effort: String?, expectedModel: String?, binding: AgentControlBinding?,
): Result<Unit> = runCatching {
    check(_currentConversation.value?.id.orEmpty() == conversationId.orEmpty()) { "SESSION_CHANGED" }
    val target = dshSessionTarget(conversationId)
    check(conversationId.isNullOrBlank() || target != null) { "DSH session is unavailable" }
    sessionControlMutex.withLock {
        fun checkOwner(afterModelWrite: Boolean = false) {
            checkDshControlBinding(binding, matchModel = !afterModelWrite)
            check(_currentConversation.value?.id.orEmpty() == conversationId.orEmpty() &&
                (target == null || dshSessionTarget(target.id) == target)) { "SESSION_CHANGED" }
        }
        checkOwner()
        val current = if (expectedModel == null) null else if (target != null) {
            readDshModelForControl(target).also { checkOwner() }
        } else _selectedModelId.value.ifBlank { modelCatalog.value.defaultSelection?.compositeId.orEmpty() }
        val chosen = dshModelForWrite(model, expectedModel, current)
        if (chosen == null) {
            // Editing only the draft effort (before a model catalog is available).
            preferences.setReasoningEffort(effort.orEmpty())
            return@withLock
        }
        val parts = chosen.split(':', limit = 2)
        require(parts.size == 2) { "模型 ID 格式应为 provider:model" }
        val (provider, name) = parts
        val validatedEffort = resolveValidatedReasoningEffort(
            chosen, effort ?: reasoningEffort.value.ifBlank { null }, notifyOnAdjust = true, draft = target == null,
        )
        val selected = if (target != null) {
            target.client.selectConfirmedModel(target.nativeId, provider, name, validatedEffort).also { checkOwner(afterModelWrite = expectedModel == null) }
        } else DshModelSelection(provider, name, validatedEffort)
        if (target != null) withContext(transcriptWorker) {
            checkOwner(afterModelWrite = expectedModel == null)
            val transcript = activeTranscript?.takeIf { it.conversationId == target.id }
            if (transcript?.controlProjection?.acceptLegacyModelAcknowledgement(selected) == true) {
                publishDshSessionControls(target.id, transcript)
            }
        }
        preferences.setSelectedModel(selected.compositeId)
        preferences.setReasoningEffort(selected.reasoningEffort.orEmpty())
        _selectedModelId.value = selected.compositeId
    }
}.onFailure { failure ->
    if (failure is CancellationException) throw failure
    if (_currentConversation.value?.id.orEmpty() == conversationId.orEmpty()) {
        _toasts.tryEmit("无法切换模型或推理档位：${failure.message ?: "未知错误"}")
    }
}

/** A reasoning change must leave the current model alone even when an earlier write is still reaching the panel. */
private suspend fun DshBackendService.readDshModelForControl(target: DshSessionCommandTarget): String? {
    val client = target.client
    val reply = try {
        client.call("session/projections", client.requestArgs { put("sessionId", target.nativeId) }) as? JsonObject
    } catch (failure: DshRemoteException) {
        if (failure.code != "gateway/invocation-unavailable") throw failure
        return _sessionControls.value?.displayedModel(target.id, modelCatalog.value.defaultSelection)?.compositeId
    }
    val baseline = DshSessionControlProjection()
    if (reply == null || !baseline.acceptBaseline(reply) || !baseline.modelKnown) return null
    return (baseline.model ?: modelCatalog.value.defaultSelection)?.compositeId
}
