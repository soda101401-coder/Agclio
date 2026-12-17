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

internal fun DshBackendService.recordConfirmedPermission(client: DshRpcClient, sessionId: String, effective: String?) {
    if (effective == null || rpc !== client || _currentConversation.value?.id != sessionId) return
    _activePermissionPreset.value = effective
    activeTranscript?.takeIf { it.conversationId == sessionId }?.setLocalPermissionPreset(effective)
}

internal fun DshBackendService.showAdjustedPermission(effective: String) {
    _toasts.tryEmit("受当前项目或宿主策略限制，权限已调整为「${permissionPresetDisplayLabel(effective)}」")
}

internal suspend fun DshBackendService.setDefaultPermissionPresetImpl(preset: String): Result<Unit> =
    savePermissionSelection(preset.trim(), syncDefaultFirst = true)

internal suspend fun DshBackendService.setPermissionPresetImpl(preset: String): Result<Unit> =
    preset.trim().takeIf { it.isNotEmpty() }?.let { savePermissionSelection(it, syncDefaultFirst = false) }
        ?: Result.success(Unit)

private suspend fun DshBackendService.savePermissionSelection(preset: String, syncDefaultFirst: Boolean): Result<Unit> {
    val sessionId = _currentConversation.value?.id?.takeIf { it.isNotBlank() }
    preferences.setDefaultPermissionPreset(preset)
    if (sessionId == null) _activePermissionPreset.value = preset.ifEmpty { resolvePreferredPermissionPreset() }
    if (preset.isEmpty()) return Result.success(Unit)
    val client = rpc
    if (client == null) {
        if (sessionId != null) _toasts.tryEmit(context.getString(R.string.dsh_preset_session_unconfirmed))
        return Result.success(Unit)
    }
    if (sessionId == null || syncDefaultFirst) syncHostDefaultPermissionPreset(client, preset)
    if (sessionId == null) return Result.success(Unit)
    if (rpc !== client || _currentConversation.value?.id != sessionId) return Result.success(Unit)
    return runCatching {
        val effective = client.setPermissionPreset(sessionId, preset)
        if (rpc !== client || _currentConversation.value?.id != sessionId ||
            preferences.defaultPermissionPreset.value != preset) return@runCatching
        recordConfirmedPermission(client, sessionId, effective)
        if (effective != null && effective != preset) {
            preferences.setDefaultPermissionPreset(effective)
            showAdjustedPermission(effective)
        } else if (effective == null && _activePermissionPreset.value != preset) {
            _toasts.tryEmit(context.getString(R.string.dsh_preset_session_unconfirmed))
        }
        if (!syncDefaultFirst) syncHostDefaultPermissionPreset(client, effective ?: preset)
    }.onFailure {
        if (it is CancellationException) throw it
        if (rpc === client && _currentConversation.value?.id == sessionId &&
            preferences.defaultPermissionPreset.value == preset) {
            _toasts.tryEmit(context.getString(R.string.dsh_preset_session_failed))
            Log.w(TAG, "permission preset switch failed: ${it.message}")
        }
    }
}
