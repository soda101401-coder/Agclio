package ai.antigem.ui.components

import ai.antigem.theme.chatContentColors

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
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
            ToolSemanticCategory.TEST_BUILD -> "测/构"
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

private fun executionStateLabel(state: ExecutionState): String = when (state) {
    ExecutionState.QUEUED -> "排队中"
    ExecutionState.RUNNING -> "运行中"
    ExecutionState.WAITING_APPROVAL -> "待审批"
    ExecutionState.WAITING_INPUT -> "待回复"
    ExecutionState.SUCCESS -> "已完成"
    ExecutionState.FAILED -> "失败"
    ExecutionState.REJECTED -> "已拒绝"
    ExecutionState.TERMINATED -> "已终止"
    ExecutionState.CANCELED -> "已取消"
    ExecutionState.UNKNOWN -> "未知"
}

@Composable
private fun executionStateColor(state: ExecutionState): Color = when (state) {
    ExecutionState.SUCCESS -> agentThinkingForeground()
    ExecutionState.FAILED, ExecutionState.TERMINATED -> chatContentColors().error
    ExecutionState.WAITING_APPROVAL -> chatContentColors().warning
    ExecutionState.WAITING_INPUT -> chatContentColors().interaction
    else -> agentThinkingForeground(state == ExecutionState.RUNNING)
}

@Composable
private fun ExecutionStateGlyph(state: ExecutionState) {
    if (state == ExecutionState.RUNNING) {
        AgentWorkingGlyph()
    } else {
        val icon = when (state) {
            ExecutionState.SUCCESS -> DsRoundedIcons.Check
            ExecutionState.FAILED -> DsRoundedIcons.Warning
            ExecutionState.REJECTED, ExecutionState.CANCELED -> DsRoundedIcons.Close
            ExecutionState.TERMINATED -> DsRoundedIcons.Stop
            else -> DsRoundedIcons.Clock
        }
        Icon(icon, contentDescription = executionStateLabel(state),
            tint = if (state == ExecutionState.SUCCESS) chatContentColors().success else executionStateColor(state),
            modifier = Modifier.size(16.dp))
    }
}

