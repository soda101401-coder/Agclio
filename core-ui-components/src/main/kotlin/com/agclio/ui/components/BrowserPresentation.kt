package com.agclio.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.data.webpreview.WebPreviewSession
import com.agclio.data.webpreview.WebPreviewState
import kotlinx.coroutines.flow.distinctUntilChanged

// Keep the complete session available to browser tools. Only filter the UI subscription.
internal fun WebPreviewState.sameBrowserPresentation(other: WebPreviewState, sheetOnly: Boolean = false): Boolean {
    if (takeoverSheetOpen != other.takeoverSheetOpen) return false
    if (takeoverSheetOpen) {
        return attached == other.attached && url == other.url && title == other.title &&
            loading == other.loading && canGoBack == other.canGoBack && canGoForward == other.canGoForward &&
            tabs == other.tabs && activeTabId == other.activeTabId && viewport == other.viewport &&
            agentDriving == other.agentDriving && agentPaused == other.agentPaused &&
            handoff == other.handoff && agentAction == other.agentAction
    }
    if (sheetOnly) return true
    if (attached != other.attached || agentDriving != other.agentDriving || handoff != other.handoff) return false
    if (!agentDriving && handoff == null) return true
    // Only these fields affect inline selection, visibility, the title or action highlight.
    return lastAgentActivityTs == other.lastAgentActivityTs && activeTabId == other.activeTabId &&
        url == other.url && title == other.title && tabs.isEmpty() == other.tabs.isEmpty() &&
        agentAction == other.agentAction
}

@Composable
internal fun WebPreviewSession.browserPresentation(
    sheetOnly: Boolean = false,
    visible: Boolean = true,
): WebPreviewState {
    // During the exit transition keep one frame without collecting the hidden session.
    if (!visible) return remember(this) { state.value }
    val updates = remember(this, sheetOnly) {
        state.distinctUntilChanged { old, new -> old.sameBrowserPresentation(new, sheetOnly) }
    }
    val current by updates.collectAsStateWithLifecycle(initialValue = remember(this) { state.value })
    return current
}
