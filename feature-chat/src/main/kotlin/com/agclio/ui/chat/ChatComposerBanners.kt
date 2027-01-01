@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.chat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalContentColor
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import com.agclio.core.resources.R
import com.agclio.data.agent.AgentChatControls
import com.agclio.data.agent.AgentConnection
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.Conversation
import com.agclio.theme.AgclioDesign
import com.agclio.theme.pressScaleFeedback
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.FileLinkHandler
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun ChatComposerAgentBanners(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    callbacks: ChatComposerCallbacks,
    fileLinkHandler: FileLinkHandler,
    currentConv: Conversation?,
    activeControls: AgentChatControls?,
    hasBackendControls: Boolean,
) {
    val context = LocalContext.current
    val messages = state.messages
    val claudeChatState = state.claudeChatState
    val isClaudeChat = state.isClaudeChat
    val isOpenCodeChat = state.isOpenCodeChat
    val isReadOnlyChat = state.isReadOnlyChat
    val isActivelyRunning = state.isActivelyRunning
    val openClaudeSetup = callbacks.openClaudeSetup
    fun showToast(message: String, type: ChatToastType? = null) = callbacks.showToast(message, type)

    if (!isReadOnlyChat && currentConv != null && !currentConv.isCloud) {
        ChatLocalTeamStatus(viewModel, currentConv, callbacks.showToast)
    }

    if (isOpenCodeChat && !isReadOnlyChat) {
        val focusedInteractions = remember(viewModel, currentConv?.id) {
            val id = currentConv?.id
            viewModel.openCodeChildInteractions.map { requests ->
                requests.filter { it.parentId == id }
            }.distinctUntilChanged()
        }
        val childInteractions by focusedInteractions.collectAsStateWithLifecycle(initialValue = emptyList())
        childInteractions.firstOrNull()?.let { first ->
            val waitingLabel = listOfNotNull(
                stringResource(R.string.agclio_execution_state_waiting_approval).takeIf { first.needsApproval },
                stringResource(R.string.agclio_execution_state_waiting_input).takeIf { first.needsInput }
            ).joinToString(" / ")
            val bannerText = if (childInteractions.size == 1) {
                "${first.title} · $waitingLabel"
            } else {
                stringResource(R.string.composer_children_waiting, "${first.title} · $waitingLabel", childInteractions.size - 1)
            }
            DsHintBanner(
                text = bannerText,
                tone = DsStatusTone.WARNING,
                actionLabel = stringResource(R.string.composer_open_child),
                onAction = { viewModel.selectConversation(first.sessionId) },
                modifier = Modifier.padding(
                    horizontal = AgclioDesign.spacing.md,
                    vertical = AgclioDesign.spacing.xs
                )
            )
        }
        val openCodeRevert by viewModel.openCodeNativeRevert.collectAsStateWithLifecycle()
        com.agclio.ui.opencode.OpenCodeNativeRevertPanel(
            observed = openCodeRevert,
            sessionId = currentConv?.id,
            running = isActivelyRunning,
            onSettle = viewModel::settleOpenCodeNativeRevert,
        )
    }

    // Empty chats already have the home prompt. Do not add a second reconnect action.
    val rustSignedIn = state.rustAuthStatus?.phase == com.agclio.data.session.AuthPhase.SIGNED_IN
    val setup = state.setupEntry.takeUnless { isReadOnlyChat }.suppressStaleSignedOut(rustSignedIn)
    if (messages.isNotEmpty() && setup != null) {
        setup.action?.let { action ->
            com.agclio.ui.designsystem.DsConnectionNotice(
                title = setup.label,
                detail = setup.detail,
                actionLabel = action.label,
                onAction = action.onClick,
                modifier = Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.md)
            )
        }
    }

    // Claude account status and live subagent navigation; model options live in the shared popover.
    if (isClaudeChat) {
        if (messages.isNotEmpty() && !state.serverRestarting && setup == null && !rustSignedIn) {
            com.agclio.ui.claude.ClaudeStatusBanner(
                state = claudeChatState,
                onSignIn = { callbacks.onOpenClaudeLogin() },
                onSetup = openClaudeSetup,
                autoWake = state.canWakeLocalCli,
                onRetry = { viewModel.refreshClaudeAccountStatus() }
            )
        }
        LaunchedEffect(viewModel) {
            viewModel.claudeControlMessages.collect { message ->
                showToast(message, ChatToastType.INFO)
            }
        }
    }
    // Surface ACP connection/auth/install strip above composer when disconnected, connecting,
    // or when an ACP turn fails with an auth error (even if controls are absent or still READY).
    if (!isReadOnlyChat && setup == null) {
        val convError = state.conversationError?.takeIf { it.isNotBlank() }
        val hasAcpError = currentConv?.acpProvider != null && convError != null
        val effectiveConnection = when {
            hasBackendControls && activeControls != null && activeControls.connection != AgentConnection.READY ->
                activeControls.connection
            else -> null
        }
        if (effectiveConnection != null) {
            val builtInAcpId = remember(currentConv?.agent) {
                currentConv?.agent?.let { AcpPreferences.builtIn(it)?.id }
            }
            val customAcpName = currentConv?.let { conversation ->
                val provider = conversation.acpProvider?.takeIf { it.isNotBlank() }
                conversation.acpProviderName?.takeIf { provider != null && provider != builtInAcpId }
            }
            AgentConnectionStrip(
                agent = currentConv?.agent ?: state.draftAgent,
                connection = effectiveConnection,
                connectionError = convError,
                onConnect = if (state.canWakeLocalCli) null else viewModel::reconnectChatControls,
                acpProviderName = customAcpName,
                onOpenAcpSettings = if (currentConv?.acpProvider != null) callbacks.onOpenAcpSettings else null,
            )
        } else if (hasAcpError && convError != null) {
            DsHintBanner(
                text = convError,
                tone = DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.chat_screen_reconnect),
                onAction = viewModel::reconnectChatControls,
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)
            )
        }
    }

    // an Antigravity cloud chat: its project, web preview, run a command, the chat on the web
    if (state.isAgyChat && currentConv?.isCloud == true) {
        com.agclio.ui.cloud.CloudChatStrip(
            projectName = state.cloudProjects.firstOrNull { it.id == currentConv?.cloudProjectId }?.name,
            onProject = { callbacks.onOpenCloudProjects() },
            onPreview = {
                if (messages.isEmpty()) AppToastHelper.showToast(
                    context.getString(R.string.main_ui_send_the_cloud_agent_a_message_first), ChatToastType.INFO
                ) else callbacks.onOpenCloudPreview()
            },
            onRunCommand = { callbacks.onOpenCloudRunCommand() }
        )
    }

    if (currentConv?.archived == true && !isReadOnlyChat) {
        ArchivedChatCalloutBanner(
            onUnarchive = { viewModel.setConversationArchived(currentConv.id, false) }
        )
    }

    // a subagent's chat can only be read: a note instead of the input
    if (isReadOnlyChat) {
        com.agclio.ui.claude.ReadOnlySubagentNote(currentConv?.subagentTypeName)
    }
}

