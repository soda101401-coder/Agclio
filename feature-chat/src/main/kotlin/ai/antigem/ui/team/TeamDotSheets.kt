package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.data.local.TeamControlNode
import ai.antigem.data.local.TeamControlNodeStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSheetHeightCap
import ai.antigem.ui.designsystem.dsTextFieldColors
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal enum class DotHubPage {
    PROFILE,
    PERSONA,
    SETTINGS,
    MODEL_PROVIDERS,
    PROVIDER_MODELS,
}

private enum class DotWorkFilter { ALL, RUNNING, DONE }

private val DOT_TIER_SUFFIX_REGEX = Regex(
    """\s*\((Extra Low|Extra High|XHigh|Extra|Max|High|Medium|Low|Med|Thinking)\)""",
    RegexOption.IGNORE_CASE,
)

private data class DotBaseModelGroup(
    val key: String,
    val agentKind: AgentKind,
    val baseName: String,
    val representative: TeamDotModelOption,
    val variantCount: Int,
    val isSelected: Boolean,
)

private fun deduplicateDotModels(
    options: List<TeamDotModelOption>,
    isOptionSelected: (TeamDotModelOption) -> Boolean,
): List<DotBaseModelGroup> {
    val buckets = LinkedHashMap<String, MutableList<TeamDotModelOption>>()
    options.forEach { opt ->
        val baseName = opt.displayName.replace(DOT_TIER_SUFFIX_REGEX, "").trim()
            .ifBlank { opt.displayName }
        val key = "${opt.agentKind.name}:${baseName.lowercase()}"
        buckets.getOrPut(key) { mutableListOf() }.add(opt)
    }
    return buckets.map { (key, list) ->
        val first = list.first()
        val baseName = first.displayName.replace(DOT_TIER_SUFFIX_REGEX, "").trim()
            .ifBlank { first.displayName }
        val selectedItem = list.firstOrNull { isOptionSelected(it) }
        val representative = selectedItem
            ?: list.firstOrNull { it.displayName.contains("Medium", ignoreCase = true) }
            ?: first
        DotBaseModelGroup(
            key = key,
            agentKind = first.agentKind,
            baseName = if (list.size > 1) baseName else first.displayName,
            representative = representative,
            variantCount = list.size,
            isSelected = selectedItem != null,
        )
    }
}

