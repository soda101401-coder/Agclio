package ai.antigem.ui.components

import ai.antigem.theme.chatContentColors

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import ai.antigem.ui.designsystem.DsIconButton
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolSemanticCategory
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.dsMaterialCardColor
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.lerp
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCompactRow
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsProgress
import java.util.Locale

private fun formatBlockDuration(ms: Long): String = when {
    ms < 1000L -> "${ms}ms"
    ms < 60_000L -> String.format(Locale.US, "%.1fs", ms / 1000.0)
    else -> "${ms / 60_000L}m ${(ms % 60_000L) / 1000L}s"
}

private fun formatCategoryCounts(counts: List<OperationSummaryCount>): String = counts
    .filter { it.count > 0 }
    .joinToString(" · ") { op ->
        val prefix = when (op.category) {
            ToolSemanticCategory.READ_FILE -> "读"
            ToolSemanticCategory.SEARCH -> "搜"
            ToolSemanticCategory.EDIT_FILE -> "改"
            ToolSemanticCategory.RUN_COMMAND -> "命令"
            ToolSemanticCategory.TEST_BUILD -> "测试"
            ToolSemanticCategory.MCP -> "MCP"
            ToolSemanticCategory.WEB -> "联网"
            ToolSemanticCategory.SUBAGENT -> "子任务"
            ToolSemanticCategory.PLAN -> "计划"
            ToolSemanticCategory.INTERACTION -> "交互"
            ToolSemanticCategory.IMAGE -> "图像"
            ToolSemanticCategory.OTHER -> "工具"
        }
        "$prefix ${op.count}"
    }

@Composable
private fun executionStateColor(state: ExecutionState): Color =
    chatContentColors().executionActionColor(state, agentThinkingForeground(state == ExecutionState.RUNNING), agentThinkingForeground())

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

/**
 * Collapsible file diff summary card with `+added / -removed` badges and monospace diff preview.
 */
