package ai.antigem.data.agent.dsh

import ai.antigem.data.json.int as jsonInt
import ai.antigem.data.json.str as jsonStr
import kotlinx.serialization.json.JsonObject

internal fun JsonObject.str(key: String): String? = jsonStr(key)
internal fun JsonObject.int(key: String): Int? = jsonInt(key)
