package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

private fun formatBlockDuration(ms: Long): String = when {
    ms < 1000L -> "${ms}ms"
    ms < 60_000L -> String.format(Locale.US, "%.1fs", ms / 1000.0)
    else -> "${ms / 60_000L}m ${(ms % 60_000L) / 1000L}s"
}

@Composable
private fun ExecutionStateGlyph(state: ExecutionState, animate: Boolean = true) {
    if (state == ExecutionState.RUNNING) {
        AgentWorkingGlyph(active = animate)
    } else {
        val icon = executionStateIcon(state) ?: DsRoundedIcons.Clock
        Icon(icon, contentDescription = executionStateLabel(state),
            tint = chatContentColors().executionResultColor(state, chatContentColors().activity, agentThinkingForeground()),
            modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon))
    }
}

/** Translate the app's generic title; leave titles supplied by providers unchanged. */
@Composable
fun displayExecutionPlanTitle(title: String): String =
    title.takeUnless { it.isBlank() || it == "任务计划" }
        ?: stringResource(R.string.agclio_execution_plan_title)

/** Task plan: a compact disclosure with real progress; full checklist only on expansion. */
@Composable
fun PlanProgressCard(
    block: StructuredBlock.PlanProgress,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
    animateProgress: Boolean = true,
    showStatusCounts: Boolean = false,
    embedded: Boolean = false
) {
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    var expanded by remember(block.id, detailed, initiallyExpanded) { mutableStateOf(detailed || initiallyExpanded) }
    val total = block.steps.size
    val done = block.completedCount
    val active = animateProgress && block.status !in setOf(
        ExecutionState.FAILED, ExecutionState.REJECTED, ExecutionState.TERMINATED, ExecutionState.CANCELED
    ) && block.steps.any { it.executionState == ExecutionState.RUNNING }
    val attention = block.steps.firstOrNull {
        it.executionState in setOf(ExecutionState.FAILED, ExecutionState.REJECTED,
            ExecutionState.WAITING_APPROVAL, ExecutionState.WAITING_INPUT)
    }?.executionState
    val summary = listOfNotNull(
        if (total > 0) "$done/$total" else null,
        attention?.let { executionStateLabel(it) }
    ).joinToString(" · ").ifBlank { null }
    val title = displayExecutionPlanTitle(shortDiagnosticTitle(block.title).orEmpty())
    val scheme = MaterialTheme.colorScheme

    if (embedded) {
        // Flat, borderless vertical-timeline checklist directly inside DsFloatingPopover (no nested card).
        Column(
            modifier = modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.xs, vertical = AgclioDesign.spacing.xxs),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (summary != null) {
                    Text(
                        text = summary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = attention?.let { executionStateColor(it) } ?: scheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
            PlanTimelineBody(
                block = block,
                active = active,
                showStatusCounts = showStatusCounts
            )
        }
        return
    }

    AgentExecutionGroup(
        title = title,
        expanded = expanded, onToggle = { expanded = !expanded },
        modifier = modifier, summary = summary, compact = true, active = active,
        headerContentColor = attention?.let { executionStateColor(it) } ?: agentThinkingForeground(active),
        leading = {
            if (active) AgentWorkingGlyph()
            else Icon(DsRoundedIcons.List, null, tint = agentThinkingForeground(), modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon))
        }
    ) {
        PlanTimelineBody(
            block = block,
            active = active,
            showStatusCounts = showStatusCounts
        )
    }
}

