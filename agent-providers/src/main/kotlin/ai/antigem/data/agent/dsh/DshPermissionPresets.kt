package ai.antigem.data.agent.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshBackendService.Companion.TAG
import ai.antigem.protocol.dsh.DshSettingsOp
import android.util.Log
import kotlinx.coroutines.CancellationException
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

internal suspend fun DshBackendService.setPermissionPresetImpl(preset: String, conversationId: String?): Result<Unit> {
    val value = preset.trim()
    if (value.isEmpty()) return Result.success(Unit)
    if (conversationId.isNullOrBlank() && _currentConversation.value?.id.isNullOrBlank()) {
        stagedPermissionPreset = DshDraftAgentPreset(currentCacheOrigin(), value)
        _activePermissionPreset.value = value
        return Result.success(Unit)
    }
    val target = dshSessionTarget(conversationId) ?: return Result.failure(IllegalStateException("SESSION_CHANGED"))
    return runCatching {
        executeDshSessionControl(target, "/permission $value")
        Unit
    }.onFailure {
        if (it is CancellationException) throw it
        if (dshSessionTarget(conversationId) == target) {
            _toasts.tryEmit(it.message ?: context.getString(R.string.dsh_preset_session_failed))
        }
    }
}