private sealed interface ComposerPriorityStrip {
    data class Banner(
        val text: String,
        val tone: DsStatusTone,
        val actionLabel: String? = null,
        val onAction: (() -> Unit)? = null,
    ) : ComposerPriorityStrip

    data object PlanMode : ComposerPriorityStrip
}

@Composable
internal fun ChatComposerLiveStrips(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    collapseLightStrips: Boolean = false,
    onSelectPromptSuggestion: ((String) -> Unit)? = null,
    onSwitchModel: (() -> Unit)? = null,
) {
    val isReadOnlyChat = state.isReadOnlyChat

    if (state.isDshChat && !isReadOnlyChat) {
        com.agclio.ui.settings.OpenPendingDshSignIn(viewModel.dshSignInAccountManager)
    }

    // DSH account quota / action cards / live strip unified under a single DSH-gated projection.
    val dshBanner by viewModel.focusedDshBannerState.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = state.isDshChat && !isReadOnlyChat && state.setupEntry == null && dshBanner.accountAlert != null) {
        dshBanner.accountAlert?.let { alert ->
            com.agclio.ui.dsh.DshAccountAlertBanner(
                alert = alert,
                topUpUrl = dshBanner.topUpUrl,
                onSignIn = viewModel::startDshOfficialSignIn,
                onDismiss = { viewModel.dismissDshAccountAlert() }
            )
        }
    }

    DsExpandableContent(expanded = state.isDshChat && !isReadOnlyChat && dshBanner.actionCards.isNotEmpty()) {
        com.agclio.ui.dsh.DshActionCardsPanel(
            cards = dshBanner.actionCards,
            onAct = { cardId, verb -> viewModel.actOnDshActionCard(cardId, verb) }
        )
    }

    // The live goal is reached from the composer `+` menu, like 轨迹账本 and @引用会话;
    // it no longer renders as its own floating card above the composer.
    val hasDshLiveStrip = dshBanner.backgroundJobs.isNotEmpty() ||
        dshBanner.teamState?.tasks.orEmpty().isNotEmpty() ||
        dshBanner.teamState?.enabled == true
    DsExpandableContent(expanded = state.isDshChat && !isReadOnlyChat && hasDshLiveStrip) {
        com.agclio.ui.dsh.DshSessionToolsStrip(
            jobs = dshBanner.backgroundJobs,
            teamState = dshBanner.teamState,
            onKillJob = { jobId -> viewModel.killDshJob(jobId) },
            onSetAgentTeamEnabled = { enabled -> viewModel.setDshAgentTeamEnabled(enabled) },
        )
    }

    val pendingThreadContexts by viewModel.pendingThreadContexts.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = !isReadOnlyChat && pendingThreadContexts.isNotEmpty()) {
        PendingThreadContextStrip(
            contexts = pendingThreadContexts,
            onRemove = viewModel::removePendingThreadContext,
        )
    }

    val isPlanModeActive by viewModel.isFocusedPlanModeActive.collectAsStateWithLifecycle()
    val activeConnection = state.routedControls
        ?.takeIf { it.conversationId == state.currentConv?.id }
        ?.connection
    val livePhase = state.activeRunState
        .takeIf { it.conversationId == state.currentConv?.id }
        ?.phase
    val observedChrome by viewModel.focusedChatChrome.collectAsStateWithLifecycle()
    val chrome = observedChrome.forSession(viewModel.chatSessionKeyFor(state.currentConv))

    // Single priority-ranked status slot above the composer (at most 1 visible strip at a time).
    // Low-value internal telemetry (MCP progress, Claude hooks, OpenCode shell)
    // stays out of the composer stack so only actionable blockers or user-facing modes surface.
    val priorityStrip: ComposerPriorityStrip? = if (isReadOnlyChat || collapseLightStrips) {
        null
    } else when {
        chrome.quotaExhausted -> ComposerPriorityStrip.Banner(
            text = stringResource(R.string.composer_live_quota_exhausted),
            tone = DsStatusTone.WARNING,
            actionLabel = onSwitchModel?.let { stringResource(R.string.composer_switch_model) },
            onAction = onSwitchModel,
        )
        livePhase == AgentRunPhase.RATE_LIMITED -> ComposerPriorityStrip.Banner(
            text = stringResource(R.string.composer_live_phase_rate_limited),
            tone = DsStatusTone.WARNING,
            actionLabel = onSwitchModel?.let { stringResource(R.string.composer_switch_model) },
            onAction = onSwitchModel,
        )
        livePhase == AgentRunPhase.RECONNECTING && activeConnection != AgentConnection.CONNECTING ->
            ComposerPriorityStrip.Banner(
                text = stringResource(R.string.composer_live_phase_reconnecting),
                tone = DsStatusTone.WARNING,
                actionLabel = stringResource(R.string.chat_screen_reconnect),
                onAction = viewModel::reconnectChatControls,
            )
        livePhase == AgentRunPhase.RETRYING -> ComposerPriorityStrip.Banner(
            text = stringResource(R.string.composer_live_phase_retrying),
            tone = DsStatusTone.WARNING,
        )
        chrome.revertStaged -> ComposerPriorityStrip.Banner(
            text = stringResource(R.string.composer_opencode_revert_staged),
            tone = DsStatusTone.WARNING,
        )
        livePhase == AgentRunPhase.COMPACTING -> ComposerPriorityStrip.Banner(
            text = stringResource(R.string.composer_live_phase_compacting),
            tone = DsStatusTone.NEUTRAL,
        )
        chrome.acpNotice != null -> ComposerPriorityStrip.Banner(
            text = chrome.acpNotice.orEmpty(),
            tone = DsStatusTone.NEUTRAL,
        )
        isPlanModeActive -> ComposerPriorityStrip.PlanMode
        else -> null
    }

    DsExpandableContent(expanded = priorityStrip != null) {
        when (val strip = priorityStrip) {
            is ComposerPriorityStrip.Banner -> DsHintBanner(
                text = strip.text,
                tone = strip.tone,
                actionLabel = strip.actionLabel,
                onAction = strip.onAction,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
            ComposerPriorityStrip.PlanMode -> PlanModeStatusBar(onExit = viewModel::exitFocusedPlanMode)
            null -> Unit
        }
    }

    val promptSuggestions = chrome.promptSuggestions
    DsExpandableContent(
        expanded = !isReadOnlyChat && !collapseLightStrips && promptSuggestions.isNotEmpty() && onSelectPromptSuggestion != null
    ) {
        if (onSelectPromptSuggestion != null && promptSuggestions.isNotEmpty()) {
            PromptSuggestionsStrip(
                suggestions = promptSuggestions,
                onSelect = onSelectPromptSuggestion,
            )
        }
    }
}

