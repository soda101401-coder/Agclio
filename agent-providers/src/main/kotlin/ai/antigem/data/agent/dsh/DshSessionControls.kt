package ai.antigem.data.agent.dsh

import ai.antigem.core.resources.R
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

/** All live plan and permission controls submit one bound native command, without an optimistic write. */
internal suspend fun DshBackendService.executeDshSessionControl(
    target: DshSessionCommandTarget, commandLine: String,
): JsonElement = sessionControlMutex.withLock {
    val reply = executeDshBound(target, { dshSessionTarget(target.id) }) {
        it.client.executeCommand(it.nativeId, commandLine)
    }
    val result = (reply as? JsonObject)?.get("result") as? JsonObject
    if (result?.str("kind") == "error") {
        throw DshRemoteException("commands/rejected", result.str("text") ?: "DSH command rejected")
    }
    reply
}

internal suspend fun DshBackendService.changeComposerPlanMode(conversationId: String, planning: Boolean): Result<Unit> {
    val target = dshSessionTarget(conversationId) ?: return Result.failure(IllegalStateException("SESSION_CHANGED"))
    return runCatching {
        executeDshSessionControl(target, if (planning) "/plan" else "/plan off")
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
    compositeModelId: String, reasoningEffort: String?, conversationId: String?,
): Result<Unit> = changeDshModelSelection(conversationId, compositeModelId, reasoningEffort, expectedModel = null)

internal suspend fun DshBackendService.setReasoningEffortImpl(
    effort: String, conversationId: String?, expectedModel: String,
): Result<Unit> = changeDshModelSelection(conversationId, expectedModel, effort, expectedModel = expectedModel)

private suspend fun DshBackendService.changeDshModelSelection(
    conversationId: String?, model: String, effort: String?, expectedModel: String?,
): Result<Unit> = runCatching {
    check(_currentConversation.value?.id.orEmpty() == conversationId.orEmpty()) { "SESSION_CHANGED" }
    val target = dshSessionTarget(conversationId)
    check(conversationId.isNullOrBlank() || target != null) { "DSH session is unavailable" }
    sessionControlMutex.withLock {
        fun checkOwner() {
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
            chosen, effort ?: reasoningEffort.value.ifBlank { null }, notifyOnAdjust = true,
        )
        val selected = if (target != null) {
            target.client.selectConfirmedModel(target.nativeId, provider, name, validatedEffort).also { checkOwner() }
        } else DshModelSelection(provider, name, validatedEffort)
        if (target != null) withContext(transcriptWorker) {
            checkOwner()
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
