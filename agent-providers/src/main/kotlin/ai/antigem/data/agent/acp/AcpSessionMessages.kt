package ai.antigem.data.agent.acp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A session-directed message is not a human prompt. IDs are scoped to a transcript. */
@Serializable
data class AcpSessionMessage(val messageId: String, val fields: JsonObject)

