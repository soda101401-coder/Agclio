package ai.antigem.data.agent.dsh

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

internal data class DshToolReceipt(val callId: String, val output: String, val isError: Boolean)

internal fun JsonObject.dshToolReceiptCallId(): String? =
    (get("message") as? JsonObject)?.str("toolCallId") ?: str("callId") ?: str("id")

/** The native result lives in message; older saved records may carry the fields directly. */
internal fun DshTranscript.readDshToolReceipt(data: JsonObject): DshToolReceipt? {
    val callId = data.dshToolReceiptCallId() ?: return null
    val message = data["message"] as? JsonObject
    val nativeError = data["error"] as? JsonObject
    val legacyFailure = data["failure"]?.takeUnless { it is JsonNull }
    val isError = message?.bool("isError") == true || data.bool("isError") == true ||
        nativeError != null || legacyFailure != null
    val parts = message?.get("content") as? JsonArray
        ?: data["parts"] as? JsonArray ?: data["content"] as? JsonArray
    val output = extractPartsByType(parts, "text").ifBlank {
        nativeError?.str("reason") ?: (legacyFailure as? JsonObject)?.str("message").orEmpty()
    }
    return DshToolReceipt(callId, output, isError)
}
