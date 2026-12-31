package com.agclio.data.session

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal fun dshObject(value: JsonElement?, key: String): JsonObject? =
    (value as? JsonObject)?.get(key) as? JsonObject

internal fun dshText(value: JsonObject?, key: String): String? =
    (value?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

internal fun dshNativeSelectedModel(ext: JsonElement?): String? {
    val selected = dshObject(dshObject(ext, "modelSelection"), "next") ?: return null
    val provider = dshText(selected, "provider") ?: return null
    val model = dshText(selected, "model") ?: return null
    return "$provider:$model"
}

/** A DSH control event is the durable native observation. Do not substitute
 * another conversation's cached defaults while its directory is unavailable. */
internal fun dshObservedControlValue(ext: JsonElement?, id: String): JsonElement? {
    val selected = dshObject(dshObject(ext, "modelSelection"), "next")
    val root = ext as? JsonObject ?: return null
    return when (id) {
        "model" -> dshNativeSelectedModel(ext)?.let(::JsonPrimitive)
        "reasoningEffort" -> if (dshNativeSelectedModel(ext) == null) null
            else selected?.get("reasoningEffort") ?: selected?.get("reasoning_effort") ?: JsonNull
        "permissionPreset" -> dshText(dshObject(ext, "permissions"), "currentValue")?.let(::JsonPrimitive)
        "mode" -> ((dshObject(ext, "plan")?.get("active")) as? JsonPrimitive)?.booleanOrNull
            ?.let { JsonPrimitive(if (it) "plan" else "normal") }
        "agentPreset" -> if ((root["agentPresetSelectable"] as? JsonPrimitive)?.booleanOrNull == false) null
            else ((root["agentPreset"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                ?: dshText(dshObject(ext, "agentPreset"), "id")
                ?: dshText(dshObject(ext, "agentPreset"), "currentValue"))?.let(::JsonPrimitive)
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
internal fun dshModelMutation(model: String, owner: JsonObject?): JsonObject? {
    if (model.isBlank()) return null
    val generation = dshText(owner, "generation") ?: return null
    val values = mapOf("model" to JsonPrimitive(model))
    return when (dshText(owner, "kind")) {
        "hosted" -> {
            val runtimeId = dshText(owner, "runtimeId") ?: return null
            JsonObject(values + mapOf("runtimeId" to JsonPrimitive(runtimeId), "generation" to JsonPrimitive(generation)))
        }
        "direct" -> JsonObject(values) // The bound bridge and Rust endpoint owner carry the direct generation.
        else -> null
    }
}
