package ai.antigem.ui.components

import ai.antigem.core.resources.R
import androidx.annotation.StringRes
import androidx.compose.ui.res.stringResource
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.ChatContentColors
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.ToolType

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Neutral foreground for thinking and the animated working row, independent of accent color. */
@Composable
internal fun agentThinkingForeground(active: Boolean = false): Color =
    if (active) chatContentColors().activity
    else MaterialTheme.colorScheme.onSurfaceVariant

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

/** Shared localized wording for execution status, whether shown or announced. */
@Composable
fun executionStateLabel(state: ExecutionState): String = stringResource(executionStateLabelRes(state))

@StringRes
internal fun executionStateLabelRes(state: ExecutionState): Int = when (state) {
    ExecutionState.QUEUED -> R.string.agclio_execution_state_queued
    ExecutionState.RUNNING -> R.string.agclio_execution_state_running
    ExecutionState.WAITING_APPROVAL -> R.string.agclio_execution_state_waiting_approval
    ExecutionState.WAITING_INPUT -> R.string.agclio_execution_state_waiting_input
    ExecutionState.SUCCESS -> R.string.agclio_execution_state_success
    ExecutionState.FAILED -> R.string.agclio_execution_state_failed
    ExecutionState.REJECTED -> R.string.agclio_execution_state_rejected
    ExecutionState.TERMINATED -> R.string.agclio_execution_state_terminated
    ExecutionState.CANCELED -> R.string.agclio_execution_state_canceled
    ExecutionState.UNKNOWN -> R.string.agclio_execution_state_unknown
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

/** Semantic action glyph for tool execution rows; preserved across running and completed states. */
internal fun toolActionIcon(
    toolType: ToolType,
    isSystemNotice: Boolean = false
): androidx.compose.ui.graphics.vector.ImageVector = if (isSystemNotice) {
    DsRoundedIcons.Notifications
} else when (toolType) {
    ToolType.BASH -> DsRoundedIcons.Terminal
    ToolType.VIEW_FILE -> DsRoundedIcons.File
    ToolType.EDIT_FILE -> DsRoundedIcons.Edit
    ToolType.LIST_DIR -> DsRoundedIcons.FolderOpen
    ToolType.GREP_SEARCH, ToolType.FIND -> DsRoundedIcons.Search
    ToolType.SEARCH_WEB -> DsRoundedIcons.Globe
    ToolType.READ_URL -> DsRoundedIcons.Link
    ToolType.GENERATE_IMAGE -> DsRoundedIcons.Image
    ToolType.MCP -> DsRoundedIcons.Mcp
    ToolType.ASK_CHOICE -> DsRoundedIcons.Help
    ToolType.MATH -> DsRoundedIcons.Code
    ToolType.SYSTEM_NOTIFICATION -> DsRoundedIcons.Notifications
    ToolType.UNKNOWN -> DsRoundedIcons.Wrench
}

/** Shared compact execution surface; active work has a stronger neutral surface. */
@Composable
internal fun AgentExecutionSurface(
    active: Boolean,
    modifier: Modifier = Modifier,
    showSurface: Boolean = true,
    cornerRadius: androidx.compose.ui.unit.Dp = AgclioDesign.radii.md,
    accentBorderColor: Color? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val dark = isAppInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    // Keep surface fill stable across active/idle transitions so light themes never flash to white (#FCFCFC).
    val stableSurface = androidx.compose.ui.graphics.lerp(
        scheme.surfaceContainerLow,
        scheme.surfaceContainerLowest,
        if (dark) 0.18f else 0.42f
    )
    DsCard(
        modifier = modifier,
        containerColor = if (!showSurface) Color.Transparent else stableSurface,
        borderColor = when {
            !showSurface -> Color.Transparent
            accentBorderColor != null -> accentBorderColor
            active -> scheme.outlineVariant.copy(alpha = if (dark) 0.72f else 0.85f)
            else -> scheme.outlineVariant.copy(alpha = if (dark) 0.50f else 0.65f)
        },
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
    summaryContent: (@Composable () -> Unit)? = null,
    leading: @Composable () -> Unit = { DsIcon(DsIconKind.Terminal) },
    compact: Boolean = false,
    headerContentColor: Color? = null,
    active: Boolean = false,
    inlineRow: Boolean = false,
    pillFrame: Boolean = false,
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    val body: @Composable ColumnScope.() -> Unit = {
        Column(modifier = Modifier.fillMaxWidth()) {
            RollingDisclosureHeader(
                title = title,
                expanded = expanded,
                onToggle = onToggle,
                summary = summary,
                summaryContent = summaryContent,
                modifier = Modifier,
                leading = leading,
                compact = compact,
                contentColor = headerContentColor,
                minHeight = if (compact && !pillFrame) AgclioDesign.sizes.agentExecutionCompactRow
                    else AgclioDesign.sizes.agentExecutionRow,
                cornerRadius = if (pillFrame) AgclioDesign.radii.lg else AgclioDesign.radii.sm
            )
            if (content != null) DsExpandableContent(expanded) {
                Column(
                    Modifier.fillMaxWidth().padding(
                        start = AgclioDesign.spacing.sm, end = AgclioDesign.spacing.sm,
                        bottom = AgclioDesign.spacing.sm
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    content = content
                )
            }
        }
    }
    // The outer shape stays constant while the content expands and while thinking stops.
    if (pillFrame) AgentExecutionSurface(active = false, modifier = modifier,
        cornerRadius = AgclioDesign.radii.lg, content = body)
    else if (inlineRow) Column(modifier = modifier, content = body)
    else AgentExecutionSurface(active = active, modifier = modifier, content = body)
}

@Composable
private fun RollingDisclosureHeader(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    summaryContent: (@Composable () -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    compact: Boolean = false,
    contentColor: Color? = null,
    minHeight: androidx.compose.ui.unit.Dp = AgclioDesign.sizes.touchTarget,
    cornerRadius: androidx.compose.ui.unit.Dp = AgclioDesign.radii.sm
) {
    val colors = MaterialTheme.colorScheme
    val secondaryColor = contentColor ?: colors.onSurfaceVariant
    val rotation = AppMotion.disclosureRotation(expanded)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(cornerRadius))
            .clickable(onClick = onToggle)
            .heightIn(min = minHeight)
            .padding(horizontal = AgclioDesign.spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        leading?.invoke()
        DsRollingText(
            text = title,
            modifier = Modifier.weight(1f),
            style = if (compact) AgclioDesign.typography.rowSubtitle else AgclioDesign.typography.rowTitle,
            color = contentColor ?: if (compact) colors.onSurfaceVariant else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (summaryContent != null) {
            summaryContent()
        } else if (!summary.isNullOrBlank()) {
            DsRollingText(
                text = summary,
                style = AgclioDesign.typography.rowSubtitle.copy(fontFeatureSettings = "tnum"),
                color = secondaryColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            DsRoundedIcons.Right,
            contentDescription = null,
            tint = secondaryColor,
            modifier = Modifier
                .size(AgclioDesign.iconSizes.md)
                .graphicsLayer { rotationZ = rotation.value }
        )
    }
}

/** A compact execution card; the host decides expansion and preserves user overrides. */
@Composable
fun AgentThinkingDisclosure(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    summary: String? = null,
    standalone: Boolean = false,
    content: @Composable () -> Unit
) {
    val foreground = if (isStreaming) agentThinkingForeground(true) else MaterialTheme.colorScheme.onSurface
    val elapsedColor = MaterialTheme.colorScheme.onSurfaceVariant
    val elapsedText = summary?.takeIf { it.isNotBlank() }
    val elapsedSlot: (@Composable () -> Unit)? = if (elapsedText != null) {
        {
            DsRollingText(
                text = elapsedText,
                style = AgclioDesign.typography.rowSubtitle.copy(fontFeatureSettings = "tnum"),
                color = elapsedColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    } else null
    AgentExecutionGroup(
        title = title,
        expanded = expanded,
        onToggle = onToggle,
        modifier = modifier,
        summaryContent = elapsedSlot,
        leading = {
            Icon(
                imageVector = DsRoundedIcons.Reasoning,
                contentDescription = null,
                tint = foreground,
                modifier = Modifier
                    .size(AgclioDesign.sizes.agentExecutionIcon)
                    .agentIconShimmer(active = isStreaming && !LocalSuppressChildExecutionShimmer.current, color = foreground)
            )
        },
        compact = true,
        headerContentColor = foreground,
        inlineRow = !standalone,
        pillFrame = standalone
    ) {
        content()
    }
}
