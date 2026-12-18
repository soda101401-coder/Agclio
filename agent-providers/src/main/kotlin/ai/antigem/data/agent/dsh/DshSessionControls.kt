package ai.antigem.data.agent.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshBackendService.Companion.TAG
import ai.antigem.protocol.dsh.DshRemoteException
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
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
    projection.agentPreset?.let { _activeAgentPreset.value = it }
    agentPresetLock.value = transcript.agentPresetLock
}
