package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.data.local.TeamControlNode
import ai.antigem.data.local.TeamControlNodeStatus
import ai.antigem.data.local.TeamControlTask
import ai.antigem.data.local.TeamControlTaskStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun TeamDotActivitySheet(
    state: TeamDotUiState,
    onDismiss: () -> Unit,
    onCancelNode: (TeamControlNode) -> Unit,
    onDismissNode: (TeamControlNode) -> Unit,
    onResolveApproval: (String, Boolean) -> Unit,
    onHoldMailbox: () -> Unit,
    onResumeMailbox: () -> Unit,
    onFlushWakeups: () -> Unit,
    onResetRoot: () -> Unit,
) {
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
    ) {
        DsSheetHeader(
            title = stringResource(R.string.team_dot_activity_title),
            subtitle = stringResource(R.string.team_dot_activity_subtitle),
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
            if (state.interruptedNodes.isNotEmpty() || state.recoveryStats.hasRecovery) {
                val count = state.interruptedNodes.size.coerceAtLeast(state.recoveryStats.recoveredNodes)
                DsHintBanner(
                    text = stringResource(R.string.team_dot_activity_recovery_banner, count),
                    icon = DsRoundedIcons.Warning,
                    tone = DsStatusTone.WARNING,
                )
            }

            // Quick control plane actions (Pause/Resume queue, Flush coalesced updates, Reset)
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

            val hasAnything = state.activeNodes.isNotEmpty() ||
                state.waitingApprovalNodes.isNotEmpty() ||
                state.tasks.isNotEmpty() ||
                state.completedNodes.isNotEmpty() ||
                state.interruptedNodes.isNotEmpty()

            if (!hasAnything) {
                DsEmptyState(
                    icon = DsRoundedIcons.Hub,
                    title = stringResource(R.string.team_dot_activity_empty),
                    subtitle = stringResource(R.string.team_dot_empty_subtitle),
                )
            } else {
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

                if (state.tasks.isNotEmpty()) {
                    DsSectionHeader(
                        title = stringResource(R.string.team_dot_activity_tasks),
                        leadingIcon = DsRoundedIcons.Branch,
                    )
                    DsSettingsGroup(count = state.tasks.size) { idx ->
                        ActivityTaskRow(task = state.tasks[idx])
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
            }
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.md))
        }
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
private fun ActivityTaskRow(task: TeamControlTask) {
    DsSettingsRow(
        title = task.title.ifBlank { task.taskId },
        subtitle = task.description.ifBlank { null },
        trailing = {
            DsStatusPill(
                label = taskStatusLabel(task.status),
                tone = taskStatusTone(task.status),
                lifecycleDot = task.status == TeamControlTaskStatus.IN_PROGRESS,
            )
        },
    )
}

@Composable
internal fun TeamDotRosterSheet(
    state: TeamDotUiState,
    onSelectCoordinator: (AgentKind) -> Unit,
    onDismiss: () -> Unit,
) {
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
    ) {
        DsSheetHeader(
            title = stringResource(R.string.team_dot_roster_title),
            subtitle = stringResource(R.string.team_dot_roster_subtitle),
        )
        DsSheetScrollColumn(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.75f),
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.sm,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            if (state.roster.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Model,
                    title = stringResource(R.string.team_dot_roster_empty),
                )
            } else {
                DsSectionHeader(
                    title = stringResource(R.string.team_dot_roster_coordinator_section),
                    leadingIcon = DsRoundedIcons.Agent,
                )
                DsSettingsGroup(count = state.roster.size) { idx ->
                    val member = state.roster[idx]
                    DsChoiceRow(
                        title = member.displayName,
                        selected = member.isCoordinator,
                        onClick = { onSelectCoordinator(member.agentKind) },
                        leading = {
                            AgentBrandLogo(
                                agent = member.agentKind,
                                size = 20.dp,
                            )
                        },
                        badge = when {
                            member.isCoordinator -> stringResource(R.string.team_dot_roster_coordinator_badge)
                            member.activeTaskCount > 0 -> stringResource(R.string.team_dot_roster_busy_badge, member.activeTaskCount)
                            else -> stringResource(R.string.team_dot_roster_ready_badge)
                        },
                    )
                }

                DsSectionHeader(
                    title = stringResource(R.string.team_dot_roster_pool_section),
                    leadingIcon = DsRoundedIcons.Model,
                )
                Column(modifier = Modifier.padding(bottom = AgclioDesign.spacing.md)) {
                    DsSettingsGroup(count = state.roster.size) { idx ->
                        val member = state.roster[idx]
                        DsSettingsRow(
                            title = member.displayName,
                            leading = {
                                AgentBrandLogo(
                                    agent = member.agentKind,
                                    size = 20.dp,
                                )
                            },
                            trailing = {
                                DsStatusPill(
                                    label = if (member.activeTaskCount > 0) {
                                        stringResource(R.string.team_dot_roster_busy_badge, member.activeTaskCount)
                                    } else {
                                        stringResource(R.string.team_dot_roster_ready_badge)
                                    },
                                    tone = if (member.activeTaskCount > 0) DsStatusTone.WARNING else DsStatusTone.SUCCESS,
                                    lifecycleDot = member.activeTaskCount > 0,
                                )
                            },
                        )
                    }
                }
            }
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

@Composable
private fun taskStatusLabel(status: TeamControlTaskStatus): String = when (status) {
    TeamControlTaskStatus.PENDING -> stringResource(R.string.team_dot_node_status_pending)
    TeamControlTaskStatus.IN_PROGRESS -> stringResource(R.string.team_dot_node_status_running)
    TeamControlTaskStatus.BLOCKED -> stringResource(R.string.team_dot_node_status_waiting_approval)
    TeamControlTaskStatus.COMPLETED -> stringResource(R.string.team_dot_node_status_completed)
    TeamControlTaskStatus.FAILED -> stringResource(R.string.team_dot_node_status_failed)
    TeamControlTaskStatus.CANCELLED -> stringResource(R.string.team_dot_node_status_cancelled)
}

private fun taskStatusTone(status: TeamControlTaskStatus): DsStatusTone = when (status) {
    TeamControlTaskStatus.BLOCKED -> DsStatusTone.WARNING
    TeamControlTaskStatus.FAILED -> DsStatusTone.DANGER
    TeamControlTaskStatus.COMPLETED -> DsStatusTone.SUCCESS
    else -> DsStatusTone.NEUTRAL
}
