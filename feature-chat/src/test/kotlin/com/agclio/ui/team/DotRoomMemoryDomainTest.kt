package com.agclio.ui.team

import com.agclio.data.agent.team.DotMemoryDomain
import org.junit.Assert.*
import org.junit.Test

class DotRoomMemoryDomainTest {
    private fun room(id: String, mode: TeamDotMode = TeamDotMode.GROUP_CHAT, preset: String = "") =
        TeamDotThreadMeta(id, "Fixture", 0, 0, mode = mode, presetId = preset)

    @Test fun customGroupsDefaultToChatAndExplicitWorkSharesDevelopmentMemory() {
        val custom = room("dot-room-user", preset = "video_team")
        assertEquals(DotWorkProfile.PURE_CHAT, initialGeneralRoomWorkProfile(custom.id, DotWorkProfile.WORK))
        assertEquals(DotWorkProfile.WORK, initialGeneralRoomWorkProfile(custom.id, DotWorkProfile.PURE_CHAT, DotWorkProfile.WORK))
        assertEquals(DotMemoryDomain.CHAT, custom.memoryDomain(DotWorkProfile.PURE_CHAT))
        assertEquals(DotMemoryDomain.WORK, custom.memoryDomain(DotWorkProfile.WORK))
        assertEquals(DotWorkProfile.WORK, initialGeneralRoomWorkProfile("dot-stream-group", DotWorkProfile.WORK))
    }

    @Test fun the_existing_settings_entry_uses_the_same_domain_as_native_turns() {
        for (id in listOf("dot-room-custom", "dot-room-video", "dot-room-novel", "dot-stream-solo")) {
            for (work in DotWorkProfile.entries) {
                val state = TeamDotUiState(activeThreadId = id, dotWorkProfile = work)
                assertEquals(room(id).memoryDomain(work), state.currentMemoryDomain())
            }
        }
    }

    @Test fun builtInVideoSharesWorkAndNovelNeverJoinsEitherMemoryDomain() {
        for (work in DotWorkProfile.entries) {
            assertEquals(DotMemoryDomain.WORK, room("dot-room-video").memoryDomain(work))
            assertNull(room("dot-room-novel").memoryDomain(work))
        }
        val solo = room("dot-room-solo", TeamDotMode.COORDINATOR)
        assertEquals("dot", solo.memoryDomain(DotWorkProfile.PURE_CHAT)?.namespace)
        assertEquals("default", solo.memoryDomain(DotWorkProfile.WORK)?.namespace)
    }
}