/**
 * Redesigned Dot Hub following the soda profile-feed + flat two-level provider model manager:
 * - PROFILE: Centered Dot avatar (+ edit badge -> PERSONA), top-right `⋮` (-> SETTINGS), and work-activity feed.
 * - PERSONA: Reply style (zero-fill trailing-check rows), Dot memory, built-in prompt, custom context.
 * - SETTINGS: Compact 1-screen controls (Solo/Group, Model entry -> MODEL_PROVIDERS, Work profile, New topic).
 * - MODEL_PROVIDERS: Flat cardless Level-1 provider directory + cross-provider search + pinned/group-member bar.
 * - PROVIDER_MODELS: Flat cardless Level-2 per-provider model list with automatic tier deduplication,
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
    onSelectReasoningTier: (String, String) -> Unit,
    onSelectAutoReasoning: () -> Unit,
    onSetWorkProfile: (DotWorkProfile) -> Unit,
    onSetBuiltInEnabled: (Boolean) -> Unit,
    onOpenBuiltInPrompt: () -> Unit,
    onSelectChatStyle: (DotChatStyle) -> Unit,
    onUpdateCustomInstructions: (String) -> Unit,
    onOpenDotMemory: () -> Unit,
    onStartNewTopic: () -> Unit,
    onCancelNode: (TeamControlNode) -> Unit,
    onDismissNode: (TeamControlNode) -> Unit,
    onResolveApproval: (String, Boolean) -> Unit,
    onHoldMailbox: () -> Unit,
    onResumeMailbox: () -> Unit,
    onFlushWakeups: () -> Unit,
    onResetRoot: () -> Unit,
    onDismiss: () -> Unit,
) {
    var activePage by remember(initialPage) { mutableStateOf(initialPage) }
    var activeProvider by remember { mutableStateOf(state.coordinatorAgent) }
    var modelQuery by remember { mutableStateOf("") }
    var showClearHistoryConfirm by remember { mutableStateOf(false) }

    val navigateBack: () -> Unit = {
        when (activePage) {
            DotHubPage.PROFILE -> onDismiss()
            DotHubPage.PERSONA -> activePage = DotHubPage.PROFILE
            DotHubPage.SETTINGS -> activePage = DotHubPage.PROFILE
            DotHubPage.MODEL_PROVIDERS -> activePage = DotHubPage.SETTINGS
            DotHubPage.PROVIDER_MODELS -> activePage = DotHubPage.MODEL_PROVIDERS
        }
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
    ) {
        when (activePage) {
            DotHubPage.PROFILE -> DotProfileFeedPage(
                state = state,
                onClose = onDismiss,
                onOpenPersona = { activePage = DotHubPage.PERSONA },
                onOpenSettings = { activePage = DotHubPage.SETTINGS },
                onCancelNode = onCancelNode,
                onDismissNode = onDismissNode,
                onResolveApproval = onResolveApproval,
                onHoldMailbox = onHoldMailbox,
                onResumeMailbox = onResumeMailbox,
                onFlushWakeups = onFlushWakeups,
                onResetRoot = onResetRoot,
            )

            DotHubPage.PERSONA -> DotPersonaPage(
                state = state,
                onBack = navigateBack,
                onSelectChatStyle = onSelectChatStyle,
                onOpenDotMemory = onOpenDotMemory,
                onSetBuiltInEnabled = onSetBuiltInEnabled,
                onOpenBuiltInPrompt = onOpenBuiltInPrompt,
                onUpdateCustomInstructions = onUpdateCustomInstructions,
            )

            DotHubPage.SETTINGS -> DotSettingsPage(
                state = state,
                onBack = navigateBack,
                onSetMode = onSetMode,
                onOpenProviders = {
                    modelQuery = ""
                    activePage = DotHubPage.MODEL_PROVIDERS
                },
                onSetRoutingPolicy = onSetRoutingPolicy,
                onSetMaxRelayRounds = onSetMaxRelayRounds,
                onSetWorkProfile = onSetWorkProfile,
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
                onOpenProvider = { agent ->
                    activeProvider = agent
                    activePage = DotHubPage.PROVIDER_MODELS
                },
                onSelectModel = onSelectModel,
                onToggleGroupMember = onToggleGroupMember,
                onTogglePinnedModel = onTogglePinnedModel,
            )

            DotHubPage.PROVIDER_MODELS -> DotProviderModelsPage(
                state = state,
                provider = activeProvider,
                onBack = navigateBack,
                onSelectModel = onSelectModel,
                onToggleGroupMember = onToggleGroupMember,
                onTogglePinnedModel = onTogglePinnedModel,
                onSelectReasoningTier = onSelectReasoningTier,
                onSelectAutoReasoning = onSelectAutoReasoning,
            )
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
private fun DotProfileFeedPage(
    state: TeamDotUiState,
    onClose: () -> Unit,
    onOpenPersona: () -> Unit,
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

    // Top row: left X, center mode tag, right ⋮
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        DsCircleIconButton(
            icon = DsRoundedIcons.Close,
            contentDescription = stringResource(R.string.team_dot_profile_close_cd),
            onClick = onClose,
            size = 36.dp,
            iconSize = 18.dp,
        )
        Text(
            text = stringResource(
                if (state.dotWorkProfile == DotWorkProfile.PURE_CHAT) R.string.team_dot_work_profile_pure_chat
                else R.string.team_dot_work_profile_work
            ),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DsCircleIconButton(
            icon = DsRoundedIcons.More,
            contentDescription = stringResource(R.string.team_dot_profile_settings_cd),
            onClick = onOpenSettings,
            size = 36.dp,
            iconSize = 18.dp,
        )
    }

    DsSheetScrollColumn(
        modifier = Modifier
            .fillMaxWidth()
            .dsSheetHeightCap(0.86f),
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
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(AgclioDesign.radii.xl))
                        .background(dsGroupedCardColor())
                        .clickable(onClick = onOpenPersona),
                    contentAlignment = Alignment.Center,
                ) {
                    AgentBrandLogo(
                        agent = state.coordinatorAgent,
                        size = 34.dp,
                    )
                }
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
                    "Dot"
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
            )
        }

        // Filter chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsPresetChip(
                label = stringResource(R.string.team_dot_profile_filter_all, allNodes.size),
                selected = workFilter == DotWorkFilter.ALL,
                onClick = { workFilter = DotWorkFilter.ALL },
            )
            DsPresetChip(
                label = stringResource(R.string.team_dot_profile_filter_running, runningNodes.size),
                selected = workFilter == DotWorkFilter.RUNNING,
                onClick = { workFilter = DotWorkFilter.RUNNING },
            )
            DsPresetChip(
                label = stringResource(R.string.team_dot_profile_filter_done, doneNodes.size),
                selected = workFilter == DotWorkFilter.DONE,
                onClick = { workFilter = DotWorkFilter.DONE },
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
    val title = node.title.ifBlank { node.modelId.ifBlank { agentDisplayName(kind) } }
    val summary = node.lastSummary.ifBlank {
        node.error?.takeIf { it.isNotBlank() }
            ?: listOfNotNull(providerDisplayName(kind), node.modelId.takeIf { it.isNotBlank() }).joinToString(" · ")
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
private fun DotPersonaPage(
    state: TeamDotUiState,
    onBack: () -> Unit,
    onSelectChatStyle: (DotChatStyle) -> Unit,
    onOpenDotMemory: () -> Unit,
    onSetBuiltInEnabled: (Boolean) -> Unit,
    onOpenBuiltInPrompt: () -> Unit,
    onUpdateCustomInstructions: (String) -> Unit,
) {
    DsSheetHeader(
        title = stringResource(R.string.team_dot_profile_persona_title),
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        leading = {
            DsCircleIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.team_dot_hub_back_cd),
                onClick = onBack,
                size = 34.dp,
                iconSize = 18.dp,
            )
        },
    )

    val styleOptions = listOf(
        Triple(
            DotChatStyle.NATURAL_CHAT,
            stringResource(R.string.team_dot_style_natural),
            stringResource(R.string.team_dot_style_natural_subtitle),
        ),
        Triple(
            DotChatStyle.CONCISE_DIRECT,
            stringResource(R.string.team_dot_style_concise),
            stringResource(R.string.team_dot_style_concise_subtitle),
        ),
        Triple(
            DotChatStyle.PLAYFUL_BUDDY,
            stringResource(R.string.team_dot_style_playful),
            stringResource(R.string.team_dot_style_playful_subtitle),
        ),
    )

    DsSheetScrollColumn(
        modifier = Modifier
            .fillMaxWidth()
            .dsSheetHeightCap(0.84f),
        contentPadding = PaddingValues(
            horizontal = AgclioDesign.spacing.screenHorizontal,
            vertical = AgclioDesign.spacing.sm,
        ),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        DsSectionHeader(title = stringResource(R.string.team_dot_style_section))
        Column(modifier = Modifier.fillMaxWidth()) {
            styleOptions.forEachIndexed { index, (style, title, subtitle) ->
                DotFlatSelectableRow(
                    title = title,
                    subtitle = subtitle,
                    selected = state.dotChatStyle == style,
                    showDivider = index < styleOptions.lastIndex,
                    horizontalPadding = 4.dp,
                    dividerStartIndent = 4.dp,
                    onClick = { onSelectChatStyle(style) },
                )
            }
        }

        DsSectionHeader(title = stringResource(R.string.team_dot_context_memory_section))
        val memoryRowCount = if (state.dotBuiltInEnabled) 3 else 2
        DsSettingsGroup(count = memoryRowCount) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.team_dot_memory_title),
                    subtitle = stringResource(R.string.team_dot_memory_subtitle),
                    icon = DsRoundedIcons.Memory,
                    showChevron = true,
                    onClick = onOpenDotMemory,
                )
                1 -> DsSettingsRow(
                    title = stringResource(R.string.team_dot_builtin_prompt_title),
                    subtitle = stringResource(
                        if (state.dotBuiltInTemplate == null) R.string.team_dot_builtin_prompt_default_badge
                        else R.string.team_dot_builtin_prompt_custom_badge
                    ),
                    icon = DsRoundedIcons.Context,
                    trailing = { DsSwitch(state.dotBuiltInEnabled, onSetBuiltInEnabled) },
                )
                else -> DsSettingsRow(
                    title = stringResource(R.string.team_dot_builtin_prompt_view_edit),
                    subtitle = stringResource(R.string.team_dot_builtin_prompt_view_edit_subtitle),
                    icon = DsRoundedIcons.File,
                    showChevron = true,
                    onClick = onOpenBuiltInPrompt,
                )
            }
        }

        var customContextDraft by remember(state.dotCustomInstructions) {
            mutableStateOf(state.dotCustomInstructions)
        }
        DsTextField(
            value = customContextDraft,
            onValueChange = { next ->
                customContextDraft = next
                onUpdateCustomInstructions(next)
            },
            label = stringResource(R.string.team_dot_custom_context_label),
            placeholder = stringResource(R.string.team_dot_custom_context_placeholder),
            singleLine = false,
            minLines = 3,
            maxLines = 6,
            modifier = Modifier.fillMaxWidth(),
            colors = dsTextFieldColors(dsGroupedCardColor()),
        )
        Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
    }
}

@Composable
private fun DotSettingsPage(
    state: TeamDotUiState,
    onBack: () -> Unit,
    onSetMode: (TeamDotMode) -> Unit,
    onOpenProviders: () -> Unit,
    onSetRoutingPolicy: (GroupRoutingPolicy) -> Unit,
    onSetMaxRelayRounds: (Int) -> Unit,
    onSetWorkProfile: (DotWorkProfile) -> Unit,
    onStartNewTopic: () -> Unit,
    onClearHistory: () -> Unit,
) {
    DsSheetHeader(
        title = stringResource(R.string.team_dot_hub_title),
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        leading = {
            DsCircleIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.team_dot_hub_back_cd),
                onClick = onBack,
                size = 34.dp,
                iconSize = 18.dp,
            )
        },
    )

    DsSheetScrollColumn(
        modifier = Modifier
            .fillMaxWidth()
            .dsSheetHeightCap(0.84f),
        contentPadding = PaddingValues(
            horizontal = AgclioDesign.spacing.screenHorizontal,
            vertical = AgclioDesign.spacing.sm,
        ),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        TeamDotModeSelector(state.mode, onSetMode)

        if (state.mode == TeamDotMode.GROUP_CHAT) {
            DsSettingsGroup(count = 1) {
                DsSettingsRow(
                    title = stringResource(R.string.team_dot_group_members_section),
                    subtitle = if (state.groupMembers.isNotEmpty()) {
                        stringResource(R.string.team_dot_hub_members_count, state.groupMembers.size)
                    } else {
                        stringResource(R.string.team_dot_group_members_hint)
                    },
                    icon = DsRoundedIcons.Model,
                    showChevron = true,
                    onClick = onOpenProviders,
                )
            }
            DsSectionHeader(title = stringResource(R.string.team_dot_group_routing_section))
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(GroupRoutingPolicy.AUTONOMOUS, stringResource(R.string.team_dot_routing_autonomous)),
                    DsSegmentOption(GroupRoutingPolicy.ROUND_ROBIN, stringResource(R.string.team_dot_routing_round_robin)),
                    DsSegmentOption(GroupRoutingPolicy.MENTION_ONLY, stringResource(R.string.team_dot_routing_mention)),
                    DsSegmentOption(GroupRoutingPolicy.AUTO_RELAY, stringResource(R.string.team_dot_routing_auto_relay)),
                ),
                selected = state.groupRoutingPolicy,
                onSelect = onSetRoutingPolicy,
            )
            DsExpandableContent(expanded = state.groupRoutingPolicy == GroupRoutingPolicy.AUTO_RELAY) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    DsSectionHeader(title = stringResource(R.string.team_dot_group_max_rounds_section))
                    DsAdaptiveSlidingSelector(
                        options = (3..5).map { DsSegmentOption(it, stringResource(R.string.team_dot_group_round_value, it)) },
                        selected = state.maxRelayRounds,
                        onSelect = onSetMaxRelayRounds,
                    )
                }
            }
        } else {
            val reasoningSuffix = state.reasoningOption?.let { opt ->
                val tier = if (state.isAutoReasoning) {
                    stringResource(R.string.team_dot_reasoning_auto)
                } else {
                    opt.choices.firstOrNull { it.id == opt.selectedChoiceId }?.let { it.label.ifBlank { it.id } }
                        ?: stringResource(R.string.team_dot_reasoning_auto)
                }
                " · $tier"
            }.orEmpty()
            DsSettingsGroup(count = 1) {
                DsSettingsRow(
                    title = stringResource(R.string.team_dot_models_title),
                    subtitle = "${providerDisplayName(state.coordinatorAgent)} · ${state.coordinatorDisplayName}$reasoningSuffix",
                    leading = {
                        AgentBrandLogo(
                            agent = state.coordinatorAgent,
                            size = 20.dp,
                        )
                    },
                    showChevron = true,
                    onClick = onOpenProviders,
                )
            }
        }

        DsSectionHeader(title = stringResource(R.string.team_dot_work_profile_section))
        DsAdaptiveSlidingSelector(
            selected = state.dotWorkProfile,
            options = listOf(
                DsSegmentOption(DotWorkProfile.PURE_CHAT, stringResource(R.string.team_dot_work_profile_pure_chat)),
                DsSegmentOption(DotWorkProfile.WORK, stringResource(R.string.team_dot_work_profile_work)),
            ),
            onSelect = onSetWorkProfile,
            modifier = Modifier.fillMaxWidth(),
        )
        DsSectionFooter(
            text = stringResource(
                if (state.dotWorkProfile == DotWorkProfile.PURE_CHAT) R.string.team_dot_work_profile_pure_chat_hint
                else R.string.team_dot_work_profile_work_hint
            ),
        )

        val fastTarget = state.fastVoiceTarget?.takeIf { it.modelId.isNotBlank() }
        val offset = if (fastTarget != null) 1 else 0
        DsSettingsGroup(count = offset + 2) { index ->
            when {
                fastTarget != null && index == 0 -> DsSettingsRow(
                    title = stringResource(R.string.team_dot_voice_fast_section),
                    subtitle = fastTarget.displayName,
                    trailing = { DsStatusPill(label = stringResource(R.string.team_dot_voice_fast_badge)) },
                )
                index == offset -> DsSettingsRow(
                    title = stringResource(R.string.team_dot_new_topic),
                    subtitle = stringResource(R.string.team_dot_new_topic_subtitle),
                    icon = DsRoundedIcons.Refresh,
                    onClick = onStartNewTopic,
                )
                else -> DsSettingsRow(
                    title = stringResource(R.string.team_dot_clear_history),
                    subtitle = stringResource(R.string.team_dot_clear_history_subtitle),
                    icon = DsRoundedIcons.Delete,
                    destructive = true,
                    enabled = state.timeline.isNotEmpty(),
                    onClick = onClearHistory,
                )
            }
        }
        Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
    }
}

/**
 * Level 1: Flat, cardless provider directory + cross-provider search + pinned favorites / group member pills.
 */
