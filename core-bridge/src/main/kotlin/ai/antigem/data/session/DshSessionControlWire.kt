package ai.antigem.data.session

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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
