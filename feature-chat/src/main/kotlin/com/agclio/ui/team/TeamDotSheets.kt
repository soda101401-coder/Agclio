package com.agclio.ui.team

import androidx.activity.compose.BackHandler
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.core.resources.R
import com.agclio.data.local.TeamControlNode
import com.agclio.data.local.TeamControlNodeStatus
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.nativeModelDisplayName
import com.agclio.domain.model.isOpaqueNativeModelLabel
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.designsystem.DsAction
import com.agclio.ui.designsystem.DsActionGroup
import com.agclio.ui.designsystem.DsPagePushContent
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.settings.AgentMemoryScreen
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal enum class DotHubPage {
    PROFILE,
    PERSONA,
    MEMORY,
    SETTINGS,
    MODEL_PROVIDERS,
    PROVIDER_MODELS,
}

private data class DotHubRoute(val page: DotHubPage, val provider: String? = null) {
    val depth: Int
        get() = when (page) {
            DotHubPage.PROFILE -> 0
            DotHubPage.PERSONA, DotHubPage.SETTINGS -> 1
            DotHubPage.MEMORY, DotHubPage.MODEL_PROVIDERS -> 2
            DotHubPage.PROVIDER_MODELS -> 3
        }
}

private enum class DotWorkFilter { ALL, RUNNING, DONE }

