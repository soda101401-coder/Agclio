package com.agclio.ui.team

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** Android renders and executes the already-reserved batches of the Rust Dot wave reducer. */
internal class RustGroupChatRouting(members: List<GroupMemberConfig>) {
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

    data class Batch(
        val step: Int,
        val targets: List<GroupMemberConfig>,
        val deliveries: List<GroupMemberConfig>,
        val attempts: Map<String, String>,
        val publicDiscussion: Boolean,
        val taskTargeted: Boolean,
        val peerFollowUp: Boolean,
        val mayContinue: Boolean,
    )

    suspend fun wave(
        claim: GroupDispatchClaim,
        user: TeamDotThreadItem.UserBubble, config: TeamDotConfig, lastSpeaker: String?, hasAttachments: Boolean,
    ): Batch? = decode(claim.beginWave(JSONObject()
        .put("phase", "wave")
        .put("members", roster)
        .put("text", user.text)
        .put("quotedMember", user.replyTo?.groupMemberId ?: JSONObject.NULL)
        .put("lastSpeaker", lastSpeaker ?: JSONObject.NULL)
        .put("hasAttachments", hasAttachments)
        .put("policy", config.groupRoutingPolicy.name)
        .put("pureChat", config.dotWorkProfile == DotWorkProfile.PURE_CHAT)
        .put("maxRelayRounds", config.maxRelayRounds), config.autonomousChatPace.name))

    suspend fun advance(claim: GroupDispatchClaim, batch: Batch, replies: JSONArray): Batch? =
        decode(claim.advanceWave(batch.step, replies))

    private suspend fun decode(raw: JSONObject?): Batch? {
        currentCoroutineContext().ensureActive()
        raw ?: return null
        fun members(name: String): List<GroupMemberConfig>? {
            val ids = raw.optJSONArray(name) ?: return null
            return buildList {
                for (i in 0 until ids.length()) add(memberById[ids.optString(i)] ?: return null)
            }
        }
        val deliveries = members("deliveries") ?: return null
        val targets = members("targets") ?: return null
        val ids = raw.optJSONObject("attempts") ?: return null
        val attempts = deliveries.associate { member ->
            member.memberId to (ids.optString(member.memberId).takeIf(String::isNotBlank) ?: return null)
        }
        val step = raw.optInt("step", -1).takeIf { it >= 0 } ?: return null
        return Batch(step, targets, deliveries, attempts, raw.optBoolean("publicDiscussion"),
            raw.optBoolean("taskTargeted"), raw.optBoolean("peerFollowUp"), raw.optBoolean("mayContinue"))
    }
}