@Composable
fun FileDiffCard(
    block: StructuredBlock.FileDiff,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
    showDiffPreview: Boolean = true
) {
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    val defaultOpenAll = showDiffPreview && (detailed || initiallyExpanded)
    var expandedPaths by remember(block.id, defaultOpenAll) {
        mutableStateOf(
            if (defaultOpenAll) block.entries.mapIndexed { idx, e -> "${idx}_${e.path}" }.toSet()
            else emptySet()
        )
    }
    val links = LocalFileLinkHandler.current
    val totalAdded = block.entries.sumOf { it.addedLines ?: 0 }
    val totalRemoved = block.entries.sumOf { it.removedLines ?: 0 }
    val scheme = MaterialTheme.colorScheme
    val contentColors = chatContentColors()
    val dark = isAppInDarkTheme()
    val allKeys = remember(block.entries) { block.entries.mapIndexed { idx, e -> "${idx}_${e.path}" }.toSet() }
    val allExpanded = allKeys.isNotEmpty() && expandedPaths.containsAll(allKeys)
    val zebraTint = scheme.onSurface.copy(alpha = if (dark) 0.03f else 0.022f)

    // Unified A2UI-style full-bleed card without nested frames or capsule pills.
    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Text(
                text = "代码改动 · ${block.entries.size} 个文件",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (totalAdded > 0) {
                Text(
                    text = "+$totalAdded",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColors.success,
                    maxLines = 1
                )
            }
            if (totalRemoved > 0) {
                Text(
                    text = "-$totalRemoved",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColors.error,
                    maxLines = 1
                )
            }
            Spacer(Modifier.weight(1f))
            if (showDiffPreview && block.entries.any { it.diffPreview.isNotBlank() }) {
                Text(
                    text = if (allExpanded) "全部收起" else "全部展开",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                        .clickable {
                            expandedPaths = if (allExpanded) emptySet() else allKeys
                        }
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
        block.entries.forEachIndexed { idx, entry ->
            DsHairlineDivider()
            val rowKey = "${idx}_${entry.path}"
            val rowExpanded = showDiffPreview && rowKey in expandedPaths
            val fileName = entry.path.substringAfterLast('/').ifBlank { entry.path }
            val parentPath = entry.path.substringBeforeLast('/', "").takeIf { it.isNotBlank() }
            val dotColor = when {
                entry.changeType.equals("add", ignoreCase = true) -> contentColors.success
                entry.changeType.equals("delete", ignoreCase = true) -> contentColors.error
                else -> scheme.primary
            }
            val chevronRotation by AppMotion.disclosureRotation(rowExpanded)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (idx % 2 == 1) zebraTint else Color.Transparent)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (showDiffPreview && entry.diffPreview.isNotBlank()) {
                                expandedPaths = if (rowExpanded) expandedPaths - rowKey else expandedPaths + rowKey
                            } else if (entry.path.isNotBlank() && !entry.changeType.equals("delete", ignoreCase = true)) {
                                links.onOpenFile(entry.path)
                            }
                        }
                        .padding(horizontal = AgclioDesign.spacing.md, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = fileName,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (parentPath != null) {
                            Text(
                                text = parentPath,
                                fontSize = 11.sp,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    entry.addedLines?.takeIf { it > 0 }?.let {
                        Text(
                            text = "+$it",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColors.success
                        )
                    }
                    entry.removedLines?.takeIf { it > 0 }?.let {
                        Text(
                            text = "-$it",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColors.error
                        )
                    }
                    if (showDiffPreview && entry.diffPreview.isNotBlank()) {
                        Icon(
                            imageVector = DsRoundedIcons.Right,
                            contentDescription = null,
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(AgclioDesign.iconSizes.sm)
                                .rotate(chevronRotation)
                        )
                    }
                }
                DsExpandableContent(expanded = rowExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = AgclioDesign.spacing.md,
                                end = AgclioDesign.spacing.md,
                                bottom = AgclioDesign.spacing.sm
                            )
                    ) {
                        FileDiffEntrySection(
                            entry = entry,
                            eventId = block.id,
                            links = links
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DiffStatBadge(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(AgclioDesign.radii.xs),
        color = Color.Transparent
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            color = color,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
        )
    }
}

private val DIFF_HUNK = Regex("""^@@ -\d+(?:,(\d+))? \+(\d+)(?:,(\d+))? @@.*$""")

/** Only context and added lines exist in the new file. Removed lines remain in the diff. */
internal fun diffNewLineNumbers(lines: List<String>): List<Int?> {
    var next = 0
    var oldRemaining = 0
    var newRemaining = 0
    return lines.map { line ->
        val hunk = DIFF_HUNK.matchEntire(line)
        if (hunk != null) {
            oldRemaining = hunk.groupValues[1].toIntOrNull() ?: 1
            next = hunk.groupValues[2].toIntOrNull() ?: 0
            newRemaining = hunk.groupValues[3].toIntOrNull() ?: 1
            null
        } else when {
            line.startsWith(" ") && oldRemaining > 0 && newRemaining > 0 -> {
                oldRemaining--
                newRemaining--
                (next++).takeIf { it > 0 }
            }
            line.startsWith("+") && newRemaining > 0 -> {
                newRemaining--
                (next++).takeIf { it > 0 }
            }
            line.startsWith("-") && oldRemaining > 0 -> {
                oldRemaining--
                null
            }
            line.startsWith("\\") -> null
            else -> {
                oldRemaining = 0
                newRemaining = 0
                null
            }
        }
    }
}

@Composable
private fun FileDiffEntrySection(entry: FileDiffEntry, eventId: String, links: FileLinkHandler) {
    val canOpenDiff = entry.diffPreview.isNotBlank() && links.onOpenAgentDiff != null
    val canOpenFile = entry.path.isNotBlank() && !entry.changeType.equals("delete", ignoreCase = true)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = entry.path,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                color = if (canOpenDiff || canOpenFile) chatContentColors().linkMuted else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).then(
                    if (canOpenDiff) Modifier.clickable { links.onOpenAgentDiff?.invoke(eventId, entry) }
                    else if (canOpenFile) Modifier.clickable { links.onOpenFile(entry.path) }
                    else Modifier
                )
            )
            entry.addedLines?.takeIf { it > 0 }?.let { DiffStatBadge("+$it", chatContentColors().editing) }
            entry.removedLines?.takeIf { it > 0 }?.let { DiffStatBadge("-$it", chatContentColors().success) }
            if (entry.diffPreview.isNotBlank()) {
                MessageContentActionBar(text = entry.diffPreview, quoteText = "${entry.path}\n${entry.diffPreview}", fillWidth = false)
            }
        }
        if (entry.path.isNotBlank()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (entry.diffPreview.isNotBlank() && links.onOpenAgentDiff != null) {
                    DsButton(text = stringResource(R.string.agclio_execution_open_diff), onClick = { links.onOpenAgentDiff?.invoke(eventId, entry) }, kind = DsButtonKind.OUTLINE, size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT)
                }
                if (!entry.changeType.equals("delete", ignoreCase = true)) {
                    DsButton(text = stringResource(R.string.agclio_execution_open_file), onClick = { links.onOpenFile(entry.path) }, kind = DsButtonKind.TEXT, size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT)
                }
            }
        }
        if (entry.diffPreview.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(AgclioDesign.radii.sm),
                color = AppColors.editorBg,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(8.dp)
                ) {
                    val diffLines = remember(entry.diffPreview) { entry.diffPreview.lines().take(60) }
                    val lineNumbers = remember(diffLines) { diffNewLineNumbers(diffLines) }
                    diffLines.forEachIndexed { index, line ->
                        val sourceLine = lineNumbers[index]?.takeIf { canOpenFile }
                        val (bg, fg) = when {
                            line.startsWith("+") && !line.startsWith("+++") ->
                                AppColors.editorAddedBg to AppColors.editorAddedText
                            line.startsWith("-") && !line.startsWith("---") ->
                                AppColors.editorRemovedBg to AppColors.editorRemovedText
                            line.startsWith("@@") ->
                                AppColors.editorInfoBg to AppColors.editorInfoText
                            else -> Color.Transparent to AppColors.editorText
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (sourceLine != null) Text(
                                text = sourceLine.toString(),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = chatContentColors().linkMuted,
                                modifier = Modifier.widthIn(min = 36.dp).clickable { links.onOpenFile("${entry.path}:$sourceLine") }.padding(end = 6.dp)
                            ) else Spacer(Modifier.width(36.dp))
                            Text(
                                text = line.ifEmpty { " " },
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                fontFamily = FontFamily.Monospace,
                                color = fg,
                                modifier = Modifier.background(bg).padding(horizontal = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Highlights user-facing deliverable artifacts (shown even in Concise mode).
 */
@Composable
fun ArtifactDeliveryCard(
    block: StructuredBlock.ArtifactDelivery,
    onOpenUri: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val canOpen = block.uri.isNotBlank() && onOpenUri != null
    val links = LocalFileLinkHandler.current
    AgentExecutionSurface(active = false, modifier = modifier) {
        DsCompactRow(
            title = block.name,
            titleColor = if (canOpen) chatContentColors().link else null,
            subtitle = block.summary.ifBlank { block.uri.takeIf { it.isNotBlank() } },
            onClick = { if (canOpen) onOpenUri?.invoke(block.uri) },
            enabled = canOpen,
            leading = {
                Icon(
                    imageVector = DsRoundedIcons.File,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            },
            trailing = if (canOpen) {
                {
                    val openWith = links.onOpenWith
                    if (openWith != null && (!block.uri.contains("://") || block.uri.startsWith("file://"))) {
                        ai.antigem.ui.designsystem.DsIconButton(
                            icon = DsRoundedIcons.More,
                            label = stringResource(R.string.file_link_handler_open_with),
                            onClick = { openWith(block.uri) }
                        )
                    } else Icon(
                        imageVector = DsRoundedIcons.External,
                        contentDescription = stringResource(R.string.agclio_execution_open_file),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else null,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xs)
        )
    }
}

/**
 * Subtle divider/banner indicating a context compaction event and optional token delta.
 */
@Composable
fun CompactionEventBanner(
    block: StructuredBlock.CompactionEvent,
    modifier: Modifier = Modifier
) {
    val before = block.beforeTokens
    val after = block.afterTokens
    val delta = when {
        before != null && after != null -> " · ${formatTelemetryTokens(before)} → ${formatTelemetryTokens(after)}"
        before != null -> " · 压缩前 ${formatTelemetryTokens(before)}"
        after != null -> " · 压缩后 ${formatTelemetryTokens(after)}"
        else -> ""
    }
    val label = when (block.status) {
        ExecutionState.RUNNING, ExecutionState.QUEUED -> "正在压缩上下文"
        ExecutionState.FAILED -> "上下文压缩失败"
        ExecutionState.CANCELED, ExecutionState.TERMINATED -> "上下文压缩已中断"
        else -> block.summary.ifBlank { "上下文压缩" }
    }

    ExecutionNoticeRow(label = "$label$delta", icon = DsRoundedIcons.Context,
        modifier = modifier, state = block.status)
}

/**
 * Subtle banner indicating a model switch mid-conversation.
 */
@Composable
fun ModelSwitchBanner(
    block: StructuredBlock.ModelSwitchEvent,
    modifier: Modifier = Modifier
) {
    val label = buildString {
        if (!block.fromModel.isNullOrBlank()) {
            append(shortModelName(block.fromModel!!))
            append(" → ")
        } else {
            append("切换模型至 ")
        }
        append(shortModelName(block.toModel))
        if (!block.reason.isNullOrBlank()) {
            append("（${block.reason}）")
        }
    }

    ExecutionNoticeRow(label = label, icon = DsRoundedIcons.Model, modifier = modifier)
}

/** Quiet inline notice; event content remains visible without decorative divider lines. */
@Composable
private fun ExecutionNoticeRow(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier,
    state: ExecutionState = ExecutionState.UNKNOWN
) {
    val color = if (state == ExecutionState.SUCCESS) agentThinkingForeground() else executionStateColor(state)
    Row(modifier = modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        if (state == ExecutionState.RUNNING) AgentWorkingGlyph()
        else Icon(icon, null, tint = color, modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon))
        Text(label, style = AgclioDesign.typography.rowSubtitle, color = color)
    }
}

/** Existing background task destination, using the same compact execution surface. */
@Composable
fun BackgroundTaskStatusCard(count: Int, onOpen: (() -> Unit)?, modifier: Modifier = Modifier) {
    AgentExecutionSurface(active = true, modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
                .heightIn(min = if (onOpen != null) AgclioDesign.sizes.touchTarget else AgclioDesign.sizes.agentExecutionCompactRow)
                .padding(horizontal = AgclioDesign.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            AgentWorkingGlyph(runPhase = AgentRunPhase.DELEGATING)
            Text("后台任务 · $count", style = AgclioDesign.typography.rowSubtitle,
                color = chatContentColors().collaboration, modifier = Modifier.weight(1f))
            if (onOpen != null) Icon(DsRoundedIcons.Right, null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon))
        }
    }
}

/** The timeline and legacy bubble set this only when a real reply footer owns the actions. */
val LocalDiagnosticActionsInFooter = androidx.compose.runtime.staticCompositionLocalOf { false }

/** Complete diagnostic content, bounded on screen and copyable without truncation. */
@Composable
internal fun ExecutionDiagnosticDetails(details: String, compactActions: Boolean = false) {
    val showActions = !LocalDiagnosticActionsInFooter.current && details.isNotBlank()
    if (compactActions && showActions) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.agclio_execution_tool_output), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            MessageContentActionBar(text = details, quoteText = details,
                copyLabel = R.string.markdown_content_copy_error_details,
                copiedLabel = R.string.markdown_content_error_details_copied, fillWidth = false)
        }
    }
    SelectionContainer {
        Text(
            text = details, style = AgclioDesign.typography.codeBlock,
            modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState())
        )
    }
    if (!compactActions && showActions) {
        MessageContentActionBar(text = details, quoteText = details,
            copyLabel = R.string.markdown_content_copy_error_details,
            copiedLabel = R.string.markdown_content_error_details_copied)
    }
}

fun StructuredBlock.RawEventFallback.diagnosticText(): String {
    val label = "$provider · $eventType"
    return listOfNotNull(label.takeIf { shortDiagnosticTitle(it) == null }, summary, rawPayload)
        .filter { it.isNotBlank() }.distinct().joinToString("\n\n").ifBlank { label }
}

/** Technical events use the same compact disclosure as diagnostics. */
@Composable
fun RawEventFallbackCard(
    block: StructuredBlock.RawEventFallback,
    modifier: Modifier = Modifier
) {
    var expanded by remember(block.id) { mutableStateOf(false) }
    val title = shortDiagnosticTitle("${block.provider} · ${block.eventType}")
        ?: stringResource(R.string.agclio_execution_logs)
    AgentExecutionGroup(
        title = title,
        expanded = expanded, onToggle = { expanded = !expanded },
        modifier = modifier, compact = true, inlineRow = true,
        leading = { Icon(DsRoundedIcons.Code, null, modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)) }
    ) {
        ExecutionDiagnosticDetails(block.diagnosticText(), compactActions = true)
    }
}

/**
 * OpenCode-Mobile-inspired compact collapsible step group header for an assistant turn
 * (e.g., "已执行 6 步 · 读 3 · 搜 2 · 改 1").
 */
@Composable
fun TurnExecutionSummaryCard(
    summaryText: String,
    stepCount: Int,
    categoryCounts: List<OperationSummaryCount>,
    expanded: Boolean,
    isRunning: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    thinkingCount: Int = 0,
    noticeCount: Int = 0,
    activePhase: AgentRunPhase? = null,
    failureCount: Int = 0,
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    val countsLabel = remember(categoryCounts, thinkingCount, noticeCount) {
        listOfNotNull(
            if (thinkingCount > 0) "思考 $thinkingCount" else null,
            formatCategoryCounts(categoryCounts).takeIf { it.isNotBlank() },
            if (noticeCount > 0) "通知 $noticeCount" else null
        ).joinToString(" · ")
    }
    val dark = isAppInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    val contentColors = chatContentColors()
    val primaryTitle = when {
        summaryText.isNotBlank() -> summaryText
        countsLabel.isNotBlank() -> countsLabel
        else -> "执行记录"
    }
    val secondaryCount = when {
        summaryText.isNotBlank() -> null
        countsLabel.isNotBlank() -> null
        else -> "$stepCount 项"
    }
    val statusSuffix = if (failureCount > 0) "$failureCount 项未通过" else null
    val statusColor = contentColors.error
    val chevronRotation by AppMotion.disclosureRotation(expanded && content != null)

    // Historical execution record card stays static with a neutral border;
    // live running phase is shown separately by AgentWorkingSpinner.
    AgentExecutionSurface(
        active = false,
        modifier = modifier.fillMaxWidth(),
        showSurface = true,
        cornerRadius = AgclioDesign.radii.lg
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .heightIn(min = AgclioDesign.sizes.agentExecutionRow)
                .padding(horizontal = AgclioDesign.spacing.md, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Icon(
                imageVector = if (stepCount > 0) DsRoundedIcons.ExecutionTrace else DsRoundedIcons.Agent,
                contentDescription = null,
                tint = if (failureCount > 0) contentColors.error else scheme.onSurfaceVariant,
                modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
            )
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                Text(
                    text = primaryTitle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!secondaryCount.isNullOrBlank()) {
                    Text(
                        text = "· $secondaryCount",
                        fontSize = 12.5.sp,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                if (!statusSuffix.isNullOrBlank()) {
                    Text(
                        text = "· $statusSuffix",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = statusColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier
                    .size(AgclioDesign.iconSizes.md)
                    .rotate(chevronRotation)
            )
        }
        DsExpandableContent(expanded = expanded && content != null) {
            DsHairlineDivider(
                color = scheme.outlineVariant.copy(alpha = if (dark) 0.45f else 0.55f)
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = AgclioDesign.spacing.sm,
                        end = AgclioDesign.spacing.sm,
                        top = AgclioDesign.spacing.sm,
                        bottom = AgclioDesign.spacing.sm
                    ),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                content?.invoke(this)
            }
        }
    }
}