/**
 * Redesigned Dot Hub following the soda profile-feed + flat two-level provider model manager:
 * - PROFILE: Centered Dot avatar (+ edit badge -> PERSONA), top-right `⋮` (-> SETTINGS), and work-activity feed.
 * - PERSONA: Reply style (zero-fill trailing-check rows), Dot memory, built-in prompt, custom context.
 * - SETTINGS: Compact 1-screen controls (Solo/Group, Model entry -> MODEL_PROVIDERS, Work profile, New topic).
 * - MODEL_PROVIDERS: Flat cardless Level-1 provider directory + cross-provider search + pinned/group-member bar.
 * - PROVIDER_MODELS: Flat cardless Level-2 per-provider model list with native model identities,
 *   zero selection fill / zero selected-only font weight (aligned with 06912ec4), and conditional reasoning footer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TeamDotHubSheet(
    state: TeamDotUiState,
    initialPage: DotHubPage = DotHubPage.PROFILE,
    onTogglePinnedModel: (TeamDotModelOption) -> Unit,
    onSetMode: (TeamDotMode) -> Unit,
    onToggleGroupMember: (TeamDotModelOption) -> Unit,
    onSetRoutingPolicy: (GroupRoutingPolicy) -> Unit,
    onSetMaxRelayRounds: (Int) -> Unit,
    onSelectModel: (TeamDotModelOption) -> Unit,
    onSelectReasoningTier: (TeamDotReasoningOption, String) -> Unit,
    onSelectAutoReasoning: (TeamDotReasoningOption) -> Unit,
    onSetWorkProfile: (DotWorkProfile) -> Unit,
    onSetBuiltInEnabled: (Boolean) -> Unit,
    onOpenBuiltInPrompt: () -> Unit,
    onSelectChatStyle: (DotChatStyle) -> Unit,
    onSelectBubbleStyle: (DotBubbleStyle) -> Unit,
    onUpdateCustomInstructions: (String) -> Unit,
    onUpdateDotProfile: (String, String) -> Unit = { _, _ -> },
    onOpenDotMemory: () -> Unit = {},
    onStartNewTopic: () -> Unit,
    onCancelNode: (TeamControlNode) -> Unit,
    onDismissNode: (TeamControlNode) -> Unit,
    onResolveApproval: (String, Boolean) -> Unit,
    onHoldMailbox: () -> Unit,
    onResumeMailbox: () -> Unit,
    onFlushWakeups: () -> Unit,
    onResetRoot: () -> Unit,
    onDismiss: () -> Unit,
    isActive: Boolean = true,
) {
    var route by remember(initialPage) {
        mutableStateOf(
            DotHubRoute(initialPage, (state.modelOptions.firstOrNull { it.selected }?.manufacturer
                ?: providerDisplayName(state.coordinatorAgent)).takeIf { initialPage == DotHubPage.PROVIDER_MODELS }),
        )
    }
    var modelQuery by remember { mutableStateOf("") }
    var showClearHistoryConfirm by remember { mutableStateOf(false) }
    val pageState = rememberSaveableStateHolder()
    val navigateBack: () -> Unit = {
        when (route.page) {
            DotHubPage.PROFILE -> onDismiss()
            DotHubPage.PERSONA, DotHubPage.SETTINGS ->
                if (initialPage == route.page) onDismiss() else route = DotHubRoute(DotHubPage.PROFILE)
            DotHubPage.MEMORY ->
                if (initialPage == DotHubPage.MEMORY) onDismiss() else route = DotHubRoute(DotHubPage.PERSONA)
            DotHubPage.MODEL_PROVIDERS ->
                if (initialPage == DotHubPage.MODEL_PROVIDERS) onDismiss() else route = DotHubRoute(DotHubPage.SETTINGS)
            DotHubPage.PROVIDER_MODELS -> route = DotHubRoute(DotHubPage.MODEL_PROVIDERS)
        }
    }

    BackHandler(enabled = isActive, onBack = navigateBack)
    DsPagePushContent(
        targetState = route,
        forward = { initial, target -> target.depth >= initial.depth },
        label = "team_dot_hub_route",
    ) { shown ->
        pageState.SaveableStateProvider(shown.provider?.let { "${shown.page.name}:$it" } ?: shown.page.name) {
            Column(Modifier.fillMaxSize()) {
                when (shown.page) {
                    DotHubPage.PROFILE -> DotProfileFeedPage(
                        state = state,
                        onClose = onDismiss,
                        onOpenPersona = { route = DotHubRoute(DotHubPage.PERSONA) },
                        onOpenModels = {
                            modelQuery = ""
                            route = DotHubRoute(DotHubPage.MODEL_PROVIDERS)
                        },
                        onOpenSettings = { route = DotHubRoute(DotHubPage.SETTINGS) },
                        onCancelNode = onCancelNode,
                        onDismissNode = onDismissNode,
                        onResolveApproval = onResolveApproval,
                        onHoldMailbox = onHoldMailbox,
                        onResumeMailbox = onResumeMailbox,
                        onFlushWakeups = onFlushWakeups,
                        onResetRoot = { showClearHistoryConfirm = true },
                    )
                    DotHubPage.PERSONA -> DotPersonaPage(
                        state = state,
                        onBack = navigateBack,
                        onUpdateDotProfile = onUpdateDotProfile,
                        onSelectChatStyle = onSelectChatStyle,
                        onOpenDotMemory = { route = DotHubRoute(DotHubPage.MEMORY) },
                        onSetBuiltInEnabled = onSetBuiltInEnabled,
                        onOpenBuiltInPrompt = onOpenBuiltInPrompt,
                        onUpdateCustomInstructions = onUpdateCustomInstructions,
                    )
                    DotHubPage.MEMORY -> Column(modifier = Modifier.fillMaxSize()) {
                        DsTopBar(
                            title = stringResource(R.string.settings_section_agent_memory_title),
                            navigationIcon = DsRoundedIcons.Back,
                            navigationDescription = stringResource(R.string.team_dot_back_cd),
                            onNavigateBack = navigateBack,
                        )
                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            val domain = state.currentMemoryDomain()
                            if (domain != null) {
                                AgentMemoryScreen(namespace = domain.namespace)
                            } else {
                                // Novel's existing specialist tools own their structured canon.
                                // There is no generic editable memory list for that store.
                                DsEmptyState(
                                    icon = DsRoundedIcons.Memory,
                                    title = stringResource(R.string.shared_mcp_builtin_novel_memory_title),
                                    subtitle = stringResource(R.string.team_dot_room_novel_subtitle),
                                    actionLabel = stringResource(R.string.team_dot_back_cd),
                                    onAction = onDismiss,
                                    modifier = Modifier.align(Alignment.Center),
                                )
                            }
                        }
                    }
                    DotHubPage.SETTINGS -> DotSettingsPage(
                        state = state,
                        onBack = navigateBack,
                        onSetMode = onSetMode,
                        onOpenProviders = {
                            modelQuery = ""
                            route = DotHubRoute(DotHubPage.MODEL_PROVIDERS)
                        },
                        onSetRoutingPolicy = onSetRoutingPolicy,
                        onSetMaxRelayRounds = onSetMaxRelayRounds,
                        onSetWorkProfile = onSetWorkProfile,
                        onSelectBubbleStyle = onSelectBubbleStyle,
                        onStartNewTopic = {
                            onStartNewTopic()
                            onDismiss()
                        },
                        onClearHistory = { showClearHistoryConfirm = true },
                    )
                    DotHubPage.MODEL_PROVIDERS -> DotModelProvidersPage(
                        state = state,
                        query = modelQuery,
                        onQueryChange = { modelQuery = it },
                        onBack = navigateBack,
                        onOpenProvider = { route = DotHubRoute(DotHubPage.PROVIDER_MODELS, it) },
                        onSelectModel = onSelectModel,
                        onToggleGroupMember = onToggleGroupMember,
                        onTogglePinnedModel = onTogglePinnedModel,
                    )
                    DotHubPage.PROVIDER_MODELS -> shown.provider?.let { provider ->
                        DotProviderModelsPage(
                            state = state,
                            provider = provider,
                            onBack = navigateBack,
                            onSelectModel = onSelectModel,
                            onToggleGroupMember = onToggleGroupMember,
                            onTogglePinnedModel = onTogglePinnedModel,
                            onSelectReasoningTier = onSelectReasoningTier,
                            onSelectAutoReasoning = onSelectAutoReasoning,
                        )
                    }
                }
            }
        }
    }

    if (showClearHistoryConfirm) {
        DsConfirmDialog(
            title = stringResource(R.string.team_dot_clear_history_confirm_title),
            message = stringResource(R.string.team_dot_clear_history_confirm_message),
            confirmLabel = stringResource(R.string.team_dot_clear_history_confirm_action),
            dismissLabel = stringResource(R.string.team_dot_clear_history_cancel),
            destructive = true,
            onConfirm = {
                showClearHistoryConfirm = false
                onResetRoot()
                onDismiss()
            },
            onDismiss = { showClearHistoryConfirm = false },
        )
    }
}

@Composable
private fun ColumnScope.DotProfileFeedPage(
    state: TeamDotUiState,
    onClose: () -> Unit,
    onOpenPersona: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenSettings: () -> Unit,
    onCancelNode: (TeamControlNode) -> Unit,
    onDismissNode: (TeamControlNode) -> Unit,
    onResolveApproval: (String, Boolean) -> Unit,
    onHoldMailbox: () -> Unit,
    onResumeMailbox: () -> Unit,
    onFlushWakeups: () -> Unit,
    onResetRoot: () -> Unit,
) {
    var workFilter by remember { mutableStateOf(DotWorkFilter.ALL) }
    val runningNodes = state.waitingApprovalNodes + state.activeNodes
    val doneNodes = state.interruptedNodes + state.completedNodes
    val allNodes = runningNodes + doneNodes
    val visibleNodes = when (workFilter) {
        DotWorkFilter.ALL -> allNodes
        DotWorkFilter.RUNNING -> runningNodes
        DotWorkFilter.DONE -> doneNodes
    }

    DsTopBar(
        title = "Dot",
        navigationIcon = DsRoundedIcons.Back,
        navigationDescription = stringResource(R.string.team_dot_back_cd),
        onNavigateBack = onClose,
        actions = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Settings,
                contentDescription = stringResource(R.string.team_dot_profile_settings_cd),
                onClick = onOpenSettings,
            )
        },
    )

    DsSheetScrollColumn(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
        contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        // Centered soda-style hero: avatar + edit badge + name + subtitle
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.sm),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            Box(contentAlignment = Alignment.Center) {
                TeamDotAvatarBadge(
                    avatarText = state.dotAvatarEmoji,
                    agentKind = state.coordinatorAgent,
                    size = 68.dp,
                    modifier = Modifier.clickable(onClick = onOpenPersona),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = 6.dp, y = 4.dp),
                ) {
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Edit,
                        contentDescription = stringResource(R.string.team_dot_profile_edit_persona_cd),
                        onClick = onOpenPersona,
                        size = 28.dp,
                        iconSize = 14.dp,
                    )
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = if (state.mode == TeamDotMode.GROUP_CHAT) {
                    stringResource(R.string.team_dot_group_title_count, state.groupMembers.size)
                } else {
                    state.dotNickname.trim().ifBlank { state.coordinatorDisplayName.ifBlank { "Dot" } }
                },
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = if (state.mode == TeamDotMode.GROUP_CHAT) {
                    stringResource(R.string.team_dot_profile_group_subtitle)
                } else {
                    "${providerDisplayName(state.coordinatorAgent)} · ${state.coordinatorDisplayName}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(onClick = onOpenModels),
            )
        }

        // Filter selector
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xs),
        ) {
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(DotWorkFilter.ALL, stringResource(R.string.team_dot_profile_filter_all, allNodes.size)),
                    DsSegmentOption(DotWorkFilter.RUNNING, stringResource(R.string.team_dot_profile_filter_running, runningNodes.size)),
                    DsSegmentOption(DotWorkFilter.DONE, stringResource(R.string.team_dot_profile_filter_done, doneNodes.size)),
                ),
                selected = workFilter,
                onSelect = { workFilter = it },
                size = DsSlidingSelectorSize.Compact,
            )
        }

        if (state.interruptedNodes.isNotEmpty() || state.recoveryStats.hasRecovery) {
            val count = state.interruptedNodes.size.coerceAtLeast(state.recoveryStats.recoveredNodes)
            Box(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal)) {
                DsHintBanner(
                    text = stringResource(R.string.team_dot_activity_recovery_banner, count),
                    icon = DsRoundedIcons.Warning,
                    tone = DsStatusTone.WARNING,
                )
            }
        }

        val quickActions = buildList {
            if (state.heldMailboxCount > 0) {
                add(
                    DsAction(
                        label = stringResource(R.string.team_dot_activity_resume_all, state.heldMailboxCount),
                        onClick = onResumeMailbox,
                        kind = DsButtonKind.PRIMARY,
                        leadingIcon = DsRoundedIcons.Play,
                    ),
                )
            } else if (state.activeNodes.isNotEmpty()) {
                add(
                    DsAction(
                        label = stringResource(R.string.team_dot_activity_hold_all),
                        onClick = onHoldMailbox,
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = DsRoundedIcons.Pause,
                    ),
                )
            }
            if (state.pendingWakeupBatchCount > 0) {
                add(
                    DsAction(
                        label = stringResource(R.string.team_dot_activity_flush_wakeups),
                        onClick = onFlushWakeups,
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = DsRoundedIcons.Refresh,
                    ),
                )
            }
            if (doneNodes.isNotEmpty()) {
                add(
                    DsAction(
                        label = stringResource(R.string.team_dot_activity_clear_root),
                        onClick = onResetRoot,
                        kind = DsButtonKind.OUTLINE,
                    ),
                )
            }
        }
        if (quickActions.isNotEmpty()) {
            Box(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal)) {
                DsActionGroup(
                    actions = quickActions,
                    size = DsButtonSize.COMPACT,
                )
            }
        }

        if (visibleNodes.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.lg),
            ) {
                DsEmptyState(
                    icon = DsRoundedIcons.History,
                    title = stringResource(R.string.team_dot_profile_work_empty),
                )
            }
        } else {
            Column(modifier = Modifier.fillMaxWidth()) {
                visibleNodes.forEachIndexed { idx, node ->
                    val needsApproval = node.status == TeamControlNodeStatus.WAITING_APPROVAL
                    DotWorkFeedRow(
                        node = node,
                        fallbackAgent = state.coordinatorAgent,
                        canceling = node.sessionId in state.cancelingNodeIds,
                        showDivider = idx < visibleNodes.lastIndex,
                        onCancel = if (node.status.isActive) {
                            {
                                if (needsApproval) onResolveApproval(node.sessionId, false)
                                else onCancelNode(node)
                            }
                        } else null,
                        onApprove = if (needsApproval) ({ onResolveApproval(node.sessionId, true) }) else null,
                        onDismiss = if (node.isInterrupted) ({ onDismissNode(node) }) else null,
                    )
                }
            }
        }
    }
}

@Composable
private fun DotWorkFeedRow(
    node: TeamControlNode,
    fallbackAgent: AgentKind,
    canceling: Boolean,
    showDivider: Boolean,
    onCancel: (() -> Unit)?,
    onApprove: (() -> Unit)?,
    onDismiss: (() -> Unit)?,
) {
    val kind = parseAgentKindOrDefault(node.agentKind, fallbackAgent)
    val modelLabel = if (node.modelId.isBlank()) null else {
        nativeModelDisplayName(node.modelId, kind)
            ?: stringResource(R.string.chat_local_team_mention_model_unsynced)
    }
    val title = node.title.takeUnless { isOpaqueNativeModelLabel(it) }.orEmpty()
        .ifBlank { modelLabel ?: agentDisplayName(kind) }
    val summary = node.lastSummary.ifBlank {
        node.error?.takeIf { it.isNotBlank() }
            ?: listOfNotNull(providerDisplayName(kind), modelLabel).joinToString(" · ")
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    DsStatusPill(
                        label = nodeStatusLabel(node.status),
                        tone = nodeStatusTone(node.status),
                        lifecycleDot = node.status.isActive,
                    )
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (onApprove != null || onCancel != null || onDismiss != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onApprove != null) {
                            DsIconButton(
                                icon = DsRoundedIcons.Check,
                                label = stringResource(R.string.team_dot_approval_approve),
                                onClick = onApprove,
                            )
                        }
                        if (onCancel != null) {
                            DsIconButton(
                                icon = DsRoundedIcons.Stop,
                                label = stringResource(R.string.team_dot_dispatch_stop_cd),
                                onClick = onCancel,
                                loading = canceling,
                            )
                        }
                        if (onDismiss != null) {
                            DsIconButton(
                                icon = DsRoundedIcons.Close,
                                label = stringResource(R.string.team_dot_dismiss_node_cd),
                                onClick = onDismiss,
                            )
                        }
                    }
                }
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .background(dsGroupedCardColor()),
                contentAlignment = Alignment.Center,
            ) {
                AgentBrandLogo(
                    agent = kind,
                    size = 22.dp,
                )
            }
        }
        if (showDivider) {
            DsHairlineDivider(
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
            )
        }
    }
}

@Composable
internal fun nodeStatusLabel(status: TeamControlNodeStatus): String = when (status) {
    TeamControlNodeStatus.PENDING -> stringResource(R.string.team_dot_node_status_pending)
    TeamControlNodeStatus.RUNNING -> stringResource(R.string.team_dot_node_status_running)
    TeamControlNodeStatus.IDLE -> stringResource(R.string.team_dot_node_status_idle)
    TeamControlNodeStatus.WAITING_APPROVAL -> stringResource(R.string.team_dot_node_status_waiting_approval)
    TeamControlNodeStatus.WAITING_INPUT -> stringResource(R.string.team_dot_node_status_waiting_input)
    TeamControlNodeStatus.COMPLETED -> stringResource(R.string.team_dot_node_status_completed)
    TeamControlNodeStatus.FAILED -> stringResource(R.string.team_dot_node_status_failed)
    TeamControlNodeStatus.CANCEL_REQUESTED -> stringResource(R.string.team_dot_node_status_canceling)
    TeamControlNodeStatus.CANCELLED -> stringResource(R.string.team_dot_node_status_cancelled)
    TeamControlNodeStatus.INTERRUPTED -> stringResource(R.string.team_dot_node_status_interrupted)
}

internal fun nodeStatusTone(status: TeamControlNodeStatus): DsStatusTone = when (status) {
    TeamControlNodeStatus.WAITING_APPROVAL,
    TeamControlNodeStatus.WAITING_INPUT,
    TeamControlNodeStatus.INTERRUPTED -> DsStatusTone.WARNING
    TeamControlNodeStatus.FAILED -> DsStatusTone.DANGER
    TeamControlNodeStatus.COMPLETED -> DsStatusTone.SUCCESS
    else -> DsStatusTone.NEUTRAL
}
