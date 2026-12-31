package com.agclio.ui.team

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DotRoomDeletionIdentityTest {
    @Test fun customGroupsAreDeletableRegardlessOfPreset() {
        assertTrue(isDeletableDotGroup("dot-room-c79093a1", TeamDotMode.GROUP_CHAT))
        // A user's preset/name edits do not make their actual room built-in.
        assertTrue(isDeletableDotGroup("legacy-custom-room", TeamDotMode.GROUP_CHAT))
    }

    @Test fun builtInsAndSoloRemainProtected() {
        for (id in listOf("dot-stream-solo", "dot-stream-group", "dot-room-video", "dot-room-novel", "")) {
            assertFalse(isDeletableDotGroup(id, TeamDotMode.GROUP_CHAT))
        }
        assertFalse(isDeletableDotGroup("dot-room-user-solo", TeamDotMode.COORDINATOR))
    }
}