@Composable
private fun DotModelProvidersPage(
    state: TeamDotUiState,
    query: String,
    onQueryChange: (String) -> Unit,
    onBack: () -> Unit,
    onOpenProvider: (AgentKind) -> Unit,
    onSelectModel: (TeamDotModelOption) -> Unit,
    onToggleGroupMember: (TeamDotModelOption) -> Unit,
    onTogglePinnedModel: (TeamDotModelOption) -> Unit,
) {
    val isGroup = state.mode == TeamDotMode.GROUP_CHAT
    val selectedMemberIds = remember(state.groupMembers) {
        state.groupMembers.mapTo(hashSetOf()) { it.memberId }
    }
    val rawOptions = remember(isGroup, state.modelOptions, state.groupModelOptions, state.groupMembers) {
        if (isGroup) {
            (state.groupModelOptions + state.groupMembers.map {
                TeamDotModelOption(it.agentKind, it.modelId, it.displayName)
            }).distinctBy { it.groupMemberId }
        } else {
            state.modelOptions
        }
    }
    val pinnedKeySet = remember(state.pinnedModelKeys) { state.pinnedModelKeys.toHashSet() }
    val trimmedQuery = query.trim()

    DsSheetHeader(
        title = if (isGroup) {
            stringResource(R.string.team_dot_group_members_section)
        } else {
            stringResource(R.string.team_dot_models_title)
        },
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        leading = {
            DsCircleIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.team_dot_hub_back_cd),
                onClick = onBack,
                size = 34.dp,
                iconSize = 18.dp,
            )
        },
    )

    DsSheetScrollColumn(
        modifier = Modifier
            .fillMaxWidth()
            .dsSheetHeightCap(0.86f),
        contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xs),
        ) {
            DsSearchField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = stringResource(R.string.team_dot_models_search_placeholder),
                clearDescription = stringResource(R.string.team_dot_models_search_clear_cd),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (trimmedQuery.isNotEmpty()) {
            val matched = remember(rawOptions, trimmedQuery, isGroup, selectedMemberIds) {
                val filtered = rawOptions.filter { opt ->
                    opt.displayName.contains(trimmedQuery, ignoreCase = true) ||
                        opt.modelId.contains(trimmedQuery, ignoreCase = true) ||
                        providerDisplayName(opt.agentKind).contains(trimmedQuery, ignoreCase = true) ||
                        agentDisplayName(opt.agentKind).contains(trimmedQuery, ignoreCase = true)
                }
                deduplicateDotModels(filtered) { opt ->
                    if (isGroup) opt.groupMemberId in selectedMemberIds else opt.selected
                }
            }
            DotFlatSectionLabel(
                title = stringResource(R.string.team_dot_models_search_results),
                count = matched.size,
            )
            if (matched.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.lg),
                ) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Search,
                        title = stringResource(R.string.team_dot_models_search_empty),
                    )
                }
            } else {
                matched.forEachIndexed { idx, group ->
                    val option = group.representative
                    val isPinned = option.groupMemberId in pinnedKeySet
                    val enabled = !isGroup || group.isSelected || selectedMemberIds.size < TeamDotPreferences.MAX_GROUP_MEMBERS
                    DotFlatSelectableRow(
                        title = group.baseName,
                        subtitle = buildModelSubtitle(
                            providerPrefix = "${providerDisplayName(option.agentKind)} (${agentDisplayName(option.agentKind)})",
                            variantCount = group.variantCount,
                        ),
                        selected = group.isSelected,
                        enabled = enabled,
                        showDivider = idx < matched.lastIndex,
                        leading = {
                            AgentBrandLogo(
                                agent = option.agentKind,
                                size = 22.dp,
                            )
                        },
                        trailingExtra = {
                            DotPinActionButton(
                                pinned = isPinned,
                                onClick = { onTogglePinnedModel(option) },
                            )
                        },
                        onClick = {
                            if (isGroup) onToggleGroupMember(option) else onSelectModel(option)
                        },
                    )
                }
            }
            return@DsSheetScrollColumn
        }

        // Group mode: current members strip
        if (isGroup && state.groupMembers.isNotEmpty()) {
            DotFlatSectionLabel(
                title = stringResource(R.string.team_dot_models_group_current_section),
                count = state.groupMembers.size,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                state.groupMembers.forEach { member ->
                    DsPresetChip(
                        label = "${member.displayName} ×",
                        selected = false,
                        onClick = {
                            onToggleGroupMember(
                                TeamDotModelOption(
                                    agentKind = member.agentKind,
                                    modelId = member.modelId,
                                    displayName = member.displayName,
                                ),
                            )
                        },
                    )
                }
            }
        }

        // Solo mode: pinned models flat section (1-tap switch)
        if (!isGroup && state.pinnedModelKeys.isNotEmpty()) {
            val pinnedGroups = remember(rawOptions, state.pinnedModelKeys) {
                val pinnedOpts = state.pinnedModelKeys.mapNotNull { key ->
                    rawOptions.firstOrNull { it.groupMemberId == key }
                }
                deduplicateDotModels(pinnedOpts) { it.selected }
            }
            if (pinnedGroups.isNotEmpty()) {
                DotFlatSectionLabel(
                    title = stringResource(R.string.team_dot_models_pinned_section),
                    count = pinnedGroups.size,
                )
                pinnedGroups.forEachIndexed { idx, group ->
                    val option = group.representative
                    DotFlatSelectableRow(
                        title = group.baseName,
                        subtitle = "${providerDisplayName(option.agentKind)} (${agentDisplayName(option.agentKind)})",
                        selected = group.isSelected,
                        showDivider = idx < pinnedGroups.lastIndex,
                        leading = {
                            AgentBrandLogo(
                                agent = option.agentKind,
                                size = 22.dp,
                            )
                        },
                        trailingExtra = {
                            DotPinActionButton(
                                pinned = true,
                                onClick = { onTogglePinnedModel(option) },
                            )
                        },
                        onClick = { onSelectModel(option) },
                    )
                }
            }
        }

        // Flat Provider Directory (strictly grouped by AgentKind / Vendor)
        val providersByAgent = remember(rawOptions) {
            rawOptions.groupBy { it.agentKind }
        }
        val orderedProviders = remember(providersByAgent) {
            listOf(
                AgentKind.AGY,
                AgentKind.DSH,
                AgentKind.CLAUDE,
                AgentKind.CODEX,
                AgentKind.OPENCODE,
            ).filter { it in providersByAgent }
        }

        if (orderedProviders.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.lg),
            ) {
                DsEmptyState(
                    icon = DsRoundedIcons.Model,
                    title = stringResource(R.string.team_dot_roster_empty),
                )
            }
        } else {
            DotFlatSectionLabel(
                title = stringResource(R.string.team_dot_models_providers_section),
                count = orderedProviders.size,
            )
            orderedProviders.forEachIndexed { idx, agent ->
                val agentOptions = providersByAgent[agent].orEmpty()
                val deduped = deduplicateDotModels(agentOptions) { opt ->
                    if (isGroup) opt.groupMemberId in selectedMemberIds else opt.selected
                }
                val activeSolo = if (!isGroup) deduped.firstOrNull { it.isSelected } else null
                val groupCount = if (isGroup) deduped.count { it.isSelected } else 0

                val trailingText = when {
                    isGroup && groupCount > 0 -> stringResource(
                        R.string.team_dot_models_provider_group_selected,
                        groupCount,
                        deduped.size,
                    )
                    !isGroup && activeSolo != null -> stringResource(R.string.team_dot_models_provider_selected)
                    else -> stringResource(R.string.team_dot_models_provider_count, deduped.size)
                }
                val trailingHighlight = (isGroup && groupCount > 0) || (!isGroup && activeSolo != null)

                DotFlatProviderRow(
                    agent = agent,
                    subtitle = activeSolo?.let {
                        stringResource(R.string.team_dot_models_provider_current_prefix, it.baseName)
                    } ?: providerSubtitle(agent),
                    trailingText = trailingText,
                    trailingHighlight = trailingHighlight,
                    showDivider = idx < orderedProviders.lastIndex,
                    onClick = { onOpenProvider(agent) },
                )
            }
        }
    }
}

