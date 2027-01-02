package com.agclio.data.session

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
