package ai.antigem.protocol.acp

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** An explicitly selected ACP v1 value, not an option descriptor or an Agent default. */
data class AcpInitialConfigValue(val configId: String, val value: JsonPrimitive) {
    init {
        require(configId.isNotBlank())
        require(value.isString || value.booleanOrNull != null) { "ACP options use string or boolean values" }
    }

    internal fun toJson() = buildJsonObject {
        put("configId", configId)
        if (!value.isString) put("type", "boolean")
        put("value", value)
    }
}
