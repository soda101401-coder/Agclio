package com.agclio.ui.components

import com.agclio.data.preferences.AppBuildConfig
import com.agclio.core.resources.R
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.OperationSummaryCount
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolSemanticCategory
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.chatContentColors
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsInsetBlock
import com.agclio.ui.designsystem.DsRollingText
import com.agclio.ui.designsystem.DsRoundedIcons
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
private fun formatCategoryCounts(counts: List<OperationSummaryCount>): String {
    val parts = buildList {
        for (op in counts) {
            if (op.count <= 0) continue
            val prefix = when (op.category) {
                ToolSemanticCategory.READ_FILE -> stringResource(R.string.agclio_execution_cat_read)
                ToolSemanticCategory.SEARCH -> stringResource(R.string.agclio_execution_cat_search)
                ToolSemanticCategory.EDIT_FILE -> stringResource(R.string.agclio_execution_cat_edit)
                ToolSemanticCategory.RUN_COMMAND -> stringResource(R.string.agclio_execution_cat_command)
                ToolSemanticCategory.TEST_BUILD -> stringResource(R.string.agclio_execution_cat_test)
                ToolSemanticCategory.MCP -> "MCP"
                ToolSemanticCategory.WEB -> stringResource(R.string.agclio_execution_cat_web)
                ToolSemanticCategory.SUBAGENT -> stringResource(R.string.agclio_execution_cat_subagent)
                ToolSemanticCategory.PLAN -> stringResource(R.string.agclio_execution_cat_plan)
                ToolSemanticCategory.INTERACTION -> stringResource(R.string.agclio_execution_cat_interaction)
                ToolSemanticCategory.IMAGE -> stringResource(R.string.agclio_execution_cat_image)
                ToolSemanticCategory.OTHER -> stringResource(R.string.agclio_execution_cat_tool)
            }
            add("$prefix ${op.count}")
        }
    }
    return parts.joinToString(" · ")
}

