package com.agclio.ui.team

import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.planTeamGroupChat
import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** Projection from Android's current room configuration into Rust's single speech planner. */
internal class RustGroupChatRouting(context: Context, members: List<GroupMemberConfig>) {
    private val context = context.applicationContext
    private val memberById = members.associateBy { it.memberId }
    private val roster = JSONArray().apply {
        members.forEach { member ->
            put(JSONObject()
                .put("id", member.memberId)
                .put("displayName", member.displayName)
                .put("handle", member.mentionHandle)
                .put("roleTitle", member.roleTitle)
                .put("persona", member.persona)
                .put("activity", member.activityLevel.name)
                .put("mentionOnly", member.mentionOnly))
        }
    }

    enum class Shape { PARALLEL, SEQUENTIAL, RELAY, AUTONOMOUS }
    data class Plan(
        val shape: Shape,
        val targets: List<GroupMemberConfig>,
        val deliveries: List<GroupMemberConfig>,
        val maxRounds: Int,
        val publicDiscussion: Boolean,
        val allowSilentPass: Boolean,
        val taskTargeted: Boolean,
        val continueOnSilence: Boolean,
    )

    suspend fun wave(
        user: TeamDotThreadItem.UserBubble, config: TeamDotConfig, lastSpeaker: String?, hasAttachments: Boolean,
    ): Plan? = plan(JSONObject()
        .put("phase", "wave")
        .put("text", user.text)
        .put("quotedMember", user.replyTo?.groupMemberId ?: JSONObject.NULL)
        .put("lastSpeaker", lastSpeaker ?: JSONObject.NULL)
        .put("hasAttachments", hasAttachments)
        .put("policy", config.groupRoutingPolicy.name)
        .put("pureChat", config.dotWorkProfile == DotWorkProfile.PURE_CHAT)
        .put("maxRelayRounds", config.maxRelayRounds))

    suspend fun relay(text: String, speaker: String): Plan? =
        plan(JSONObject().put("phase", "relay").put("text", text).put("speaker", speaker))

    suspend fun peers(text: String, speaker: String, taskTargeted: Boolean, pace: AutonomousChatPace): Plan? =
        plan(JSONObject().put("phase", "peers").put("text", text).put("speaker", speaker)
            .put("taskTargeted", taskTargeted).put("alreadyDelivered", true).put("pace", pace.name))

    private suspend fun plan(request: JSONObject): Plan? {
        val raw = RustPublicServices.planTeamGroupChat(context, request.put("members", roster)) ?: return null
        currentCoroutineContext().ensureActive()
        val shape = Shape.entries.firstOrNull { it.name.equals(raw.optString("shape"), ignoreCase = true) } ?: return null
        val memberIds = raw.optJSONArray("targets") ?: return null
        val targets = buildList {
            for (i in 0 until memberIds.length()) {
                val member = memberById[memberIds.optString(i)] ?: return null
                add(member)
            }
        }
        val deliveryIds = raw.optJSONArray("deliveries")
        val deliveries = if (deliveryIds != null) buildList {
            for (i in 0 until deliveryIds.length()) {
                val member = memberById[deliveryIds.optString(i)] ?: return null
                add(member)
            }
        } else if (request.optString("phase") == "wave") memberById.values.toList() else emptyList()
        val maxRounds = if (shape == Shape.RELAY && raw.has("maxRounds")) raw.optInt("maxRounds") else 0
        return Plan(
            shape, targets, deliveries, maxRounds, raw.optBoolean("publicDiscussion"), raw.optBoolean("allowSilentPass"),
            raw.optBoolean("taskTargeted"), raw.optBoolean("continueOnSilence"),
        )
    }
}
