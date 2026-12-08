package ai.antigem.ui.components

import ai.antigem.theme.chatContentColors
import ai.antigem.theme.ChatContentColors
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ExecutionState

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Neutral foreground for thinking and the animated working row, independent of accent color. */
@Composable
internal fun agentThinkingForeground(active: Boolean = false): Color =
    if (active) chatContentColors().activity
    else if (isAppInDarkTheme()) Color(0xFFA6A6A6) else Color(0xFF696969)

/** Shared phase-to-palette mapping; the theme module remains independent of domain models.
 * Behavior colors are retained in both live and historical records.
 */
internal fun ChatContentColors.runIndicator(phase: AgentRunPhase?, neutral: Color): Color = when (phase) {
    AgentRunPhase.IDLE, AgentRunPhase.QUEUED, AgentRunPhase.INTERRUPTED, AgentRunPhase.CANCELED -> neutral
    AgentRunPhase.READING -> reading
    AgentRunPhase.SEARCHING -> searching
    AgentRunPhase.EDITING -> editing
    AgentRunPhase.TESTING_BUILDING, AgentRunPhase.RUNNING_COMMAND -> execution
    AgentRunPhase.CALLING_MCP, AgentRunPhase.DELEGATING -> collaboration
    AgentRunPhase.WAITING_INPUT -> interaction
    AgentRunPhase.RETRYING, AgentRunPhase.RATE_LIMITED, AgentRunPhase.RECONNECTING,
    AgentRunPhase.WAITING_APPROVAL -> warning
    AgentRunPhase.COMPLETED -> success
    AgentRunPhase.FAILED -> error
    else -> activity
}

/** Action and result colors are separate: a successful action keeps its behavior title. */
internal fun ChatContentColors.executionActionColor(state: ExecutionState, behavior: Color, neutral: Color): Color = when (state) {
    ExecutionState.RUNNING, ExecutionState.SUCCESS -> behavior
    ExecutionState.WAITING_APPROVAL -> warning
    ExecutionState.WAITING_INPUT -> interaction
    ExecutionState.FAILED, ExecutionState.TERMINATED -> error
    ExecutionState.QUEUED, ExecutionState.REJECTED, ExecutionState.CANCELED, ExecutionState.UNKNOWN -> neutral
}

internal fun ChatContentColors.executionResultColor(state: ExecutionState, behavior: Color, neutral: Color): Color =
    if (state == ExecutionState.SUCCESS) success else executionActionColor(state, behavior, neutral)

internal fun executionStateLabel(state: ExecutionState): String = when (state) {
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

internal fun executionStateIcon(state: ExecutionState): androidx.compose.ui.graphics.vector.ImageVector? = when (state) {
    ExecutionState.SUCCESS -> DsRoundedIcons.Check
    ExecutionState.FAILED -> DsRoundedIcons.ExecutionFailed
    ExecutionState.REJECTED, ExecutionState.CANCELED -> DsRoundedIcons.Close
    ExecutionState.TERMINATED -> DsRoundedIcons.Stop
    ExecutionState.QUEUED, ExecutionState.RUNNING,
    ExecutionState.WAITING_APPROVAL, ExecutionState.WAITING_INPUT -> DsRoundedIcons.Clock
    ExecutionState.UNKNOWN -> null
}

/** Shared compact execution surface; active work has a stronger neutral surface. */
@Composable
internal fun AgentExecutionSurface(
    active: Boolean,
    modifier: Modifier = Modifier,
    showSurface: Boolean = true,
    cornerRadius: androidx.compose.ui.unit.Dp = AntiGemDesign.radii.md,
    content: @Composable ColumnScope.() -> Unit
) {
    DsCard(
        modifier = modifier,
        containerColor = if (!showSurface) Color.Transparent else if (active) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        borderColor = if (showSurface) MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f) else Color.Transparent,
        cornerRadius = cornerRadius,
        contentPadding = PaddingValues(0.dp),
        flat = true,
        content = content
    )
}

/**
 * One contiguous group of execution records. The timeline owns ordering and grouping;
 * this presentation never merges events across text, user requests or approval boundaries.
 * Existing tool cards, child tasks and approval panels can be supplied as content.
 */
@Composable
fun AgentExecutionGroup(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    leading: @Composable () -> Unit = { DsIcon(DsIconKind.Terminal) },
    compact: Boolean = false,
    headerContentColor: Color? = null,
    active: Boolean = false,
    inlineRow: Boolean = false,
    cardWhenExpanded: Boolean = false,
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    val body: @Composable ColumnScope.() -> Unit = {
        DsDisclosureHeader(
            title = title, expanded = expanded, onToggle = onToggle, summary = summary,
            modifier = Modifier,
            leading = leading, compact = compact, contentColor = headerContentColor,
            minHeight = if (compact) AntiGemDesign.sizes.agentExecutionCompactRow else AntiGemDesign.sizes.agentExecutionRow
        )
        if (content != null) DsExpandableContent(expanded) {
            Column(
                Modifier.fillMaxWidth().padding(
                    start = AntiGemDesign.spacing.sm, end = AntiGemDesign.spacing.sm,
                    bottom = AntiGemDesign.spacing.sm
                ),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs),
                content = content
            )
        }
    }
    if (cardWhenExpanded) AgentExecutionSurface(active = active, modifier = modifier,
        showSurface = true, cornerRadius = AntiGemDesign.radii.lg, content = body)
    else if (inlineRow) Column(modifier = modifier, content = body)
    else AgentExecutionSurface(active = active, modifier = modifier, content = body)
}

/** A compact execution card; the host decides expansion and preserves user overrides. */
@Composable
fun AgentThinkingDisclosure(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    content: @Composable () -> Unit
) {
    val foreground = agentThinkingForeground(isStreaming)
    AgentExecutionGroup(
        title = title,
        expanded = expanded,
        onToggle = onToggle,
        modifier = modifier,
        leading = { AgentWorkingGlyph(active = isStreaming, runPhase = if (isStreaming) AgentRunPhase.THINKING else null) },
        compact = true,
        headerContentColor = foreground,
        active = isStreaming,
        inlineRow = true
    ) {
        content()
    }
}
