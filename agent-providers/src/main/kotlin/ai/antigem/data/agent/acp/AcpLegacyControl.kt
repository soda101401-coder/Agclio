package ai.antigem.data.agent.acp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun JsonObject.withLegacyCurrentMode(value: String): JsonObject? {
    val modes = obj("modes") ?: return null
    return JsonObject(this + ("modes" to JsonObject(modes + ("currentModeId" to JsonPrimitive(value)))))
}
