package ai.antigem.data.local

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Room orchestration mode backed by Rust `team-control-v1` (`/api/local/team/control/rooms`).
 */
enum class TeamControlRoomMode(val wire: String) {
    SUPERVISOR("SUPERVISOR"),
    GROUP_CHAT("GROUP_CHAT");

    companion object {
        fun fromWire(raw: String?): TeamControlRoomMode =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: SUPERVISOR
    }
}

/** Speaker selection policy for group chat rooms. */
enum class TeamControlRoutingPolicy(val wire: String) {
    MENTION_ONLY("MENTION_ONLY"),
    AUTO_RELAY("AUTO_RELAY"),
    ROUND_ROBIN("ROUND_ROBIN");

    companion object {
        fun fromWire(raw: String?): TeamControlRoutingPolicy =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: MENTION_ONLY
    }
}

enum class TeamControlRoomMessageStatus(val wire: String) {
    QUEUED("QUEUED"),
    STREAMING("STREAMING"),
    PARKED("PARKED"),
    COMPLETED("COMPLETED"),
    ABORTED("ABORTED"),
    FAILED("FAILED");

    companion object {
        fun fromWire(raw: String?): TeamControlRoomMessageStatus =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: COMPLETED
    }
}

data class TeamControlRoomConfig(
    val rootSessionId: String,
    val mode: TeamControlRoomMode = TeamControlRoomMode.SUPERVISOR,
    val routingPolicy: TeamControlRoutingPolicy = TeamControlRoutingPolicy.MENTION_ONLY,
    val maxAutoRounds: Int = 3,
    val paused: Boolean = false,
    val memberIds: List<String> = emptyList(),
    val updatedAtMs: Long = 0L,
)

data class TeamControlRoomMessage(
    val messageId: String,
    val rootSessionId: String,
    val seq: Long,
    val senderId: String,
    val senderName: String = "",
    val agentKind: String = "",
    val modelId: String = "",
    val mentions: List<String> = emptyList(),
    val content: String = "",
    val roundIndex: Int = 0,
    val status: TeamControlRoomMessageStatus = TeamControlRoomMessageStatus.COMPLETED,
    val createdAtMs: Long = 0L,
)

/** Room operations on the local team control host. */
object TeamControlRoomClient {
    suspend fun upsertConfig(
        context: Context,
        config: TeamControlRoomConfig,
    ): TeamControlRoomConfig? {
        val body = JSONObject().apply {
            put("action", "upsert_config")
            put("root_session_id", config.rootSessionId)
            put("mode", config.mode.wire)
            put("routing_policy", config.routingPolicy.wire)
            put("max_auto_rounds", config.maxAutoRounds.coerceIn(1, 5))
            put("paused", config.paused)
            put("member_ids", JSONArray(config.memberIds))
        }
        val res = RustPublicServices.teamControlRooms(context, body) ?: return null
        return res.optJSONObject("config")?.let(::parseConfig)
    }

    suspend fun getConfig(
        context: Context,
        rootSessionId: String,
    ): TeamControlRoomConfig? {
        val body = JSONObject().apply {
            put("action", "get_config")
            put("root_session_id", rootSessionId)
        }
        val res = RustPublicServices.teamControlRooms(context, body) ?: return null
        return res.optJSONObject("config")?.let(::parseConfig)
    }

    suspend fun setPaused(
        context: Context,
        rootSessionId: String,
        paused: Boolean,
    ): TeamControlRoomConfig? {
        val body = JSONObject().apply {
            put("action", "set_paused")
            put("root_session_id", rootSessionId)
            put("paused", paused)
        }
        val res = RustPublicServices.teamControlRooms(context, body) ?: return null
        return res.optJSONObject("config")?.let(::parseConfig)
    }

