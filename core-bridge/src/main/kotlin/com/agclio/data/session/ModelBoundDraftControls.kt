package com.agclio.data.session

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
fun projectModelBoundDraftControls(catalog: ProviderControlCatalog, selectedModel: String, draftDefaults: Boolean = true): List<ConfigOption> {
    val options = catalog.configOptions
    if (catalog.provider !in setOf(ProviderId.CLAUDE, ProviderId.CODEX, ProviderId.OPENCODE, ProviderId.DSH, ProviderId.AGY)) return options
    fun JsonElement?.obj() = this as? JsonObject
    fun JsonElement?.text() = (this as? JsonPrimitive)?.contentOrNull
    fun JsonElement?.bool() = (this as? JsonPrimitive)?.booleanOrNull
    fun JsonElement?.rows(): List<JsonElement> = (this as? JsonArray).orEmpty()
    fun JsonElement?.id() = obj()?.let { it["id"].text() ?: it["value"].text() } ?: text()

    val baseModel = options.firstOrNull { it.id == "model" } ?: return options
    val entries = baseModel.choices.filterIsInstance<JsonObject>()
    val observed = baseModel.value.text() ?: entries.singleOrNull {
        it["isDefault"].bool() == true || it["native"].obj()?.get("isDefault").bool() == true
    }.id()
    fun resolve(id: String?) = entries.singleOrNull { it.id() == id }
        ?: entries.singleOrNull { id != null && it["catalogKey"].text() == id }
    val observedModel = resolve(observed).id() ?: observed
    val requested = selectedModel.ifBlank { observedModel.orEmpty() }
    val model = resolve(requested)
    val modelId = model.id() ?: requested
    val native = model?.get("native").obj()
    val bound = catalog.modelBoundControls[modelId].orEmpty().associateBy { it.id }
    val meta = catalog.modelControlMeta[modelId]
    val result = options.associateByTo(linkedMapOf()) { it.id }
    if (catalog.provider == ProviderId.AGY) {
        model?.id()?.let { result["model"] = baseModel.copy(value = JsonPrimitive(it)) }
    }
    fun allowed(value: JsonElement, choices: List<JsonElement>) = choices.any {
        it == value || it.obj()?.get("id") == value || it.obj()?.get("value") == value
    }
    fun project(id: String, category: String, label: String, legacyChoices: List<JsonElement>,
        defaults: JsonElement = JsonNull, type: String = "select", known: Boolean = false) {
        val structured = bound[id]
        val authorityKnown = when (id) {
            "effort", "reasoningEffort", "variant" -> meta?.effortsKnown
            "thinking" -> meta?.thinkingKnown
            else -> null
        }
        val prior = result[id]
        val advertised = structured?.choices?.takeIf { it.isNotEmpty() }
            ?: if (authorityKnown == true) emptyList() else legacyChoices
        val choices = advertised.map { choice ->
            // Preserve actual native default-selection markers, not old model choices.
            val actualChoice = prior?.choices?.firstOrNull { modelId == observedModel && it.id() == choice.id() }
            val marker = actualChoice.obj()?.get("nativeSelected")
            if (marker != null && choice is JsonObject) JsonObject(choice + ("nativeSelected" to marker)) else choice
        }
        if (choices.isEmpty()) {
            if (known || modelId != observedModel || prior?.choices.isNullOrEmpty()) result.remove(id)
            return
        }
        val actual = prior?.value?.takeIf { modelId == observedModel && it != JsonNull && allowed(it, choices) }
        val default = (structured?.value?.takeUnless { it == JsonNull } ?: defaults).takeIf { draftDefaults && allowed(it, choices) }
        result[id] = (structured ?: prior ?: ConfigOption(id, category, label)).copy(
            value = actual ?: default ?: JsonNull, choices = choices, controlType = structured?.controlType ?: type)
    }
    when (catalog.provider) {
        ProviderId.CLAUDE -> {
            project("effort", "thought_level", "Effort", native?.get("supportedEffortLevels").rows(),
                known = meta?.effortsKnown ?: (native?.get("supportedEffortLevels") is JsonArray))
            result["permission_mode"]?.let { permission ->
                if (native?.get("supportsAutoMode").bool() != true)
                    result[permission.id] = permission.copy(choices = permission.choices.filterNot { it.id() == "auto" })
            }
        }
        ProviderId.CODEX -> {
            val effort = native?.get("supportedReasoningEfforts").rows()
                .mapNotNull { it.obj()?.get("reasoningEffort")?.takeIf { value -> value.text() != null } }
            project("effort", "thought_level", "Reasoning Effort", effort, native?.get("defaultReasoningEffort") ?: JsonNull,
                known = meta?.effortsKnown ?: (native?.get("supportedReasoningEfforts") is JsonArray))
            project("serviceTier", "speed", "Speed", emptyList())
        }
        ProviderId.OPENCODE -> {
            val variants = model?.get("variants").rows()
            val reset = buildJsonObject { put("id", "default"); put("label", "Default"); put("value", JsonNull) }
            project("variant", "thought_level", "Variant", if (variants.isEmpty()) emptyList() else listOf(reset) + variants,
                known = meta?.effortsKnown ?: (model?.get("variants") is JsonArray))
        }
        ProviderId.DSH -> project("reasoningEffort", "thought_level", "Reasoning",
            model?.get("reasoningEfforts").rows(), model?.get("defaultReasoningEffort") ?: JsonNull,
            known = meta?.effortsKnown ?: (model?.get("reasoningEfforts") is JsonArray))
        // AGY selects reasoning tiers via model variants, never a separate boolean thinking switch.
        ProviderId.AGY -> { result.remove("thinking") }
        else -> Unit
    }
    // Consume every structured native row, including controls added upstream.
    bound.values.filter { it.choices.isNotEmpty() }.forEach { option ->
        if (catalog.provider == ProviderId.AGY && option.id == "thinking") return@forEach
        project(option.id, option.category, option.label, emptyList(), type = option.controlType ?: "select")
    }
    return result.values.toList()
}

