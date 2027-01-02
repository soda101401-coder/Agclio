package com.agclio.data.session

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class DshControlOwner(
    val kind: String,
    val runtimeId: String?,
    val generation: String,
)

internal fun SessionSnapshot.dshControlOwner(): DshControlOwner? {
    val kind = canonicalMeta.providerPresentation?.dshControls?.ownerKind?.takeIf(String::isNotBlank) ?: return null
    val generation = canonicalMeta.ownerGeneration?.takeIf(String::isNotBlank) ?: return null
    return DshControlOwner(kind = kind, runtimeId = canonicalMeta.runtimeId?.takeIf(String::isNotBlank), generation = generation)
}

internal fun dshNativeSelectedModel(controls: CanonicalDshControls?): String? =
    controls?.selectedModel?.takeIf(String::isNotBlank)

/** A DSH control event is the durable native observation. Do not substitute
 * another conversation's cached defaults while its directory is unavailable. */
internal fun dshObservedControlValue(controls: CanonicalDshControls?, id: String): JsonElement? {
    if (controls == null) return null
    return when (id) {
        "model" -> dshNativeSelectedModel(controls)?.let(::JsonPrimitive)
        "reasoningEffort" -> if (dshNativeSelectedModel(controls) == null) null
            else controls.reasoningEffort?.let(::JsonPrimitive) ?: JsonNull
        "permissionPreset" -> controls.permissionPreset?.takeIf(String::isNotBlank)?.let(::JsonPrimitive)
        "mode" -> controls.planActive?.let { JsonPrimitive(if (it) "plan" else "normal") }
        "agentPreset" -> if (controls.agentPresetSelectable == false) null
            else controls.agentPreset?.takeIf(String::isNotBlank)?.let(::JsonPrimitive)
        else -> null
    }
}

/** A null default is selected only when the current session actually observed it. */
internal fun ConfigOption.withObservedCatalogValue(value: JsonElement?, nativeNullDefault: Boolean): ConfigOption = copy(
    value = value ?: JsonNull,
    choices = choices.map { choice ->
        if (choice !is JsonObject || choice["value"] != JsonNull) choice
        else JsonObject((choice - "nativeSelected") + if (value == JsonNull && nativeNullDefault)
            mapOf("nativeSelected" to JsonPrimitive(true)) else emptyMap())
    },
)

/** Existing model writes must keep the native owner that produced the visible controls. */
internal fun dshModelMutation(model: String, owner: DshControlOwner?): JsonObject? {
    if (model.isBlank() || owner == null) return null
    val generation = owner.generation.takeIf(String::isNotBlank) ?: return null
    val values = mapOf("model" to JsonPrimitive(model))
    return when (owner.kind) {
        "hosted" -> {
            val runtimeId = owner.runtimeId?.takeIf(String::isNotBlank) ?: return null
            JsonObject(values + mapOf("runtimeId" to JsonPrimitive(runtimeId), "generation" to JsonPrimitive(generation)))
        }
        "direct" -> JsonObject(values) // The bound bridge and Rust endpoint owner carry the direct generation.
        else -> null
    }
}