    suspend fun postMessage(
        context: Context,
        rootSessionId: String,
        messageId: String?,
        senderId: String,
        senderName: String,
        agentKind: String,
        modelId: String,
        mentions: List<String>,
        content: String,
        roundIndex: Int = 0,
        status: TeamControlRoomMessageStatus = TeamControlRoomMessageStatus.COMPLETED,
    ): TeamControlRoomMessage? {
        val body = JSONObject().apply {
            put("action", "post_message")
            put("root_session_id", rootSessionId)
            if (!messageId.isNullOrBlank()) put("message_id", messageId)
            put("sender_id", senderId)
            put("sender_name", senderName)
            put("agent_kind", agentKind)
            put("model_id", modelId)
            put("mentions", JSONArray(mentions))
            put("content", content)
            put("round_index", roundIndex)
            put("status", status.wire)
        }
        val res = RustPublicServices.teamControlRooms(context, body) ?: return null
        return res.optJSONObject("message")?.let(::parseMessage)
    }

    suspend fun listMessages(
        context: Context,
        rootSessionId: String,
        afterSeq: Long = 0L,
        limit: Int? = null,
    ): List<TeamControlRoomMessage> {
        val body = JSONObject().apply {
            put("action", "list_messages")
            put("root_session_id", rootSessionId)
            put("after_seq", afterSeq.coerceAtLeast(0L))
            if (limit != null) put("limit", limit)
        }
        val res = RustPublicServices.teamControlRooms(context, body) ?: return emptyList()
        val arr = res.optJSONArray("messages") ?: return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { add(parseMessage(it)) }
            }
        }
    }

    suspend fun advanceCursor(
        context: Context,
        rootSessionId: String,
        memberId: String,
        seq: Long,
    ): Long? {
        val body = JSONObject().apply {
            put("action", "advance_cursor")
            put("root_session_id", rootSessionId)
            put("member_id", memberId)
            put("seq", seq.coerceAtLeast(0L))
        }
        val res = RustPublicServices.teamControlRooms(context, body) ?: return null
        return if (res.has("cursor_seq")) res.optLong("cursor_seq") else null
    }

    suspend fun getCursor(
        context: Context,
        rootSessionId: String,
        memberId: String,
    ): Long {
        val body = JSONObject().apply {
            put("action", "get_cursor")
            put("root_session_id", rootSessionId)
            put("member_id", memberId)
        }
        val res = RustPublicServices.teamControlRooms(context, body) ?: return 0L
        return res.optLong("cursor_seq", 0L)
    }

    suspend fun clearMessages(
        context: Context,
        rootSessionId: String,
    ): Boolean {
        val body = JSONObject().apply {
            put("action", "clear_messages")
            put("root_session_id", rootSessionId)
        }
        return RustPublicServices.teamControlRooms(context, body)?.optBoolean("cleared", false) == true
    }

    private fun parseConfig(obj: JSONObject): TeamControlRoomConfig {
        val members = buildList {
            val arr = obj.optJSONArray("member_ids")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }
        return TeamControlRoomConfig(
            rootSessionId = obj.optString("root_session_id"),
            mode = TeamControlRoomMode.fromWire(obj.optString("mode")),
            routingPolicy = TeamControlRoutingPolicy.fromWire(obj.optString("routing_policy")),
            maxAutoRounds = obj.optInt("max_auto_rounds", 3).coerceIn(1, 5),
            paused = obj.optBoolean("paused", false),
            memberIds = members,
            updatedAtMs = obj.optLong("updated_at_ms", 0L),
        )
    }

    private fun parseMessage(obj: JSONObject): TeamControlRoomMessage {
        val mentions = buildList {
            val arr = obj.optJSONArray("mentions")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }
        return TeamControlRoomMessage(
            messageId = obj.optString("message_id"),
            rootSessionId = obj.optString("root_session_id"),
            seq = obj.optLong("seq", 0L),
            senderId = obj.optString("sender_id"),
            senderName = obj.optString("sender_name"),
            agentKind = obj.optString("agent_kind"),
            modelId = obj.optString("model_id"),
            mentions = mentions,
            content = obj.optString("content"),
            roundIndex = obj.optInt("round_index", 0),
            status = TeamControlRoomMessageStatus.fromWire(obj.optString("status")),
            createdAtMs = obj.optLong("created_at_ms", 0L),
        )
    }
}
