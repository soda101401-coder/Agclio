package com.agclio.ui.team

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Report the actually visible room, not the last selected room stored for navigation. */
@Composable
internal fun ObserveDotNotificationRoom(controller: TeamDotController, visible: Boolean) {
    val owner = remember { Any() }
    val roomId by controller.convStore.activeThreadId.collectAsStateWithLifecycle()
    DisposableEffect(owner, roomId, visible) {
        if (visible && roomId.isNotBlank()) DotMessageNotifications.showRoom(owner, roomId, controller.appContext)
        onDispose { DotMessageNotifications.hideRoom(owner) }
    }
}
