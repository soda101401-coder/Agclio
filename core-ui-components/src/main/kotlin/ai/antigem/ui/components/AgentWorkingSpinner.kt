package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Suppresses child step shimmer while an enclosing live Trace header owns the active shimmer. */
internal val LocalSuppressChildExecutionShimmer = compositionLocalOf { false }

/** Shared foreground for live turn status indicators and labels, matching ChatContentColors. */
@Composable
private fun workingForeground(active: Boolean, phase: AgentRunPhase?) =
    if (active) chatContentColors().runIndicator(phase, agentThinkingForeground(true)) else agentThinkingForeground(false)

/** Unified V2 rounded-stroke vector icon per live execution phase, shared by live status and active Trace headers. */
internal fun workingPhaseIcon(phase: AgentRunPhase?): ImageVector = when (phase) {
    AgentRunPhase.READING -> DsRoundedIcons.File
    AgentRunPhase.SEARCHING -> DsRoundedIcons.Search
    AgentRunPhase.EDITING -> DsRoundedIcons.Edit
    AgentRunPhase.RUNNING_COMMAND,
    AgentRunPhase.TESTING_BUILDING -> DsRoundedIcons.Terminal
    AgentRunPhase.CALLING_MCP -> DsRoundedIcons.Mcp
    AgentRunPhase.DELEGATING -> DsRoundedIcons.Agent
    AgentRunPhase.COMPACTING -> DsRoundedIcons.Context
    AgentRunPhase.WAITING_APPROVAL,
    AgentRunPhase.RETRYING,
    AgentRunPhase.RATE_LIMITED,
    AgentRunPhase.RECONNECTING -> DsRoundedIcons.Clock
    AgentRunPhase.WAITING_INPUT -> DsRoundedIcons.Help
    AgentRunPhase.IDLE,
    AgentRunPhase.QUEUED,
    AgentRunPhase.WAITING_MODEL,
    AgentRunPhase.THINKING,
    AgentRunPhase.GENERATING,
    AgentRunPhase.COMPLETED,
    AgentRunPhase.INTERRUPTED,
    AgentRunPhase.FAILED,
    AgentRunPhase.CANCELED,
    null -> DsRoundedIcons.Reasoning
}

/** Shared live status label formatter for both initial thinking rows and active in-place Trace headers. */
fun agentWorkingStatusLabel(snapshot: AgentRunSnapshot?, fallback: String): String = when {
    snapshot == null -> fallback
    snapshot.label.isNotBlank() -> snapshot.label
    snapshot.phase == AgentRunPhase.RETRYING && snapshot.retryAttempt > 0 -> {
        if (snapshot.maxRetries > 0) "${snapshot.phase.defaultLabel()} (${snapshot.retryAttempt}/${snapshot.maxRetries})"
        else "${snapshot.phase.defaultLabel()} (#${snapshot.retryAttempt})"
    }
    snapshot.phase == AgentRunPhase.DELEGATING && snapshot.activeSubagentCount > 1 ->
        "${snapshot.phase.defaultLabel()} (${snapshot.activeSubagentCount})"
    else -> snapshot.effectiveLabel
}

/** Live turn status at the timeline tail when no active Trace group is hosting the live header. */
@Composable
fun AgentWorkingSpinner(modifier: Modifier = Modifier, snapshot: AgentRunSnapshot? = null) {
    val active = snapshot?.isActive ?: true
    val needsAttention = snapshot?.phase?.needsAttention == true
    val isAnimating = active && !needsAttention && !AgclioDesign.reducedMotion
    val label = agentWorkingStatusLabel(snapshot, stringResource(R.string.agent_working_spinner_running))
    val foreground = workingForeground(active, snapshot?.phase)
    val textStyle = TextStyle(
        fontSize = 12.5.sp,
        fontWeight = FontWeight.Medium,
        color = foreground,
        fontFeatureSettings = "tnum"
    )
    Row(
        modifier = modifier
            .padding(horizontal = AgclioDesign.spacing.lg)
            .padding(top = AgclioDesign.spacing.xs)
            .fillMaxWidth()
            .heightIn(min = AgclioDesign.sizes.agentExecutionCompactRow)
            .padding(horizontal = AgclioDesign.spacing.md),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = workingPhaseIcon(snapshot?.phase),
            contentDescription = null,
            tint = foreground,
            modifier = Modifier
                .size(AgclioDesign.sizes.agentExecutionIcon)
                .agentIconShimmer(active = isAnimating, color = foreground)
        )
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            DsRollingText(
                text = label,
                style = textStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.agentLabelShimmer(active = isAnimating, color = foreground)
            )
        }
    }
}

/** Draw-phase horizontal text shimmer using SrcIn so alpha modulation actually applies to glyph strokes. */
@Composable
fun Modifier.agentLabelShimmer(
    active: Boolean,
    color: Color,
): Modifier {
    val animate = active && !AgclioDesign.reducedMotion
    val shimmerPhase = AppMotion.repeatingPhase(
        animate,
        AppMotion.Durations.AGENT_LABEL_SHIMMER_CYCLE,
        "agent_label_shimmer"
    )
    if (!animate || shimmerPhase == null) return this
    val shimmerColors = remember(color) {
        listOf(
            color.copy(alpha = 0.48f),
            color.copy(alpha = 1f),
            color.copy(alpha = 0.48f)
        )
    }
    return this
        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        .drawWithContent {
            drawContent()
            val halfBandPx = (size.width * 0.45f).coerceIn(24.dp.toPx(), 72.dp.toPx())
            val travelPx = size.width + halfBandPx * 2f
            val shift = shimmerPhase.value * travelPx - halfBandPx
            drawRect(
                brush = Brush.linearGradient(
                    colors = shimmerColors,
                    start = Offset(shift - halfBandPx, 0f),
                    end = Offset(shift + halfBandPx, 0f)
                ),
                blendMode = BlendMode.SrcIn
            )
        }
}

/**
 * Draw-phase diagonal stroke shimmer for active V2 execution vector icons.
 * Keeps the icon geometry completely still while sweeping a soft highlight across strokes.
 */
@Composable
internal fun Modifier.agentIconShimmer(
    active: Boolean,
    color: Color,
): Modifier {
    val animate = active && !AgclioDesign.reducedMotion
    val shimmerPhase = AppMotion.repeatingPhase(
        animate,
        AppMotion.Durations.AGENT_LABEL_SHIMMER_CYCLE,
        "agent_icon_shimmer"
    )
    if (!animate || shimmerPhase == null) return this
    val shimmerColors = remember(color) {
        listOf(
            color.copy(alpha = 0.38f),
            color.copy(alpha = 1f),
            color.copy(alpha = 0.38f)
        )
    }
    return this
        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        .drawWithContent {
            drawContent()
            val span = size.maxDimension
            val band = span * 0.65f
            val shift = shimmerPhase.value * (span * 2f + band * 2f) - band
            drawRect(
                brush = Brush.linearGradient(
                    colors = shimmerColors,
                    start = Offset(shift - band, shift - band),
                    end = Offset(shift + band, shift + band)
                ),
                blendMode = BlendMode.SrcIn
            )
        }
}
