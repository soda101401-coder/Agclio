package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsBlockScanIndicator
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

private val GENERIC_SUBAGENT_LABELS = setOf(
    "conversation", "subagent", "subagents", "subtask", "subtasks", "agent",
    "子智能体", "子智能体任务", "子任务", "子 agent", "子agent"
)

private fun String.meaningfulSubagentLabel(): String? =
    trim().takeUnless { it.isBlank() || it.lowercase(Locale.ROOT) in GENERIC_SUBAGENT_LABELS }

private fun formatMeaningfulDuration(ms: Long): String? = when {
    ms < 1000L -> null
    ms < 60_000L -> String.format(Locale.US, "%.1fs", ms / 1000.0)
    else -> "${ms / 60_000L}m ${(ms % 60_000L) / 1000L}s"
}

/** Translate the app's generic title; leave titles supplied by providers unchanged. */
@Composable
fun displayExecutionPlanTitle(title: String): String =
    title.takeUnless { it.isBlank() || it == "任务计划" || it == "任务清单" }
        ?: stringResource(R.string.agclio_execution_plan_title)

/** Task plan: a compact borderless disclosure with real progress; full checklist only on expansion. */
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

    if (embedded) {
        EmbeddedPlanChecklist(
            block = block,
            active = active,
            modifier = modifier
        )
        return
    }

    AgentExecutionGroup(
        title = title,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        modifier = modifier,
        summary = summary,
        compact = true,
        inlineRow = true,
        active = active,
        headerContentColor = attention?.let { executionStateColor(it) } ?: agentThinkingForeground(active),
        leading = {
            Icon(
                DsRoundedIcons.List,
                null,
                tint = agentThinkingForeground(active),
                modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
            )
        }
    ) {
        PlanTimelineBody(
            block = block,
            active = active,
            showStatusCounts = showStatusCounts
        )
    }
}

/** Action-first single-line checklist shared by the execution trace and floating status card. */
@Composable
private fun EmbeddedPlanChecklist(
    block: StructuredBlock.PlanProgress,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val contentColors = chatContentColors()
    val activeRowBg = scheme.onSurface.copy(alpha = if (isDark) 0.065f else 0.045f)
    val rowShape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        block.steps.forEach { step ->
            val state = step.executionState
            val stateLabel = executionStateLabel(state)
            val isDone = state == ExecutionState.SUCCESS
            val isRunning = state == ExecutionState.RUNNING
            val isWaiting = state == ExecutionState.WAITING_APPROVAL || state == ExecutionState.WAITING_INPUT
            val isFailed = state == ExecutionState.FAILED ||
                state == ExecutionState.REJECTED ||
                state == ExecutionState.TERMINATED ||
                state == ExecutionState.CANCELED
            val textColor = when {
                isWaiting -> contentColors.warning
                isFailed -> contentColors.error
                isRunning -> scheme.onSurface
                else -> scheme.onSurfaceVariant
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(rowShape)
                    .then(if (isRunning || isWaiting) Modifier.background(activeRowBg) else Modifier)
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
                        isRunning -> DsBlockScanIndicator(
                            modifier = Modifier.clearAndSetSemantics { },
                            color = contentColors.activity,
                            blockCount = 3,
                            blockWidth = 3.dp,
                            blockHeight = 7.dp,
                            blockSpacing = 1.5.dp,
                            lift = 1.5.dp,
                            cornerRadius = 1.dp,
                            delayMillis = 0
                        )
                        isDone -> Icon(
                            imageVector = DsRoundedIcons.Check,
                            contentDescription = null,
                            tint = contentColors.success,
                            modifier = Modifier.size(13.dp)
                        )
                        isWaiting -> Icon(
                            imageVector = DsRoundedIcons.Warning,
                            contentDescription = null,
                            tint = contentColors.warning,
                            modifier = Modifier.size(13.dp)
                        )
                        isFailed -> Icon(
                            imageVector = DsRoundedIcons.ExecutionFailed,
                            contentDescription = null,
                            tint = contentColors.error,
                            modifier = Modifier.size(13.dp)
                        )
                        else -> Box(
                            modifier = Modifier
                                .size(11.dp)
                                .border(
                                    width = 1.4.dp,
                                    color = scheme.outlineVariant.copy(alpha = 0.85f),
                                    shape = CircleShape
                                )
                        )
                    }
                }
                Text(
                    text = step.text.trim(),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = if (isRunning || isWaiting || isFailed) FontWeight.Medium else FontWeight.Normal,
                    color = textColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .agentLabelShimmer(active = isRunning && active, color = textColor)
                )
            }
        }
    }
}

/** Quiet borderless checklist body aligned with EmbeddedPlanChecklist. */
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
        val fraction = (done.toFloat() / total).coerceIn(0f, 1f)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.xs, vertical = 2.dp)
                .height(2.dp)
                .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                .background(scheme.onSurface.copy(alpha = 0.08f))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .height(2.dp)
                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                    .background(if (done >= total) contentColors.success else contentColors.activity)
            )
        }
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
        EmbeddedPlanChecklist(
            block = block,
            active = active,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xs)
        )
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

/**
 * Quiet borderless inline row for delegated subtasks inside the execution trace,
 * aligned with ThinkingAccordion, AgentToolCallCard, and BackgroundTaskStatusCard.
 */
