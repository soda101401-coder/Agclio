package com.agclio.ui.team

import com.agclio.data.agent.team.dotVisibleReply
import com.agclio.ui.team.TeamDotConversationStore.Companion.DEFAULT_THREAD_TITLE
import com.agclio.ui.team.TeamDotConversationStore.Companion.SOLO_STREAM_ID
import com.agclio.ui.team.TeamDotConversationStore.Companion.GROUP_STREAM_ID
import org.json.JSONArray
import org.json.JSONObject

internal fun decodeDotHistoryIndex(root: JSONObject): DotHistoryIndexSnapshot {
    val savedActiveId = root.optString("activeThreadId", "")
    val hidden = LinkedHashSet<String>()
    val hiddenArr = root.optJSONArray("hiddenBackendConversationIds")
    if (hiddenArr != null) {
        for (i in 0 until hiddenArr.length()) {
            hiddenArr.optString(i, "").takeIf { it.isNotBlank() }?.let(hidden::add)
        }
    }
    val arr = root.optJSONArray("threads") ?: JSONArray()
    val parsed = ArrayList<TeamDotThreadMeta>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val id = obj.optString("id", "").trim()
        if (id.isBlank()) continue
        val mode = when (id) {
            SOLO_STREAM_ID -> TeamDotMode.COORDINATOR
            GROUP_STREAM_ID -> TeamDotMode.GROUP_CHAT
            else -> runCatching { TeamDotMode.valueOf(obj.optString("mode", "")) }.getOrNull() ?: continue
        }
        val boundArr = obj.optJSONArray("boundBackendConversationIds")
        val bound = LinkedHashSet<String>()
        if (boundArr != null) {
            for (j in 0 until boundArr.length()) {
                boundArr.optString(j, "").takeIf { it.isNotBlank() }?.let(bound::add)
            }
        }
        parsed += TeamDotThreadMeta(
            id = id,
            title = obj.optString("title", DEFAULT_THREAD_TITLE).ifBlank { DEFAULT_THREAD_TITLE },
            createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis()),
            updatedAtMs = obj.optLong("updatedAtMs", System.currentTimeMillis()),
            lastPreview = obj.optString("lastPreview", ""),
            mode = mode,
            presetId = obj.optString("presetId", "").trim(),
            avatarEmoji = obj.optString("avatarEmoji", "").trim(),
            boundBackendConversationIds = bound,
            boundTeamRootIds = obj.optJSONArray("boundTeamRootIds")?.let { a ->
                (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) }.toSet()
            }.orEmpty(),
        )
    }
    return DotHistoryIndexSnapshot(savedActiveId, parsed, hidden)
}

