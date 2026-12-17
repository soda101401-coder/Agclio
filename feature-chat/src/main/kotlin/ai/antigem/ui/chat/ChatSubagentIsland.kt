@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.dsCollapseRebound
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.PlanProgressCard
import ai.antigem.ui.components.displayExecutionPlanTitle
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsMaterialBackdrop
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

private enum class UnifiedStatusTab { PLAN, AGENTS }
private enum class UnifiedStatusBadge { WAITING, RUNNING, DONE }

private fun formatCompactDuration(ms: Long): String = when {
    ms < 1_000L -> "${ms}ms"
    ms < 60_000L -> String.format(Locale.US, "%.0fs", ms / 1000.0)
    else -> "${ms / 60_000L}m ${(ms % 60_000L) / 1000L}s"
}

private fun StructuredBlock.SubagentActivity.isWaiting(): Boolean =
    status == ExecutionState.WAITING_APPROVAL || status == ExecutionState.WAITING_INPUT

private fun StructuredBlock.SubagentActivity.displayRole(fallback: String): String =
    role.trim().ifBlank { agentType.trim() }.ifBlank { fallback }

/**
 * Shared borderless execution status body reused by both the Top-Workspace floating card
 * and the Bottom-Workspace right capsule popover.
 */
@Composable
internal fun UnifiedExecutionStatusBody(
    convId: String,
    latestPlan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity>,
    onOpenChild: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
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

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (hasBoth) {
            val planLabel = buildString {
                append(stringResource(R.string.agclio_plan_tab))
                val total = latestPlan!!.steps.size
                if (total > 0) append(" ${latestPlan.completedCount}/$total")
            }
            val agentLabel = if (hasWaiting) {
                "${stringResource(R.string.agclio_subagent_tab)} · ${stringResource(R.string.agclio_subagent_waiting)}"
            } else {
                "${stringResource(R.string.agclio_subagent_tab)} ${subagents.size}"
            }
            val options = remember(planLabel, agentLabel) {
                listOf(
                    DsSegmentOption(UnifiedStatusTab.PLAN, planLabel),
                    DsSegmentOption(UnifiedStatusTab.AGENTS, agentLabel),
                )
            }
            DsAdaptiveSlidingSelector(
                options = options,
                selected = selectedTab,
                onSelect = { selectedTab = it },
                modifier = Modifier.fillMaxWidth(),
                style = DsSlidingSelectorStyle.HighContrast,
                size = DsSlidingSelectorSize.Compact
            )
            DsSegmentedContent(
                selected = selectedTab,
                indexOf = { if (it == UnifiedStatusTab.PLAN) 0 else 1 },
                modifier = Modifier.fillMaxWidth(),
                label = "unified_execution_status_tab"
            ) { tab ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 168.dp)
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
                            onOpenChild = onOpenChild
                        )
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 168.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                if (latestPlan != null) {
                    PlanProgressCard(
                        block = latestPlan,
                        initiallyExpanded = true,
                        showStatusCounts = false,
                        embedded = true
                    )
                } else {
                    CompactSubagentStatusList(
                        subagents = subagents,
                        onOpenChild = onOpenChild
                    )
                }
            }
        }
    }
}

/**
 * Clean, flat, hairline-separated subagent list with zero nested cards or noisy technical tags.
 */
