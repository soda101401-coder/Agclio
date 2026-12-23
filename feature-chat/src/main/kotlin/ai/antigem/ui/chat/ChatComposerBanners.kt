@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.FileLinkHandler
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
    acpError: String?,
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

    if (!isReadOnlyChat && currentConv != null && !currentConv.paseo && !currentConv.isCloud) {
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
        childInteractions.forEach { request ->
            DsHintBanner(
                text = request.title + " · " + listOfNotNull(
                    stringResource(R.string.agclio_execution_state_waiting_approval).takeIf { request.needsApproval },
                    stringResource(R.string.agclio_execution_state_waiting_input).takeIf { request.needsInput }
                ).joinToString(" / "),
                tone = DsStatusTone.WARNING,
                actionLabel = stringResource(R.string.composer_open_child),
                onAction = { viewModel.selectConversation(request.sessionId) },
                modifier = Modifier.padding(
                    horizontal = AgclioDesign.spacing.md,
                    vertical = AgclioDesign.spacing.xs
                )
            )
        }
        val openCodeRevert by viewModel.openCodeNativeRevert.collectAsStateWithLifecycle()
        ai.antigem.ui.opencode.OpenCodeNativeRevertPanel(
            observed = openCodeRevert,
            sessionId = currentConv?.id,
            running = isActivelyRunning,
            onSettle = viewModel::settleOpenCodeNativeRevert,
        )
    }

    // Empty chats already have the home prompt. Do not add a second reconnect action.
    val setup = state.setupEntry?.takeUnless { isReadOnlyChat }
    if (messages.isNotEmpty() && setup != null) {
        setup.action?.let { action ->
            ai.antigem.ui.designsystem.DsConnectionNotice(
                title = setup.label,
                detail = setup.detail,
                actionLabel = action.label,
                onAction = action.onClick,
                modifier = Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.md)
            )
        }
    }

    // Claude startup/status and live subagent navigation; model options live in the shared popover.
    if (isClaudeChat) {
        DsExpandableContent(
            expanded = state.claudeStartup != null
        ) {
            ai.antigem.ui.claude.ClaudeStartupNotice(state.claudeStartup ?: "")
        }
        if (messages.isNotEmpty() && !state.serverRestarting && setup == null) {
            ai.antigem.ui.claude.ClaudeStatusBanner(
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
    // Only surface ACP connection/install strip above composer when disconnected or connecting;
    // reasoning tiers & execution permissions live in the clean Level-1 ComposerModelCardPopover.
    if (hasBackendControls && !isReadOnlyChat && setup == null) {
        activeControls?.takeIf { it.connection != AgentConnection.READY }?.let { controls ->
            val isCustomAcp = currentConv?.acpProvider?.let {
                it.isNotBlank() && it !in setOf("agy", "codex", "claude", "opencode")
            } == true
            AgentConnectionStrip(
                agent = currentConv?.agent ?: state.draftAgent,
                connection = controls.connection,
                connectionError = acpError,
                onConnect = if (state.canWakeLocalCli) null else viewModel::reconnectChatControls,
                acpProviderName = currentConv?.acpProviderName?.takeIf { isCustomAcp },
                onOpenAcpSettings = if (currentConv?.acpProvider != null) callbacks.onOpenAcpSettings else null,
            )
        }
    }

    // an Antigravity cloud chat: its project, web preview, run a command, the chat on the web
    if (state.isAgyChat && currentConv?.isCloud == true) {
        ai.antigem.ui.cloud.CloudChatStrip(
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
        ai.antigem.ui.claude.ReadOnlySubagentNote(currentConv?.subagentTypeName)
    }
}

@Composable
internal fun ChatComposerLiveStrips(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    collapseLightStrips: Boolean = false,
    serverQueuedCount: Int = 0,
    onSelectPromptSuggestion: ((String) -> Unit)? = null,
) {
    val isReadOnlyChat = state.isReadOnlyChat

    // DSH account quota / action cards / live strip unified under a single DSH-gated projection.
    val dshBanner by viewModel.focusedDshBannerState.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = state.isDshChat && !isReadOnlyChat && state.setupEntry == null && dshBanner.accountAlert != null) {
        dshBanner.accountAlert?.let { alert ->
            ai.antigem.ui.dsh.DshAccountAlertBanner(
                alert = alert,
                topUpUrl = dshBanner.topUpUrl,
                onSignIn = { viewModel.startDshOfficialSignIn(autoInstallIfMissing = false) },
                onDismiss = { viewModel.dismissDshAccountAlert() }
            )
        }
    }

    DsExpandableContent(expanded = state.isDshChat && !isReadOnlyChat && dshBanner.actionCards.isNotEmpty()) {
        ai.antigem.ui.dsh.DshActionCardsPanel(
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
        ai.antigem.ui.dsh.DshSessionToolsStrip(
            jobs = dshBanner.backgroundJobs,
            teamState = dshBanner.teamState,
            onFollowJobOutput = viewModel::followDshJobOutput,
            onKillJob = { jobId -> viewModel.killDshJob(jobId) },
            onSetAgentTeamEnabled = { enabled -> viewModel.setDshAgentTeamEnabled(enabled) },
        )
    }

    val isPlanModeActive by viewModel.isFocusedPlanModeActive.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = isPlanModeActive && !collapseLightStrips) {
        PlanModeStatusBar(onExit = viewModel::exitFocusedPlanMode)
    }

    val pendingThreadContexts by viewModel.pendingThreadContexts.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = !isReadOnlyChat && pendingThreadContexts.isNotEmpty()) {
        PendingThreadContextStrip(
            contexts = pendingThreadContexts,
            onRemove = viewModel::removePendingThreadContext,
        )
    }

    val activeConnection = state.routedControls
        ?.takeIf { it.conversationId == state.currentConv?.id }
        ?.connection
    val livePhase = state.activeRunState
        .takeIf { it.conversationId == state.currentConv?.id }
        ?.phase
    val livePhaseNotice: Pair<Int, DsStatusTone>? = when (livePhase) {
        AgentRunPhase.COMPACTING -> R.string.composer_live_phase_compacting to DsStatusTone.NEUTRAL
        AgentRunPhase.RECONNECTING -> if (activeConnection == AgentConnection.CONNECTING) null
            else R.string.composer_live_phase_reconnecting to DsStatusTone.WARNING
        AgentRunPhase.RETRYING -> R.string.composer_live_phase_retrying to DsStatusTone.WARNING
        AgentRunPhase.RATE_LIMITED -> R.string.composer_live_phase_rate_limited to DsStatusTone.WARNING
        else -> null
    }
    DsExpandableContent(expanded = !isReadOnlyChat && !collapseLightStrips && livePhaseNotice != null) {
        livePhaseNotice?.let { (resId, tone) ->
            DsHintBanner(
                text = stringResource(resId),
                tone = tone,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }
    }

    val activeMcpProgress by viewModel.activeMcpToolProgress.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = !isReadOnlyChat && !collapseLightStrips && activeMcpProgress != null) {
        activeMcpProgress?.let { msg ->
            DsHintBanner(
                text = stringResource(R.string.composer_mcp_progress_prefix, msg),
                tone = DsStatusTone.NEUTRAL,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }
    }

    val activeQuotaExhausted by viewModel.activeQuotaExhausted.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = !isReadOnlyChat && !collapseLightStrips && activeQuotaExhausted) {
        DsHintBanner(
            text = stringResource(R.string.composer_live_quota_exhausted),
            tone = DsStatusTone.WARNING,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
        )
    }

    val activeClaudeHook by viewModel.activeClaudeHook.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = !isReadOnlyChat && !collapseLightStrips && activeClaudeHook != null) {
        activeClaudeHook?.let { hook ->
            DsHintBanner(
                text = stringResource(R.string.composer_claude_hook_running_prefix, hook),
                tone = DsStatusTone.NEUTRAL,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }
    }

    val activeOpenCodeShell by viewModel.activeOpenCodeShell.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = !isReadOnlyChat && !collapseLightStrips && activeOpenCodeShell) {
        DsHintBanner(
            text = stringResource(R.string.composer_opencode_shell_running),
            tone = DsStatusTone.NEUTRAL,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
        )
    }

    val activeOpenCodeRevertStaged by viewModel.activeOpenCodeRevertStaged.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = !isReadOnlyChat && !collapseLightStrips && activeOpenCodeRevertStaged) {
        DsHintBanner(
            text = stringResource(R.string.composer_opencode_revert_staged),
            tone = DsStatusTone.WARNING,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
        )
    }

    val activeAcpNotice by viewModel.activeAcpNotice.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = !isReadOnlyChat && !collapseLightStrips && activeAcpNotice != null) {
        activeAcpNotice?.let { notice ->
            DsHintBanner(
                text = notice,
                tone = DsStatusTone.NEUTRAL,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }
    }

    val activePaseoWaitingOn by viewModel.activePaseoWaitingOn.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = !isReadOnlyChat && !collapseLightStrips && activePaseoWaitingOn != null) {
        activePaseoWaitingOn?.let { waiting ->
            DsHintBanner(
                text = stringResource(R.string.composer_paseo_waiting_on_prefix, waiting),
                tone = DsStatusTone.WARNING,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }
    }

    val activePaseoBgCount by viewModel.activePaseoBackgroundWorkCount.collectAsStateWithLifecycle()
    DsExpandableContent(expanded = !isReadOnlyChat && !collapseLightStrips && activePaseoBgCount > 0) {
        DsHintBanner(
            text = stringResource(R.string.composer_paseo_background_work_count, activePaseoBgCount),
            tone = DsStatusTone.NEUTRAL,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
        )
    }

    val activePaseoDisposition by viewModel.activePaseoSendDisposition.collectAsStateWithLifecycle()
    val paseoDispositionRes = when (activePaseoDisposition?.lowercase()) {
        "queued" -> R.string.composer_paseo_disposition_queued
        "steered" -> R.string.composer_paseo_disposition_steered
        "interrupted" -> R.string.composer_paseo_disposition_interrupted
        else -> null
    }
    DsExpandableContent(expanded = !isReadOnlyChat && !collapseLightStrips && paseoDispositionRes != null) {
        paseoDispositionRes?.let { resId ->
            DsHintBanner(
                text = stringResource(resId),
                tone = DsStatusTone.NEUTRAL,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }
    }

    val promptSuggestions by viewModel.activePromptSuggestions.collectAsStateWithLifecycle()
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

    DsExpandableContent(expanded = !isReadOnlyChat && !collapseLightStrips && serverQueuedCount > 0) {
        DsHintBanner(
            text = stringResource(R.string.composer_scroll_pill_queued, serverQueuedCount),
            tone = DsStatusTone.NEUTRAL,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
        )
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
        val interaction = remember { MutableInteractionSource() }
        val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
        val contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        Surface(
            modifier = Modifier.pressScaleFeedback(interaction),
            shape = pillShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = contentColor,
            border = BorderStroke(
                AgclioDesign.borders.hairline,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
            ),
            tonalElevation = AgclioDesign.elevation.flat,
            shadowElevation = AgclioDesign.elevation.flat,
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 32.dp)
                    .clip(pillShape)
                    .clickable(
                        interactionSource = interaction,
                        indication = LocalIndication.current,
                        role = Role.Button,
                        onClick = onUnarchive,
                    )
                    .padding(
                        horizontal = AgclioDesign.spacing.md,
                        vertical = AgclioDesign.spacing.xs,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                Text(
                    text = stringResource(R.string.composer_archived_chat_label),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                )
                Text(
                    text = "· ${stringResource(R.string.chat_history_drawer_unarchive)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = contentColor.copy(alpha = AgclioDesign.alpha.secondaryText),
                )
            }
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
        val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
        suggestions.forEach { suggestion ->
            val interaction = remember(suggestion) { MutableInteractionSource() }
            Surface(
                modifier = Modifier.pressScaleFeedback(interaction),
                shape = pillShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(
                    AgclioDesign.borders.hairline,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                ),
                tonalElevation = AgclioDesign.elevation.flat,
                shadowElevation = AgclioDesign.elevation.flat,
            ) {
                Text(
                    text = suggestion,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .clip(pillShape)
                        .clickable(
                            interactionSource = interaction,
                            indication = LocalIndication.current,
                            role = Role.Button,
                            onClick = { onSelect(suggestion) },
                        )
                        .padding(
                            horizontal = AgclioDesign.spacing.md,
                            vertical = AgclioDesign.spacing.xs,
                        ),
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
        val interaction = remember { MutableInteractionSource() }
        val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
        val contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        Surface(
            modifier = Modifier.pressScaleFeedback(interaction),
            shape = pillShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = contentColor,
            border = BorderStroke(
                AgclioDesign.borders.hairline,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
            ),
            tonalElevation = AgclioDesign.elevation.flat,
            shadowElevation = AgclioDesign.elevation.flat
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 32.dp)
                    .clip(pillShape)
                    .clickable(
                        interactionSource = interaction,
                        indication = LocalIndication.current,
                        role = Role.Button,
                        onClick = onExit
                    )
                    .padding(
                        horizontal = AgclioDesign.spacing.md,
                        vertical = AgclioDesign.spacing.xs
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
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
                    color = contentColor
                )
                Text(
                    text = "· ${stringResource(R.string.chat_plan_mode_exit)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = contentColor.copy(alpha = AgclioDesign.alpha.secondaryText)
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
}