/**
 * Unified compact pill chip for auxiliary strips rendered above the chat composer
 * (pending thread references/handoffs, Plan Mode, archived callout, prompt suggestions, DSH dock).
 * Enforces a consistent 32dp minimum height, hairline border, and `labelMedium` typography.
 */
@Composable
internal fun ComposerCompactChip(
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    contentPadding: PaddingValues = PaddingValues(
        horizontal = AgclioDesign.spacing.md,
        vertical = AgclioDesign.spacing.xs,
    ),
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Box(
            modifier = modifier
                .then(if (onClick != null) Modifier.pressScaleFeedback(interaction) else Modifier)
                .clip(pillShape)
                .background(containerColor, pillShape)
                .border(
                    width = AgclioDesign.borders.hairline,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                    shape = pillShape,
                )
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 32.dp)
                    .then(
                        if (onClick != null) {
                            Modifier.clickable(
                                interactionSource = interaction,
                                indication = LocalIndication.current,
                                role = Role.Button,
                                onClick = onClick,
                            )
                        } else {
                            Modifier
                        }
                    )
                    .padding(contentPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                content = content,
            )
        }
    }
}

@Composable
private fun ArchivedChatCalloutBanner(
    onUnarchive: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.xs,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        ComposerCompactChip(
            onClick = onUnarchive,
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = contentColor,
        ) {
            Text(
                text = stringResource(R.string.composer_archived_chat_label),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "· ${stringResource(R.string.chat_history_drawer_unarchive)}",
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = AgclioDesign.alpha.secondaryText),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PromptSuggestionsStrip(
    suggestions: List<String>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.xs,
            ),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        suggestions.forEach { suggestion ->
            ComposerCompactChip(
                onClick = { onSelect(suggestion) },
            ) {
                Text(
                    text = suggestion,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PlanModeStatusBar(
    onExit: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.xs
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ComposerCompactChip(
            onClick = onExit,
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = contentColor,
        ) {
            Icon(
                imageVector = DsRoundedIcons.Plan,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(AgclioDesign.iconSizes.xs)
            )
            Text(
                text = stringResource(R.string.chat_plan_mode_label),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = contentColor,
                maxLines = 1,
            )
            Text(
                text = "· ${stringResource(R.string.chat_plan_mode_exit)}",
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = AgclioDesign.alpha.secondaryText),
                maxLines = 1,
            )
            Icon(
                imageVector = DsRoundedIcons.Close,
                contentDescription = stringResource(R.string.chat_plan_mode_exit_description),
                tint = contentColor.copy(alpha = AgclioDesign.alpha.secondaryText),
                modifier = Modifier.size(AgclioDesign.iconSizes.xs)
            )
        }
    }
}
