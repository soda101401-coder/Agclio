@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.chat

import com.agclio.data.local.hasSharedBridgeCapability
import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.core.resources.R
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.StructuredBlock
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.theme.chatContentColors
import com.agclio.theme.dsCollapseRebound
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.components.PlanProgressCard
import com.agclio.ui.components.executionStateLabel
import com.agclio.ui.components.agentLabelShimmer
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSegmentedContent
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSlidingSelectorStyle
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private enum class UnifiedStatusTab { PLAN, AGENTS }

internal fun StructuredBlock.SubagentActivity.isWaiting(): Boolean =
    status == ExecutionState.WAITING_APPROVAL || status == ExecutionState.WAITING_INPUT

private fun StructuredBlock.SubagentActivity.isFailed(): Boolean =
    status == ExecutionState.FAILED ||
        status == ExecutionState.REJECTED ||
        status == ExecutionState.TERMINATED ||
        status == ExecutionState.CANCELED

private val SUBAGENT_PLACEHOLDER_LABELS = setOf(
    "conversation",
    "subagent",
    "sub-agent",
    "sub agent",
    "agent",
    "child",
    "child conversation",
    "子智能体",
    "子智能体任务",
    "子任务",
    "子会话",
)

private fun String.cleanSubagentLabel(): String {
    val trimmed = trim()
    return if (trimmed.isBlank() || trimmed.lowercase() in SUBAGENT_PLACEHOLDER_LABELS) "" else trimmed
}

private fun StructuredBlock.SubagentActivity.displayRole(fallback: String): String =
    role.cleanSubagentLabel()
        .ifBlank { agentType.cleanSubagentLabel() }
        .ifBlank { fallback }

private fun StructuredBlock.SubagentActivity.displayRoleAndEngine(): String {
    val cleanRole = role.cleanSubagentLabel()
    val cleanEngine = listOf(agentType.cleanSubagentLabel(), modelId.trim())
        .filter { it.isNotBlank() }
        .joinToString(" · ")
    return listOf(cleanRole, cleanEngine)
        .filter { it.isNotBlank() }
        .distinct()
        .joinToString(" · ")
}

/** Action-first primary label: show what the subagent is actually doing rather than durations or placeholder boilerplate. */
private fun StructuredBlock.SubagentActivity.displayAction(fallback: String): String =
    if (status.isActive || isWaiting()) {
        taskPrompt.cleanSubagentLabel()
            .ifBlank { resultSummary.cleanSubagentLabel() }
            .ifBlank { displayRole(fallback) }
    } else {
        resultSummary.cleanSubagentLabel()
            .ifBlank { taskPrompt.cleanSubagentLabel() }
            .ifBlank { displayRole(fallback) }
    }

/**
 * Shared borderless execution status body used by the Bottom-Workspace right capsule popover.
 */
@Composable
internal fun UnifiedExecutionStatusBody(
    convId: String,
    latestPlan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity>,
    onOpenChild: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
    onStopChild: ((String) -> Unit)? = null,
    onApproveChild: ((String) -> Unit)? = null,
    onRejectChild: ((String) -> Unit)? = null,
    onRetryChild: ((String) -> Unit)? = null,
) {
    val hasPlan = latestPlan != null
    val hasSubagents = subagents.isNotEmpty()
    if (!hasPlan && !hasSubagents) return

    val hasBoth = hasPlan && hasSubagents
    val hasWaiting = subagents.any { it.isWaiting() }
    val defaultTab = remember(convId, hasPlan, hasSubagents, hasWaiting) {
        when {
            hasWaiting -> UnifiedStatusTab.AGENTS
            hasPlan -> UnifiedStatusTab.PLAN
            else -> UnifiedStatusTab.AGENTS
        }
    }
    var selectedTab by remember(convId, defaultTab) { mutableStateOf(defaultTab) }
    LaunchedEffect(hasWaiting) {
        if (hasWaiting && hasBoth) selectedTab = UnifiedStatusTab.AGENTS
    }

    val planTotal = latestPlan?.steps?.size ?: 0
    val planDone = latestPlan?.completedCount ?: 0

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (hasBoth) {
            InlineStatusTabBar(
                selectedTab = selectedTab,
                onSelectTab = { selectedTab = it },
                planCountLabel = if (planTotal > 0) "$planDone/$planTotal" else "",
                subagentCount = subagents.size,
                hasWaiting = hasWaiting,
            )
            DsSegmentedContent(
                selected = selectedTab,
                indexOf = { if (it == UnifiedStatusTab.PLAN) 0 else 1 },
                modifier = Modifier.fillMaxWidth(),
                label = "unified_execution_status_tab"
            ) { tab ->
                UnifiedStatusScrollBody(
                    tab = tab,
                    latestPlan = latestPlan,
                    subagents = subagents,
                    onOpenChild = onOpenChild,
                    onStopChild = onStopChild,
                    onApproveChild = onApproveChild,
                    onRejectChild = onRejectChild,
                    onRetryChild = onRetryChild,
                )
            }
        } else {
            UnifiedStatusScrollBody(
                tab = if (latestPlan != null) UnifiedStatusTab.PLAN else UnifiedStatusTab.AGENTS,
                latestPlan = latestPlan,
                subagents = subagents,
                onOpenChild = onOpenChild,
                onStopChild = onStopChild,
                onApproveChild = onApproveChild,
                onRejectChild = onRejectChild,
                onRetryChild = onRetryChild,
            )
        }
    }
}

