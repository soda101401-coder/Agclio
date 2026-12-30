package com.agclio.ui.team

import org.junit.Assert.*
import org.junit.Test

class TeamDotVideoAssetsTest {
    @Test fun onlyVideoWorkGroupUsesRegisteredVideoAssets() {
        val config = TeamDotConfig(groupPresetId = TeamDotGroupPreset.VIDEO_TEAM.id, dotWorkProfile = DotWorkProfile.WORK)
        assertTrue(isVideoWorkRoom(TeamDotMode.GROUP_CHAT, config))
        assertFalse(isVideoWorkRoom(TeamDotMode.COORDINATOR, config))
        assertFalse(isVideoWorkRoom(TeamDotMode.GROUP_CHAT, config.copy(dotWorkProfile = DotWorkProfile.PURE_CHAT)))
        assertFalse(isVideoWorkRoom(TeamDotMode.GROUP_CHAT, config.copy(groupPresetId = TeamDotGroupPreset.GENERAL.id)))
    }

    @Test fun agentReceivesExactRoomAndProfileReferencesWithoutMediaPayload() {
        val own = DotVideoAssetRef("room-a", "profile-a", "plan-1", "primary", 7)
        val foreign = own.copy(profile = "other", assetId = "private")
        val otherRoom = own.copy(roomId = "room-b", assetId = "hidden")
        val attachments = listOf(own, own, foreign, otherRoom).mapIndexed { i, ref ->
            TeamDotAttachment("attachment-$i", "movie.mp4", localUri = "content://example/private", size = 300_000_000, videoAsset = ref)
        }
        val prompt = videoAssetPrompt("room-a", "profile-a", attachments)
        assertTrue(prompt.contains("planId=plan-1 assetId=primary version=7"))
        assertEquals(1, prompt.lines().count { it.contains("assetId=primary") })
        assertFalse(prompt.contains("content://"))
        assertFalse(prompt.contains("assetId=private"))
        assertFalse(prompt.contains("assetId=hidden"))
        assertTrue(videoAssetPrompt("unknown", "profile-a", attachments).isEmpty())
    }
}