/** The only absence that can remove an explicitly model-bound row is an authoritative native empty capability. */
private fun ProviderControlCatalog.exactModelKey(model: String): String {
    val choices = configOptions.firstOrNull { it.category == "model" }?.choices.orEmpty().filterIsInstance<JsonObject>()
    fun JsonObject.key(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull
    val row = choices.singleOrNull { it.key("id") == model } ?: choices.singleOrNull { it.key("catalogKey") == model }
    return row?.key("id") ?: model
}

internal fun ProviderControlCatalog.explicitlyUnsupportedControl(model: String, id: String): Boolean {
    if (provider == ProviderId.AGY && id == "thinking") return true
    val key = exactModelKey(model)
    if (modelBoundControls[key].orEmpty().any { it.id == id && it.choices.isNotEmpty() }) return false
    val meta = modelControlMeta[key] ?: return false
    return when (id) {
        "effort", "reasoningEffort", "variant" -> meta.effortsKnown == true
        "thinking" -> meta.thinkingKnown == true
        else -> false
    }
}

/** Previous observations here have the exact same verified session/epoch/model owner.
 * Retain structure for unknown capabilities; never adopt their value as a new native receipt. */
internal fun ProviderControlCatalog.retainKnownModelStructure(previous: ProviderControlCatalog, model: String): ProviderControlCatalog {
    if (model.isBlank()) return this
    val key = exactModelKey(model)
    val present = modelBoundControls[key].orEmpty()
    val old = previous.modelBoundControls[previous.exactModelKey(model)].orEmpty().ifEmpty {
        projectModelBoundDraftControls(previous, model, draftDefaults = false)
            .filter { it.id in setOf("effort", "reasoningEffort", "variant", "thinking") }
    }
    val retained = old.filter { prior ->
        prior.choices.isNotEmpty() && present.none { it.id == prior.id && it.choices.isNotEmpty() } &&
            !explicitlyUnsupportedControl(model, prior.id)
    }.map { it.copy(value = JsonNull) }
    if (retained.isEmpty()) return this
    return copy(modelBoundControls = modelBoundControls + (key to (present.filterNot { row -> retained.any { it.id == row.id } } + retained)))
}

fun ProviderControlCatalog.explicitlyUnsupportedControlIds(model: String): Set<String> =
    setOf("effort", "reasoningEffort", "variant", "thinking").filterTo(mutableSetOf()) { explicitlyUnsupportedControl(model, it) }

/** A Rust-resolved session option receipt may survive unrelated transcript revisions,
 * never a changed control basis, bridge generation, or a not-yet-observed revision. */
internal fun ProviderControlCatalogResponse.canUseSessionOptions(epoch: Long, revision: Long, sameBasis: Boolean): Boolean =
    sessionOptions != null && sameBasis && epoch != 0L && snapshotEpoch == epoch &&
        snapshotRevision?.let { it in 1L..revision } == true
