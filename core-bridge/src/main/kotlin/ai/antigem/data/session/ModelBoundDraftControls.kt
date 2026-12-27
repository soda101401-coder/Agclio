package ai.antigem.data.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Only offer variations advertised by the selected model's own Rust/native catalog. */
internal fun projectModelBoundDraftControls(catalog: ProviderControlCatalog, selectedModel: String): List<ConfigOption> {
    val options = catalog.configOptions
    if (catalog.provider !in setOf(ProviderId.CLAUDE, ProviderId.CODEX, ProviderId.OPENCODE, ProviderId.DSH, ProviderId.AGY)) return options
    fun JsonElement?.obj() = this as? JsonObject
    fun JsonElement?.text() = (this as? JsonPrimitive)?.contentOrNull
    fun JsonElement?.bool() = (this as? JsonPrimitive)?.booleanOrNull
    fun JsonElement?.rows(): List<JsonElement> = (this as? JsonArray).orEmpty()
    fun JsonElement?.id() = obj()?.let { it["id"].text() ?: it["value"].text() } ?: text()

    val baseModel = options.firstOrNull { it.id == "model" } ?: return options
    val entries = baseModel.choices.filterIsInstance<JsonObject>()
    val observedModel = baseModel.value.text() ?: entries.singleOrNull {
        it["isDefault"].bool() == true || it["native"].obj()?.get("isDefault").bool() == true
    }.id()
    val modelId = selectedModel.ifBlank { observedModel.orEmpty() }
    val model = entries.singleOrNull { it.id() == modelId }
        ?: entries.singleOrNull { it["catalogKey"].text() == modelId }
    val native = model?.get("native").obj()
    val result = options.associateByTo(linkedMapOf()) { it.id }
    if (catalog.provider == ProviderId.AGY) {
        model?.id()?.let { result["model"] = baseModel.copy(value = JsonPrimitive(it)) }
    }
    fun project(id: String, category: String, label: String, choices: List<JsonElement>,
        defaults: JsonElement = JsonNull, type: String = "select") {
        if (choices.isEmpty()) {
            result.remove(id)
            return
        }
        val prior = result[id]
        val value = if (modelId == observedModel && prior != null && prior.value != JsonNull) prior.value else defaults
        result[id] = (prior ?: ConfigOption(id, category, label)).copy(value = value, choices = choices, controlType = type)
    }
    when (catalog.provider) {
        ProviderId.CLAUDE -> {
            project("effort", "thought_level", "Effort", native?.get("supportedEffortLevels").rows())
            result["permission_mode"]?.let { permission ->
                if (native?.get("supportsAutoMode").bool() != true)
                    result[permission.id] = permission.copy(choices = permission.choices.filterNot { it.id() == "auto" })
            }
        }
        ProviderId.CODEX -> {
            val effort = native?.get("supportedReasoningEfforts").rows()
                .mapNotNull { it.obj()?.get("reasoningEffort")?.takeIf { value -> value.text() != null } }
            project("effort", "thought_level", "Reasoning Effort", effort, native?.get("defaultReasoningEffort") ?: JsonNull)
            val tiers = catalog.nativeExt.obj()?.get("serviceTiersByModel").obj()?.get(modelId).rows()
            project("serviceTier", "speed", "Speed", tiers)
        }
        ProviderId.OPENCODE -> {
            val variants = model?.get("variants").rows()
            val reset = buildJsonObject { put("id", "default"); put("label", "Default"); put("value", JsonNull) }
            project("variant", "thought_level", "Variant", if (variants.isEmpty()) emptyList() else listOf(reset) + variants)
        }
        ProviderId.DSH -> project("reasoningEffort", "thought_level", "Reasoning",
            model?.get("reasoningEfforts").rows(), model?.get("defaultReasoningEffort") ?: JsonNull)
        ProviderId.AGY -> project("thinking", "reasoning", "Thinking",
            if (native?.get("supportsThinking").bool() == true) listOf(JsonPrimitive(true), JsonPrimitive(false)) else emptyList(),
            type = "boolean")
        else -> Unit
    }
    return result.values.toList()
}
