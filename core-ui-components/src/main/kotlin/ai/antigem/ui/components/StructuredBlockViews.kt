package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.PlaylistAddCheck
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.style.TextDecoration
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
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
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

@Composable
private fun ExecutionStateBadge(state: ExecutionState) {
    val (label, tone) = when (state) {
        ExecutionState.QUEUED -> "排队中" to DsStatusTone.NEUTRAL
        ExecutionState.RUNNING -> "运行中" to DsStatusTone.NEUTRAL
        ExecutionState.WAITING_APPROVAL -> "待审批" to DsStatusTone.WARNING
        ExecutionState.WAITING_INPUT -> "待回复" to DsStatusTone.WARNING
        ExecutionState.SUCCESS -> "已完成" to DsStatusTone.SUCCESS
        ExecutionState.FAILED -> "失败" to DsStatusTone.DANGER
        ExecutionState.REJECTED -> "已拒绝" to DsStatusTone.DANGER
        ExecutionState.TERMINATED -> "已终止" to DsStatusTone.WARNING
        ExecutionState.CANCELED -> "已取消" to DsStatusTone.NEUTRAL
        ExecutionState.UNKNOWN -> "未知" to DsStatusTone.NEUTRAL
    }
    DsStatusPill(label = label, tone = tone)
}

/**
 * Displays a structured task plan with progress bar and checklist items (`☑` / `◐` / `☐`).
 */
