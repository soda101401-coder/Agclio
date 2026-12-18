package ai.antigem.data.agent.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.opencode.str
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun JsonObject.codexModeId(): String? = when (str("mode")) {
    "default" -> "build"
    "plan" -> "plan"
    else -> null
}

/** An unsent draft may stage a ModeKind while optional discovery is still unknown. */
internal fun codexCanStagePlan(id: String?, presets: List<JsonObject>?): Boolean =
    presets?.any { it.codexModeId() == "plan" } ?: (id?.startsWith("codex-new-") == true)

internal fun codexModeChoices(id: String?, plan: Boolean?, presets: List<JsonObject>?): List<String> =
    (presets.orEmpty().mapNotNull { it.codexModeId() } +
        if (plan == true || codexCanStagePlan(id, presets) && presets == null) listOf("plan", "build") else emptyList())
        .distinct().sortedBy { it != "build" }

internal fun CodexChatBackend.projectCodexModeControl(id: String?, plan: Boolean?, presets: List<JsonObject>?): AgentControl {
    val ids = codexModeChoices(id, plan, presets)
    return AgentControl("mode", application.getString(R.string.agent_control_mode),
        (if (plan == true) "plan" else "build").takeIf { it in ids },
        ids.map {
            AgentControlChoice(it, application.getString(if (it == "plan") R.string.quick_permission_plan else R.string.codex_control_execute),
                if (it == "plan" && presets == null) application.getString(R.string.composer_applies_on_send) else "")
        },
        category = "mode")
}

/** All user mode actions stage the same current-chat state, not a second slash-mode flag. */
internal fun CodexChatBackend.selectCodexMode(expectedId: String?, choice: String): Boolean {
    val conv = currentConversation.value?.takeIf { it.id == expectedId && isFocusedNativeChat(it) && !it.readOnly } ?: return false
    val presets = focusedCodexModePresets()
    val preset = presets?.firstOrNull { it.codexModeId() == choice }
    val model = preset.str("model")?.takeIf { it.isNotBlank() }
    val selectable = choice == "inherit" || choice == "build" && choice in codexModeChoices(conv.id, _planMode.value, presets) ||
        choice == "plan" && codexCanStagePlan(conv.id, presets)
    if (!selectable ||
        (model != null && model != _selectedModelId.value && availableModels.value.none { it.id == model })) {
        _toasts.tryEmit(application.getString(R.string.codex_mode_unavailable))
        return false
    }
    if (currentConversation.value?.id != conv.id) return false
    if (model != null && model != _selectedModelId.value) selectModelImpl(model, persistPreference = false)
    if (preset?.containsKey("reasoning_effort") == true) {
        val effort = preset["reasoning_effort"]
        val id = _selectedModelId.value
        val value = when {
            effort == JsonNull -> ""
            effort is JsonPrimitive && (id.isBlank() || effort.content in modelEfforts[id].orEmpty()) -> effort.content
            else -> null
        }
        if (value != null) {
            effortSelectionRevision.incrementAndGet()
            _effort.value = value
        }
    }
    planSelectionRevision.incrementAndGet()
    _planMode.value = when (choice) { "plan" -> true; "build" -> false; else -> null }
    return true
}

internal fun CodexChatBackend.focusedCodexModePresets(): List<JsonObject>? =
    nativeModePresets.value.takeIf { modelCatalogOwner?.first == modelCatalogScope() }

internal fun codexPlanPrompt(command: String): String? =
    command.takeIf { it.startsWith("/plan", ignoreCase = true) && (it.length == 5 || it[5].isWhitespace()) }
        ?.drop(5)?.trim()

internal fun codexStartedModel(selected: String, response: JsonObject?): String =
    response.str("model")?.takeIf { it.isNotBlank() } ?: selected
