package com.agclio.ui.team

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.NativeBrowserSessions
import kotlinx.coroutines.launch

private data class DotBrowserRoom(val room: String, val members: Map<String, String>, val primary: String?)

private fun TeamDotController.browserRoom(): DotBrowserRoom? {
    val room = convStore.activeThreadId.value
    val thread = convStore.threads.value.firstOrNull { it.id == room } ?: return null
    val cfg = prefs.config.value.forRoomProjection(thread)
    if (cfg.dotWorkProfile != DotWorkProfile.WORK) return null
    if (thread.mode == TeamDotMode.GROUP_CHAT) {
        if (cfg.activeRoomProfileId != room) return null
        return DotBrowserRoom(room, cfg.groupMembers.associate { it.memberId to it.modelId },
            cfg.workAdministrator.validFor(cfg.groupMembers)?.memberId)
    }
    val voice = voiceCallOwner?.takeIf { it.roomId == room && it.workProfile == DotWorkProfile.WORK }
    val agent = voice?.agent ?: activeAgent()
    val model = voice?.modelId ?: activeModelId(agent).ifBlank { uiState.value.coordinatorModelId }
    val member = dotSoloMemberId(agent, voice)
    return DotBrowserRoom(room, mapOf(member to model), member)
}

internal fun TeamDotController.notifyDotBrowserUserTurnStarted(roomId: String) {
    browserRoom()?.takeIf { it.room == roomId }?.let { room ->
        NativeBrowserSessions.onUserTurnStarted(
            ownerMatches = { owner -> viewModel.teamRuntime.dotGroup.ownsBrowserSession(room.room, owner, room.members) },
        )
    }
}

internal class DotBrowserActions(
    val open: () -> Unit,
    val hasBrowser: Boolean,
    val owns: (BrowserSessionOwner) -> Boolean,
    val requestedOwner: BrowserSessionOwner?,
    val consumeRequestedOwner: (BrowserSessionOwner) -> Unit,
)

@Composable
internal fun rememberDotBrowserActions(controller: TeamDotController, state: TeamDotUiState,
    visible: Boolean): DotBrowserActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentVisible by rememberUpdatedState(visible)
    val room = controller.browserRoom()?.takeIf { it.room == state.activeThreadId }
    var requestedOwner by remember(room) { mutableStateOf<BrowserSessionOwner?>(null) }
    val group = controller.viewModel.teamRuntime.dotGroup
    val entries by NativeBrowserSessions.entries.collectAsStateWithLifecycle()
    fun current() = currentVisible && room != null && controller.browserRoom() == room
    fun owns(owner: BrowserSessionOwner): Boolean =
        current() && group.ownsBrowserSession(room!!.room, owner, room.members)

    val open = {
        if (current() && room != null) scope.launch {
            val actual = NativeBrowserSessions.entries.value.filter { owns(it.owner) && it.session.isActiveHost(it.host) }
            val primary = group.primaryBrowserOwner(room.room, room.members, room.primary)
            val existing = actual.singleOrNull() ?: actual.singleOrNull { it.owner == primary }
            val owner = existing?.owner ?: primary.takeIf { actual.isEmpty() }
            val confirmed = owner != null && (existing != null ||
                group.confirmPrimaryBrowserOwner(room.room, room.members, room.primary, owner))
            if (!current()) return@launch
            val opened = confirmed && NativeBrowserSessions.openInteractive(owner!!) { owns(owner) &&
                (existing != null || group.primaryBrowserOwner(room.room, room.members, room.primary) == owner) }
            if (opened && current()) requestedOwner = owner
            if (!opened && current()) AppToastHelper.showToast(
                context.getString(if (actual.size > 1) R.string.team_dot_browser_choose_hint
                    else R.string.team_dot_browser_start_hint), ChatToastType.INFO)
        }
        Unit
    }
    return DotBrowserActions(open, entries.any { owns(it.owner) && it.session.isActiveHost(it.host) }, ::owns, requestedOwner, { if (requestedOwner == it) requestedOwner = null })
}