@Composable
fun SubagentActivityCard(
    block: StructuredBlock.SubagentActivity,
    onOpenChild: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val fallbackTitle = stringResource(R.string.agclio_subagent_sheet_title)
    val title = shortDiagnosticTitle(block.role)?.meaningfulSubagentLabel()
        ?: shortDiagnosticTitle(block.agentType)?.meaningfulSubagentLabel()
        ?: shortDiagnosticTitle(block.taskPrompt)?.meaningfulSubagentLabel()
        ?: shortDiagnosticTitle(block.resultSummary)?.meaningfulSubagentLabel()
        ?: fallbackTitle
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    var expanded by remember(block.id, detailed) { mutableStateOf(detailed) }
    val isRunning = block.status == ExecutionState.RUNNING || block.status == ExecutionState.QUEUED
    val isWaiting = block.status == ExecutionState.WAITING_APPROVAL || block.status == ExecutionState.WAITING_INPUT
    val isFailed = block.status == ExecutionState.FAILED ||
        block.status == ExecutionState.REJECTED ||
        block.status == ExecutionState.TERMINATED ||
        block.status == ExecutionState.CANCELED
    val isDone = block.status == ExecutionState.SUCCESS
    val scheme = MaterialTheme.colorScheme
    val contentColors = chatContentColors()
    val statusColor = when {
        isRunning -> contentColors.collaboration
        isWaiting -> contentColors.warning
        isFailed -> contentColors.error
        isDone -> contentColors.success
        else -> scheme.onSurfaceVariant
    }
    val statusBadge = listOfNotNull(
        executionStateLabel(block.status),
        block.durationMs?.let(::formatMeaningfulDuration)
    ).joinToString(" · ")
    val promptText = block.taskPrompt.meaningfulSubagentLabel().orEmpty()
    val summaryText = block.resultSummary.meaningfulSubagentLabel().orEmpty()
    val childId = block.childConversationId?.takeIf { it.isNotBlank() }
    val hasExpandableDetail = promptText.isNotBlank() || summaryText.isNotBlank() || (childId != null && onOpenChild != null)
    val chevronRotation = AppMotion.disclosureRotation(expanded)
    val railColor = scheme.onSurface.copy(alpha = 0.12f)

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                .then(if (hasExpandableDetail) Modifier.clickable { expanded = !expanded } else Modifier)
                .heightIn(min = AgclioDesign.sizes.agentExecutionCompactRow)
                .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xxs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Box(
                modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon),
                contentAlignment = Alignment.Center
            ) {
                when {
                    isRunning -> DsBlockScanIndicator(
                        color = contentColors.collaboration,
                        blockCount = 3,
                        blockWidth = 3.dp,
                        blockHeight = 7.dp,
                        blockSpacing = 1.5.dp,
                        lift = 1.5.dp,
                        cornerRadius = 1.dp,
                        delayMillis = 0
                    )
                    isDone -> Icon(
                        imageVector = DsRoundedIcons.Check,
                        contentDescription = null,
                        tint = contentColors.success,
                        modifier = Modifier.size(13.dp)
                    )
                    isWaiting -> Icon(
                        imageVector = DsRoundedIcons.Warning,
                        contentDescription = null,
                        tint = contentColors.warning,
                        modifier = Modifier.size(13.dp)
                    )
                    isFailed -> Icon(
                        imageVector = DsRoundedIcons.ExecutionFailed,
                        contentDescription = null,
                        tint = contentColors.error,
                        modifier = Modifier.size(13.dp)
                    )
                    else -> Icon(
                        imageVector = DsRoundedIcons.Agent,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
            Text(
                text = title,
                style = AgclioDesign.typography.rowSubtitle.copy(
                    fontWeight = if (isRunning || isWaiting || isFailed) FontWeight.Medium else FontWeight.Normal
                ),
                color = if (isRunning || isWaiting || isFailed) scheme.onSurface else scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .agentLabelShimmer(active = isRunning, color = scheme.onSurface)
            )
            if (statusBadge.isNotBlank()) {
                Text(
                    text = statusBadge,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = if (isDone) contentColors.success else statusColor,
                    maxLines = 1
                )
            }
            if (hasExpandableDetail) {
                Icon(
                    imageVector = DsRoundedIcons.Right,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                    modifier = Modifier
                        .size(AgclioDesign.iconSizes.xs)
                        .graphicsLayer { rotationZ = chevronRotation.value }
                )
            }
        }
        if (hasExpandableDetail) {
            DsExpandableContent(expanded = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            val railX = 16.dp.toPx()
                            val vInset = 4.dp.toPx()
                            if (size.height > vInset * 2f) {
                                drawLine(
                                    color = railColor,
                                    start = Offset(railX, vInset),
                                    end = Offset(railX, size.height - vInset),
                                    strokeWidth = 1.25.dp.toPx(),
                                    cap = StrokeCap.Round
                                )
                            }
                        }
                        .padding(start = 26.dp, end = AgclioDesign.spacing.sm, top = 2.dp, bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    val detailText = summaryText.ifBlank { promptText }
                    if (detailText.isNotBlank() && detailText != title) {
                        SelectionContainer {
                            Text(
                                text = detailText,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }
                    if (childId != null && onOpenChild != null) {
                        DsButton(
                            text = stringResource(R.string.agclio_subagent_open_child),
                            onClick = { onOpenChild(childId) },
                            kind = DsButtonKind.TEXT,
                            leadingIcon = DsRoundedIcons.External
                        )
                    }
                }
            }
        }
    }
}
