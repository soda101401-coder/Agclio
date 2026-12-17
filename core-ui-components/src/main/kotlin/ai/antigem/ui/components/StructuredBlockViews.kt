package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolSemanticCategory
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.dsSubtleSpecularHighlight
import ai.antigem.ui.designsystem.DsCompactRow
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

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
internal fun executionStateColor(state: ExecutionState): Color =
    chatContentColors().executionActionColor(state, agentThinkingForeground(state == ExecutionState.RUNNING), agentThinkingForeground())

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
                val iconTarget = block.uri.ifBlank { block.name }
                Icon(
                    imageVector = DsRoundedIcons.File,
                    contentDescription = null,
                    tint = fileTypeIconColor(
                        targetPath = iconTarget,
                        isDir = isDirectoryReference(iconTarget),
                        isDark = isAppInDarkTheme(),
                        fallback = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    modifier = Modifier.size(AgclioDesign.iconSizes.sm)
                )
            },
            trailing = if (canOpen) {
                {
                    val openWith = links.onOpenWith
                    if (openWith != null && (!block.uri.contains("://") || block.uri.startsWith("file://"))) {
                        DsIconButton(
                            icon = DsRoundedIcons.More,
                            label = stringResource(R.string.file_link_handler_open_with),
                            onClick = { openWith(block.uri) }
                        )
                    } else Icon(
                        imageVector = DsRoundedIcons.External,
                        contentDescription = stringResource(R.string.agclio_execution_open_file),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(AgclioDesign.iconSizes.sm)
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
    val icon = if (block.status == ExecutionState.FAILED) DsRoundedIcons.Error else DsRoundedIcons.Context

    ExecutionNoticeRow(label = "$label$delta", icon = icon, modifier = modifier, state = block.status)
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
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        Icon(icon, null, tint = color, modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon))
        Text(label, style = AgclioDesign.typography.rowSubtitle, color = color)
    }
}

/** Existing background task destination, using the same compact execution surface. */
@Composable
fun BackgroundTaskStatusCard(count: Int, onOpen: (() -> Unit)?, modifier: Modifier = Modifier) {
    AgentExecutionSurface(active = true, modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
                .heightIn(min = if (onOpen != null) AgclioDesign.sizes.touchTarget else AgclioDesign.sizes.agentExecutionCompactRow)
                .padding(horizontal = AgclioDesign.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Icon(
                imageVector = DsRoundedIcons.Agent,
                contentDescription = null,
                tint = chatContentColors().collaboration,
                modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
            )
            Text(
                text = "后台任务 · $count",
                style = AgclioDesign.typography.rowSubtitle,
                color = chatContentColors().collaboration,
                modifier = Modifier.weight(1f)
            )
            if (onOpen != null) Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
            )
        }
    }
}

/** The timeline and legacy bubble set this only when a real reply footer owns the actions. */
val LocalDiagnosticActionsInFooter = androidx.compose.runtime.staticCompositionLocalOf { false }

/** Complete diagnostic content, bounded on screen and copyable without truncation. */
@Composable
fun ExecutionDiagnosticDetails(details: String, compactActions: Boolean = false) {
    val showActions = !LocalDiagnosticActionsInFooter.current && details.isNotBlank()
    if (compactActions && showActions) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.agclio_execution_tool_output),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            MessageContentActionBar(
                text = details,
                quoteText = details,
                copyLabel = R.string.markdown_content_copy_error_details,
                copiedLabel = R.string.markdown_content_error_details_copied,
                fillWidth = false
            )
        }
    }
    DsInsetBlock(modifier = Modifier.fillMaxWidth()) {
        SelectionContainer {
            Text(
                text = details,
                style = AgclioDesign.typography.codeBlock,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(AgclioDesign.spacing.sm)
            )
        }
    }
    if (!compactActions && showActions) {
        MessageContentActionBar(
            text = details,
            quoteText = details,
            copyLabel = R.string.markdown_content_copy_error_details,
            copiedLabel = R.string.markdown_content_error_details_copied
        )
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
        expanded = expanded,
        onToggle = { expanded = !expanded },
        modifier = modifier,
        compact = true,
        inlineRow = true,
        leading = {
            Icon(
                imageVector = DsRoundedIcons.Code,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
            )
        }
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
    val chevronRotation = AppMotion.disclosureRotation(expanded && content != null)
    val stripShape = RoundedCornerShape(11.dp)
    val stripColor = scheme.onSurface.copy(alpha = if (dark) 0.055f else 0.038f)

    // Full-width flush inset strip: borderless low-contrast tint aligned with prose column,
    // unfolding vertically in place with zero width jump.
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .dsSubtleSpecularHighlight(stripShape, enabled = true),
        shape = stripShape,
        color = stripColor,
        contentColor = scheme.onSurface,
        shadowElevation = 0.dp,
        tonalElevation = 0.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .heightIn(min = 32.dp)
                    .padding(horizontal = 11.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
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
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!secondaryCount.isNullOrBlank()) {
                        Text(
                            text = "· $secondaryCount",
                            style = AgclioDesign.typography.rowSubtitle,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    if (!statusSuffix.isNullOrBlank()) {
                        Text(
                            text = "· $statusSuffix",
                            style = MaterialTheme.typography.labelMedium,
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
                    tint = scheme.onSurfaceVariant.copy(alpha = 0.78f),
                    modifier = Modifier
                        .size(AgclioDesign.iconSizes.sm)
                        .graphicsLayer { rotationZ = chevronRotation.value }
                )
            }
            DsExpandableContent(expanded = expanded && content != null) {
                DsHairlineDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AgclioDesign.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    content?.invoke(this)
                }
            }
        }
    }
}
