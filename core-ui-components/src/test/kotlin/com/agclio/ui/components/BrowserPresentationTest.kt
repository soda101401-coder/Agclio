package com.agclio.ui.components

import com.agclio.data.webpreview.WebPreviewHandoffState
import com.agclio.data.webpreview.WebPreviewState
import com.agclio.data.webpreview.WebPreviewTabSummary
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserPresentationTest {
    private val idle = WebPreviewState(attached = true, activeTabId = "a")
    private val live = idle.copy(agentDriving = true, url = "https://example.org")

    @Test fun backgroundUpdatesDoNotWakeTheComposer() {
        val changed = idle.copy(title = "Updated", loading = true, recentRoutes = listOf("/next"))
        assertTrue(idle.sameBrowserPresentation(changed))
        assertTrue(live.sameBrowserPresentation(live.copy(consoleErrors = 10, hmrPulseTs = 42)))
        assertFalse(idle.sameBrowserPresentation(live))
        assertFalse(live.sameBrowserPresentation(idle))
    }

    @Test fun preserveOwnerPriorityAndInlineTransitions() {
        assertFalse(live.sameBrowserPresentation(live.copy(lastAgentActivityTs = 100)))
        assertFalse(live.sameBrowserPresentation(live.copy(title = "Ready")))
        assertFalse(live.sameBrowserPresentation(live.copy(activeTabId = "b")))
        assertFalse(live.sameBrowserPresentation(live.copy(tabs = listOf(WebPreviewTabSummary("a")))))
        assertFalse(idle.sameBrowserPresentation(idle.copy(handoff = WebPreviewHandoffState("id", "help"))))
        assertFalse(live.sameBrowserPresentation(live.copy(attached = false)))
    }

    @Test fun sheetOnlyHostWakesOnOpenAndTracksControlsUntilClosed() {
        val open = live.copy(takeoverSheetOpen = true)
        assertTrue(idle.sameBrowserPresentation(live, sheetOnly = true))
        assertFalse(live.sameBrowserPresentation(open, sheetOnly = true))
        assertTrue(open.sameBrowserPresentation(open.copy(consoleErrors = 7, hmrPulseTs = 99, recentRoutes = listOf("/x")), sheetOnly = true))
        assertFalse(open.sameBrowserPresentation(open.copy(canGoBack = true), sheetOnly = true))
        assertFalse(open.sameBrowserPresentation(live, sheetOnly = true))
    }
}