@Composable
private fun CompactSubagentStatusList(
    subagents: List<StructuredBlock.SubagentActivity>,
    onOpenChild: ((String) -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val fallbackRole = stringResource(R.string.agclio_subagent_sheet_title)
    val waitingLabel = stringResource(R.string.agclio_subagent_waiting)
    val doneLabel = stringResource(R.string.agclio_subagent_done)

    Column(modifier = Modifier.fillMaxWidth()) {
        subagents.forEachIndexed { index, block ->
            if (index > 0) {
                DsHairlineDivider()
            }
            val isWaiting = block.isWaiting()
            val isRunning = block.status.isActive && !isWaiting
            val isFailed = block.status == ExecutionState.FAILED ||
                block.status == ExecutionState.REJECTED ||
                block.status == ExecutionState.TERMINATED ||
                block.status == ExecutionState.CANCELED
            val dotColor = when {
                isWaiting -> AppColors.warning
                isRunning -> scheme.primary
                isFailed -> AppColors.danger
                else -> AppColors.success
            }
            val roleText = block.displayRole(fallbackRole)
            val actionLine = block.resultSummary.ifBlank { block.taskPrompt }.trim()
            val metaText = when {
                isWaiting -> waitingLabel
                block.durationMs != null && block.durationMs!! > 0L -> formatCompactDuration(block.durationMs!!)
                isRunning -> "…"
                else -> doneLabel
            }
            val metaColor = when {
                isWaiting -> AppColors.warning
                isRunning -> scheme.primary
                isFailed -> AppColors.danger
                else -> scheme.onSurfaceVariant
            }
            val childId = block.childConversationId?.takeIf { it.isNotBlank() }
            val clickableModifier = if (childId != null && onOpenChild != null) {
                Modifier.clickable { onOpenChild(childId) }
            } else {
                Modifier
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(clickableModifier)
                    .padding(horizontal = 4.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    Text(
                        text = roleText,
                        fontSize = 12.5.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (actionLine.isNotBlank()) {
                        Text(
                            text = actionLine,
                            fontSize = 11.5.sp,
                            lineHeight = 15.sp,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Text(
                    text = metaText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = metaColor,
                    maxLines = 1
                )
                if (childId != null && onOpenChild != null) {
                    Icon(
                        imageVector = DsRoundedIcons.Right,
                        contentDescription = null,
                        tint = scheme.onSurfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
        }
    }
}

/**
 * Top-Workspace mode: detached floating liquid-glass execution status card anchored directly
 * above the composer. Expands UPWARD from the grounded ~40dp summary bar so the trigger bar
 * stays anchored right above the input field.
 */
@Composable
internal fun ChatComposerAttachedStatusCard(
    convId: String,
    latestPlan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity>,
    onOpenChild: ((String) -> Unit)? = null,
) {
    val hasContent = latestPlan != null || subagents.isNotEmpty()
    val reducedMotion = AgclioDesign.reducedMotion
    val waitingCount = subagents.count { it.isWaiting() }
    var expanded by remember(convId) { mutableStateOf(false) }
    LaunchedEffect(hasContent) {
        if (!hasContent) expanded = false
    }
    LaunchedEffect(waitingCount) {
        if (waitingCount > 0) expanded = true
    }

    DsExpandableContent(expanded = hasContent) {
        val scheme = MaterialTheme.colorScheme
        val isDark = isAppInDarkTheme()
        val runningStep = latestPlan?.steps?.firstOrNull { it.executionState == ExecutionState.RUNNING }
        val runningSubagents = subagents.filter { it.status.isActive && !it.isWaiting() }
        val waitingSubagent = subagents.firstOrNull { it.isWaiting() }
        val planTotal = latestPlan?.steps?.size ?: 0
        val planDone = latestPlan?.completedCount ?: 0
        val planActive = latestPlan != null && (
            runningStep != null || (latestPlan.status.isActive && (planTotal == 0 || planDone < planTotal))
        )
        val badgeState = when {
            waitingCount > 0 -> UnifiedStatusBadge.WAITING
            runningSubagents.isNotEmpty() || planActive -> UnifiedStatusBadge.RUNNING
            else -> UnifiedStatusBadge.DONE
        }
        val chevronRotation by animateFloatAsState(
            targetValue = if (expanded) 180f else 0f,
            animationSpec = AppMotion.Springs.snappy(reducedMotion),
            label = "floating_status_chevron"
        )

        val fallbackRole = stringResource(R.string.agclio_subagent_sheet_title)
        val waitingLabel = stringResource(R.string.agclio_subagent_waiting)
        val doneLabel = stringResource(R.string.agclio_subagent_done)
        val liveTitle = when {
            waitingSubagent != null -> "$waitingLabel · ${waitingSubagent.displayRole(fallbackRole)}"
            runningStep != null -> runningStep.text.trim()
            runningSubagents.isNotEmpty() -> {
                val lead = runningSubagents.first()
                val detail = lead.resultSummary.ifBlank { lead.taskPrompt }.trim()
                if (detail.isNotBlank()) "${lead.displayRole(fallbackRole)} · $detail"
                else lead.displayRole(fallbackRole)
            }
            latestPlan != null -> displayExecutionPlanTitle(latestPlan.title)
            else -> "${stringResource(R.string.agclio_subagent_tab)} · $doneLabel"
        }

        val metaText = buildList {
            if (latestPlan != null && planTotal > 0) add("$planDone/$planTotal")
            when {
                waitingCount > 0 -> add(stringResource(R.string.agclio_status_waiting_count, waitingCount))
                runningSubagents.isNotEmpty() -> add("+${runningSubagents.size}")
                subagents.isNotEmpty() && latestPlan == null -> add("${subagents.size}")
            }
        }.joinToString(" · ")

        val cardShape = RoundedCornerShape(18.dp)
        val baseSurface = dsElevatedFloatingSurfaceColor()
        val isGlass = dsMaterialHasBackdrop()
        val cardColor = if (isGlass) {
            Color.Transparent
        } else {
            val minAlpha = if (isDark) 0.93f else 0.96f
            val tinted = dsMaterialCardColor(baseSurface)
            tinted.copy(alpha = tinted.alpha.coerceAtLeast(minAlpha))
        }
        val borderColor = if (badgeState == UnifiedStatusBadge.WAITING) {
            AppColors.warning.copy(alpha = 0.44f)
        } else {
            scheme.outlineVariant.copy(alpha = if (isDark) 0.28f else 0.36f)
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (isGlass) Modifier.dsMaterialBackdrop(cardShape, baseSurface, pressedScale = 1f, observePress = false) else Modifier),
            shape = cardShape,
            color = cardColor,
            contentColor = scheme.onSurface,
            shadowElevation = if (isDark || isGlass) 0.dp else 3.dp,
            border = BorderStroke(0.5.dp, borderColor),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // 1. Expandable body sits ABOVE the trigger bar so expansion grows naturally UPWARD.
                DsExpandableContent(expanded = expanded) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        UnifiedExecutionStatusBody(
                            convId = convId,
                            latestPlan = latestPlan,
                            subagents = subagents,
                            onOpenChild = onOpenChild,
                            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 8.dp)
                        )
                        DsHairlineDivider()
                    }
                }

                // 2. Grounded compact ~40dp trigger/summary bar anchored right above the composer.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .clickable { expanded = !expanded }
                        .padding(horizontal = 13.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AnimatedContent(
                        targetState = badgeState,
                        transitionSpec = {
                            (fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                                scaleIn(initialScale = 0.78f, animationSpec = AppMotion.Springs.snappy(reducedMotion))) togetherWith
                                (fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reducedMotion)) +
                                    scaleOut(targetScale = 0.78f, animationSpec = AppMotion.Springs.snappy(reducedMotion)))
                        },
                        contentAlignment = Alignment.Center,
                        label = "floating_status_badge"
                    ) { badge ->
                        when (badge) {
                            UnifiedStatusBadge.WAITING -> Box(
                                Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(AppColors.warning)
                            )
                            UnifiedStatusBadge.RUNNING -> DsActivityIndicator(
                                color = scheme.primary,
                                diameter = 13.dp,
                                delayMillis = 0
                            )
                            UnifiedStatusBadge.DONE -> Icon(
                                imageVector = DsRoundedIcons.Check,
                                contentDescription = null,
                                tint = AppColors.success,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }

                    Text(
                        text = liveTitle,
                        fontSize = 12.5.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (badgeState == UnifiedStatusBadge.WAITING) AppColors.warning else scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    if (metaText.isNotBlank()) {
                        Text(
                            text = metaText,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (badgeState == UnifiedStatusBadge.WAITING) AppColors.warning else scheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }

                    Icon(
                        imageVector = DsRoundedIcons.Up,
                        contentDescription = stringResource(
                            if (expanded) R.string.agclio_status_collapse else R.string.agclio_status_expand
                        ),
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(14.dp)
                            .graphicsLayer { rotationZ = chevronRotation }
                    )
                }

                // 3. Subtle hairline progress bar on bottom edge when collapsed & plan is active.
                if (!expanded && latestPlan != null && planTotal > 0 && badgeState != UnifiedStatusBadge.DONE) {
                    val fraction = (planDone.toFloat() / planTotal.toFloat()).coerceIn(0f, 1f)
                    val progressColor = if (badgeState == UnifiedStatusBadge.WAITING) AppColors.warning else scheme.primary
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.5.dp)
                            .background(scheme.onSurface.copy(alpha = 0.06f))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(fraction)
                                .height(1.5.dp)
                                .background(progressColor)
                        )
                    }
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
    topControlBorder: BorderStroke,
    topControlShadow: Dp,
    showLocalRuntime: Boolean,
    workspaceRuntimeId: String?,
    activeLocalWorkspacePath: String?,
    panelWidth: Dp,
    panelHeight: Dp,
    onOpenTerminal: () -> Unit,
    onSelectWorktree: ((path: String, name: String) -> Unit)? = null,
    workspacePicker: @Composable (onDismiss: () -> Unit) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var expanded by remember { mutableStateOf(false) }
    val showGitTab = showLocalRuntime && !activeLocalWorkspacePath.isNullOrBlank()
    var activeTab by remember(showLocalRuntime, showGitTab) { mutableStateOf(WorkspacePopoverTab.PROJECTS) }
    val reducedMotion = AgclioDesign.reducedMotion
    val gitPreview = if (showGitTab) {
        rememberWorkspaceGitPreview(
            workspacePath = activeLocalWorkspacePath.orEmpty(),
            expanded = expanded,
            delayMs = AppMotion.Durations.resolve(240, reducedMotion).toLong(),
            isGitTabSelected = { activeTab == WorkspacePopoverTab.GIT },
        )
    } else null

    Box {
        DsCircleIconButton(
            icon = DsRoundedIcons.Folder,
            contentDescription = stringResource(R.string.agclio_workspace_button_desc),
            onClick = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                expanded = !expanded
            },
            modifier = Modifier
                .dsCollapseRebound(expanded = expanded),
            containerColor = topControlBase,
            border = topControlBorder,
            shadowElevation = topControlShadow,
            separatedSurface = true,
            contentColor = MaterialTheme.colorScheme.onSurface
        )
        AnimatedVisibility(
            visible = showLocalRuntime,
            enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                scaleIn(initialScale = 0.6f, animationSpec = AppMotion.Springs.snappy(reducedMotion)),
            exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reducedMotion)) +
                scaleOut(targetScale = 0.6f, animationSpec = AppMotion.Springs.snappy(reducedMotion)),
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
            maxMenuWidth = panelWidth,
            scrollContent = false
        ) {
            Box(Modifier.fillMaxWidth().heightIn(max = panelHeight)) {
                if (showLocalRuntime) {
                    val projectsLabel = stringResource(R.string.agy_cloud_ui_projects)
                    val runtimeLabel = stringResource(R.string.workspace_tab_runtime)
                    val tabs = remember(showGitTab, projectsLabel, runtimeLabel) {
                        buildList {
                            add(DsSegmentOption(WorkspacePopoverTab.PROJECTS, projectsLabel))
                            if (showGitTab) {
                                add(DsSegmentOption(WorkspacePopoverTab.GIT, "Git"))
                            }
                            add(DsSegmentOption(WorkspacePopoverTab.RUNTIME, runtimeLabel))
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
                                                ChatGitWorkbenchState.openWorktrees = openWorktrees
                                                ChatGitWorkbenchState.activePath = gitPath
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
