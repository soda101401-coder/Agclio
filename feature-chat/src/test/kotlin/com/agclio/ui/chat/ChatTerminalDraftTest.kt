package com.agclio.ui.chat

import org.junit.Assert.*
import org.junit.Test

class ChatTerminalDraftTest {
    @Test fun appendKeepsLiveEditableDraftAndSelectionWhitespace() {
        assertEquals("unsaved  \n\n  panic: bad\n", appendTerminalSelection("unsaved  ", "  panic: bad\n"))
        assertEquals("  error\n", appendTerminalSelection("", "  error\n"))
        assertNull(appendTerminalSelection("existing", " \n"))
        assertNull(appendTerminalSelection("existing", "x".repeat(8001)))
    }

    @Test fun deliberateNavigationDoesNotInvalidateButWorkspaceAndOwnerDo() {
        val origin = SendOriginSnapshot("conversation", "CODEX", "host", "/project", terminalBoundary = 1)
        val owner = ScreenshotDraftTarget("conversation" to 1L, origin, "session", 1L, "/project", null, null, null, true)
        val expected = owner.forTerminalDraft()
        assertEquals(expected, owner.copy(destination = origin.copy(terminalBoundary = 2)).forTerminalDraft())
        assertNotEquals(expected, owner.copy(workingDirectory = "/other").forTerminalDraft())
        assertNotEquals(expected, owner.copy(destination = origin.copy(workspaceUri = "/other")).forTerminalDraft())
        assertNotEquals(expected, owner.copy(focus = "conversation" to 2L).forTerminalDraft())
        assertNotEquals(expected, owner.copy(destination = origin.copy(hostKey = "other-profile")).forTerminalDraft())
        assertNotEquals(expected, owner.copy(writable = false).forTerminalDraft())
    }

    @Test fun capturedEditorRejectsNewOwnerIncludingReturnToOldEditor() {
        val binding = ChatTerminalDraftBinding()
        var editor = "A" to 1L
        var written = ""
        val release = binding.bind {
            val expected = editor
            val append: (String) -> Boolean = { text -> if (editor != expected) false else { written += text; true } }
            append
        }
        val original = binding.capture()!!
        assertTrue(original("first"))
        editor = "B" to 2L
        assertFalse(original("wrong"))
        editor = "A" to 3L
        assertFalse(original("wrong after return"))
        release()
        val replacement = binding.bind { { _: String -> error("stale action must not call replacement") } }
        editor = "A" to 3L
        assertFalse(original("wrong again"))
        assertEquals("first", written)
        replacement()
        assertNull(binding.capture())
    }
}
