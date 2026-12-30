package com.agclio.ui.chat

import com.agclio.domain.model.AgentKind
import org.junit.Assert.*
import org.junit.Test

class ChatWorkspaceNavigationTest {
    @Test fun ordinaryLocalNeverShowsProjectCapsule() {
        assertFalse(showNativeProjectCapsule(false, false))
        assertTrue(showNativeProjectCapsule(false, true))
        assertTrue(showNativeProjectCapsule(true, false))
    }

    @Test fun nativeCloudStillHasAnEntryWhileOtherLocalAgentsBrowseFolders() {
        assertTrue(openNativeProjectPicker(false, false, AgentKind.CODEX, false, false))
        assertTrue(openNativeProjectPicker(false, false, AgentKind.CLAUDE, false, false))
        assertTrue(openNativeProjectPicker(false, false, AgentKind.AGY, false, true))
        assertFalse(openNativeProjectPicker(false, false, AgentKind.AGY, false, false))
        assertFalse(openNativeProjectPicker(false, false, AgentKind.OPENCODE, false, false))
        assertFalse(openNativeProjectPicker(false, false, AgentKind.DSH, false, false))
        assertFalse(openNativeProjectPicker(false, false, AgentKind.CODEX, true, true))
        assertTrue(openNativeProjectPicker(true, false, AgentKind.DSH, true, false))
    }
}
