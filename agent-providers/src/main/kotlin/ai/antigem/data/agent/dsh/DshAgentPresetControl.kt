package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentControlType
import ai.antigem.protocol.dsh.DshAgentPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Agent composition only, never the independent permission preset. */
internal data class DshAgentPresetLock(val sessionId: String, val presetId: String?) {
    fun forSession(id: String?) = takeIf { sessionId == id }
}

internal fun dshAgentPresetLock(sessionId: String, values: JsonObject?): DshAgentPresetLock? {
    val selectable = values?.get("agentPresetSelectable") as? JsonPrimitive ?: return null
    if (sessionId.isBlank() || selectable.isString || selectable.booleanOrNull != false) return null
    val preset = (values["agentPreset"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    return DshAgentPresetLock(sessionId, preset)
}

internal fun dshAgentPresetControl(
    presets: List<DshAgentPreset>,
    active: String,
    lock: DshAgentPresetLock?,
    draft: Boolean,
): AgentControl? {
    if (lock != null) {
        val name = presets.firstOrNull { it.id == lock.presetId }?.let(::agentPresetLabel) ?: lock.presetId
        return AgentControl(
            id = "agent_preset", type = AgentControlType.READ_ONLY, placement = AgentControlPlacement.QUICK,
            label = if (name == null) "预设已固定" else "预设已固定 · $name",
            selectedId = lock.presetId, choices = emptyList()
        )
    }
    if (presets.size <= 1) return null
    return AgentControl(
        id = "agent_preset", label = "预设", placement = AgentControlPlacement.QUICK,
        selectedId = active.takeIf { id -> presets.any { it.id == id } }
            ?: presets.firstOrNull { draft && it.isDefault }?.id,
        choices = presets.map { AgentControlChoice(it.id, agentPresetLabel(it), it.description.orEmpty()) }
    )
}

private fun agentPresetLabel(preset: DshAgentPreset): String = when (preset.id.lowercase()) {
    "standard" -> "标准"
    "ptc", "code" -> "PTC"
    "minimal" -> "极简"
    "cordis", "creator" -> "创造"
    else -> preset.name.ifBlank { preset.id }
}

internal fun DshBackendService.stageDshPreset(id: String, binding: AgentControlBinding?): DshDraftAgentPreset {
    val draft = binding ?: dshControlBinding(_currentConversation.value?.id, "", AgentControlScope.SESSION)
        ?: error("SESSION_CHANGED")
    val owner = draft.owner as? DshDraftControlOwner ?: error("SESSION_CHANGED")
    checkDshControlBinding(draft)
    return DshDraftAgentPreset(owner, draft.workspaceId, id)
}

internal fun DshBackendService.currentDshDraftPreset(preset: DshDraftAgentPreset?): String? {
    val binding = dshControlBinding(_currentConversation.value?.id, "", AgentControlScope.SESSION)
    return preset?.takeIf { it.isFor(binding) }?.id
}

internal suspend fun DshBackendService.selectAgentPresetImpl(
    presetId: String, sessionId: String?, binding: AgentControlBinding?,
): Result<Unit> = runCatching {
    if (presetId.isBlank()) return@runCatching
    sessionControlMutex.withLock {
        check(canSelectAgentPreset(sessionId)) { "SESSION_CHANGED" }
        checkDshControlBinding(binding)
        if (sessionId.isNullOrBlank()) {
            stagedAgentPreset = stageDshPreset(presetId, binding)
            _activeAgentPreset.value = presetId
            return@withLock
        }
        val target = dshSessionTarget(sessionId) ?: error("SESSION_CHANGED")
        val selected = target.client.selectAgentPreset(target.nativeId, presetId)
        withContext(transcriptWorker) {
            if (dshSessionTarget(sessionId) != target) return@withContext
            checkDshControlBinding(binding, matchModel = false)
            val transcript = activeTranscript?.takeIf { it.conversationId == sessionId }
            if (transcript == null || transcript.controlProjection.acceptLegacyPresetAcknowledgement(selected)) {
                _activeAgentPreset.value = selected
            }
        }
    }
}.onFailure { err ->
    if (err is CancellationException) throw err
    if (_currentConversation.value?.id.orEmpty() == sessionId.orEmpty()) {
        _toasts.tryEmit("切换预设失败：${err.message ?: "未知错误"}")
    }
}
