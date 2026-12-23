package ai.antigem.data.agent.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.opencode.str
import kotlinx.serialization.json.JsonObject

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

internal fun projectCodexModeControl(
    id: String?, observed: Boolean?, staged: Boolean?, presets: List<JsonObject>?, text: (Int) -> String,
): AgentControl {
    val ids = codexModeChoices(id, observed == true || staged == true, presets)
    val modes = if (ids.isNotEmpty()) listOf("inherit") + ids else ids
    val observedId = observed?.let(::codexModeSelection)
    val nextId = if (observed == null || staged != null) codexModeSelection(staged) else null
    return AgentControl("mode", text(R.string.agent_control_mode),
        observedId,
        modes.map {
            val label = when (it) {
                "plan" -> R.string.quick_permission_plan
                "build" -> R.string.codex_control_execute
                else -> R.string.agclio_native_chat_codex_follow_session
            }
            AgentControlChoice(it, text(label),
                if (it == "plan" && presets == null) text(R.string.composer_applies_on_send) else "")
        },
        category = "mode", transition = codexPreparedTransition(nextId?.takeIf { it in modes && it != observedId }))
}

/** All user mode actions stage the same current-chat state, not a second slash-mode flag. */
internal fun CodexSessionFacade.selectCodexMode(expectedId: String?, choice: String): Boolean {
    val conv = currentConversation.value?.takeIf { it.id == expectedId && isFocusedNativeChat(it) && !it.readOnly } ?: return false
    val presets = focusedCodexModePresets()
    val preset = presets?.firstOrNull { it.codexModeId() == choice }
    val model = preset.str("model")?.takeIf { it.isNotBlank() }
    val selectable = choice == "inherit" || choice == "build" && choice in codexModeChoices(conv.id, currentCodexPlan(conv.id), presets) ||
        choice == "plan" && codexCanStagePlan(conv.id, presets)
    if (!selectable ||
        (model != null && model != _selectedModelId.value && availableModels.value.none { it.id == model })) {
        _toasts.tryEmit(application.getString(R.string.codex_mode_unavailable))
        return false
    }
    if (currentConversation.value?.id != conv.id) return false
    if (model != null && model != _selectedModelId.value) selectModelImpl(model, persistPreference = false)
    val id = _selectedModelId.value
    codexPresetEffort(preset, id, modelEfforts[id].orEmpty())?.let {
        stageCodexEffort(conv, id, it)
    }
    planSelectionRevision.incrementAndGet()
    _planMode.value = if (choice == "inherit") null
        else CodexPlanChoice(preparedCodexScope(conv), choice == "plan")
    return true
}

internal fun CodexSessionFacade.focusedCodexModePresets(): List<JsonObject>? =
    nativeModePresets.value.takeIf { modelCatalogOwner?.first == modelCatalogScope() }

internal fun codexModeSelection(plan: Boolean?): String = when (plan) {
    true -> "plan"
    false -> "build"
    null -> "inherit"
}

// Native Option<Option<Effort>> serializes an absent mask as JSON null, not as an App-side reset.
internal fun codexPresetEffort(preset: JsonObject?, model: String, allowed: List<String>): String? =
    preset.str("reasoning_effort")?.takeIf { it.isNotBlank() && (model.isBlank() || it in allowed) }

internal fun codexPlanPrompt(command: String): String? =
    command.takeIf { it.startsWith("/plan", ignoreCase = true) && (it.length == 5 || it[5].isWhitespace()) }
        ?.drop(5)?.trim()

internal fun codexStartedModel(selected: String, response: JsonObject?): String =
    response.str("model")?.takeIf { it.isNotBlank() } ?: selected
