package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Read-only native transcript; its IDs are not application conversation IDs. */
@Serializable
data class AcpNativeChildSession(
    val sessionId: String,
    val parentId: String,
    val metadata: JsonObject,
    val entries: List<AcpNativeChildEntry>,
    val historicalUpdates: Map<String, JsonObject>,
    val currentUpdates: Map<String, JsonObject>,
    val connected: Boolean,
    // Earlier connection snapshots stay separate: LOAD may be incomplete and
    // chunk streams without stable IDs cannot safely be concatenated.
    val priorTranscripts: List<List<AcpNativeChildEntry>> = emptyList(),
    @Transient val resumedFromCache: Boolean = false,
)

@Serializable
sealed interface AcpNativeChildEntry {
    @Serializable @SerialName("chat")
    data class Message(val message: ChatMessage, val nativeMessageId: String? = null) : AcpNativeChildEntry
    @Serializable @SerialName("directed")
    data class Directed(val message: AcpSessionMessage) : AcpNativeChildEntry
}

/** Compose the existing connection registry and per-session message projection.
 * The transport reader calls this on Main in notification order.
 * No child event is passed to the root chat reducer.
 */
internal class AcpSubagentProjection(
    private val rootId: String,
    private var setup: AcpChildSetup,
    private val onChildCancelled: (String) -> Unit = {},
    private val resumeChildren: List<AcpNativeChildSession> = emptyList(),
    resumeDirected: List<AcpSessionMessage> = emptyList(),
    private val reduce: (String, MutableList<ChatMessage>, JsonObject, Boolean) -> Unit,
) {
    val registry = AcpSubagentRegistry(rootId, setup)
    private val rootMessages = AcpSessionMessages(rootId).apply {
        if (setup == AcpChildSetup.RESUME) restoreCached(resumeDirected)
    }
    private class Transcript(id: String) {
        val messages = mutableListOf<ChatMessage>()
        val directed = AcpSessionMessages(id)
        val nativeMessageIds = linkedMapOf<String, String>()
        // Prefixes keep the locally generated chat IDs and protocol message IDs separate.
        val order = mutableListOf<Pair<Boolean, String>>()
        val historical = linkedMapOf<String, JsonObject>()
        val current = linkedMapOf<String, JsonObject>()
        var breakBeforeNext = false
        var resumed = false

        fun restoreCached(cached: AcpNativeChildSession) {
            resumed = true
            historical.putAll(cached.historicalUpdates + cached.currentUpdates)
            for (entry in cached.entries) when (entry) {
                is AcpNativeChildEntry.Message -> {
                    val message = entry.message.copy(isStreaming = false)
                    messages += message
                    order += false to message.id
                    entry.nativeMessageId?.let { nativeMessageIds[it] = message.id }
                }
                is AcpNativeChildEntry.Directed -> order += true to entry.message.messageId
            }
            directed.restoreCached(cached.entries.filterIsInstance<AcpNativeChildEntry.Directed>().map { it.message })
            // Chunks with a stable ID and tool updates can target cached
            // entries; an unidentifiable new chunk must not extend old text.
            breakBeforeNext = true
        }

        fun entries(): List<AcpNativeChildEntry> {
            val chatById = messages.associateBy { it.id }
            val directedById = directed.snapshot().associateBy { it.messageId }
            val nativeByLocalId = nativeMessageIds.entries.associate { it.value to it.key }
            return order.mapNotNull { (isDirected, id) ->
                if (isDirected) directedById[id]?.let { AcpNativeChildEntry.Directed(it) }
                else chatById[id]?.let { AcpNativeChildEntry.Message(it, nativeByLocalId[id]) }
            }
        }
    }
    private val children = linkedMapOf<String, Transcript>()

    fun completeSetup() {
        registry.completeSetup()
        setup = AcpChildSetup.LIVE
    }

    fun failSetup() {
        registry.failSetup()
        children.clear()
    }

    fun rootDirectedMessages(): List<AcpSessionMessage> = rootMessages.snapshot()

    fun snapshot(): List<AcpNativeChildSession> = registry.snapshot().mapNotNull { child ->
        val transcript = children[child.sessionId] ?: return@mapNotNull null
        val live = setup == AcpChildSetup.LIVE
        AcpNativeChildSession(
            child.sessionId, child.parentId,
            if (live) child.metadata else JsonObject(child.metadata - setOf("state", "capabilities")),
            transcript.entries(), transcript.historical.toMap(),
            if (live) transcript.current.toMap() else emptyMap(), live,
            resumedFromCache = transcript.resumed,
        )
    }

    /** Returns true if this is a subagent/directed-message event owned by this projection.
     * Unknown sessions and malformed announcements never grant identity.
     */
    fun accept(envelope: JsonObject): Boolean {
        if (envelope["method"] != JsonPrimitive("session/update")) return false
        val params = envelope["params"] as? JsonObject ?: return false
        val id = params.string("sessionId") ?: return false
        val event = params["update"] as? JsonObject ?: return false
        val type = event.string("sessionUpdate") ?: return false
        if (type == "subagent_update") {
            if (registry.announce(envelope)) {
                val child = event.string("sessionId") ?: return true
                val transcript = children.getOrPut(child) {
                    Transcript(child).apply {
                        // RESUME never replays. Cache is only restored after
                        // this connection has independently announced ownership.
                        if (setup != AcpChildSetup.LOAD) {
                            val parentId = registry.child(child)?.parentId
                            resumeChildren.firstOrNull { it.sessionId == child && it.parentId == parentId }
                                ?.let(::restoreCached)
                        }
                    }
                }
                val state = event["state"] as? JsonObject
                if (state?.string("state") == "idle") {
                    transcript.breakBeforeNext = true
                    if (setup != AcpChildSetup.LOAD && state.string("stopReason") == "cancelled") {
                        for (index in transcript.messages.indices) {
                            transcript.messages[index] = cancelAcpChildMessage(transcript.messages[index])
                        }
                        onChildCancelled(child)
                    }
                }
            }
            return true
        }
        if (!registry.owns(id)) return false
        if (id == rootId) {
            if (type !in setOf("session_message", "session_message_chunk")) return false
            rootMessages.accept(envelope)
            return true
        }
        val transcript = children[id] ?: return true
        when (type) {
            "session_message", "session_message_chunk" -> {
                if (transcript.directed.accept(envelope)) {
                    val messageId = event.string("messageId") ?: return true
                    val key = true to messageId
                    if (key !in transcript.order) transcript.order += key
                }
            }
            "config_option_update", "current_mode_update", "session_info_update", "usage_update" -> {
                val updates = if (setup == AcpChildSetup.LOAD) transcript.historical else transcript.current
                updates[type] = event
            }
            "user_message_chunk", "agent_message_chunk", "agent_thought_chunk", "tool_call", "tool_call_update", "plan", "plan_update", "plan_removed" -> {
                val nativeMessageId = if (type in setOf("user_message_chunk", "agent_message_chunk", "agent_thought_chunk"))
                    event.string("messageId") else null
                val previousId = nativeMessageId?.let { transcript.nativeMessageIds[it] }
                if (previousId != null) {
                    val index = transcript.messages.indexOfFirst { it.id == previousId }
                    if (index >= 0) {
                        val previous = transcript.messages[index]
                        val isolated = mutableListOf(previous)
                        reduce(id, isolated, event, false)
                        if (isolated.size == 1 && isolated.single().id == previousId) {
                            transcript.messages[index] = isolated.single()
                        }
                    }
                } else {
                    val count = transcript.messages.size
                    reduce(id, transcript.messages, event, nativeMessageId != null ||
                        transcript.breakBeforeNext || transcript.order.lastOrNull()?.first == true)
                    for (message in transcript.messages.drop(count)) {
                        transcript.order += false to message.id
                        if (nativeMessageId != null) transcript.nativeMessageIds[nativeMessageId] = message.id
                        transcript.breakBeforeNext = false
                    }
                }
            }
        }
        return true
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
}

/** Connection loss invalidates live state and config without inventing a final outcome. */
internal fun AcpNativeChildSession.disconnected(): AcpNativeChildSession =
    copy(metadata = JsonObject(metadata - setOf("state", "capabilities")),
        entries = entries.map { entry -> if (entry is AcpNativeChildEntry.Message)
            entry.copy(message = entry.message.copy(isStreaming = false)) else entry },
        historicalUpdates = historicalUpdates + currentUpdates, currentUpdates = emptyMap(), connected = false)

/** Cached records are display-only and never seed the connection registry.
 * Retain distinct earlier transcripts without pretending a partial LOAD is
 * complete. RESUME does not replay, so earlier entries remain visible.
 */
internal fun retainAcpChildHistory(
    cached: List<AcpNativeChildSession>,
    observed: List<AcpNativeChildSession>,
): List<AcpNativeChildSession> {
    val result = cached.associate { it.sessionId to it.disconnected() }.toMutableMap()
    for (child in observed) {
        val old = result[child.sessionId]?.takeIf { it.parentId == child.parentId }
        val earlier = old?.let {
            if (child.resumedFromCache) it.priorTranscripts else it.priorTranscripts + listOf(it.entries)
        }.orEmpty()
            .filter { it.isNotEmpty() && it != child.entries }.distinct()
        result[child.sessionId] = child.copy(
            historicalUpdates = old?.historicalUpdates.orEmpty() + child.historicalUpdates,
            priorTranscripts = earlier,
        )
    }
    return result.values.toList()
}

internal fun retainAcpDirectedHistory(
    cached: List<AcpSessionMessage>, observed: List<AcpSessionMessage>,
): List<AcpSessionMessage> =
    (cached + observed).associateBy { it.messageId }.values.toList()