@Composable
fun PlanProgressCard(
    block: StructuredBlock.PlanProgress,
    modifier: Modifier = Modifier
) {
    val total = block.steps.size
    val done = block.completedCount
    val progress = if (total > 0) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f

    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = DsRoundedIcons.List,
                    contentDescription = null,
                    tint = DsRoundedIcons.foreground(),
                    modifier = Modifier.size(DsRoundedIcons.messageSize)
                )
                Text(
                    text = block.title.ifBlank { "任务计划" },
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (total > 0) {
                    Text(
                        text = "$done/$total",
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = if (done == total) AppColors.success else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (total > 0) {
                Spacer(modifier = Modifier.height(8.dp))
                DsProgress(
                    progress = progress,
                    tone = if (done == total) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                )
                Spacer(modifier = Modifier.height(8.dp))

                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    block.steps.forEach { step ->
                        val (glyph, glyphColor, isCompleted) = when (step.executionState) {
                            ExecutionState.SUCCESS -> Triple("☑", AppColors.success, true)
                            ExecutionState.RUNNING -> Triple("◐", MaterialTheme.colorScheme.onSurfaceVariant, false)
                            ExecutionState.FAILED, ExecutionState.REJECTED -> Triple("✕", AppColors.danger, false)
                            ExecutionState.CANCELED, ExecutionState.TERMINATED -> Triple("–", MaterialTheme.colorScheme.onSurfaceVariant, false)
                            ExecutionState.WAITING_APPROVAL, ExecutionState.WAITING_INPUT -> Triple("◐", AppColors.warning, false)
                            else -> Triple("☐", MaterialTheme.colorScheme.onSurfaceVariant, false)
                        }
                        Row(
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Text(
                                text = glyph,
                                fontSize = 13.sp,
                                color = glyphColor,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = step.text,
                                fontSize = 12.5.sp,
                                color = if (isCompleted) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                textDecoration = if (isCompleted) TextDecoration.LineThrough else TextDecoration.None
                            )
                        }
                    }
                }
            } else if (block.markdownSummary.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = block.markdownSummary,
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Displays delegated subagent execution activity with role/type, status badge, prompt, summary, duration,
 * and optional jump-to-child action.
 */
@Composable
fun SubagentActivityCard(
    block: StructuredBlock.SubagentActivity,
    onOpenChild: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val title = block.role.ifBlank { block.agentType.ifBlank { "子智能体任务" } }
    val subtitleType = block.agentType.takeIf { it.isNotBlank() && it != title }
    var expanded by remember(block.id) { mutableStateOf(false) }

    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(AntiGemDesign.radii.sm))
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Hub,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (subtitleType != null || block.durationMs != null) {
                        val meta = buildList {
                            subtitleType?.let { add(it) }
                            block.durationMs?.takeIf { it > 0L }?.let { add(formatBlockDuration(it)) }
                        }.joinToString(" · ")
                        Text(
                            text = meta,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                ExecutionStateBadge(state = block.status)
            }

            if (block.taskPrompt.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = block.taskPrompt,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (block.resultSummary.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(AntiGemDesign.radii.sm),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = block.resultSummary,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(8.dp),
                        maxLines = if (expanded) Int.MAX_VALUE else 4,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (block.taskPrompt.isNotBlank() || block.resultSummary.isNotBlank()) {
                DsButton(text = if (expanded) "收起详情" else "展开详情",
                    onClick = { expanded = !expanded }, kind = DsButtonKind.TEXT)
            }

            val childId = block.childConversationId?.takeIf { it.isNotBlank() }
            if (childId != null && onOpenChild != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    DsButton(
                        text = "查看子对话",
                        onClick = { onOpenChild(childId) },
                        kind = DsButtonKind.TEXT,
                        leadingIcon = DsRoundedIcons.External,
                        contentColor = MaterialTheme.colorScheme.onSurface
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
    modifier: Modifier = Modifier
) {
    var expanded by remember(block.id) { mutableStateOf(false) }
    val links = LocalFileLinkHandler.current
    val totalAdded = block.entries.sumOf { it.addedLines ?: 0 }
    val totalRemoved = block.entries.sumOf { it.removedLines ?: 0 }
    val diffStatSummary = buildList {
        if (totalAdded > 0) add("+$totalAdded")
        if (totalRemoved > 0) add("-$totalRemoved")
    }.joinToString(" ").ifBlank { null }

    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        Column {
            DsDisclosureHeader(
                title = block.summary.ifBlank { "文件变更（${block.entries.size} 个文件）" },
                expanded = expanded,
                onToggle = { expanded = !expanded },
                summary = diffStatSummary,
                leading = {
                    Icon(
                        imageVector = DsRoundedIcons.Diff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(DsRoundedIcons.messageSize)
                    )
                },
                modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.xs)
            )

            DsExpandableContent(expanded = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DsHairlineDivider()
                    block.entries.forEach { entry ->
                        FileDiffEntrySection(entry = entry, eventId = block.id, links = links)
                    }
                }
            }
        }
    }
}

@Composable
private fun DiffStatBadge(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(AntiGemDesign.radii.xs),
        color = color.copy(alpha = 0.14f)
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

@Composable
private fun FileDiffEntrySection(entry: FileDiffEntry, eventId: String, links: FileLinkHandler) {
    val quoteHandler = LocalAgentQuoteHandler.current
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
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            entry.addedLines?.takeIf { it > 0 }?.let { DiffStatBadge("+$it", AppColors.success) }
            entry.removedLines?.takeIf { it > 0 }?.let { DiffStatBadge("-$it", AppColors.danger) }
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
                    entry.diffPreview.lines().take(60).forEach { line ->
                        val (bg, fg) = when {
                            line.startsWith("+") && !line.startsWith("+++") ->
                                AppColors.editorAddedBg to AppColors.editorAddedText
                            line.startsWith("-") && !line.startsWith("---") ->
                                AppColors.editorRemovedBg to AppColors.editorRemovedText
                            line.startsWith("@@") ->
                                AppColors.editorInfoBg to AppColors.editorInfoText
                            else -> Color.Transparent to AppColors.editorText
                        }
                        Text(
                            text = line.ifEmpty { " " },
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            fontFamily = FontFamily.Monospace,
                            color = fg,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(bg)
                                .padding(horizontal = 4.dp)
                        )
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
    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        DsCompactRow(
            title = block.name,
            subtitle = block.summary.ifBlank { block.uri.takeIf { it.isNotBlank() } },
            onClick = { if (canOpen) onOpenUri?.invoke(block.uri) },
            enabled = canOpen,
            leading = {
                Icon(
                    imageVector = DsRoundedIcons.File,
                    contentDescription = null,
                    tint = AppColors.primary,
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
                        tint = AppColors.primary,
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

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        DsHairlineDivider(modifier = Modifier.weight(1f))
        DsStatusPill(
            label = "$label$delta",
            tone = if (block.status == ExecutionState.FAILED) DsStatusTone.DANGER else DsStatusTone.NEUTRAL,
            icon = DsRoundedIcons.Context
        )
        DsHairlineDivider(modifier = Modifier.weight(1f))
    }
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

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        DsHairlineDivider(modifier = Modifier.weight(1f))
        DsStatusPill(
            label = label,
            tone = DsStatusTone.NEUTRAL,
            icon = DsRoundedIcons.Model
        )
        DsHairlineDivider(modifier = Modifier.weight(1f))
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
    var expanded by remember(block.id) { mutableStateOf(false) }

    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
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
                modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.xs)
            )

            if (block.summary.isNotBlank() && !expanded) {
                Text(
                    text = block.summary,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
                )
            }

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
        headerContentColor = agentThinkingForeground(isRunning),
        summary = activePhase?.takeIf { isRunning && it.isActive }?.compactLabel(),
        leading = {
            if (isRunning) {
                AgentWorkingGlyph()
            } else {
                Icon(
                    imageVector = if (!isRunning && stepCount > 0) DsRoundedIcons.Success else DsRoundedIcons.Agent,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    )
}
