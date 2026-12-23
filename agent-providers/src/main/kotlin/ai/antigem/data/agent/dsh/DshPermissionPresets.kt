package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.protocol.dsh.DshRemoteException
import ai.antigem.protocol.dsh.DshProtocolException
import ai.antigem.data.agent.dsh.DshBackendService.Companion.TAG
import ai.antigem.protocol.dsh.DshSettingsOp
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import kotlinx.serialization.json.JsonPrimitive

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
    }.onFailure {
        if (it is CancellationException) throw it
        Log.w(TAG, "sync permission.defaultPreset=$preset failed: ${it.message}")
    }
}

internal fun DshBackendService.showAdjustedPermission(effective: String) {
    _toasts.tryEmit("受当前项目或宿主策略限制，权限已调整为「${permissionPresetDisplayLabel(effective)}」")
}

internal suspend fun DshBackendService.setDefaultPermissionPresetImpl(preset: String): Result<Unit> {
    val value = preset.trim()
    preferences.setDefaultPermissionPreset(value)
    if (_currentConversation.value == null && stagedPermissionPreset == null) {
        _activePermissionPreset.value = resolvePreferredPermissionPreset()
    }
    if (value.isNotEmpty()) rpc?.let { syncHostDefaultPermissionPreset(it, value) }
    return Result.success(Unit)
}

internal suspend fun DshBackendService.setPermissionPresetImpl(
    preset: String, conversationId: String?, binding: AgentControlBinding?,
): AgentControlWriteState {
    val value = preset.trim()
    if (value.isEmpty()) return AgentControlWriteState.Rejected()
    return try {
        if (conversationId.isNullOrBlank() && _currentConversation.value?.id.isNullOrBlank()) {
            sessionControlMutex.withLock {
                stagedPermissionPreset = stageDshPreset(value, binding)
                _activePermissionPreset.value = value
                AgentControlWriteState.PreparedForNextTurn
            }
        } else {
            val target = dshSessionTarget(conversationId) ?: error("SESSION_CHANGED")
            dshCommandWriteState(executeDshSessionControl(target, "/permission $value", binding))
        }
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: DshConnection.HttpStatusException) {
        if (failure.statusCode == 401 || failure.statusCode == 403) AgentControlWriteState.Rejected(failure.message)
        else AgentControlWriteState.AwaitingNative
    } catch (failure: IOException) {
        AgentControlWriteState.AwaitingNative
    } catch (failure: DshRemoteException) {
        AgentControlWriteState.Rejected(failure.remoteMessage)
    } catch (_: DshProtocolException) {
        AgentControlWriteState.AwaitingNative
    } catch (_: IllegalArgumentException) {
        // Kotlinx also uses this for a JSON response with the wrong top-level shape.
        AgentControlWriteState.AwaitingNative
    } catch (failure: IllegalStateException) {
        if (failure.message == "SESSION_CHANGED") AgentControlWriteState.Rejected(failure.message)
        else AgentControlWriteState.AwaitingNative
    }
}

internal fun DshBackendService.permissionPresetDisplayLabel(id: String): String = when (id.lowercase()) {
    "read-only", "readonly" -> "只读"
    "workspace-write" -> "工作区写入"
    "auto" -> "自动"
    "full-access", "danger-full-access" -> "完全访问"
    else -> _permissionPresets.value.firstOrNull { it.id == id }?.label ?: id
}
