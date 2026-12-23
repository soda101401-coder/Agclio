package ai.antigem.data.agent.claude

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentControlScope

/** Display the native user settings and CLI catalog. A draft override never writes these defaults. */
internal fun projectClaudeChatDefaults(
    defaults: ClaudeChatDefaults?,
    models: List<ClaudeModelInfo>,
    version: String?,
): List<AgentControl> {
    if (defaults == null || models.isEmpty()) return emptyList()
    val enabled = models.filterNot { it.disabled }.distinctBy { it.value }
    val modelDefault = enabled.firstOrNull { it.value == "default" }
    val nativeModels = enabled.filter { it.value.isNotBlank() && it.value != "default" }
    val modelChoices = listOf(AgentControlChoice("default", "Default", modelDefault?.description.orEmpty())) +
        nativeModels.map { AgentControlChoice(it.value, it.displayName.ifBlank { it.value }, it.description) }
    val selected = defaults.model ?: "default"
    return buildList {
        add(AgentControl("model", "Default model", selected, modelChoices,
            placement = AgentControlPlacement.SETTINGS, scope = AgentControlScope.GLOBAL, confirmedWrite = true, category = "model"))
        val (key, model) = defaultEffortModel(defaults, nativeModels) ?: return@buildList
        if (!versionSupportsClaudeSavedEffort(version, defaults.effort_min_version)) return@buildList
        val efforts = model.supportedEffortLevels.filter { it in defaults.persisted_efforts }.distinct()
        if (efforts.isNotEmpty()) add(AgentControl("effort", "Default effort",
            defaults.effort_by_model[key] ?: "default",
            listOf(AgentControlChoice("default", "Default")) + efforts.map { AgentControlChoice(it, it) },
            placement = AgentControlPlacement.SETTINGS, scope = AgentControlScope.GLOBAL, confirmedWrite = true, category = "thought_level"))
    }
}

/** Use only the model identity reported by the CLI; do not manufacture an ID from a label. */
internal fun defaultEffortModel(defaults: ClaudeChatDefaults, models: List<ClaudeModelInfo>): Pair<String, ClaudeModelInfo>? {
    val id = defaults.model?.takeIf { it != "default" } ?: return null
    val model = models.firstOrNull { !it.disabled && it.value != "default" && (it.value == id || it.resolvedModel == id) }
        ?: return null
    val key = model.resolvedModel?.removeSuffix("[1m]")?.takeIf(String::isNotBlank) ?: return null
    return key to model
}

private fun versionSupportsClaudeSavedEffort(version: String?, minimum: List<Int>): Boolean {
    if (minimum.size != 3) return false
    val word = version?.trim()?.substringBefore(' ')?.removePrefix("v") ?: return false
    val parts = word.substringBefore('+').substringBefore('-').split('.')
    if (parts.size != 3) return false
    for (i in 0..2) {
        val number = parts[i].toIntOrNull() ?: return false
        if (number != minimum[i]) return number > minimum[i]
    }
    return '-' !in word.substringBefore('+')
}
