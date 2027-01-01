package com.agclio.ui.team

import com.agclio.domain.model.AgentKind
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GroupAdministratorTest {
    private fun member(id: String, membership: String) =
        GroupMemberConfig(id, AgentKind.CODEX, "model", id, id, membershipId = membership)
    private fun room(id: String) = TeamDotThreadMeta(id, id, 0L, 0L, mode = TeamDotMode.GROUP_CHAT)

    @Test fun newVideoRosterDefaultsToDirectorButExistingAutomaticChoiceStaysAutomatic() {
        val director = member("director", "native-director")
        val reviewer = member("reviewer", "native-reviewer")
        val roster = listOf(director, reviewer)
        val ref = GroupAdministratorRef("director", "native-director")
        assertEquals(ref, newVideoAdministrator(null, roster, roster))
        assertNull(newVideoAdministrator(null, null, roster))
        val custom = GroupAdministratorRef("reviewer", "native-reviewer")
        assertEquals(custom, newVideoAdministrator(custom, null, roster))
        assertNull(newVideoAdministrator(GroupAdministratorRef("director", "stale"), null, roster))
    }

    @Test fun chooserUsesExactRoomAndMembershipAndCanReturnToAutomatic() {
        val original = member("model", "original")
        val ref = GroupAdministratorRef("model", "original")
        val a = TeamDotConfig(activeRoomProfileId = "a", dotWorkProfile = DotWorkProfile.WORK, groupMembers = listOf(original))
        val selected = a.withWorkAdministrator("a", ref)
        assertEquals(ref, selected.workAdministrator)
        assertEquals(selected, selected.withWorkAdministrator("other", null))
        assertNull(selected.withWorkAdministrator("a", null).workAdministrator)
        val replaced = selected.copy(groupMembers = listOf(member("model", "replacement")))
        assertNull(ref.validFor(replaced.groupMembers))
        assertEquals(replaced, replaced.withWorkAdministrator("a", ref))
        assertEquals(ref, ref.validFor(listOf(original.copy(displayName = "Renamed"))))
    }

    @Test fun roomProjectionAndJsonRetainOnlyTheExactSelection() {
        val ref = GroupAdministratorRef("same", "a-membership")
        val otherRef = GroupAdministratorRef("same", "b-membership")
        val a = TeamDotConfig(activeRoomProfileId = "a", dotWorkProfile = DotWorkProfile.WORK,
            groupMembers = listOf(member("same", "a-membership")), workAdministrator = ref,
            roomProfiles = mapOf("b" to TeamDotRoomProfile(dotWorkProfile = DotWorkProfile.WORK,
                groupMembers = listOf(member("same", "b-membership")), workAdministrator = otherRef)))
        assertEquals(ref, a.forRoomProjection(room("a")).workAdministrator)
        assertEquals(otherRef, a.forRoomProjection(room("b")).workAdministrator)
        assertNull(a.forRoomProjection(room("fresh")).workAdministrator)
        assertEquals(ref, decodeGroupAdministrator(JSONObject().put("workAdministrator", ref.toJson())))
        assertNull(decodeGroupAdministrator(JSONObject()))
        assertNull(decodeGroupAdministrator(JSONObject().put("workAdministrator",
            GroupAdministratorRef("same", "").toJson())))
    }

    @Test fun explicitSelectionOfLegacyMemberEstablishesIdentityWithoutGuessing() {
        val a = TeamDotConfig(activeRoomProfileId = "old", dotWorkProfile = DotWorkProfile.WORK,
            groupMembers = listOf(member("same", "")))
        val chosen = a.withWorkAdministrator("old", GroupAdministratorRef("same", ""))
        assertTrue(chosen.workAdministrator!!.membershipId.isNotBlank())
        assertEquals(chosen.workAdministrator, chosen.workAdministrator.validFor(chosen.groupMembers))
        assertEquals(a, a.copy(dotWorkProfile = DotWorkProfile.PURE_CHAT)
            .withWorkAdministrator("old", GroupAdministratorRef("same", "")).copy(dotWorkProfile = DotWorkProfile.WORK))
    }
}