/**
 * Level 2: Flat, cardless single-provider model list.
 * Zero background tint & zero selected-only font weight on selected rows (strictly matching 06912ec4).
 */
@Composable
private fun DotProviderModelsPage(
    state: TeamDotUiState,
    provider: AgentKind,
    onBack: () -> Unit,
    onSelectModel: (TeamDotModelOption) -> Unit,
    onToggleGroupMember: (TeamDotModelOption) -> Unit,
    onTogglePinnedModel: (TeamDotModelOption) -> Unit,
    onSelectReasoningTier: (String, String) -> Unit,
    onSelectAutoReasoning: () -> Unit,
) {
    val isGroup = state.mode == TeamDotMode.GROUP_CHAT
    val selectedMemberIds = remember(state.groupMembers) {
        state.groupMembers.mapTo(hashSetOf()) { it.memberId }
    }
    val pinnedKeySet = remember(state.pinnedModelKeys) { state.pinnedModelKeys.toHashSet() }

    val providerModels = remember(isGroup, provider, state.modelOptions, state.groupModelOptions, state.groupMembers) {
        val source = if (isGroup) {
            (state.groupModelOptions + state.groupMembers.map {
                TeamDotModelOption(it.agentKind, it.modelId, it.displayName)
            }).distinctBy { it.groupMemberId }
        } else {
            state.modelOptions
        }
        val filtered = source.filter { it.agentKind == provider }
        deduplicateDotModels(filtered) { opt ->
            if (isGroup) opt.groupMemberId in selectedMemberIds else opt.selected
        }
    }

    DsSheetHeader(
        title = "${providerDisplayName(provider)} · ${agentDisplayName(provider)}",
        subtitle = providerSubtitle(provider),
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        leading = {
            DsCircleIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.team_dot_hub_back_cd),
                onClick = onBack,
                size = 34.dp,
                iconSize = 18.dp,
            )
        },
    )

    DsSheetScrollColumn(
        modifier = Modifier
            .fillMaxWidth()
            .dsSheetHeightCap(0.84f),
        contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        if (providerModels.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.lg),
            ) {
                DsEmptyState(
                    icon = DsRoundedIcons.Model,
                    title = stringResource(R.string.team_dot_roster_empty),
                )
            }
        } else {
            providerModels.forEachIndexed { idx, group ->
                val option = group.representative
                val isPinned = option.groupMemberId in pinnedKeySet
                val enabled = !isGroup || group.isSelected || selectedMemberIds.size < TeamDotPreferences.MAX_GROUP_MEMBERS
                val memberHandle = if (isGroup) {
                    state.groupMembers.firstOrNull { it.memberId == option.groupMemberId }?.mentionHandle
                } else null
                DotFlatSelectableRow(
                    title = group.baseName,
                    subtitle = memberHandle?.let { "@$it" }
                        ?: buildModelSubtitle(providerPrefix = null, variantCount = group.variantCount),
                    selected = group.isSelected,
                    enabled = enabled,
                    showDivider = idx < providerModels.lastIndex,
                    leading = {
                        AgentBrandLogo(
                            agent = option.agentKind,
                            size = 22.dp,
                        )
                    },
                    trailingExtra = {
                        DotPinActionButton(
                            pinned = isPinned,
                            onClick = { onTogglePinnedModel(option) },
                        )
                    },
                    onClick = {
                        if (isGroup) onToggleGroupMember(option) else onSelectModel(option)
                    },
                )
            }
        }

        // Conditional flat reasoning tier section (Solo mode, only when selected model belongs to this provider)
        val reasoningOption = state.reasoningOption
        if (!isGroup && state.coordinatorAgent == provider && reasoningOption != null) {
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
            DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal))
            DotFlatSectionLabel(
                title = stringResource(R.string.team_dot_reasoning_section),
                count = null,
            )
            DotFlatSelectableRow(
                title = stringResource(R.string.team_dot_reasoning_auto),
                subtitle = stringResource(R.string.team_dot_reasoning_auto_subtitle),
                selected = state.isAutoReasoning,
                showDivider = reasoningOption.choices.isNotEmpty(),
                dividerStartIndent = AgclioDesign.spacing.screenHorizontal,
                onClick = onSelectAutoReasoning,
            )
            reasoningOption.choices.forEachIndexed { idx, choice ->
                DotFlatSelectableRow(
                    title = choice.label.ifBlank { choice.id },
                    subtitle = null,
                    selected = !state.isAutoReasoning && choice.id == reasoningOption.selectedChoiceId,
                    showDivider = idx < reasoningOption.choices.lastIndex,
                    dividerStartIndent = AgclioDesign.spacing.screenHorizontal,
                    onClick = { onSelectReasoningTier(reasoningOption.optionId, choice.id) },
                )
            }
        }

        Text(
            text = stringResource(R.string.team_dot_models_provider_merged_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.md,
            ),
        )
    }
}