@Composable
internal fun executionStateColor(state: ExecutionState): Color =
    chatContentColors().executionActionColor(state, agentThinkingForeground(state == ExecutionState.RUNNING), agentThinkingForeground())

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
        before != null && after != null -> "${formatTelemetryTokens(before)} → ${formatTelemetryTokens(after)}"
        before != null -> stringResource(R.string.agclio_execution_compaction_before, formatTelemetryTokens(before))
        after != null -> stringResource(R.string.agclio_execution_compaction_after, formatTelemetryTokens(after))
        else -> null
    }
    val label = stringResource(when (block.status) {
        ExecutionState.RUNNING, ExecutionState.QUEUED -> R.string.agclio_chat_run_phase_compacting
        ExecutionState.FAILED -> R.string.agclio_execution_compaction_failed
        ExecutionState.CANCELED, ExecutionState.TERMINATED -> R.string.agclio_execution_compaction_interrupted
        else -> R.string.agclio_execution_compaction_completed
    })
    val icon = if (block.status == ExecutionState.FAILED) DsRoundedIcons.Error else DsRoundedIcons.Context
    val detail = block.summary.trim().takeUnless { it.isBlank() || it == "上下文已压缩" || it == label }
    if (detail == null) {
        ExecutionNoticeRow(
            label = listOfNotNull(label, delta).joinToString(" · "),
            icon = icon,
            modifier = modifier,
            state = block.status
        )
        return
    }
    var expanded by remember(block.id) { mutableStateOf(false) }
    val color = if (block.status == ExecutionState.SUCCESS) agentThinkingForeground() else executionStateColor(block.status)
    AgentExecutionGroup(
        title = label,
        summary = delta,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        modifier = modifier,
        compact = true,
        inlineRow = true,
        headerContentColor = color,
        leading = {
            Icon(icon, null, tint = color, modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon))
        }
    ) {
        SelectionContainer {
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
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

/** Quiet borderless inline row for active background/daemon tasks, aligned with AgentWorkingSpinner. */
@Composable
fun BackgroundTaskStatusCard(
    count: Int,
    onOpen: (() -> Unit)?,
    modifier: Modifier = Modifier,
    summary: String? = null,
) {
    val label = if (count > 1) {
        stringResource(R.string.agclio_chat_tool_action_background_observing_count, count)
    } else {
        stringResource(R.string.agclio_chat_tool_action_background_observing)
    }
    val foreground = chatContentColors().execution
    val isAnimating = !AgclioDesign.reducedMotion
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
            .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
            .heightIn(min = AgclioDesign.sizes.agentExecutionCompactRow)
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        Icon(
            imageVector = DsRoundedIcons.Terminal,
            contentDescription = null,
            tint = foreground,
            modifier = Modifier
                .size(AgclioDesign.sizes.agentExecutionIcon)
                .agentIconShimmer(active = isAnimating, color = foreground)
        )
        DsRollingText(
            text = label,
            style = AgclioDesign.typography.rowSubtitle.copy(
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum"
            ),
            color = foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .agentLabelShimmer(active = isAnimating, color = foreground)
        )
        if (count > 1) {
            Text(
                text = stringResource(R.string.agent_live_update_chip_count, count),
                style = AgclioDesign.typography.rowSubtitle.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        if (onOpen != null) Icon(
            imageVector = DsRoundedIcons.Right,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
        )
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
    return listOfNotNull(label, summary, rawPayload)
        .filter { it.isNotBlank() }.distinct().joinToString("\n\n").ifBlank { label }
}

fun StructuredBlock.RawEventFallback.isVisibleInChat(): Boolean =
    AppBuildConfig.isDebug

/** Technical events use the same compact disclosure as diagnostics. */
@Composable
fun RawEventFallbackCard(
    block: StructuredBlock.RawEventFallback,
    modifier: Modifier = Modifier
) {
    if (!block.isVisibleInChat()) return
    var expanded by remember(block.id) { mutableStateOf(false) }
    AgentExecutionGroup(
        title = stringResource(R.string.agclio_execution_native_event),
        summary = executionStateLabel(block.status),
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
 * Turn summary with a live preview and a single disclosure for the full execution history.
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
    hasDetails: Boolean = false,
    showRecent: Boolean = false,
    recentContent: @Composable () -> Unit = {},
    showRecentCount: Boolean = true,
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    val categorySummary = formatCategoryCounts(categoryCounts)
    val thinkingLabel = if (thinkingCount > 0) {
        stringResource(R.string.agclio_execution_count_thinking, thinkingCount)
    } else null
    val noticeLabel = if (noticeCount > 0) {
        stringResource(R.string.agclio_execution_count_notice, noticeCount)
    } else null
    val failureLabel = if (failureCount > 0) {
        stringResource(R.string.agclio_execution_count_unsuccessful, failureCount)
    } else null
    val countsLabel = remember(categorySummary, thinkingLabel, noticeLabel, failureLabel) {
        listOfNotNull(
            failureLabel,
            thinkingLabel,
            categorySummary.takeIf { it.isNotBlank() },
            noticeLabel
        ).joinToString(" · ")
    }
    val totalToolCalls = remember(categoryCounts) { categoryCounts.sumOf { it.count } }
    val dark = isAppInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    val contentColors = chatContentColors()
    val needsAttention = activePhase?.needsAttention == true
    val isLiveExpanded = isRunning && expanded && content != null && (hasDetails || stepCount > 0)
    val isAnimating = isRunning && !isLiveExpanded && !needsAttention && !AgclioDesign.reducedMotion
    val liveForeground = contentColors.runIndicator(activePhase, agentThinkingForeground(true))
    val phaseLabelRes = activePhase?.let { workingLabelResource(it.compactLabelResource(), showRecent) }
        ?: R.string.agclio_execution_plan_in_progress
    val phaseFallbackLabel = stringResource(phaseLabelRes)
    val settledTitle = when {
        !isRunning && summaryText.isNotBlank() -> summaryText
        totalToolCalls > 0 -> stringResource(R.string.agclio_execution_executed_calls, totalToolCalls)
        countsLabel.isNotBlank() -> countsLabel
        else -> stringResource(R.string.agclio_execution_records_title)
    }
    val primaryTitle = when {
        showRecent -> summaryText.ifBlank { phaseFallbackLabel }
        isLiveExpanded -> when {
            countsLabel.isNotBlank() -> stringResource(R.string.agclio_execution_in_progress_summary, countsLabel)
            stepCount > 0 -> stringResource(R.string.agclio_execution_in_progress_steps, stepCount)
            else -> summaryText.takeIf { it.isNotBlank() } ?: phaseFallbackLabel
        }
        isRunning -> summaryText.takeIf { it.isNotBlank() } ?: phaseFallbackLabel
        else -> settledTitle
    }
    val secondaryCount = when {
        showRecent -> {
            val calls = if (showRecentCount) stringResource(R.string.agclio_execution_executed_calls, totalToolCalls) else null
            val details = if (isLiveExpanded) countsLabel.takeIf { it.isNotBlank() } else failureLabel
            listOfNotNull(calls, details).joinToString(" · ").takeIf { it.isNotBlank() }
        }
        isLiveExpanded -> null
        isRunning -> when {
            countsLabel.isNotBlank() -> countsLabel
            stepCount > 0 -> stringResource(R.string.agclio_execution_steps_count, stepCount)
            else -> null
        }
        totalToolCalls == 0 && countsLabel.isNotBlank() && summaryText.isBlank() -> null
        failureLabel != null -> countsLabel
        summaryText.isNotBlank() -> null
        totalToolCalls > 0 && countsLabel.isNotBlank() -> countsLabel
        countsLabel.isNotBlank() -> null
        stepCount > 0 -> stringResource(R.string.agclio_execution_items_count, stepCount)
        else -> null
    }
    val chevronRotation = AppMotion.disclosureRotation(expanded && content != null)
    val headerIcon = when {
        isLiveExpanded || phaseLabelRes == R.string.agclio_chat_run_phase_executing -> DsRoundedIcons.ExecutionTrace
        isRunning -> workingPhaseIcon(activePhase)
        stepCount > 0 -> DsRoundedIcons.ExecutionTrace
        else -> DsRoundedIcons.Agent
    }
    val headerTint = when {
        isLiveExpanded -> scheme.onSurfaceVariant
        isRunning -> liveForeground
        failureCount > 0 -> contentColors.error
        else -> scheme.onSurfaceVariant
    }
    val titleColor = when {
        isLiveExpanded -> scheme.onSurfaceVariant
        isRunning -> liveForeground
        expanded -> scheme.onSurface
        else -> scheme.onSurfaceVariant
    }
    val railColor = scheme.onSurface.copy(alpha = if (dark) 0.14f else 0.12f)
    val headerShape = RoundedCornerShape(10.dp)

    // Unified single-state Trace: live header shimmers in place with diagonal icon highlight,
    // settles into a quiet collapsible disclosure with a vertical left rail and zero layout jump.
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(headerShape)
                .clickable(onClick = onToggle)
                .heightIn(min = 32.dp)
                .padding(horizontal = 4.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = headerIcon,
                contentDescription = null,
                tint = headerTint,
                modifier = Modifier
                    .size(AgclioDesign.sizes.agentExecutionIcon)
                    .agentIconShimmer(active = isAnimating, color = liveForeground)
            )
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                val hasSecondary = !secondaryCount.isNullOrBlank()
                DsRollingText(
                    text = primaryTitle,
                    modifier = Modifier
                        .then(if (hasSecondary) Modifier else Modifier.weight(1f, fill = false))
                        .agentLabelShimmer(active = isAnimating, color = liveForeground),
                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                    fontWeight = FontWeight.Medium,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (hasSecondary) {
                    DsRollingText(
                        text = "· $secondaryCount",
                        modifier = Modifier.weight(1f, fill = false),
                        style = AgclioDesign.typography.rowSubtitle.copy(fontFeatureSettings = "tnum"),
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (content != null && (hasDetails || stepCount > 0 || expanded)) {
                Icon(
                    imageVector = DsRoundedIcons.Right,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                    modifier = Modifier
                        .size(AgclioDesign.iconSizes.sm)
                        .graphicsLayer { rotationZ = chevronRotation.value }
                )
            }
        }
        DsExpandableContent(expanded = showRecent && !expanded) {
            CompositionLocalProvider(
                LocalRecentExecution provides true,
                LocalSuppressChildExecutionShimmer provides true
            ) { recentContent() }
        }
        DsExpandableContent(expanded = expanded && content != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .drawBehind {
                        val railX = 11.dp.toPx()
                        val strokeWidth = 1.5.dp.toPx()
                        val vInset = 4.dp.toPx()
                        if (size.height > vInset * 2f) {
                            drawLine(
                                color = railColor,
                                start = Offset(railX, vInset),
                                end = Offset(railX, size.height - vInset),
                                strokeWidth = strokeWidth,
                                cap = StrokeCap.Round
                            )
                        }
                    }
                    .padding(start = 22.dp, top = 2.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                CompositionLocalProvider(LocalSuppressChildExecutionShimmer provides (isRunning && !isLiveExpanded)) {
                    content?.invoke(this)
                }
            }
        }
    }
}
