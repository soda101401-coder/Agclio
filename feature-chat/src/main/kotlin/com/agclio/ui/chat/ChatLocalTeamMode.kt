package com.agclio.ui.chat

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.LocalFileLinkHandler
import com.agclio.ui.components.label
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone

/** Ordinary Team work is in the shared composer slot. Preserve urgent wake and recovery actions. */
@Composable
internal fun ChatLocalTeamStatus(
    viewModel: ChatViewModel,
    conversation: Conversation,
    showToast: (String, ChatToastType?) -> Unit,
) {
    val team = viewModel.teamRuntime
    val sessions by team.sessions.collectAsStateWithLifecycle()
    val unconfirmedWakeRoots by team.unconfirmedWakeRoots.collectAsStateWithLifecycle()
    val runtimeId = viewModel.workspaceRuntimeId(conversation)
    val graphCurrent = sessions.filter { team.matchesNativeConversation(it, conversation, runtimeId) }
        .maxByOrNull { it.updatedAtMs }
    if (graphCurrent?.sessionId?.let { it in unconfirmedWakeRoots } == true) {
        DsHintBanner(
            text = stringResource(R.string.chat_local_team_wake_unconfirmed),
            tone = DsStatusTone.WARNING,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
        )
    }
    val recovered by team.recoveredNodes.collectAsStateWithLifecycle()
    val interrupted = remember(recovered, graphCurrent) {
        recovered.filter { it.rootSessionId == graphCurrent?.rootSessionId && it.parentSessionId != null }
    }
    if (interrupted.isEmpty()) return
    val openConversation = LocalFileLinkHandler.current.onOpenConversation
    DsSettingsGroup(
        count = interrupted.size,
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)
            .heightIn(max = 192.dp).verticalScroll(rememberScrollState()),
        dividerStartIndent = 54.dp,
    ) { index ->
        val node = interrupted[index]
        key(node.sessionId) {
            val kind = AgentKind.entries.firstOrNull { it.name.equals(node.agentKind, ignoreCase = true) } ?: AgentKind.AGY
            DsSettingsRow(
                title = node.title.ifBlank { kind.label() },
                subtitle = listOfNotNull(kind.label(), stringResource(R.string.chat_local_team_interrupted),
                    node.error?.takeIf { it.isNotBlank() }).joinToString(" · "),
                leading = { AgentBrandLogo(agent = kind, size = 18.dp) },
                trailing = {
                    DsIconButton(icon = DsRoundedIcons.Close, label = stringResource(R.string.team_dot_dismiss_node_cd),
                        onClick = { viewModel.viewModelScope.launch { team.dismissRecoveredNode(node.sessionId) } })
                },
                onClick = { node.nativeOwner?.conversationId?.let(openConversation) },
            )
        }
    }
}
