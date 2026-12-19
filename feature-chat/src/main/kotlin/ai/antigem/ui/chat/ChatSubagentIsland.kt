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
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.dsCollapseRebound
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.PlanProgressCard
import ai.antigem.ui.components.executionStateLabel
import ai.antigem.ui.components.agentLabelShimmer
import ai.antigem.ui.components.displayExecutionPlanTitle
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsFloatingControlBorder
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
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
private enum class UnifiedStatusBadge { WAITING, RUNNING, DONE }

private fun StructuredBlock.SubagentActivity.isWaiting(): Boolean =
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
                    onOpenChild = onOpenChild
                )
            }
        } else {
            UnifiedStatusScrollBody(
                tab = if (latestPlan != null) UnifiedStatusTab.PLAN else UnifiedStatusTab.AGENTS,
                latestPlan = latestPlan,
                subagents = subagents,
                onOpenChild = onOpenChild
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
                onOpenChild = onOpenChild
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
    val countColor = when {
        warning -> AppColors.warning
        selected -> scheme.onSurfaceVariant
        else -> scheme.onSurfaceVariant.copy(alpha = 0.72f)
    }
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
            val isRunning = block.status.isActive && !isWaiting
            val isFailed = block.isFailed()
            val roleText = block.displayRole(fallbackRole)
            val actionText = block.displayAction(fallbackRole)
            val stateLabel = executionStateLabel(block.status)
            val primaryColor = when {
                isWaiting -> AppColors.warning
                isFailed -> AppColors.danger
                isRunning -> scheme.onSurface
                else -> scheme.onSurfaceVariant.copy(alpha = 0.72f)
            }
            val trailingTag = when {
                isWaiting -> waitingLabel
                roleText != actionText -> roleText
                else -> ""
            }
            val trailingColor = if (isWaiting) AppColors.warning else scheme.onSurfaceVariant.copy(alpha = 0.72f)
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
                    .semantics(mergeDescendants = true) { stateDescription = stateLabel }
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
                        isRunning -> DsActivityIndicator(
                            modifier = Modifier.clearAndSetSemantics { },
                            color = contentColors.collaboration,
                            diameter = 13.dp,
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
                        modifier = if (isWaiting) Modifier.semantics { hideFromAccessibility() } else Modifier,
                        fontSize = 11.5.sp,
                        fontWeight = if (isWaiting) FontWeight.Medium else FontWeight.Normal,
                        color = trailingColor,
                        maxLines = 1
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
 * Top-Workspace mode: pure-solid floating execution status capsule -> borderless floating sheet
 * anchored directly above the composer. Zero horizontal dividers or progress hairlines.
 */
@Composable
internal fun ChatComposerAttachedStatusCard(
    convId: String,
    latestPlan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity>,
    onOpenChild: ((String) -> Unit)? = null,
) {
    val hasPlan = latestPlan != null
    val hasSubagents = subagents.isNotEmpty()
    val hasContent = hasPlan || hasSubagents
    val hasBoth = hasPlan && hasSubagents
    val reducedMotion = AgclioDesign.reducedMotion
    val waitingCount = subagents.count { it.isWaiting() }
    var expanded by remember(convId) { mutableStateOf(false) }

    val defaultTab = remember(convId, hasPlan, hasSubagents, waitingCount) {
        when {
            waitingCount > 0 -> UnifiedStatusTab.AGENTS
            hasPlan -> UnifiedStatusTab.PLAN
            else -> UnifiedStatusTab.AGENTS
        }
    }
    var selectedTab by remember(convId, defaultTab) { mutableStateOf(defaultTab) }

    LaunchedEffect(hasContent) {
        if (!hasContent) expanded = false
    }
    LaunchedEffect(waitingCount) {
        if (waitingCount > 0) {
            expanded = true
            if (hasBoth) selectedTab = UnifiedStatusTab.AGENTS
        }
    }

    DsExpandableContent(expanded = hasContent) {
        val scheme = MaterialTheme.colorScheme
        val contentColors = chatContentColors()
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
        val activeTint = when {
            badgeState == UnifiedStatusBadge.WAITING -> AppColors.warning
            runningStep != null -> contentColors.activity
            runningSubagents.isNotEmpty() -> contentColors.collaboration
            else -> contentColors.activity
        }

        val fallbackRole = stringResource(R.string.agclio_subagent_sheet_title)
        val doneLabel = stringResource(R.string.agclio_subagent_done)
        val liveActionTitle = when {
            waitingSubagent != null -> waitingSubagent.displayAction(fallbackRole)
            runningStep != null -> runningStep.text.trim()
            runningSubagents.isNotEmpty() -> runningSubagents.first().displayAction(fallbackRole)
            latestPlan != null -> displayExecutionPlanTitle(latestPlan.title)
            else -> "${stringResource(R.string.agclio_subagent_tab)} · $doneLabel"
        }

        val collapsedMeta = buildList {
            if (latestPlan != null && planTotal > 0) add("$planDone/$planTotal")
            when {
                waitingCount > 0 -> add(stringResource(R.string.agclio_status_waiting_count, waitingCount))
                subagents.isNotEmpty() -> add("${subagents.size}")
            }
        }.joinToString(" · ")

        val singleExpandedLabel = when {
            hasPlan -> buildString {
                append(stringResource(R.string.agclio_plan_tab))
                if (planTotal > 0) append(" $planDone/$planTotal")
            }
            waitingCount > 0 -> "${stringResource(R.string.agclio_subagent_tab)} · ${stringResource(R.string.agclio_status_waiting_count, waitingCount)}"
            else -> "${stringResource(R.string.agclio_subagent_tab)} ${subagents.size}"
        }

        val cardColor = dsElevatedFloatingSurfaceColor().copy(alpha = 1f)
        val cardBorder = if (badgeState == UnifiedStatusBadge.WAITING) {
            BorderStroke(AgclioDesign.borders.hairline, AppColors.warning.copy(alpha = 0.44f))
        } else {
            dsFloatingControlBorder()
        }

        AnimatedContent(
            targetState = expanded,
            transitionSpec = {
                (fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                    scaleIn(initialScale = 0.96f, animationSpec = AppMotion.Springs.snappy(reducedMotion))) togetherWith
                    (fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reducedMotion)) +
                        scaleOut(targetScale = 0.96f, animationSpec = AppMotion.Springs.snappy(reducedMotion)))
            },
            contentAlignment = Alignment.BottomCenter,
            modifier = Modifier.fillMaxWidth(),
            label = "attached_status_pill_to_sheet"
        ) { isExpanded ->
            if (!isExpanded) {
                val pillShape = CircleShape
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        modifier = Modifier
                            .dsFloatingControlElevation(shape = pillShape, isDark = isDark),
                        shape = pillShape,
                        color = cardColor,
                        contentColor = scheme.onSurface,
                        shadowElevation = AgclioDesign.elevation.flat,
                        border = cardBorder,
                    ) {
                        Row(
                            modifier = Modifier
                                .heightIn(min = 34.dp)
                                .clickable { expanded = true }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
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
                                    UnifiedStatusBadge.WAITING -> Icon(
                                        imageVector = DsRoundedIcons.Warning,
                                        contentDescription = null,
                                        tint = AppColors.warning,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    UnifiedStatusBadge.RUNNING -> DsActivityIndicator(
                                        color = activeTint,
                                        diameter = 13.dp,
                                        delayMillis = 0
                                    )
                                    UnifiedStatusBadge.DONE -> Icon(
                                        imageVector = DsRoundedIcons.Check,
                                        contentDescription = null,
                                        tint = AppColors.success,
                                        modifier = Modifier.size(13.dp)
                                    )
                                }
                            }

                            val titleColor = if (badgeState == UnifiedStatusBadge.WAITING) AppColors.warning else scheme.onSurface
                            Text(
                                text = liveActionTitle,
                                fontSize = 12.5.sp,
                                lineHeight = 16.sp,
                                fontWeight = FontWeight.Medium,
                                color = titleColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .agentLabelShimmer(
                                        active = badgeState == UnifiedStatusBadge.RUNNING,
                                        color = titleColor
                                    )
                            )

                            if (collapsedMeta.isNotBlank()) {
                                Text(
                                    text = collapsedMeta,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (badgeState == UnifiedStatusBadge.WAITING) AppColors.warning else scheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }

                            Icon(
                                imageVector = DsRoundedIcons.Up,
                                contentDescription = stringResource(R.string.agclio_status_expand),
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }
                }
            } else {
                val sheetShape = RoundedCornerShape(AgclioDesign.radii.cardGroup)
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .dsFloatingControlElevation(shape = sheetShape, isDark = isDark),
                    shape = sheetShape,
                    color = cardColor,
                    contentColor = scheme.onSurface,
                    shadowElevation = AgclioDesign.elevation.flat,
                    border = cardBorder,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        // Top header bar: inline tab pills or quiet single title + collapse chevron (zero dividers).
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 28.dp)
                                .clickable { expanded = false }
                                .padding(horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (hasBoth) {
                                InlineStatusTabBar(
                                    selectedTab = selectedTab,
                                    onSelectTab = { selectedTab = it },
                                    planCountLabel = if (planTotal > 0) "$planDone/$planTotal" else "",
                                    subagentCount = subagents.size,
                                    hasWaiting = waitingCount > 0,
                                )
                                Spacer(modifier = Modifier.weight(1f))
                            } else {
                                Text(
                                    text = singleExpandedLabel,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (waitingCount > 0) AppColors.warning else scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Icon(
                                imageVector = DsRoundedIcons.Down,
                                contentDescription = stringResource(R.string.agclio_status_collapse),
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                        }

                        if (hasBoth) {
                            DsSegmentedContent(
                                selected = selectedTab,
                                indexOf = { if (it == UnifiedStatusTab.PLAN) 0 else 1 },
                                modifier = Modifier.fillMaxWidth(),
                                label = "attached_status_card_tab"
                            ) { tab ->
                                UnifiedStatusScrollBody(
                                    tab = tab,
                                    latestPlan = latestPlan,
                                    subagents = subagents,
                                    onOpenChild = onOpenChild
                                )
                            }
                        } else {
                            UnifiedStatusScrollBody(
                                tab = if (hasPlan) UnifiedStatusTab.PLAN else UnifiedStatusTab.AGENTS,
                                latestPlan = latestPlan,
                                subagents = subagents,
                                onOpenChild = onOpenChild
                            )
                        }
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
    onOpenGitWorkbench: (path: String, openWorktrees: Boolean) -> Unit,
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
