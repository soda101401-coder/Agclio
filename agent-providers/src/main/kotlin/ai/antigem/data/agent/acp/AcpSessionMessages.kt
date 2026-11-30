package ai.antigem.data.agent.acp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A session-directed message is not a human prompt. IDs are scoped to a transcript. */
@Serializable
data class AcpSessionMessage(val messageId: String, val fields: JsonObject)

/** Ordered per-session message projection, shared by live and replay receivers. */
internal class AcpSessionMessages(private val sessionId: String) {
    private val entries = linkedMapOf<String, AcpSessionMessage>()

    fun snapshot(): List<AcpSessionMessage> = entries.values.toList()

    /** Only use for a verified same-session RESUME, which does not replay. */
    fun restoreCached(messages: List<AcpSessionMessage>) {
        check(entries.isEmpty())
        messages.forEach { entries[it.messageId] = it }
    }

    /**
     * Full content replaces previous chunks. Omitted fields are unchanged,
     * null clears them, and chunks never patch participants or message metadata.
     */
    fun accept(envelope: JsonObject): Boolean {
        if (envelope["method"] != JsonPrimitive("session/update")) return false
        val params = envelope["params"] as? JsonObject ?: return false
        if (params["sessionId"] != JsonPrimitive(sessionId)) return false
        val update = params["update"] as? JsonObject ?: return false
        val kind = update["sessionUpdate"]
        if (kind != JsonPrimitive("session_message") && kind != JsonPrimitive("session_message_chunk")) return false
        val id = (update["messageId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() } ?: return false
        val fields = entries[id]?.fields.orEmpty().toMutableMap()
        if (kind == JsonPrimitive("session_message_chunk")) {
            val chunk = update["content"] as? JsonObject ?: return false
            fields["content"] = JsonArray((fields["content"] as? JsonArray).orEmpty() + chunk)
        } else {
            for ((key, value) in update) {
                if (key == "sessionUpdate" || key == "messageId") continue
                if (key == "content" && value != JsonNull && value !is JsonArray) return false
                if (value == JsonNull) fields.remove(key) else fields[key] = value
            }
        }
        entries[id] = AcpSessionMessage(id, JsonObject(fields))
        return true
    }
}
