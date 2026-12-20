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
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

private enum class DotHubTab { CHAT, PERSONA }
private enum class DotHubPage { MAIN, MODEL_PICKER, GROUP_MEMBERS, BACKGROUND }

/**
 * Clean, layered settings sheet opened from the Dot header pill or `+` button.
 * Separates daily chat controls (Chat tab) from persona/memory/prompt settings (Persona tab),
 * tucking long lists (20+ models, group member pickers, background nodes) into focused subpages.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TeamDotHubSheet(
    state: TeamDotUiState,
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
    var activeTab by remember { mutableStateOf(DotHubTab.CHAT) }
    var activePage by remember { mutableStateOf(DotHubPage.MAIN) }
    var showClearHistoryConfirm by remember { mutableStateOf(false) }

    val backgroundCount = state.waitingApprovalNodes.size +
        state.activeNodes.size +
        state.interruptedNodes.size +
        state.completedNodes.size +
        state.heldMailboxCount +
        state.pendingWakeupBatchCount

    val headerTitle = when (activePage) {
        DotHubPage.MAIN -> stringResource(R.string.team_dot_hub_title)
        DotHubPage.MODEL_PICKER -> stringResource(R.string.team_dot_hub_model_row)
        DotHubPage.GROUP_MEMBERS -> stringResource(R.string.team_dot_group_members_section)
        DotHubPage.BACKGROUND -> stringResource(R.string.team_dot_activity_title)
    }
    val headerSubtitle = when (activePage) {
        DotHubPage.MAIN -> if (state.mode == TeamDotMode.GROUP_CHAT) {
            stringResource(R.string.team_dot_group_title_count, state.groupMembers.size)
        } else {
            state.coordinatorDisplayName
        }
        DotHubPage.MODEL_PICKER -> state.coordinatorDisplayName
        DotHubPage.GROUP_MEMBERS -> stringResource(R.string.team_dot_group_members_hint)
        DotHubPage.BACKGROUND -> stringResource(R.string.team_dot_activity_subtitle)
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
    ) {
        DsSheetHeader(
            title = headerTitle,
            subtitle = headerSubtitle,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
            leading = if (activePage != DotHubPage.MAIN) {
                {
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Back,
                        contentDescription = stringResource(R.string.team_dot_hub_back_cd),
                        onClick = { activePage = DotHubPage.MAIN },
                        size = 34.dp,
                        iconSize = 18.dp,
                    )
                }
            } else null,
        )
        DsSheetScrollColumn(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.82f),
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.sm,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            when (activePage) {
                DotHubPage.MAIN -> {
                    if (state.interruptedNodes.isNotEmpty() || state.recoveryStats.hasRecovery) {
                        val count = state.interruptedNodes.size.coerceAtLeast(state.recoveryStats.recoveredNodes)
                        DsHintBanner(
                            text = stringResource(R.string.team_dot_activity_recovery_banner, count),
                            icon = DsRoundedIcons.Warning,
                            tone = DsStatusTone.WARNING,
                        )
                    }

                    DsAdaptiveSlidingSelector(
                        selected = activeTab,
                        options = listOf(
                            DsSegmentOption(DotHubTab.CHAT, stringResource(R.string.team_dot_hub_tab_chat)),
                            DsSegmentOption(DotHubTab.PERSONA, stringResource(R.string.team_dot_hub_tab_persona)),
                        ),
                        onSelect = { activeTab = it },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    DsSegmentedContent(
                        selected = activeTab,
                        indexOf = { it.ordinal },
                        modifier = Modifier.fillMaxWidth(),
                        label = "team_dot_hub_tabs",
                    ) { tab ->
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                        ) {
                            when (tab) {
                                DotHubTab.CHAT -> DotHubChatTab(
                                    state = state,
                                    backgroundCount = backgroundCount,
                                    onSetMode = onSetMode,
                                    onOpenModelPicker = { activePage = DotHubPage.MODEL_PICKER },
                                    onOpenGroupMembers = { activePage = DotHubPage.GROUP_MEMBERS },
                                    onSetRoutingPolicy = onSetRoutingPolicy,
                                    onSetMaxRelayRounds = onSetMaxRelayRounds,
                                    onSetWorkProfile = onSetWorkProfile,
                                    onStartNewTopic = {
                                        onStartNewTopic()
                                        onDismiss()
                                    },
                                    onClearHistory = { showClearHistoryConfirm = true },
                                    onOpenBackground = { activePage = DotHubPage.BACKGROUND },
                                )

                                DotHubTab.PERSONA -> DotHubPersonaTab(
                                    state = state,
                                    onSelectChatStyle = onSelectChatStyle,
                                    onOpenDotMemory = onOpenDotMemory,
                                    onSetBuiltInEnabled = onSetBuiltInEnabled,
                                    onOpenBuiltInPrompt = onOpenBuiltInPrompt,
                                    onUpdateCustomInstructions = onUpdateCustomInstructions,
                                )
                            }
                        }
                    }
                }

                DotHubPage.MODEL_PICKER -> DotHubModelPickerPage(
                    state = state,
                    onSelectModel = onSelectModel,
                    onSelectReasoningTier = onSelectReasoningTier,
                    onSelectAutoReasoning = onSelectAutoReasoning,
                )

                DotHubPage.GROUP_MEMBERS -> DotHubGroupMembersPage(
                    state = state,
                    onToggleGroupMember = onToggleGroupMember,
                )

                DotHubPage.BACKGROUND -> DotHubBackgroundPage(
                    state = state,
                    onCancelNode = onCancelNode,
                    onDismissNode = onDismissNode,
                    onResolveApproval = onResolveApproval,
                    onHoldMailbox = onHoldMailbox,
                    onResumeMailbox = onResumeMailbox,
                    onFlushWakeups = onFlushWakeups,
                    onResetRoot = onResetRoot,
                )
            }

            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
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
private fun DotHubChatTab(
    state: TeamDotUiState,
    backgroundCount: Int,
    onSetMode: (TeamDotMode) -> Unit,
    onOpenModelPicker: () -> Unit,
    onOpenGroupMembers: () -> Unit,
    onSetRoutingPolicy: (GroupRoutingPolicy) -> Unit,
    onSetMaxRelayRounds: (Int) -> Unit,
    onSetWorkProfile: (DotWorkProfile) -> Unit,
    onStartNewTopic: () -> Unit,
    onClearHistory: () -> Unit,
    onOpenBackground: () -> Unit,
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
                onClick = onOpenGroupMembers,
            )
        }
        DsSectionHeader(title = stringResource(R.string.team_dot_group_routing_section))
        DsAdaptiveSlidingSelector(
            options = listOf(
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
        val hasReasoning = state.reasoningOption != null
        val reasoningLabel = state.reasoningOption?.let { opt ->
            if (state.isAutoReasoning) {
                stringResource(R.string.team_dot_reasoning_auto)
            } else {
                opt.choices.firstOrNull { it.id == opt.selectedChoiceId }?.let { it.label.ifBlank { it.id } }
                    ?: stringResource(R.string.team_dot_reasoning_auto)
            }
        }
        DsSettingsGroup(count = if (hasReasoning) 2 else 1) { index ->
            if (index == 0) {
                DsSettingsRow(
                    title = stringResource(R.string.team_dot_hub_model_row),
                    subtitle = state.coordinatorDisplayName,
                    leading = {
                        AgentBrandLogo(
                            agent = state.coordinatorAgent,
                            size = 20.dp,
                        )
                    },
                    showChevron = true,
                    onClick = onOpenModelPicker,
                )
            } else {
                DsSettingsRow(
                    title = stringResource(R.string.team_dot_reasoning_section),
                    subtitle = reasoningLabel,
                    icon = DsRoundedIcons.Settings,
                    showChevron = true,
                    onClick = onOpenModelPicker,
                )
            }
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

    val showBackgroundRow = backgroundCount > 0
    DsSettingsGroup(count = if (showBackgroundRow) 3 else 2) { index ->
        when (index) {
            0 -> DsSettingsRow(
                title = stringResource(R.string.team_dot_new_topic),
                subtitle = stringResource(R.string.team_dot_new_topic_subtitle),
                icon = DsRoundedIcons.Refresh,
                onClick = onStartNewTopic,
            )
            1 -> DsSettingsRow(
                title = stringResource(R.string.team_dot_clear_history),
                subtitle = stringResource(R.string.team_dot_clear_history_subtitle),
                icon = DsRoundedIcons.Delete,
                destructive = true,
                enabled = state.timeline.isNotEmpty(),
                onClick = onClearHistory,
            )
            else -> DsSettingsRow(
                title = stringResource(R.string.team_dot_activity_title),
                subtitle = stringResource(R.string.team_dot_activity_subtitle),
                icon = DsRoundedIcons.History,
                trailing = {
                    DsStatusPill(
                        label = backgroundCount.toString(),
                        tone = if (state.waitingApprovalNodes.isNotEmpty() || state.interruptedNodes.isNotEmpty()) {
                            DsStatusTone.WARNING
                        } else {
                            DsStatusTone.NEUTRAL
                        },
                    )
                },
                showChevron = true,
                onClick = onOpenBackground,
            )
        }
    }
}

@Composable
private fun DotHubPersonaTab(
    state: TeamDotUiState,
    onSelectChatStyle: (DotChatStyle) -> Unit,
    onOpenDotMemory: () -> Unit,
    onSetBuiltInEnabled: (Boolean) -> Unit,
    onOpenBuiltInPrompt: () -> Unit,
    onUpdateCustomInstructions: (String) -> Unit,
) {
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
    DsSectionHeader(title = stringResource(R.string.team_dot_style_section))
    DsSettingsGroup(count = styleOptions.size) { index ->
        val (style, title, subtitle) = styleOptions[index]
        DsChoiceRow(
            title = title,
            subtitle = subtitle,
            selected = state.dotChatStyle == style,
            onClick = { onSelectChatStyle(style) },
        )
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

    state.fastVoiceTarget?.takeIf { it.modelId.isNotBlank() }?.let { target ->
        DsSectionHeader(title = stringResource(R.string.team_dot_voice_fast_section))
        DsSettingsGroup(count = 1) {
            DsSettingsRow(
                title = target.displayName,
                subtitle = stringResource(R.string.team_dot_voice_fast_subtitle),
                trailing = { DsStatusPill(label = stringResource(R.string.team_dot_voice_fast_badge)) },
            )
        }
    }
}

@Composable
private fun DotHubModelPickerPage(
    state: TeamDotUiState,
    onSelectModel: (TeamDotModelOption) -> Unit,
    onSelectReasoningTier: (String, String) -> Unit,
    onSelectAutoReasoning: () -> Unit,
) {
    state.reasoningOption?.let { option ->
        DsSectionHeader(title = stringResource(R.string.team_dot_reasoning_section))
        DsSettingsGroup(count = option.choices.size + 1) { index ->
            if (index == 0) {
                DsChoiceRow(
                    title = stringResource(R.string.team_dot_reasoning_auto),
                    subtitle = stringResource(R.string.team_dot_reasoning_auto_subtitle),
                    selected = state.isAutoReasoning,
                    onClick = onSelectAutoReasoning,
                )
            } else {
                val choice = option.choices[index - 1]
                DsChoiceRow(
                    title = choice.label.ifBlank { choice.id },
                    selected = !state.isAutoReasoning && choice.id == option.selectedChoiceId,
                    onClick = { onSelectReasoningTier(option.optionId, choice.id) },
                )
            }
        }
    }

    DsSectionHeader(title = stringResource(R.string.team_dot_roster_coordinator_section))
    if (state.modelOptions.isEmpty()) {
        DsEmptyState(
            icon = DsRoundedIcons.Model,
            title = stringResource(R.string.team_dot_roster_empty),
        )
    } else {
        DsSettingsGroup(count = state.modelOptions.size) { idx ->
            val option = state.modelOptions[idx]
            DsChoiceRow(
                title = option.displayName,
                subtitle = if (option.modelId.isNotBlank()) agentDisplayName(option.agentKind) else null,
                selected = option.selected,
                onClick = { onSelectModel(option) },
                leading = {
                    AgentBrandLogo(
                        agent = option.agentKind,
                        size = 20.dp,
                    )
                },
            )
        }
    }
}

@Composable
private fun DotHubGroupMembersPage(
    state: TeamDotUiState,
    onToggleGroupMember: (TeamDotModelOption) -> Unit,
) {
    val selectedMembers = state.groupMembers.associateBy { it.memberId }
    val options = (state.groupModelOptions + state.groupMembers.map {
        TeamDotModelOption(it.agentKind, it.modelId, it.displayName)
    }).distinctBy { it.groupMemberId }
    if (options.isEmpty()) {
        DsEmptyState(
            icon = DsRoundedIcons.Model,
            title = stringResource(R.string.team_dot_roster_empty),
        )
    } else {
        DsSettingsGroup(count = options.size) { index ->
            val option = options[index]
            val member = selectedMembers[option.groupMemberId]
            DsChoiceRow(
                title = option.displayName,
                subtitle = member?.let { "@${it.mentionHandle}" } ?: agentDisplayName(option.agentKind),
                selected = member != null,
                enabled = member != null || selectedMembers.size < 5,
                onClick = { onToggleGroupMember(option) },
                leading = { AgentBrandLogo(agent = option.agentKind, size = 20.dp) },
            )
        }
    }
}

@Composable
private fun DotHubBackgroundPage(
    state: TeamDotUiState,
    onCancelNode: (TeamControlNode) -> Unit,
    onDismissNode: (TeamControlNode) -> Unit,
    onResolveApproval: (String, Boolean) -> Unit,
    onHoldMailbox: () -> Unit,
    onResumeMailbox: () -> Unit,
    onFlushWakeups: () -> Unit,
    onResetRoot: () -> Unit,
) {
    val quickActions = buildList {
        if (state.heldMailboxCount > 0) {
            add(
                DsAction(
                    label = stringResource(R.string.team_dot_activity_resume_all, state.heldMailboxCount),
                    onClick = onResumeMailbox,
                    kind = DsButtonKind.PRIMARY,
                    leadingIcon = DsRoundedIcons.Play,
                )
            )
        } else if (state.activeNodes.isNotEmpty()) {
            add(
                DsAction(
                    label = stringResource(R.string.team_dot_activity_hold_all),
                    onClick = onHoldMailbox,
                    kind = DsButtonKind.SECONDARY,
                    leadingIcon = DsRoundedIcons.Pause,
                )
            )
        }
        if (state.pendingWakeupBatchCount > 0) {
            add(
                DsAction(
                    label = stringResource(R.string.team_dot_activity_flush_wakeups),
                    onClick = onFlushWakeups,
                    kind = DsButtonKind.SECONDARY,
                    leadingIcon = DsRoundedIcons.Refresh,
                )
            )
        }
        if (state.interruptedNodes.isNotEmpty() || state.completedNodes.isNotEmpty()) {
            add(
                DsAction(
                    label = stringResource(R.string.team_dot_activity_clear_root),
                    onClick = onResetRoot,
                    kind = DsButtonKind.OUTLINE,
                )
            )
        }
    }
    if (quickActions.isNotEmpty()) {
        DsActionGroup(
            actions = quickActions,
            size = DsButtonSize.COMPACT,
        )
    }

    if (state.waitingApprovalNodes.isNotEmpty()) {
        DsSectionHeader(
            title = stringResource(R.string.team_dot_activity_waiting_approval),
            leadingIcon = DsRoundedIcons.Warning,
        )
        DsSettingsGroup(count = state.waitingApprovalNodes.size) { idx ->
            val node = state.waitingApprovalNodes[idx]
            ActivityNodeRow(
                node = node,
                fallbackAgent = state.coordinatorAgent,
                canceling = node.sessionId in state.cancelingNodeIds,
                onCancel = { onResolveApproval(node.sessionId, false) },
                onApprove = { onResolveApproval(node.sessionId, true) },
            )
        }
    }

    if (state.activeNodes.isNotEmpty()) {
        DsSectionHeader(
            title = stringResource(R.string.team_dot_activity_in_progress),
            leadingIcon = DsRoundedIcons.Play,
        )
        DsSettingsGroup(count = state.activeNodes.size) { idx ->
            val node = state.activeNodes[idx]
            ActivityNodeRow(
                node = node,
                fallbackAgent = state.coordinatorAgent,
                canceling = node.sessionId in state.cancelingNodeIds,
                onCancel = { onCancelNode(node) },
            )
        }
    }

    val finished = state.interruptedNodes + state.completedNodes
    if (finished.isNotEmpty()) {
        DsSectionHeader(
            title = stringResource(R.string.team_dot_activity_completed),
            leadingIcon = DsRoundedIcons.History,
        )
        DsSettingsGroup(count = finished.size) { idx ->
            val node = finished[idx]
            ActivityNodeRow(
                node = node,
                fallbackAgent = state.coordinatorAgent,
                canceling = false,
                onCancel = null,
                onDismiss = if (node.isInterrupted) ({ onDismissNode(node) }) else null,
            )
        }
    }

    if (state.waitingApprovalNodes.isEmpty() && state.activeNodes.isEmpty() && finished.isEmpty()) {
        DsEmptyState(
            icon = DsRoundedIcons.History,
            title = stringResource(R.string.team_dot_activity_empty),
        )
    }
}

@Composable
private fun ActivityNodeRow(
    node: TeamControlNode,
    fallbackAgent: AgentKind,
    canceling: Boolean,
    onCancel: (() -> Unit)?,
    onApprove: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val kind = parseAgentKindOrDefault(node.agentKind, fallbackAgent)
    val title = node.title.ifBlank { node.modelId.ifBlank { agentDisplayName(kind) } }
    val subtitle = node.lastSummary.ifBlank {
        node.error?.takeIf { it.isNotBlank() }
            ?: listOfNotNull(agentDisplayName(kind), node.modelId.takeIf { it.isNotBlank() }).joinToString(" · ")
    }
    DsSettingsRow(
        title = title,
        subtitle = subtitle,
        leading = {
            AgentBrandLogo(
                agent = kind,
                size = 20.dp,
            )
        },
        trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsStatusPill(
                    label = nodeStatusLabel(node.status),
                    tone = nodeStatusTone(node.status),
                    lifecycleDot = node.status.isActive,
                )
                if (onApprove != null) {
                    DsIconButton(
                        icon = DsRoundedIcons.Check,
                        label = stringResource(R.string.team_dot_approval_approve),
                        onClick = onApprove,
                    )
                }
                if (onCancel != null && node.status.isActive) {
                    DsIconButton(
                        icon = DsRoundedIcons.Stop,
                        label = stringResource(R.string.team_dot_dispatch_stop_cd),
                        onClick = onCancel,
                        loading = canceling,
                    )
                }
                if (onDismiss != null && node.isInterrupted) {
                    DsIconButton(
                        icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.team_dot_dismiss_node_cd),
                        onClick = onDismiss,
                    )
                }
            }
        },
    )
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
