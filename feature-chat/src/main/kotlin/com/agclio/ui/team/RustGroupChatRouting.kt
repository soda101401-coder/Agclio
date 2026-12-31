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
                .put("membershipId", member.membershipId)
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
        val handedOffWork: String = "",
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
        .put("workAdministrator", config.workAdministrator.validFor(memberById.values.toList())?.toJson() ?: JSONObject.NULL)
        .put("pureChat", config.dotWorkProfile == DotWorkProfile.PURE_CHAT)
        .put("maxRelayRounds", config.maxRelayRounds), config.autonomousChatPace.name))

    class ContinuationUnavailable : IllegalStateException("Group wave continuation was not confirmed")

    suspend fun advance(claim: GroupDispatchClaim, batch: Batch, replies: JSONArray): Batch? {
        // A successful null batch ends the wave. A missing or malformed
        // journal response does not, and must not turn into a successful finish.
        val response = claim.advanceWave(batch.step, replies) ?: throw ContinuationUnavailable()
        currentCoroutineContext().ensureActive()
        if (!response.has("batch")) throw ContinuationUnavailable()
        if (response.isNull("batch")) return null
        return decode(response.optJSONObject("batch")) ?: throw ContinuationUnavailable()
    }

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
        val handedOffWork = raw.optJSONObject("handoff")?.let { handoff ->
            val from = memberById[handoff.optString("from")] ?: return null
            if (targets.singleOrNull()?.memberId != handoff.optString("to") || !raw.optBoolean("peerFollowUp")) return null
            val text = handoff.optString("text").takeIf { it.isNotBlank() } ?: return null
            "@${from.mentionHandle}: $text"
        }.orEmpty()
        return Batch(step, targets, deliveries, attempts, raw.optBoolean("publicDiscussion"),
            raw.optBoolean("taskTargeted"), raw.optBoolean("peerFollowUp"), raw.optBoolean("mayContinue"), handedOffWork)
    }
}
