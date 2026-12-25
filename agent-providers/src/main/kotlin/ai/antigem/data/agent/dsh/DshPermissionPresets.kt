package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlWriteState

internal suspend fun DshBackendService.setDefaultPermissionPresetImpl(preset: String): Result<Unit> {
    val value = preset.trim()
    preferences.setDefaultPermissionPreset(value)
    if (_currentConversation.value == null && stagedPermissionPreset == null) {
        _activePermissionPreset.value = resolvePreferredPermissionPreset()
    }
    return Result.success(Unit)
}

internal suspend fun DshBackendService.setPermissionPresetImpl(
    preset: String, conversationId: String?, binding: AgentControlBinding?,
): AgentControlWriteState = AgentControlWriteState.Rejected("DSH 尚未连接")
