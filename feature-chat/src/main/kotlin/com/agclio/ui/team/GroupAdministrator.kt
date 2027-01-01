package com.agclio.ui.team

import org.json.JSONObject
import java.util.UUID

/** Room-local assignment preference, never a persistent native execution owner. */
internal data class GroupAdministratorRef(val memberId: String, val membershipId: String) {
    fun toJson() = JSONObject().put("memberId", memberId).put("membershipId", membershipId)
}

internal fun GroupAdministratorRef?.validFor(members: List<GroupMemberConfig>): GroupAdministratorRef? =
    this?.takeIf { ref -> ref.membershipId.isNotBlank() && members.count {
        it.memberId == ref.memberId && it.membershipId == ref.membershipId
    } == 1 }

internal fun decodeGroupAdministrator(obj: JSONObject): GroupAdministratorRef? =
    obj.optJSONObject("workAdministrator")?.let {
        GroupAdministratorRef(it.optString("memberId"), it.optString("membershipId"))
            .takeIf { ref -> ref.memberId.isNotBlank() && ref.membershipId.isNotBlank() }
    }


// A stale chooser callback must not mutate a different room or a replacement member.
internal fun TeamDotConfig.withWorkAdministrator(roomId: String, selected: GroupAdministratorRef?): TeamDotConfig {
    val active = activeRoomProfileId.ifBlank { TeamDotConversationStore.GROUP_STREAM_ID }
    if (active != roomId || dotWorkProfile != DotWorkProfile.WORK) return this
    if (selected == null) return copy(workAdministrator = null)
    val member = groupMembers.singleOrNull {
        it.memberId == selected.memberId && it.membershipId == selected.membershipId
    } ?: return this
    val identified = if (member.membershipId.isBlank()) member.copy(membershipId = UUID.randomUUID().toString()) else member
    return copy(groupMembers = groupMembers.map { if (it === member) identified else it },
        workAdministrator = GroupAdministratorRef(identified.memberId, identified.membershipId))
}


/** The video preset generates its director first; never reinterpret an existing room's auto choice. */
internal fun newVideoAdministrator(
    previous: GroupAdministratorRef?,
    newlyGenerated: List<GroupMemberConfig>?,
    roster: List<GroupMemberConfig>,
): GroupAdministratorRef? = previous.validFor(roster)
    ?: newlyGenerated?.firstOrNull()?.let { GroupAdministratorRef(it.memberId, it.membershipId) }.validFor(roster)