@Composable
private fun UnifiedStatusScrollBody(
    tab: UnifiedStatusTab,
    latestPlan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity>,
    onOpenChild: ((String) -> Unit)?,
    onStopChild: ((String) -> Unit)?,
    onApproveChild: ((String) -> Unit)? = null,
    onRejectChild: ((String) -> Unit)? = null,
    onRetryChild: ((String) -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 180.dp)
            .verticalScroll(rememberScrollState())
    ) {
        when (tab) {
            UnifiedStatusTab.PLAN -> if (latestPlan != null) {
                PlanProgressCard(
                    block = latestPlan,
                    initiallyExpanded = true,
                    showStatusCounts = false,
                    embedded = true
                )
            }
            UnifiedStatusTab.AGENTS -> CompactSubagentStatusList(
                subagents = subagents,
                onOpenChild = onOpenChild,
                onStopChild = onStopChild,
                onApproveChild = onApproveChild,
                onRejectChild = onRejectChild,
                onRetryChild = onRetryChild,
            )
        }
    }
}

/**
 * Lightweight inline tab switcher embedded directly into the card bottom bar (or popover header),
 * avoiding bulky nested segmented controls inside the floating glass surface.
 */
@Composable
private fun InlineStatusTabBar(
    selectedTab: UnifiedStatusTab,
    onSelectTab: (UnifiedStatusTab) -> Unit,
    planCountLabel: String,
    subagentCount: Int,
    hasWaiting: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.selectableGroup(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        InlineStatusTabPill(
            label = stringResource(R.string.agclio_plan_tab),
            count = planCountLabel,
            selected = selectedTab == UnifiedStatusTab.PLAN,
            warning = false,
            onClick = { onSelectTab(UnifiedStatusTab.PLAN) }
        )
        InlineStatusTabPill(
            label = stringResource(R.string.agclio_subagent_tab),
            count = subagentCount.toString(),
            selected = selectedTab == UnifiedStatusTab.AGENTS,
            warning = hasWaiting,
            onClick = { onSelectTab(UnifiedStatusTab.AGENTS) }
        )
    }
}

@Composable
private fun InlineStatusTabPill(
    label: String,
    count: String,
    selected: Boolean,
    warning: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
    val bgColor = when {
        selected && warning -> AppColors.warning.copy(alpha = if (isDark) 0.16f else 0.11f)
        selected -> scheme.onSurface.copy(alpha = if (isDark) 0.12f else 0.075f)
        else -> Color.Transparent
    }
    val labelColor = when {
        warning -> AppColors.warning
        selected -> scheme.onSurface
        else -> scheme.onSurfaceVariant
    }
    val countColor = if (warning) labelColor else scheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .clip(pillShape)
            .background(bgColor)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = labelColor,
            maxLines = 1
        )
        if (count.isNotBlank()) {
            Text(
                text = count,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Normal,
                color = countColor,
                maxLines = 1
            )
        }
    }
}

