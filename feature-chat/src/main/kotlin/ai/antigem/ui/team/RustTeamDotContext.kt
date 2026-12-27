package ai.antigem.ui.team

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.projectTeamDotContext
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal object RustTeamDotContext {
    data class Group(
        val prompt: String,
        val effort: String,
        val references: Map<String, TeamDotReplyRef>,
        val published: Set<String>,
    )

    data class Solo(val history: String, val effort: String, val complex: Boolean, val nextTurns: Int)

    suspend fun group(
        context: Context,
        transcript: List<TeamDotThreadItem>,
        trigger: TeamDotThreadItem.UserBubble,
        announcement: String,
        owner: String,
        peers: String,
        shared: String,
        policy: GroupRoutingPolicy,
        workProfile: DotWorkProfile,
        publicDiscussion: Boolean,
        allowSilentPass: Boolean,
        taskOwner: Boolean,
        handles: Map<String, String>,
    ): Group? = withContext(Dispatchers.Default) {
        val raw = RustPublicServices.projectTeamDotContext(context, JSONObject()
            .put("mode", "group")
            .put("pureChat", workProfile == DotWorkProfile.PURE_CHAT)
            .put("transcript", toWire(transcript, group = true, handles = handles))
            .put("trigger", user(trigger))
            .put("announcement", announcement)
            .put("owner", owner)
            .put("peers", peers)
            .put("shared", if (publicDiscussion) "" else shared)
            .put("autonomous", policy == GroupRoutingPolicy.AUTONOMOUS)
            .put("relay", policy == GroupRoutingPolicy.AUTO_RELAY)
            .put("publicDiscussion", publicDiscussion)
            .put("allowSilentPass", allowSilentPass)
            .put("taskOwner", taskOwner)) ?: return@withContext null
        val prompt = raw.optString("roomPrompt").takeIf { it.isNotBlank() } ?: return@withContext null
        val references = buildMap {
            val refs = raw.optJSONArray("refs")
            val originals = transcript.associateBy { it.id }
            for (i in 0 until (refs?.length() ?: 0)) {
                val item = refs?.optJSONObject(i) ?: continue
                val id = item.optString("messageId")
                val original = originals[id] ?: continue
                val peer = original as? TeamDotThreadItem.DotBubble
                val key = item.optString("key").takeIf { it.isNotBlank() } ?: continue
                val ref = TeamDotReplyRef(id, item.optString("sender"), item.optString("snippet"),
                    groupMemberId = peer?.groupMemberId, senderAgent = peer?.senderAgent)
                put(key, ref)
                put("#$key", ref)
            }
        }
        val published = buildSet {
            val list = raw.optJSONArray("publishedTexts")
            for (i in 0 until (list?.length() ?: 0)) {
                list?.optString(i)?.let { add(it) }
            }
        }
        Group(prompt, raw.optString("effort"), references, published)
    }

    suspend fun solo(
        context: Context,
        transcript: List<TeamDotThreadItem>,
        triggerId: String,
        text: String,
        lastActiveMs: Long,
        nowMs: Long,
        priorTurns: Int,
        stickyHigh: Boolean,
        hasActiveChildren: Boolean,
        checkRotation: Boolean,
        manualEffort: String,
    ): Solo? = withContext(Dispatchers.Default) {
        val raw = RustPublicServices.projectTeamDotContext(context, JSONObject()
            .put("mode", "solo")
            .put("transcript", toWire(transcript, group = false))
            .put("triggerId", triggerId)
            .put("text", text)
            .put("lastActiveMs", lastActiveMs)
            .put("nowMs", nowMs)
            .put("priorTurns", priorTurns)
            .put("stickyHigh", stickyHigh)
            .put("hasActiveChildren", hasActiveChildren)
            .put("checkRotation", checkRotation)
            .put("manualEffort", manualEffort)) ?: return@withContext null
        val effort = raw.optString("effort").takeIf { it.isNotBlank() } ?: return@withContext null
        Solo(raw.optString("history"), effort, raw.optBoolean("complex"), raw.optInt("nextTurns"))
    }

    /** There is no route from internal agent transcripts, failed or streaming rows into this wire. */
    private fun toWire(
        timeline: List<TeamDotThreadItem>, group: Boolean, handles: Map<String, String> = emptyMap(),
    ): JSONArray = JSONArray().apply {
        val boundary = timeline.indexOfLast { it is TeamDotThreadItem.TopicDivider }
        for (index in boundary + 1 until timeline.size) {
            val item = timeline[index]
            when (item) {
                is TeamDotThreadItem.UserBubble -> put(user(item))
                is TeamDotThreadItem.DotBubble -> {
                    if (item.failed || item.groupStatus != GroupBubbleStatus.COMPLETED ||
                        (group && item.groupMemberId == null)) continue
                    put(JSONObject()
                        .put("id", item.id)
                        .put("kind", "peer")
                        .put("text", item.text)
                        .put("sender", item.senderName ?: JSONObject.NULL)
                        .put("handle", item.groupMemberId?.let(handles::get) ?: JSONObject.NULL)
                        .putQuote(item.replyTo))
                }
                is TeamDotThreadItem.TopicDivider, is TeamDotThreadItem.SystemNotice -> Unit
            }
        }
    }

    private fun user(item: TeamDotThreadItem.UserBubble): JSONObject = JSONObject()
        .put("id", item.id)
        .put("kind", "user")
        .put("text", item.text)
        .put("hasAttachments", item.attachments.isNotEmpty())
        .putQuote(item.replyTo)

    private fun JSONObject.putQuote(quote: TeamDotReplyRef?): JSONObject = if (quote == null) this else
        put("quote", JSONObject().put("sender", quote.senderName).put("snippet", quote.snippet))
}
