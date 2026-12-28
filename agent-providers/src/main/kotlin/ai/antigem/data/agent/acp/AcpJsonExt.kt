package ai.antigem.data.agent.acp

import ai.antigem.data.json.obj as jsonObj
import ai.antigem.data.json.str as jsonStr
import ai.antigem.data.json.strictString
import kotlinx.serialization.json.JsonObject

internal fun JsonObject.obj(key: String): JsonObject? = jsonObj(key)
internal fun JsonObject.text(key: String): String? = jsonStr(key)
internal fun JsonObject.string(key: String): String? = strictString(key)