@Composable
private fun DotFlatSectionLabel(
    title: String,
    count: Int?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                top = AgclioDesign.spacing.md,
                bottom = AgclioDesign.spacing.xs,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (count != null) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DotFlatProviderRow(
    agent: AgentKind,
    subtitle: String,
    trailingText: String,
    trailingHighlight: Boolean,
    showDivider: Boolean,
    onClick: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .defaultMinSize(minHeight = 56.dp)
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .background(dsGroupedCardColor()),
                contentAlignment = Alignment.Center,
            ) {
                AgentBrandLogo(
                    agent = agent,
                    size = 20.dp,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = providerDisplayName(agent),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Normal,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = agentDisplayName(agent),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = trailingText,
                style = MaterialTheme.typography.labelMedium,
                color = if (trailingHighlight) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(18.dp),
            )
        }
        if (showDivider) {
            DsHairlineDivider(
                modifier = Modifier.padding(
                    start = AgclioDesign.spacing.screenHorizontal + 46.dp,
                    end = AgclioDesign.spacing.screenHorizontal,
                ),
            )
        }
    }
}

/**
 * Pure flat full-bleed selectable row:
 * - Zero card wrapper
 * - Zero persistent selected background fill
 * - Zero selected-only font weight or color jump (strictly aligned with commit 06912ec4)
 * - Trailing checkmark indicates selection cleanly
 */
