package com.agclio.data.session

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Pure table lookup over Rust's precomputed [ProviderControlCatalog.modelBoundControls].
 * All provider-specific capability parsing, default resolution, and unsupported-control
 * rules live in Rust (`provider_defaults.rs` / `cold_session_controls.rs`).
 */
fun projectModelBoundDraftControls(
    catalog: ProviderControlCatalog,
    selectedModel: String,
    draftDefaults: Boolean = true,
): List<ConfigOption> {
    val options = catalog.configOptions
    val baseModel = options.firstOrNull { it.id == "model" || it.category == "model" } ?: return options
    fun JsonElement?.obj() = this as? JsonObject
    fun JsonElement?.text() = (this as? JsonPrimitive)?.contentOrNull
    fun JsonElement?.bool() = (this as? JsonPrimitive)?.booleanOrNull
    fun JsonElement?.id() = obj()?.let { it["id"].text() ?: it["value"].text() } ?: text()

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
    val bound = catalog.modelBoundControls[modelId].orEmpty().associateBy { it.id }
    val meta = catalog.modelControlMeta[modelId]
    val allBoundIds = catalog.modelBoundControls.values.flatten().mapTo(mutableSetOf()) { it.id }
    val result = options.associateByTo(linkedMapOf()) { it.id }
    model?.id()?.let { resolvedId ->
        if (baseModel.value.text() != resolvedId && baseModel.choices.any { it.id() == resolvedId }) {
            result[baseModel.id] = baseModel.copy(value = JsonPrimitive(resolvedId))
        }
    }

    fun allowed(value: JsonElement, choices: List<JsonElement>) = choices.any {
        it == value || it.obj()?.get("id") == value || it.obj()?.get("value") == value
    }

    val modelChanged = modelId != observedModel
    val knownUnsupported = catalog.explicitlyUnsupportedControlIds(modelId)
    for (id in result.keys.toList()) {
        if (id == baseModel.id) continue
        val offered = bound[id]?.takeIf { it.choices.isNotEmpty() }
        if (offered == null && (id in knownUnsupported || (modelChanged && id in allBoundIds))) {
            result.remove(id)
        }
    }

    for (structured in bound.values) {
        if (structured.choices.isEmpty() || structured.id in knownUnsupported) continue
        val prior = result[structured.id]
        val choices = structured.choices.map { choice ->
            val actualChoice = prior?.choices?.firstOrNull { !modelChanged && it.id() == choice.id() }
            val marker = actualChoice.obj()?.get("nativeSelected")
            if (marker != null && choice is JsonObject && "nativeSelected" !in choice) {
                JsonObject(choice + ("nativeSelected" to marker))
            } else choice
        }
        val actual = prior?.value?.takeIf { !modelChanged && it != JsonNull && allowed(it, choices) }
        val metaDefault = meta?.defaultEffort?.takeIf {
            structured.id in setOf("effort", "reasoningEffort", "variant")
        }?.let(::JsonPrimitive)
        val default = (structured.value.takeUnless { it == JsonNull } ?: metaDefault)
            ?.takeIf { draftDefaults && allowed(it, choices) }
        result[structured.id] = structured.copy(
            value = actual ?: default ?: JsonNull,
            choices = choices,
            controlType = structured.controlType ?: prior?.controlType ?: "select",
        )
    }
    return result.values.toList()
}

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

fun ProviderControlCatalog.explicitlyUnsupportedControlIds(model: String): Set<String> =
    setOf("effort", "reasoningEffort", "variant", "thinking").filterTo(mutableSetOf()) { explicitlyUnsupportedControl(model, it) }

/** A Rust-resolved session option receipt may survive unrelated transcript revisions,
 * never a changed control basis, bridge generation, or a not-yet-observed revision. */
internal fun ProviderControlCatalogResponse.canUseSessionOptions(epoch: Long, revision: Long, sameBasis: Boolean): Boolean =
    sessionOptions != null && sameBasis && epoch != 0L && snapshotEpoch == epoch &&
        snapshotRevision?.let { it in 1L..revision } == true