internal fun parseMessagesArray(arr: JSONArray): List<TeamDotThreadItem> =
    runCatching {
        val out = ArrayList<TeamDotThreadItem>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").ifBlank { continue }
            val text = obj.optString("text", "")
            val ts = obj.optLong("ts", 0L)
            when (obj.optString("type")) {
                "user" -> {
                    val replyObj = obj.optJSONObject("replyTo")
                    val replyRef = replyObj?.let { r ->
                        val refId = r.optString("messageId", "").ifBlank { return@let null }
                        val refSnippet = r.optString("snippet", "").ifBlank { return@let null }
                        TeamDotReplyRef(
                            messageId = refId,
                            senderName = r.optString("senderName", "").ifBlank { "Dot" },
                            snippet = refSnippet,
                            groupMemberId = r.optString("groupMemberId").takeIf { it.isNotBlank() },
                            senderAgent = r.optString("senderAgent").takeIf { it.isNotBlank() }?.let {
                                runCatching { com.agclio.domain.model.AgentKind.valueOf(it) }.getOrNull()
                            },
                        )
                    }
                    val attArr = obj.optJSONArray("attachments")
                    val attachments = if (attArr != null) {
                        buildList(attArr.length()) {
                            for (j in 0 until attArr.length()) {
                                val a = attArr.optJSONObject(j) ?: continue
                                val attId = a.optString("id", "").ifBlank { continue }
                                add(
                                    TeamDotAttachment(
                                        id = attId,
                                        name = a.optString("name", "attachment"),
                                        path = a.optString("path", ""),
                                        isImage = a.optBoolean("isImage", false),
                                        localUri = a.optString("localUri").takeIf { it.isNotBlank() },
                                        size = a.optLong("size", 0L),
                                        mimeType = a.optString("mimeType").takeIf { it.isNotBlank() },
                                        reference = a.optBoolean("reference", false),
                                        videoAsset = a.optJSONObject("videoAsset")?.toDotVideoAssetRef(),
                                    )
                                )
                            }
                        }
                    } else emptyList()
                    out += TeamDotThreadItem.UserBubble(
                        id = id,
                        text = text,
                        timestampMs = ts,
                        fromVoice = obj.optBoolean("fromVoice", false),
                        replyTo = replyRef,
                        attachments = attachments,
                        reactions = decodeDotReactions(obj.optJSONArray("reactions")),
                    )
                }
                "dot" -> {
                    val failed = obj.optBoolean("failed")
                    val rawStatus = obj.optString("groupStatus", "")
                    val parsedStatus = GroupBubbleStatus.entries.firstOrNull { it.name == rawStatus }
                        ?: if (failed) GroupBubbleStatus.FAILED else GroupBubbleStatus.COMPLETED
                    // Interrupted streaming placeholders from prior app kill reconcile to ABORTED.
                    val settledStatus = if (parsedStatus == GroupBubbleStatus.STREAMING || parsedStatus == GroupBubbleStatus.QUEUED) {
                        GroupBubbleStatus.ABORTED
                    } else parsedStatus
                    out += TeamDotThreadItem.DotBubble(
                        id = id,
                        text = dotVisibleReply(text),
                        timestampMs = ts,
                        isAck = obj.optBoolean("isAck", false),
                        isCallSummary = obj.optBoolean("isCallSummary", false),
                        callDurationSec = obj.optInt("callDurationSec", 0),
                        groupMemberId = obj.optString("groupMemberId").takeIf { it.isNotBlank() },
                        senderMembershipId = obj.optString("senderMembershipId").takeIf { it.isNotBlank() },
                        senderAgent = obj.optString("senderAgent").takeIf { it.isNotBlank() }?.let {
                            runCatching { com.agclio.domain.model.AgentKind.valueOf(it) }.getOrNull()
                        },
                        senderName = obj.optString("senderName").takeIf { it.isNotBlank() },
                        groupStatus = settledStatus,
                        errorReason = dotVisibleReply(obj.optString("errorReason")).takeIf { it.isNotBlank() },
                        failed = failed || settledStatus == GroupBubbleStatus.FAILED,
                        executionTools = decodeDotExecutionTools(obj.optJSONArray("executionTools")),
                        soloContextReceipt = obj.optString("soloContextReceipt").takeIf { it.isNotBlank() },
                        replyTo = obj.optJSONObject("replyTo")?.let { r ->
                            val refId = r.optString("messageId", "").ifBlank { return@let null }
                            val refSnippet = r.optString("snippet", "").ifBlank { return@let null }
                            TeamDotReplyRef(
                                messageId = refId,
                                senderName = r.optString("senderName", "").ifBlank { "Dot" },
                                snippet = refSnippet,
                                groupMemberId = r.optString("groupMemberId").takeIf { it.isNotBlank() },
                                senderAgent = r.optString("senderAgent").takeIf { it.isNotBlank() }?.let {
                                    runCatching { com.agclio.domain.model.AgentKind.valueOf(it) }.getOrNull()
                                },
                            )
                        },
                        reactions = decodeDotReactions(obj.optJSONArray("reactions")),
                    )
                }
                "topic_divider" -> out += TeamDotThreadItem.TopicDivider(
                    id = id,
                    timestampMs = ts,
                )
                "system_notice" -> {
                    val rawKind = obj.optString("kind", "")
                    val kind = SystemNoticeKind.entries.firstOrNull { it.name == rawKind }
                        ?: SystemNoticeKind.INFO
                    if (text.isNotBlank()) {
                        out += TeamDotThreadItem.SystemNotice(
                            id = id,
                            timestampMs = ts,
                            text = text,
                            kind = kind,
                        )
                    }
                }
            }
        }
        out
    }.getOrDefault(emptyList())

internal fun decodeDotReactions(arr: JSONArray?): List<TeamDotReaction> {
    if (arr == null) return emptyList()
    val rows = linkedMapOf<String, TeamDotReaction>()
    var localActor = false
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val emoji = o.optString("emoji").trim()
        val count = o.optInt("count", 0)
        if (emoji.isEmpty() || count <= 0 || emoji in rows) continue
        val claimedMine = o.optBoolean("mine", false)
        val mine = claimedMine && !localActor
        val actorCount = if (claimedMine && !mine) count - 1 else count
        if (actorCount <= 0) continue
        rows[emoji] = TeamDotReaction(emoji, actorCount, mine)
        if (mine) localActor = true
    }
    return rows.values.toList()
}

internal data class DotHistoryIndexSnapshot(
    val activeThreadId: String,
    val threads: List<TeamDotThreadMeta>,
    val hiddenIds: Set<String>,
)

internal fun encodeDotHistoryIndex(snap: DotHistoryIndexSnapshot): JSONObject {
    val arr = JSONArray()
    snap.threads.forEach { meta ->
        val obj = JSONObject().apply {
            put("id", meta.id)
            put("title", meta.title)
            put("createdAtMs", meta.createdAtMs)
            put("updatedAtMs", meta.updatedAtMs)
            put("lastPreview", meta.lastPreview)
            put("mode", meta.mode.name)
            if (meta.presetId.isNotBlank()) put("presetId", meta.presetId)
            if (meta.avatarEmoji.isNotBlank()) put("avatarEmoji", meta.avatarEmoji)
            put("boundBackendConversationIds", JSONArray(meta.boundBackendConversationIds.toList()))
            put("boundTeamRootIds",JSONArray(meta.boundTeamRootIds.toList()))
        }
        arr.put(obj)
    }
    return JSONObject().apply {
        put("activeThreadId", snap.activeThreadId)
        put("threads", arr)
        put("hiddenBackendConversationIds", JSONArray(snap.hiddenIds.toList()))
    }
}