/** Task plan: a compact disclosure with real progress; full checklist only on expansion. */
@Composable
fun PlanProgressCard(
    block: StructuredBlock.PlanProgress,
    modifier: Modifier = Modifier
) {
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    var expanded by remember(block.id, detailed) { mutableStateOf(detailed) }
    val total = block.steps.size
    val done = block.completedCount
    val active = block.steps.any { it.executionState == ExecutionState.RUNNING }
    val attention = block.steps.firstOrNull {
        it.executionState in setOf(ExecutionState.FAILED, ExecutionState.REJECTED,
            ExecutionState.WAITING_APPROVAL, ExecutionState.WAITING_INPUT)
    }?.executionState
    val summary = listOfNotNull(
        if (total > 0) "$done/$total" else null,
        attention?.let(::executionStateLabel)
    ).joinToString(" · ").ifBlank { null }
    AgentExecutionGroup(
        title = block.title.ifBlank { "任务计划" },
        expanded = expanded, onToggle = { expanded = !expanded },
        modifier = modifier, summary = summary, compact = true, active = active,
        headerContentColor = attention?.let { executionStateColor(it) } ?: agentThinkingForeground(active),
        leading = {
            if (active) AgentWorkingGlyph()
            else Icon(DsRoundedIcons.List, null, tint = agentThinkingForeground(), modifier = Modifier.size(16.dp))
        }
    ) {
        if (total > 0) {
            DsProgress(progress = (done.toFloat() / total).coerceIn(0f, 1f),
                color = chatContentColors().success)
            block.steps.forEach { step ->
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    ExecutionStateGlyph(step.executionState)
                    Text(step.text, modifier = Modifier.weight(1f),
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = when (step.executionState) {
                            ExecutionState.SUCCESS -> MaterialTheme.colorScheme.onSurfaceVariant
                            ExecutionState.RUNNING -> chatContentColors().activity
                            else -> MaterialTheme.colorScheme.onSurface
                        })
                }
            }
        }
        if (block.markdownSummary.isNotBlank()) {
            SelectionContainer {
                Text(block.markdownSummary, style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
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
    val title = block.role.ifBlank { block.agentType.ifBlank { "子智能体任务" } }
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    var expanded by remember(block.id, detailed) { mutableStateOf(detailed) }
    val active = block.status == ExecutionState.RUNNING
    val summary = listOfNotNull(executionStateLabel(block.status),
        block.durationMs?.takeIf { it > 0 }?.let(::formatBlockDuration)).joinToString(" · ")
    AgentExecutionGroup(
        title = title, expanded = expanded, onToggle = { expanded = !expanded },
        modifier = modifier, summary = summary, compact = true, active = active,
        headerContentColor = if (active || block.status == ExecutionState.SUCCESS) chatContentColors().collaboration else executionStateColor(block.status),
        leading = {
            if (active) AgentWorkingGlyph(runPhase = AgentRunPhase.DELEGATING)
            else if (block.status == ExecutionState.SUCCESS) ExecutionStateGlyph(block.status)
            else Icon(DsRoundedIcons.Hub, null, tint = executionStateColor(block.status), modifier = Modifier.size(16.dp))
        }
    ) {
        block.agentType.takeIf { it.isNotBlank() && it != title }?.let {
            Text(it, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (block.taskPrompt.isNotBlank()) SelectionContainer {
            Text(block.taskPrompt, style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (block.resultSummary.isNotBlank()) SelectionContainer {
            Text(block.resultSummary, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface)
        }
        val childId = block.childConversationId?.takeIf { it.isNotBlank() }
        if (childId != null && onOpenChild != null) {
            DsButton(text = "查看子对话", onClick = { onOpenChild(childId) },
                kind = DsButtonKind.TEXT, leadingIcon = DsRoundedIcons.External)
        }
    }
}

/**
 * Collapsible file diff summary card with `+added / -removed` badges and monospace diff preview.
 */
@Composable
fun FileDiffCard(
    block: StructuredBlock.FileDiff,
    modifier: Modifier = Modifier
) {
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    var expanded by remember(block.id, detailed) { mutableStateOf(detailed) }
    val links = LocalFileLinkHandler.current
    val totalAdded = block.entries.sumOf { it.addedLines ?: 0 }
    val totalRemoved = block.entries.sumOf { it.removedLines ?: 0 }
    val diffStatSummary = buildList {
        if (totalAdded > 0) add("+$totalAdded")
        if (totalRemoved > 0) add("-$totalRemoved")
    }.joinToString(" ").ifBlank { null }

    AgentExecutionGroup(
        title = block.summary.ifBlank { "文件变更（${block.entries.size} 个文件）" },
        expanded = expanded, onToggle = { expanded = !expanded },
        modifier = modifier, summary = diffStatSummary, compact = true,
        headerContentColor = chatContentColors().editing,
        leading = { Icon(DsRoundedIcons.Diff, null, tint = chatContentColors().editing, modifier = Modifier.size(16.dp)) }
    ) {
        block.entries.forEach { entry ->
            FileDiffEntrySection(entry = entry, eventId = block.id, links = links)
        }
    }
}

@Composable
private fun DiffStatBadge(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(AntiGemDesign.radii.xs),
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
    val quoteHandler = LocalAgentQuoteHandler.current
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
            entry.addedLines?.takeIf { it > 0 }?.let { DiffStatBadge("+$it", chatContentColors().success) }
            entry.removedLines?.takeIf { it > 0 }?.let { DiffStatBadge("-$it", chatContentColors().error) }
            if (quoteHandler != null && entry.diffPreview.isNotBlank()) {
                ai.antigem.ui.designsystem.DsIconButton(
                    icon = DsRoundedIcons.Reply, label = stringResource(R.string.agclio_gesture_quote),
                    onClick = { quoteHandler("${entry.path}\n${entry.diffPreview}") }, modifier = Modifier.size(32.dp)
                )
            }
        }
        if (entry.path.isNotBlank()) {
            Row(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                if (entry.diffPreview.isNotBlank() && links.onOpenAgentDiff != null) {
                    DsButton(text = stringResource(R.string.agclio_execution_open_diff), onClick = { links.onOpenAgentDiff?.invoke(eventId, entry) }, kind = DsButtonKind.OUTLINE)
                }
                if (!entry.changeType.equals("delete", ignoreCase = true)) {
                    DsButton(text = stringResource(R.string.agclio_execution_open_file), onClick = { links.onOpenFile(entry.path) }, kind = DsButtonKind.TEXT)
                }
            }
        }
        if (entry.diffPreview.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(AntiGemDesign.radii.sm),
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
            modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.xs)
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
    Row(modifier = modifier.fillMaxWidth().padding(horizontal = AntiGemDesign.spacing.sm, vertical = AntiGemDesign.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
        if (state == ExecutionState.RUNNING) AgentWorkingGlyph()
        else Icon(icon, null, tint = color, modifier = Modifier.size(16.dp))
        Text(label, style = AntiGemDesign.typography.rowSubtitle, color = color)
    }
}

/** Existing background task destination, using the same compact execution surface. */
@Composable
fun BackgroundTaskStatusCard(count: Int, onOpen: (() -> Unit)?, modifier: Modifier = Modifier) {
    AgentExecutionSurface(active = true, modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
                .heightIn(min = if (onOpen != null) AntiGemDesign.sizes.touchTarget else 30.dp)
                .padding(horizontal = AntiGemDesign.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
        ) {
            AgentWorkingGlyph(runPhase = AgentRunPhase.DELEGATING)
            Text("后台任务 · $count", style = AntiGemDesign.typography.rowSubtitle,
                color = chatContentColors().collaboration, modifier = Modifier.weight(1f))
            if (onOpen != null) Icon(DsRoundedIcons.Right, null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
        }
    }
}

/**
 * Collapsible technical details card for provider-specific or unrecognized raw events (shown in Detailed mode).
 */
@Composable
fun RawEventFallbackCard(
    block: StructuredBlock.RawEventFallback,
    modifier: Modifier = Modifier
) {
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    var expanded by remember(block.id, detailed) { mutableStateOf(detailed) }

    AgentExecutionSurface(active = false, modifier = modifier) {
        Column {
            DsDisclosureHeader(
                title = "${block.provider} · ${block.eventType}",
                expanded = expanded,
                onToggle = { expanded = !expanded },
                leading = {
                    Icon(
                        imageVector = DsRoundedIcons.Code,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp)
                    )
                },
                compact = true,
                minHeight = 30.dp
            )

            DsExpandableContent(expanded = expanded) {
                Column(modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
                    if (block.summary.isNotBlank()) {
                        Text(
                            text = block.summary,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }
                    if (block.rawPayload.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(AntiGemDesign.radii.sm),
                            color = AppColors.codeBg,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            SelectionContainer {
                                Text(
                                    text = block.rawPayload.take(4000),
                                    fontSize = 11.sp,
                                    lineHeight = 16.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = AppColors.codeText,
                                    modifier = Modifier
                                        .horizontalScroll(rememberScrollState())
                                        .padding(8.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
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
    activePhase: AgentRunPhase? = null
) {
    val countsLabel = remember(categoryCounts, thinkingCount, noticeCount) {
        listOfNotNull(
            if (thinkingCount > 0) "思考 $thinkingCount" else null,
            formatCategoryCounts(categoryCounts).takeIf { it.isNotBlank() },
            if (noticeCount > 0) "通知 $noticeCount" else null
        ).joinToString(" · ")
    }
    val headline = remember(summaryText, stepCount, countsLabel, expanded) {
        if (summaryText.isNotBlank()) {
            summaryText
        } else {
            if (expanded && countsLabel.isNotBlank()) "执行记录 · $countsLabel" else "执行记录 · $stepCount 项"
        }
    }

    AgentExecutionGroup(
        title = headline, expanded = expanded, onToggle = onToggle,
        modifier = modifier, compact = true,
        active = isRunning,
        inlineRow = true,
        headerContentColor = if (isRunning) chatContentColors().runIndicator(activePhase) else agentThinkingForeground(),
        summary = activePhase?.takeIf { isRunning && it.isActive }?.compactLabel(),
        leading = {
            if (isRunning) {
                AgentWorkingGlyph(runPhase = activePhase)
            } else {
                Icon(
                    imageVector = if (stepCount > 0) DsRoundedIcons.List else DsRoundedIcons.Agent,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    )
}
