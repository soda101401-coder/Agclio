package com.agclio.ui.chat

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ModelFamily

/**
 * Paint the current model without selecting one. A missing initial directory is
 * not an instruction to choose a model: the original CLI chooses its default.
 */
internal fun resolveComposerDisplayModel(
    agent: AgentKind?, // null = native ACP, including AGY ACP
    selectedModelId: String,
    savedModelId: String?,
    models: List<AiModel>,
    defaultLabel: String,
    knownModelNames: Map<String, String> = emptyMap(),
): AiModel {
    fun exact(id: String): AiModel? = models.firstOrNull { it.id == id }
    fun aliasOf(id: String): AiModel? = when (agent) {
        AgentKind.DSH -> if (':' !in id) models.singleOrNull {
            it.id.substringAfter(':').equals(id, ignoreCase = true)
        } else null
        AgentKind.AGY -> models.singleOrNull { it.key.isNotBlank() && it.key.equals(id, ignoreCase = true) }
        else -> null
    }
    fun hasReadableLabel(id: String): Boolean {
        val matched = exact(id) ?: aliasOf(id)
        if (matched != null) {
            return matched.displayName.isNotBlank() && !isInternalPlaceholderModelId(matched.displayName)
        }
        val known = knownModelNames[id]
        return !known.isNullOrBlank() && !isInternalPlaceholderModelId(known)
    }
    fun knownId(id: String?): String? = id?.takeIf {
        it.isNotBlank() &&
            (!isInternalPlaceholderModelId(it) || hasReadableLabel(it)) &&
            (it != "default" || exact(it) != null)
    }
    val id = knownId(selectedModelId) ?: knownId(savedModelId)
    if (id == null) {
        return models.singleOrNull { it.isDefault }
            ?: AiModel("", defaultLabel, family = ModelFamily.OTHER, supportsThinking = false)
    }
    exact(id)?.let { return it }
    aliasOf(id)?.let { return it }

    // An observed historical model remains identifiable if its directory is
    // momentarily unavailable. Do not replace it with another model or a spinner.
    val label = knownModelNames[id]?.takeIf(String::isNotBlank) ?: when (agent) {
        AgentKind.OPENCODE -> id.substringAfter('/')
        AgentKind.DSH -> id.substringAfter(':')
        else -> id
    }
    val family = when {
        id.contains("claude", ignoreCase = true) || agent == AgentKind.CLAUDE -> ModelFamily.CLAUDE
        id.contains("gemini", ignoreCase = true) -> ModelFamily.GEMINI
        else -> ModelFamily.OTHER
    }
    return AiModel(id, label, family = family, supportsThinking = false)
}