@Composable
private fun DotFlatSelectableRow(
    title: String,
    subtitle: String?,
    selected: Boolean,
    showDivider: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
    horizontalPadding: androidx.compose.ui.unit.Dp = AgclioDesign.spacing.screenHorizontal,
    dividerStartIndent: androidx.compose.ui.unit.Dp = AgclioDesign.spacing.screenHorizontal + 34.dp,
    leading: (@Composable () -> Unit)? = null,
    trailingExtra: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val titleColor = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = AgclioDesign.alpha.disabled)
    val subColor = if (enabled) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = onClick,
                )
                .defaultMinSize(minHeight = 52.dp)
                .padding(horizontal = horizontalPadding, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            if (leading != null) {
                Box(
                    modifier = Modifier.size(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    leading()
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Normal,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = subColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (trailingExtra != null) {
                trailingExtra()
            }
            Box(
                modifier = Modifier.size(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    Icon(
                        imageVector = DsRoundedIcons.Check,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        if (showDivider) {
            DsHairlineDivider(
                modifier = Modifier.padding(start = dividerStartIndent, end = horizontalPadding),
            )
        }
    }
}

@Composable
private fun DotPinActionButton(
    pinned: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = DsRoundedIcons.Pin,
            contentDescription = stringResource(
                if (pinned) R.string.team_dot_models_unpin_cd else R.string.team_dot_models_pin_cd
            ),
            tint = if (pinned) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun buildModelSubtitle(
    providerPrefix: String?,
    variantCount: Int,
): String? {
    val parts = buildList {
        if (!providerPrefix.isNullOrBlank()) add(providerPrefix)
        if (variantCount > 1) add(stringResource(R.string.team_dot_models_variants_merged, variantCount))
    }
    return parts.joinToString(" · ").ifBlank { null }
}

@Composable
private fun providerSubtitle(agent: AgentKind): String = when (agent) {
    AgentKind.AGY -> stringResource(R.string.team_dot_provider_subtitle_agy)
    AgentKind.DSH -> stringResource(R.string.team_dot_provider_subtitle_dsh)
    AgentKind.CLAUDE -> stringResource(R.string.team_dot_provider_subtitle_claude)
    AgentKind.CODEX -> stringResource(R.string.team_dot_provider_subtitle_codex)
    AgentKind.OPENCODE -> stringResource(R.string.team_dot_provider_subtitle_opencode)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TeamDotBuiltInPromptSheet(
    state: TeamDotUiState,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val original = state.dotBuiltInTemplate ?: DEFAULT_DOT_BUILTIN_TEMPLATE
    var draft by remember(original) { mutableStateOf(original) }
    var previewMode by remember { mutableStateOf(true) }
    val isDefault = draft == DEFAULT_DOT_BUILTIN_TEMPLATE
    val dirty = draft != original

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
    ) {
        DsSheetHeader(
            title = stringResource(R.string.team_dot_builtin_prompt_title),
            subtitle = stringResource(R.string.team_dot_builtin_prompt_sheet_subtitle),
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        )
        DsSheetScrollColumn(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.84f),
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.sm,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(true, stringResource(R.string.team_dot_builtin_prompt_preview)),
                    DsSegmentOption(false, stringResource(R.string.team_dot_builtin_prompt_edit)),
                ),
                selected = previewMode,
                onSelect = { previewMode = it },
            )
            DsSegmentedContent(
                selected = previewMode,
                indexOf = { if (it) 0 else 1 },
                modifier = Modifier.fillMaxWidth(),
                label = "team_dot_builtin_prompt_mode",
            ) { isPreview ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    if (isPreview) {
                        val rendered = remember(draft, state.dotChatStyle) {
                            renderDotBuiltInTemplate(draft, state.dotChatStyle, isComplex = false)
                        }
                        if (rendered.isBlank()) {
                            DsEmptyState(
                                icon = DsRoundedIcons.File,
                                title = stringResource(R.string.team_dot_builtin_prompt_empty),
                            )
                        } else {
                            DsGroupedCard(
                                contentPadding = PaddingValues(AgclioDesign.spacing.md),
                            ) {
                                SelectionContainer {
                                    MarkdownContent(content = rendered)
                                }
                            }
                        }
                    } else {
                        Text(
                            text = stringResource(R.string.team_dot_builtin_prompt_token_hint),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        DsTextField(
                            value = draft,
                            onValueChange = { draft = it.take(4_000) },
                            placeholder = stringResource(R.string.team_dot_builtin_prompt_placeholder),
                            singleLine = false,
                            minLines = 10,
                            maxLines = 18,
                            modifier = Modifier.fillMaxWidth(),
                            colors = dsTextFieldColors(dsGroupedCardColor()),
                        )
                    }
                }
            }
            DsActionGroup(
                actions = listOf(
                    DsAction(
                        label = stringResource(R.string.team_dot_builtin_prompt_reset),
                        onClick = { draft = DEFAULT_DOT_BUILTIN_TEMPLATE },
                        kind = DsButtonKind.SECONDARY,
                        enabled = !isDefault,
                        leadingIcon = DsRoundedIcons.Refresh,
                    ),
                    DsAction(
                        label = stringResource(R.string.team_dot_builtin_prompt_save),
                        onClick = {
                            onSave(draft)
                            onDismiss()
                        },
                        kind = DsButtonKind.PRIMARY,
                        enabled = dirty,
                    ),
                ),
            )
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
        }
    }
}