/** Sequential vertical-rail checklist without horizontal dividers between steps. */
@Composable
private fun PlanTimelineBody(
    block: StructuredBlock.PlanProgress,
    active: Boolean,
    showStatusCounts: Boolean
) {
    val total = block.steps.size
    val done = block.completedCount
    val scheme = MaterialTheme.colorScheme
    val contentColors = chatContentColors()

    if (block.title.isNotBlank() && shortDiagnosticTitle(block.title) == null) {
        Text(
            text = block.title,
            style = AgclioDesign.typography.rowSubtitle,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xs)
        )
    }
    if (total > 0) {
        DsProgress(
            progress = (done.toFloat() / total).coerceIn(0f, 1f),
            color = contentColors.success,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xs)
        )
        if (showStatusCounts) {
            val counts = block.steps.groupingBy { it.executionState }.eachCount()
            val statusText = listOf(ExecutionState.SUCCESS, ExecutionState.RUNNING, ExecutionState.QUEUED,
                ExecutionState.WAITING_APPROVAL, ExecutionState.WAITING_INPUT, ExecutionState.FAILED,
                ExecutionState.REJECTED, ExecutionState.TERMINATED, ExecutionState.CANCELED, ExecutionState.UNKNOWN)
                .mapNotNull { state -> counts[state]?.takeIf { it > 0 }?.let { count ->
                    val label = when (state) {
                        ExecutionState.QUEUED -> stringResource(R.string.agclio_execution_plan_pending)
                        ExecutionState.RUNNING -> stringResource(R.string.agclio_execution_plan_in_progress)
                        else -> executionStateLabel(state)
                    }
                    stringResource(R.string.agclio_execution_plan_status_count, count, label)
                } }.joinToString(" · ")
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xs)
            )
        }
        Column(modifier = Modifier.fillMaxWidth()) {
            block.steps.forEachIndexed { idx, step ->
                val isLast = idx == block.steps.lastIndex
                val isDone = step.executionState == ExecutionState.SUCCESS
                val isRunning = step.executionState == ExecutionState.RUNNING
                val isFailed = step.executionState == ExecutionState.FAILED
                val railColor = when {
                    isDone -> contentColors.success.copy(alpha = 0.45f)
                    isRunning -> contentColors.activity.copy(alpha = 0.55f)
                    isFailed -> contentColors.error.copy(alpha = 0.45f)
                    else -> scheme.outlineVariant.copy(alpha = 0.55f)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min)
                        .padding(horizontal = AgclioDesign.spacing.xs),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Column(
                        modifier = Modifier.width(18.dp).fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier.padding(top = 6.dp).size(18.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            when {
                                isRunning -> Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(contentColors.activity.copy(alpha = 0.16f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(contentColors.activity)
                                    )
                                }
                                isDone -> Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(contentColors.success.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = DsRoundedIcons.Check,
                                        contentDescription = null,
                                        tint = contentColors.success,
                                        modifier = Modifier.size(11.dp)
                                    )
                                }
                                isFailed -> Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(contentColors.error.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(contentColors.error)
                                    )
                                }
                                else -> Box(
                                    modifier = Modifier
                                        .size(14.dp)
                                        .border(1.5.dp, scheme.outlineVariant, CircleShape)
                                )
                            }
                        }
                        if (!isLast) {
                            Box(
                                modifier = Modifier
                                    .width(2.dp)
                                    .weight(1f)
                                    .padding(vertical = 2.dp)
                                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                    .background(railColor)
                            )
                        }
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(bottom = if (isLast) 2.dp else 6.dp)
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .background(if (isRunning) scheme.surfaceVariant.copy(alpha = 0.55f) else Color.Transparent)
                            .padding(
                                horizontal = if (isRunning) AgclioDesign.spacing.sm else 2.dp,
                                vertical = if (isRunning) 6.dp else 5.dp
                            ),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = step.text,
                            style = AgclioDesign.typography.rowSubtitle,
                            textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                            color = when {
                                isDone -> scheme.onSurfaceVariant
                                isRunning -> scheme.onSurface
                                isFailed -> contentColors.error
                                else -> scheme.onSurface
                            },
                            fontWeight = if (isRunning) FontWeight.Medium else FontWeight.Normal
                        )
                        if (isRunning) {
                            Text(
                                text = stringResource(R.string.agclio_execution_plan_in_progress),
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColors.activity
                            )
                        }
                    }
                }
            }
        }
    }
    if (block.markdownSummary.isNotBlank()) {
        SelectionContainer {
            Text(
                text = block.markdownSummary,
                style = AgclioDesign.typography.rowSubtitle,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xs)
            )
        }
    }
}

/** Compact status row shared by the plan popup's root and native child activities. */
@Composable
fun PlanAgentStatusRow(
    title: String,
    detail: String,
    status: ExecutionState,
    statusLabel: String = executionStateLabel(status),
    mainAgent: Boolean = false
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        Box(Modifier.size(32.dp).clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Icon(if (mainAgent) DsRoundedIcons.Agent else DsRoundedIcons.Branch,
                contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = AgclioDesign.typography.rowSubtitle, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(detail.trim().ifBlank { statusLabel }, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End) {
            ExecutionStateGlyph(status)
            if (detail.isNotBlank()) Text(statusLabel, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 90.dp))
        }
    }
}

/** Delegated activity: one header, with original prompt, result and child action in its disclosure. */
@Composable
fun SubagentActivityCard(
    block: StructuredBlock.SubagentActivity,
    onOpenChild: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val title = shortDiagnosticTitle(block.role) ?: shortDiagnosticTitle(block.agentType) ?: "子智能体任务"
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    var expanded by remember(block.id, detailed) { mutableStateOf(detailed) }
    val active = block.status == ExecutionState.RUNNING
    val scheme = MaterialTheme.colorScheme
    val contentColors = chatContentColors()
    val statusColor = when (block.status) {
        ExecutionState.RUNNING -> contentColors.activity
        ExecutionState.SUCCESS -> contentColors.success
        ExecutionState.FAILED -> contentColors.error
        else -> scheme.onSurfaceVariant
    }
    val statusBadge = listOfNotNull(
        executionStateLabel(block.status),
        block.durationMs?.takeIf { it > 0 }?.let(::formatBlockDuration)
    ).joinToString(" · ")
    val previewLine = block.resultSummary.ifBlank { block.taskPrompt }.trim()
    val childId = block.childConversationId?.takeIf { it.isNotBlank() }
    val chevronRotation by AppMotion.disclosureRotation(expanded)

    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = AgclioDesign.spacing.md, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (previewLine.isNotBlank()) {
                    Text(
                        text = previewLine,
                        fontSize = 11.5.sp,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Text(
                text = statusBadge,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = statusColor,
                maxLines = 1
            )
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(AgclioDesign.iconSizes.sm).rotate(chevronRotation)
            )
        }
        DsExpandableContent(expanded = expanded) {
            DsHairlineDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                block.agentType.takeIf { it.isNotBlank() && it != title }?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                }
                if (block.taskPrompt.isNotBlank()) SelectionContainer {
                    Text(block.taskPrompt, style = AgclioDesign.typography.rowSubtitle, color = scheme.onSurfaceVariant)
                }
                if (block.resultSummary.isNotBlank()) SelectionContainer {
                    Text(block.resultSummary, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
                }
                if (childId != null && onOpenChild != null) {
                    DsButton(
                        text = "查看子对话",
                        onClick = { onOpenChild(childId) },
                        kind = DsButtonKind.TEXT,
                        leadingIcon = DsRoundedIcons.External
                    )
                }
            }
        }
    }
}
