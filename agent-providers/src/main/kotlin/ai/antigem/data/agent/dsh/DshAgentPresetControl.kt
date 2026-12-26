package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentControlType
import ai.antigem.protocol.dsh.DshAgentPreset
import kotlinx.coroutines.sync.withLock

/** Agent composition only, never the independent permission preset. */
internal data class DshAgentPresetLock(val sessionId: String, val presetId: String?) {
    fun forSession(id: String?) = takeIf { sessionId == id }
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
