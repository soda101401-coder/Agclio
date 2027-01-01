package com.agclio.ui.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamDotRoomProjectionTest {
    private fun group(id: String, title: String) =
        TeamDotThreadMeta(id, title, 0L, 0L, mode = TeamDotMode.GROUP_CHAT)

    @Test fun discussionPaceBelongsToRoomAndLegacyGlobalValueIsPreserved() {
        val a = TeamDotConfig(activeRoomProfileId = "a", autonomousChatPace = AutonomousChatPace.LIVELY,
            roomProfiles = mapOf("b" to TeamDotRoomProfile(autonomousChatPace = AutonomousChatPace.QUIET)))
        assertEquals(AutonomousChatPace.LIVELY, a.forRoomProjection(group("a", "A")).autonomousChatPace)
        assertEquals(AutonomousChatPace.QUIET, a.forRoomProjection(group("b", "B")).autonomousChatPace)
        assertEquals(AutonomousChatPace.BALANCED, a.forRoomProjection(group("fresh", "Fresh")).autonomousChatPace)
        val legacy = savedDiscussionPace(org.json.JSONObject().put("autonomousChatPace", "LIVELY"), AutonomousChatPace.BALANCED)
        assertEquals(AutonomousChatPace.LIVELY, savedDiscussionPace(org.json.JSONObject(), legacy))
        assertEquals(AutonomousChatPace.QUIET, savedDiscussionPace(org.json.JSONObject().put("autonomousChatPace", "QUIET"), legacy))
    }

    @Test fun nextRoomNeverBorrowsPreviousGroupProfileBeforeActivation() {
        val a = TeamDotConfig(activeRoomProfileId = "a", groupName = "Team A",
            groupAnnouncement = "A announcement",
            roomProfiles = mapOf("b" to TeamDotRoomProfile(groupName = "Team B", groupAnnouncement = "B announcement")))
        val b = a.forRoomProjection(group("b", "B"))
        assertEquals("b", b.activeRoomProfileId)
        assertEquals("Team B", b.groupName)
        assertEquals("B announcement", b.groupAnnouncement)
        assertEquals("A announcement", a.forRoomProjection(group("a", "A")).groupAnnouncement)
        val fresh = a.forRoomProjection(group("c", "Fresh C"))
        assertEquals("Fresh C", fresh.groupName)
        assertTrue(fresh.groupAnnouncement.isEmpty())
        assertTrue(fresh.groupMembers.isEmpty())
    }

    @Test fun builtinWorkRoomsAndSoloModeAreIndependent() {
        val video = group("video", "Video").copy(presetId = TeamDotGroupPreset.VIDEO_TEAM.id)
        val novel = group("novel", "Novel").copy(presetId = TeamDotGroupPreset.NOVEL_TEAM.id)
        val solo = TeamDotThreadMeta("solo", "Dot", 0L, 0L, mode = TeamDotMode.COORDINATOR)
        val config = TeamDotConfig(activeRoomProfileId = video.id,
            groupPresetId = video.presetId, dotWorkProfile = DotWorkProfile.PURE_CHAT,
            soloWorkProfile = DotWorkProfile.PURE_CHAT,
            roomProfiles = mapOf(novel.id to TeamDotRoomProfile(groupPresetId = novel.presetId)))
        assertEquals(DotWorkProfile.WORK, config.forRoomProjection(video).dotWorkProfile)
        assertEquals(DotWorkProfile.WORK, config.forRoomProjection(novel).dotWorkProfile)
        assertEquals(DotWorkProfile.PURE_CHAT, config.forRoomProjection(group("custom", "Custom")).dotWorkProfile)
        assertEquals(DotWorkProfile.PURE_CHAT, config.copy(dotWorkProfile = DotWorkProfile.WORK).forRoomProjection(solo).dotWorkProfile)
        assertEquals(DotWorkProfile.WORK, config.copy(soloWorkProfile = DotWorkProfile.WORK).forRoomProjection(solo).dotWorkProfile)
    }

    @Test fun onlyCompletedAttachmentsAreSavedForReturningToOriginalRoom() {
        val a = TeamDotAttachment("a", "first.txt")
        val uploading = TeamDotAttachment("pending", "still loading.txt", isUploading = true)
        val b = TeamDotAttachment("b", "other-room.txt")
        val drafts = mutableMapOf("a" to TeamDotAttachmentDraft.capture(listOf(a, uploading), emptyMap()))
        assertTrue(drafts["b"] == null)
        drafts["b"] = TeamDotAttachmentDraft.capture(listOf(b), emptyMap())
        assertEquals(listOf(a), drafts.remove("a")?.attachments)
        assertEquals(listOf(b), drafts.remove("b")?.attachments)
    }
}
