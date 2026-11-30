package ai.antigem.data.agent.acp

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** An Agent-owned child, registered exclusively by an ACP subagent_update. */
internal data class AcpRegisteredChild(
    val sessionId: String,
    val parentId: String,
    val metadata: JsonObject,
) {
    internal val advertisesCancel: Boolean
        get() = (metadata["capabilities"] as? JsonObject)?.get("cancel") is JsonObject
}

/**
 * Connection-local ownership, not a database or a native file identity.
 * Discard on disconnect and rebuild from the next connection's announcements.
 * Call from the serialized ACP notification/interaction state owner.
 */
internal enum class AcpChildSetup { NEW, LOAD, RESUME, LIVE }

internal class AcpSubagentRegistry(
    private val rootId: String,
    private var setup: AcpChildSetup,
) {
    init { require(rootId.isNotBlank()) }

    private val children = linkedMapOf<String, AcpRegisteredChild>()

    fun owns(sessionId: String): Boolean = !failed && (sessionId == rootId || sessionId in children)

    fun child(sessionId: String): AcpRegisteredChild? = children[sessionId]

    fun snapshot(): List<AcpRegisteredChild> = children.values.toList()

    /** Call at the ordered successful setup response, not at UI completion. */
    fun completeSetup() { setup = AcpChildSetup.LIVE }

    /** A failed setup cannot retain any ownership or control authorization. */
    fun failSetup() { children.clear(); failed = true }

    private var failed = false

    fun canCancel(sessionId: String): Boolean =
        !failed && setup == AcpChildSetup.LIVE && child(sessionId)?.advertisesCancel == true

    /**
     * Only the outer envelope identifies the immediate parent. A repeated
     * announcement patches its metadata; it cannot move the child.
     * Unknown parents, self references and reuse of the root fail closed.
     */
    fun announce(envelope: JsonObject): Boolean {
        if (envelope.string("method") != "session/update") return false
        val params = envelope["params"] as? JsonObject ?: return false
        val parent = params.string("sessionId") ?: return false
        val update = params["update"] as? JsonObject ?: return false
        if (update.string("sessionUpdate") != "subagent_update") return false
        val id = update.string("sessionId") ?: return false
        if (!owns(parent) || id == rootId || id == parent) return false
        val old = children[id]
        if (old != null && old.parentId != parent) return false
        // New children cannot form cycles: their parent must already be owned.
        // Omitted fields retain their value; null clears; objects replace whole.
        val metadata = old?.metadata.orEmpty().toMutableMap()
        for ((key, value) in update) {
            if (key == "sessionId" || key == "sessionUpdate") continue
            // A load replays recorded state and capability; neither is effective now.
            if (setup == AcpChildSetup.LOAD && key in setOf("state", "capabilities")) continue
            if (value == JsonNull) metadata.remove(key) else metadata[key] = value
        }
        children[id] = AcpRegisteredChild(id, parent, JsonObject(metadata))
        return true
    }

    /** Route by outer sessionId only, never by an ID found in tool output. */
    fun childFor(envelope: JsonObject): AcpRegisteredChild? =
        (envelope["params"] as? JsonObject)?.string("sessionId")?.let(::child)

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
}
