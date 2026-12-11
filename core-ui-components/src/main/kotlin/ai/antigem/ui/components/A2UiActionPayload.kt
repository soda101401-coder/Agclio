package ai.antigem.ui.components

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal fun a2UiActionPayload(surfaceId: String, actionName: String, formValues: Map<String, Any>): String =
    buildJsonObject {
        putJsonObject("renderer_to_agent") {
            putJsonObject("userAction") {
                put("surfaceId", surfaceId)
                put("name", actionName)
                put("dataModel", JsonObject(formValues.mapValues { (_, value) ->
                    when (value) {
                        is Boolean -> JsonPrimitive(value)
                        is Number -> JsonPrimitive(value)
                        is List<*> -> JsonArray(value.map { JsonPrimitive(it.toString()) })
                        else -> JsonPrimitive(value.toString())
                    }
                }))
            }
        }
    }.toString()
