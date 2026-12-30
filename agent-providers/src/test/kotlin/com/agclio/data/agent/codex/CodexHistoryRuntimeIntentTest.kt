package com.agclio.data.agent.codex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexHistoryRuntimeIntentTest {
    @Test fun onlyExplicitKnownHistoryReopenSelectsTheUserRuntimeWithoutInventingAnOwner() {
        var selected = 0
        val current = { selected++; "app:linux:debian" }
        assertEquals("app:linux:ubuntu", codexLaunchRuntimeIntent("app:linux:ubuntu", "resume", true, current))
        assertEquals(0, selected)
        assertNull(codexLaunchRuntimeIntent(null, "resume", false, current))
        assertNull(codexLaunchRuntimeIntent(null, "send", true, current))
        assertNull(codexLaunchRuntimeIntent(null, "list", true, current))
        assertEquals(0, selected)
        assertEquals("app:linux:debian", codexLaunchRuntimeIntent(null, "resume", true, current))
        assertEquals("app:linux:debian", codexLaunchRuntimeIntent(null, "create", false, current))
        assertEquals(2, selected)
    }
}
