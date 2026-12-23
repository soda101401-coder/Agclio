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

internal fun JsonObject.withDshDraft(draft: JsonObject?): JsonObject =
    if (draft.isNullOrEmpty()) this else JsonObject(this + ("dshDraft" to draft))