/**
 * Clean, action-first single-line subagent list: semantic indicator + what it is doing + quiet role/state tag.
 * Zero milliseconds, zero solid black dots, zero redundant status sublines.
 */
@Composable
private fun CompactSubagentStatusList(
    subagents: List<StructuredBlock.SubagentActivity>,
    onOpenChild: ((String) -> Unit)? = null,
    onStopChild: ((String) -> Unit)? = null,
    onApproveChild: ((String) -> Unit)? = null,
    onRejectChild: ((String) -> Unit)? = null,
    onRetryChild: ((String) -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val contentColors = chatContentColors()
    val fallbackRole = stringResource(R.string.agclio_subagent_sheet_title)
    val waitingLabel = stringResource(R.string.agclio_subagent_waiting)
    val activeRowBg = scheme.onSurface.copy(alpha = if (isDark) 0.065f else 0.045f)
    val rowShape = RoundedCornerShape(12.dp)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        subagents.forEach { block ->
            val isWaiting = block.isWaiting()
            val isRunning = block.status == ExecutionState.RUNNING
            val isQueued = block.status == ExecutionState.QUEUED
            val isUnknown = block.status == ExecutionState.UNKNOWN
            val isFailed = block.isFailed()
            val roleText = block.displayRoleAndEngine().ifBlank { block.displayRole(fallbackRole) }
            val actionText = block.displayAction(fallbackRole)
            val stateLabel = executionStateLabel(block.status)
            val primaryColor = when {
                isWaiting || isUnknown -> AppColors.warning
                isFailed -> AppColors.danger
                isRunning -> scheme.onSurface
                else -> scheme.onSurfaceVariant
            }
            val trailingTag = when {
                block.statusDetail.isNotBlank() -> listOf(block.statusDetail, roleText.takeUnless { it == actionText }.orEmpty())
                    .filter { it.isNotBlank() }.distinct().joinToString(" · ")
                isWaiting -> waitingLabel
                isQueued || isUnknown || isFailed -> stateLabel
                roleText != actionText -> roleText
                else -> ""
            }
            val trailingColor = if (isWaiting || isUnknown) primaryColor else scheme.onSurfaceVariant
            val childId = block.childConversationId?.takeIf { it.isNotBlank() }
            val highlightModifier = if (isRunning || isWaiting) {
                Modifier.background(activeRowBg)
            } else {
                Modifier
            }
            val clickableModifier = if (childId != null && onOpenChild != null) {
                Modifier.clickable { onOpenChild(childId) }
            } else {
                Modifier
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(rowShape)
                    .then(highlightModifier)
                    .then(clickableModifier)
                    .semantics(mergeDescendants = true) { stateDescription = listOf(stateLabel, block.statusDetail).filter { it.isNotBlank() }.distinct().joinToString(" · ") }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Box(
                    modifier = Modifier.size(14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    when {
                        isWaiting -> Icon(
                            imageVector = DsRoundedIcons.Warning,
                            contentDescription = null,
                            tint = AppColors.warning,
                            modifier = Modifier.size(13.dp)
                        )
                        isQueued -> Icon(DsRoundedIcons.Clock, null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(13.dp))
                        isUnknown -> Icon(DsRoundedIcons.Warning, null, tint = AppColors.warning, modifier = Modifier.size(13.dp))
                        isRunning -> DsBlockScanIndicator(
                            modifier = Modifier.clearAndSetSemantics { },
                            color = contentColors.collaboration,
                            blockCount = 3,
                            blockWidth = 3.dp,
                            blockHeight = 8.dp,
                            blockSpacing = 2.dp,
                            lift = 1.5.dp,
                            cornerRadius = 1.2.dp,
                            delayMillis = 0
                        )
                        isFailed -> Icon(
                            imageVector = DsRoundedIcons.ExecutionFailed,
                            contentDescription = null,
                            tint = AppColors.danger,
                            modifier = Modifier.size(13.dp)
                        )
                        else -> Icon(
                            imageVector = DsRoundedIcons.Check,
                            contentDescription = null,
                            tint = AppColors.success,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }
                Text(
                    text = actionText,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = if (isRunning || isWaiting || isFailed) FontWeight.Medium else FontWeight.Normal,
                    color = primaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .agentLabelShimmer(active = isRunning, color = primaryColor)
                )
                if (trailingTag.isNotBlank()) {
                    Text(
                        text = trailingTag,
                        modifier = if (isWaiting) {
                            Modifier.semantics { hideFromAccessibility() }
                        } else {
                            // Row measures this role before the weighted action; keep room for the latter.
                            Modifier.layout { measurable, constraints ->
                                val roleMax = if (constraints.hasBoundedWidth) {
                                    (constraints.maxWidth * 0.4f).toInt().coerceAtLeast(constraints.minWidth)
                                } else constraints.maxWidth
                                val placeable = measurable.measure(constraints.copy(maxWidth = roleMax))
                                layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
                            }
                        },
                        fontSize = 11.5.sp,
                        fontWeight = if (isWaiting) FontWeight.Medium else FontWeight.Normal,
                        color = trailingColor,
                        maxLines = 1,
                        overflow = if (isWaiting) TextOverflow.Clip else TextOverflow.Ellipsis
                    )
                }
                if (childId != null && block.status == ExecutionState.WAITING_APPROVAL && onApproveChild != null) {
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Check,
                        contentDescription = stringResource(R.string.chat_local_team_approve_child),
                        onClick = { onApproveChild(childId) },
                        size = 28.dp,
                        iconSize = 14.dp,
                        containerColor = AppColors.success.copy(alpha = if (isDark) 0.18f else 0.12f),
                        contentColor = AppColors.success,
                    )
                }
                if (childId != null && block.status == ExecutionState.WAITING_APPROVAL && onRejectChild != null) {
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Close,
                        contentDescription = stringResource(R.string.chat_local_team_reject_child),
                        onClick = { onRejectChild(childId) },
                        size = 28.dp,
                        iconSize = 14.dp,
                        containerColor = AppColors.danger.copy(alpha = if (isDark) 0.16f else 0.10f),
                        contentColor = AppColors.danger,
                    )
                }
                if (childId != null && onRetryChild != null && block.canRetry) {
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Refresh,
                        contentDescription = stringResource(R.string.chat_local_team_retry_child),
                        onClick = { onRetryChild(childId) },
                        size = 28.dp,
                        iconSize = 14.dp,
                        containerColor = Color.Transparent,
                        contentColor = scheme.primary,
                    )
                }
                if (childId != null && onStopChild != null && block.canCancel && block.status != ExecutionState.WAITING_APPROVAL) {
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Stop,
                        contentDescription = stringResource(R.string.agent_tool_call_card_stop_command),
                        onClick = { onStopChild(childId) },
                        size = 28.dp,
                        iconSize = 14.dp,
                        containerColor = Color.Transparent,
                        contentColor = scheme.onSurfaceVariant,
                    )
                }
                if (childId != null && onOpenChild != null) {
                    Icon(
                        imageVector = DsRoundedIcons.Right,
                        contentDescription = null,
                        tint = scheme.onSurfaceVariant.copy(alpha = 0.55f),
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
        }
    }
}

/**
 * Scheme 2: Top-right circular Workspace switcher button replacing `+`, reusing the existing
 * 3-tab Projects / Git / Runtime popover anchored downward from the top bar with [dsCollapseRebound].
 */
@Composable
internal fun ChatTopBarWorkspaceButton(
    topControlBase: Color,
    topControlBorder: BorderStroke?,
    topControlShadow: Dp,
    showLocalRuntime: Boolean,
    workspaceRuntimeId: String?,
    activeLocalWorkspacePath: String?,
    panelWidth: Dp,
    panelHeight: Dp,
    onOpenTerminal: () -> Unit,
    onSelectWorktree: ((path: String, name: String) -> Unit)? = null,
    onOpenGitWorkbench: (path: String, openWorktrees: Boolean) -> Unit,
    workspacePicker: @Composable (onDismiss: () -> Unit) -> Unit,
    cloudWorkspace: Boolean = false,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var expanded by remember { mutableStateOf(false) }
    val workspaceTrigger = rememberDsPopupTriggerState()
    val showGitTab = !activeLocalWorkspacePath.isNullOrBlank() && ((showLocalRuntime && workspaceRuntimeId != null) || (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() && com.agclio.data.local.RustPublicServices.hasSharedBridgeCapability("workspace-worktrees-v1")))
    var activeTab by remember(showLocalRuntime, showGitTab) { mutableStateOf(WorkspacePopoverTab.PROJECTS) }
    val reducedMotion = AgclioDesign.reducedMotion
    val gitPreview = if (showGitTab) {
        rememberWorkspaceGitPreview(
            workspacePath = activeLocalWorkspacePath.orEmpty(),
            runtimeId = workspaceRuntimeId,
            expanded = expanded,
        )
    } else null

    Box {
        DsCircleIconButton(
            icon = if (cloudWorkspace) DsRoundedIcons.Cloud else DsRoundedIcons.Folder,
            contentDescription = stringResource(R.string.agclio_workspace_button_desc),
            onClick = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                expanded = !expanded
            },
            modifier = Modifier
                .dsCollapseRebound(expanded = expanded, trigger = workspaceTrigger),
            containerColor = topControlBase,
            border = topControlBorder,
            shadowElevation = topControlShadow,
            separatedSurface = true,
            contentColor = MaterialTheme.colorScheme.onSurface
        )
        AnimatedVisibility(
            visible = showLocalRuntime,
            enter = AppMotion.Transitions.badgePopEnter(reducedMotion),
            exit = AppMotion.Transitions.badgePopExit(reducedMotion),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 6.dp, end = 6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(AppColors.success)
            )
        }
        DsAnchoredPopup(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            belowAnchor = true,
            trigger = workspaceTrigger,
            maxMenuWidth = panelWidth,
            scrollContent = false
        ) {
            Box(Modifier.fillMaxWidth().heightIn(max = panelHeight)) {
                if (showLocalRuntime || showGitTab) {
                    val projectsLabel = stringResource(R.string.agy_cloud_ui_projects)
                    val runtimeLabel = stringResource(R.string.workspace_tab_runtime)
                    val tabs = remember(showLocalRuntime, showGitTab, projectsLabel, runtimeLabel) {
                        buildList {
                            add(DsSegmentOption(WorkspacePopoverTab.PROJECTS, projectsLabel))
                            if (showGitTab) {
                                add(DsSegmentOption(WorkspacePopoverTab.GIT, "Git"))
                            }
                            if (showLocalRuntime) add(DsSegmentOption(WorkspacePopoverTab.RUNTIME, runtimeLabel))
                        }
                    }
                    Column {
                        DsAdaptiveSlidingSelector(
                            options = tabs,
                            selected = activeTab,
                            onSelect = { activeTab = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(8.dp),
                            style = DsSlidingSelectorStyle.HighContrast,
                            size = DsSlidingSelectorSize.Compact
                        )
                        Box(Modifier.weight(1f, fill = false)) {
                            DsSegmentedContent(
                                selected = activeTab,
                                indexOf = { tab -> tabs.indexOfFirst { it.value == tab }.coerceAtLeast(0) },
                                modifier = Modifier.fillMaxWidth(),
                                label = "topbar_workspace_panel_tab"
                            ) { currentTab ->
                                when (currentTab) {
                                    WorkspacePopoverTab.RUNTIME -> {
                                        WorkspaceRuntimePanel(workspaceRuntimeId) {
                                            expanded = false
                                            onOpenTerminal()
                                        }
                                    }
                                    WorkspacePopoverTab.GIT -> {
                                        val gitPath = activeLocalWorkspacePath.orEmpty()
                                        WorkspaceGitTabPanel(
                                            preview = gitPreview,
                                            onSelectWorktree = { path, name ->
                                                expanded = false
                                                onSelectWorktree?.invoke(path, name)
                                            },
                                            onOpenWorkbench = { openWorktrees ->
                                                expanded = false
                                                onOpenGitWorkbench(gitPath, openWorktrees)
                                            },
                                        )
                                    }
                                    WorkspacePopoverTab.PROJECTS -> {
                                        workspacePicker { expanded = false }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    workspacePicker { expanded = false }
                }
            }
        }
    }
}
