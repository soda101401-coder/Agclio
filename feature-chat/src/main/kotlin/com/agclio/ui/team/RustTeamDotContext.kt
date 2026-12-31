package com.agclio.ui.team

import com.agclio.data.agent.team.DotGroupHistory
import com.agclio.data.agent.team.DotGroupHistorySpan
import com.agclio.data.agent.team.DotGroupConfirmedContext
import com.agclio.data.agent.team.DotGroupIncrementalHistory
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.projectTeamDotContext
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
        val history: DotGroupHistory?,
    )

    data class Solo(val history: String, val effort: String, val complex: Boolean, val receipt: JSONObject)

    suspend fun group(
        context: Context,
        transcript: List<TeamDotThreadItem>,
        trigger: TeamDotThreadItem.UserBubble,
        member: GroupMemberConfig,
        videoRoomId: String? = null,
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
        deliveryOnly: Boolean = false,
        peerFollowUp: Boolean = false,
        responsibleMembers: String = "",
        handedOffWork: String = "",
        confirmedContext: DotGroupConfirmedContext? = null,
        chatStyle: DotChatStyle? = null,
        discussionPace: AutonomousChatPace? = null,
    ): Group? = withContext(Dispatchers.Default) {
        val videoProfile = videoRoomId?.let { com.agclio.data.local.AgentPersistentStorage.activeProfile(context) }
        val raw = RustPublicServices.projectTeamDotContext(context, JSONObject()
            .put("mode", "group")
            .put("pureChat", workProfile == DotWorkProfile.PURE_CHAT)
            .put("transcript", toWire(transcript, group = true, handles = handles,
                videoRoomId = videoRoomId, videoProfile = videoProfile))
            .put("trigger", user(trigger, videoRoomId, videoProfile))
            .put("announcement", announcement)
            .put("owner", owner)
            .put("peers", peers)
            .put("shared", if (publicDiscussion) "" else shared)
            .put("autonomous", policy == GroupRoutingPolicy.AUTONOMOUS)
            .put("relay", policy == GroupRoutingPolicy.AUTO_RELAY)
            .put("publicDiscussion", publicDiscussion)
            .put("allowSilentPass", allowSilentPass)
            .put("taskOwner", taskOwner)
            .put("chatStyle", chatStyle?.name)
            .put("discussionPace", discussionPace?.name)
            .put("memberRole", JSONObject()
                .put("name", member.displayName)
                .put("handle", member.mentionHandle)
                .put("roleTitle", member.roleTitle)
                .put("persona", member.persona)
                .put("activity", member.activityLevel.name)
                .put("mentionOnly", member.mentionOnly))
            .put("responsibleMembers", responsibleMembers)
            .put("handedOffWork", handedOffWork)
            .put("deliveryOnly", deliveryOnly)
            .put("peerFollowUp", peerFollowUp)
            .put("confirmedHistoryKeys", JSONArray(confirmedContext?.keys.orEmpty().toList()))) ?: return@withContext null
        val prompt = raw.optString("roomPrompt").takeIf { it.isNotBlank() } ?: return@withContext null
        val incremental = raw.optJSONObject("incremental")
        val variants = listOfNotNull(raw, incremental)
        val references = buildMap {
            val originals = transcript.associateBy { it.id }
            for (variant in variants) {
                val refs = variant.optJSONArray("refs")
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
        }
        val published = buildSet {
            for (variant in variants) {
                val list = variant.optJSONArray("publishedTexts")
                for (i in 0 until (list?.length() ?: 0)) {
                    list?.optString(i)?.let { add(it) }
                }
            }
        }
        fun parseHistory(variant: JSONObject): DotGroupHistory? {
            val variantPrompt = variant.optString("roomPrompt").takeIf { it.isNotBlank() } ?: return null
            val array = variant.optJSONArray("historySpans") ?: return null
            val items = (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { span ->
                    DotGroupHistorySpan(span.optString("key"), span.optInt("start", -1), span.optInt("end", -1),
                        span.optString("fullKey", span.optString("key")))
                }
            }
            return DotGroupHistory(variantPrompt, items, variant.optString("triggerKey"))
                .takeIf { items.size == array.length() && it.valid() }
        }
        val history = parseHistory(raw)?.let { full ->
            val additional = incremental?.let(::parseHistory)
            if (confirmedContext != null && additional != null && additional.triggerKey == full.triggerKey)
                full.copy(incremental = DotGroupIncrementalHistory(confirmedContext, additional))
            else full
        }
        Group(prompt, raw.optString("effort"), references, published, history)
    }

    suspend fun solo(
        context: Context,
        transcript: List<TeamDotThreadItem>,
        triggerId: String,
        text: String,
        roomId: String,
        rootIds: Set<String>,
        nowMs: Long,
        checkRotation: Boolean,
        manualEffort: String,
        voiceCallId: String? = null,
    ): Solo? = withContext(Dispatchers.Default) {
        val raw = RustPublicServices.projectTeamDotContext(context, JSONObject()
            .put("mode", "solo")
            .put("transcript", toWire(transcript, group = false, voiceCallId = voiceCallId))
            .put("triggerId", triggerId)
            .put("text", text)
            .put("roomId", roomId)
            .put("topicId", transcript.filterIsInstance<TeamDotThreadItem.TopicDivider>().lastOrNull()?.id ?: "")
            .put("rootIds", JSONArray(rootIds.toList()))
            .put("nowMs", nowMs)
            .put("checkRotation", checkRotation)
            .put("manualEffort", manualEffort)) ?: return@withContext null
        val effort = raw.optString("effort").takeIf { it.isNotBlank() } ?: return@withContext null
        val receipt = raw.optJSONObject("receipt") ?: return@withContext null
        Solo(raw.optString("history"), effort, raw.optBoolean("complex"), receipt)
    }

    /** Immutable for every parallel recipient of this round; a newer user
     * message supersedes any unstarted optional continuation. */
    internal fun autonomousRoundSnapshot(
        timeline: List<TeamDotThreadItem>, triggerId: String, step: Int,
    ): List<TeamDotThreadItem>? {
        val snapshot = timeline.toList()
        if (step > 0) {
            val triggerIndex = snapshot.indexOfFirst { it.id == triggerId }
            if (triggerIndex < 0 || snapshot.subList(triggerIndex + 1, snapshot.size).any { it is TeamDotThreadItem.UserBubble }) return null
        }
        return snapshot
    }

    /** Only public message text/identity; no host-only reactions, internal agent
     * transcripts, or failed/streaming rows may enter the model context wire.
     */
    internal fun toWire(
        timeline: List<TeamDotThreadItem>, group: Boolean, handles: Map<String, String> = emptyMap(),
        voiceCallId: String? = null, videoRoomId: String? = null, videoProfile: String? = null,
    ): JSONArray = JSONArray().apply {
        val boundary = timeline.indexOfLast { it is TeamDotThreadItem.TopicDivider }
        for (index in boundary + 1 until timeline.size) {
            val item = timeline[index]
            when (item) {
                is TeamDotThreadItem.UserBubble -> put(user(item, videoRoomId, videoProfile))
                is TeamDotThreadItem.DotBubble -> {
                    if (item.failed || item.groupStatus != GroupBubbleStatus.COMPLETED ||
                        (group && item.groupMemberId == null)) continue
                    put(JSONObject()
                        .put("id", item.id)
                        .put("kind", "peer")
                        .put("text", item.text)
                        .put("sender", item.senderName ?: JSONObject.NULL)
                        .put("handle", item.groupMemberId?.let(handles::get) ?: JSONObject.NULL)
                        .putQuote(item.replyTo)
                        .apply {
                            if (!group) item.soloContextReceipt?.let { raw ->
                                runCatching { JSONObject(raw) }.getOrNull()?.let { receipt ->
                                    if (dotSoloReceiptMatchesCall(receipt.optString("voiceCallId"), voiceCallId)) {
                                        put("soloContextReceipt", receipt)
                                    }
                                }
                            }
                        })
                }
                is TeamDotThreadItem.TopicDivider, is TeamDotThreadItem.SystemNotice -> Unit
            }
        }
    }

    private fun user(item: TeamDotThreadItem.UserBubble, videoRoomId: String? = null,
        videoProfile: String? = null): JSONObject = JSONObject()
        .put("id", item.id)
        .put("kind", "user")
        .put("text", if (videoRoomId != null && videoProfile != null) {
            listOf(item.text, videoAssetPrompt(videoRoomId, videoProfile, item.attachments))
                .filter { it.isNotBlank() }.joinToString("\n\n")
        } else item.text)
        .put("hasAttachments", item.attachments.isNotEmpty())
        .putQuote(item.replyTo)

    private fun JSONObject.putQuote(quote: TeamDotReplyRef?): JSONObject = if (quote == null) this else
        put("quote", JSONObject().put("sender", quote.senderName).put("snippet", quote.snippet))
}
