package ai.antigem.ui.components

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Difference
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
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolSemanticCategory
import ai.antigem.theme.AppColors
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
    val (label, color) = when (state) {
        ExecutionState.QUEUED -> "排队中" to MaterialTheme.colorScheme.onSurfaceVariant
        ExecutionState.RUNNING -> "运行中" to MaterialTheme.colorScheme.onSurfaceVariant
        ExecutionState.WAITING_APPROVAL -> "待审批" to AppColors.warning
        ExecutionState.WAITING_INPUT -> "待回复" to AppColors.warning
        ExecutionState.SUCCESS -> "已完成" to MaterialTheme.colorScheme.onSurface
        ExecutionState.FAILED -> "失败" to AppColors.danger
        ExecutionState.REJECTED -> "已拒绝" to AppColors.danger
        ExecutionState.TERMINATED -> "已终止" to AppColors.warning
        ExecutionState.CANCELED -> "已取消" to MaterialTheme.colorScheme.onSurfaceVariant
        ExecutionState.UNKNOWN -> "未知" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = color.copy(alpha = 0.14f)
    ) {
        Text(
            text = label,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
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

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = AppColors.card,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.PlaylistAddCheck,
                    contentDescription = null,
                    tint = AppColors.primary,
                    modifier = Modifier.size(18.dp)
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
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress.coerceAtLeast(if (done > 0) 0.03f else 0f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(if (done == total) AppColors.success else AppColors.primary)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))

                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    block.steps.forEach { step ->
                        val normalized = step.status.lowercase(Locale.US)
                        val (glyph, glyphColor, isCompleted) = when (normalized) {
                            "completed", "done", "success" -> Triple("☑", AppColors.success, true)
                            "in_progress", "running" -> Triple("◐", AppColors.info, false)
                            "failed", "error" -> Triple("✕", AppColors.danger, false)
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

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = AppColors.card,
        border = BorderStroke(1.dp, AppColors.accentAlt.copy(alpha = 0.25f))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(AppColors.accentAlt.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Hub,
                        contentDescription = null,
                        tint = AppColors.accentAlt,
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
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (block.resultSummary.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = block.resultSummary,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(8.dp),
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            val childId = block.childConversationId?.takeIf { it.isNotBlank() }
            if (childId != null && onOpenChild != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = { onOpenChild(childId) }) {
                        Text("查看子对话", fontSize = 12.sp, color = AppColors.accentAlt)
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.Outlined.OpenInNew,
                            contentDescription = null,
                            tint = AppColors.accentAlt,
                            modifier = Modifier.size(14.dp)
                        )
                    }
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
    val totalAdded = block.entries.sumOf { it.addedLines ?: 0 }
    val totalRemoved = block.entries.sumOf { it.removedLines ?: 0 }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(),
        shape = RoundedCornerShape(14.dp),
        color = AppColors.card,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Difference,
                    contentDescription = null,
                    tint = AppColors.info,
                    modifier = Modifier.size(17.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = block.summary.ifBlank { "文件变更（${block.entries.size} 个文件）" },
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (block.entries.size == 1) {
                        Text(
                            text = block.entries.first().path,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (totalAdded > 0) {
                    DiffStatBadge(text = "+$totalAdded", color = AppColors.success)
                }
                if (totalRemoved > 0) {
                    DiffStatBadge(text = "-$totalRemoved", color = AppColors.danger)
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                    block.entries.forEach { entry ->
                        FileDiffEntrySection(entry = entry)
                    }
                }
            }
        }
    }
}

@Composable
private fun DiffStatBadge(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(6.dp),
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
private fun FileDiffEntrySection(entry: FileDiffEntry) {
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
        }
        if (entry.diffPreview.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(8.dp),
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
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(if (canOpen) Modifier.clickable { onOpenUri?.invoke(block.uri) } else Modifier),
        shape = RoundedCornerShape(14.dp),
        color = AppColors.card,
        border = BorderStroke(1.dp, AppColors.primary.copy(alpha = 0.32f))
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(AppColors.primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.Description,
                    contentDescription = null,
                    tint = AppColors.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = block.name,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (block.summary.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = block.summary,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (canOpen) {
                Icon(
                    imageVector = Icons.Outlined.OpenInNew,
                    contentDescription = "打开产物",
                    tint = AppColors.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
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
    val delta = if (before != null && after != null) {
        " · ${formatTelemetryTokens(before)} → ${formatTelemetryTokens(after)}"
    } else ""

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        )
        Surface(
            shape = RoundedCornerShape(50),
            color = AppColors.warning.copy(alpha = 0.12f),
            border = BorderStroke(0.75.dp, AppColors.warning.copy(alpha = 0.25f))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Compress,
                    contentDescription = null,
                    tint = AppColors.warning,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = "${block.summary.ifBlank { "上下文已压缩" }}$delta",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = AppColors.warning
                )
            }
        }
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        )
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
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        )
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.SwapHoriz,
                    contentDescription = null,
                    tint = AppColors.info,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = label,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        )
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

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Code,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = "${block.provider} · ${block.eventType}",
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }

            if (block.summary.isNotBlank() && !expanded) {
                Text(
                    text = block.summary,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 10.dp, end = 10.dp, bottom = 8.dp)
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp)) {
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
                            shape = RoundedCornerShape(8.dp),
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
    modifier: Modifier = Modifier
) {
    val countsLabel = remember(categoryCounts) { formatCategoryCounts(categoryCounts) }
    val headline = remember(summaryText, stepCount, countsLabel, isRunning) {
        if (summaryText.isNotBlank()) {
            summaryText
        } else {
            val lead = if (isRunning) "正在执行 $stepCount 步" else "已执行 $stepCount 步"
            if (countsLabel.isNotBlank()) "$lead · $countsLabel" else lead
        }
    }

    Surface(
        onClick = onToggle,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(
            0.75.dp,
            if (isRunning) AppColors.info.copy(alpha = 0.35f)
            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (isRunning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 1.8.dp,
                    color = AppColors.info
                )
            } else {
                Icon(
                    imageVector = if (stepCount > 0) Icons.Outlined.CheckCircle else Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    tint = AppColors.success,
                    modifier = Modifier.size(15.dp)
                )
            }

            Text(
                text = headline,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "折叠步骤" else "展开步骤",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
