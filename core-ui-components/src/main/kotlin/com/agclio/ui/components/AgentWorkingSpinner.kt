package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.chatContentColors
import com.agclio.ui.designsystem.DsRollingText
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.State
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.withTransform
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

private val BG_OBSERVING_COUNT_REGEX = Regex("""^后台观察中\s*\((\d+)\)$""")

private fun mapRawStatusLabelResource(rawLabel: String): Int? {
    val normalized = rawLabel.trim().trimEnd('.', '…').trim().lowercase(java.util.Locale.ROOT)
    return when (normalized) {
        "idle" -> AgentRunPhase.IDLE.compactLabelResource()
        "queued", "pending" -> AgentRunPhase.QUEUED.compactLabelResource()
        "starting", "connecting", "waiting", "waiting for model", "waiting model", "loading" ->
            AgentRunPhase.WAITING_MODEL.compactLabelResource()
        "thinking", "reasoning", "planning" -> AgentRunPhase.THINKING.compactLabelResource()
        "running", "working", "generating", "responding", "streaming", "executing" ->
            AgentRunPhase.GENERATING.compactLabelResource()
        "reading", "reading file", "reading files" -> AgentRunPhase.READING.compactLabelResource()
        "searching", "searching files", "searching code" -> AgentRunPhase.SEARCHING.compactLabelResource()
        "editing", "editing file", "editing files", "writing" -> AgentRunPhase.EDITING.compactLabelResource()
        "running command", "running shell", "command" -> AgentRunPhase.RUNNING_COMMAND.compactLabelResource()
        "calling mcp", "mcp", "mcp call" -> AgentRunPhase.CALLING_MCP.compactLabelResource()
        "testing", "building", "running tests" -> AgentRunPhase.TESTING_BUILDING.compactLabelResource()
        "delegating", "running subtasks", "running subagent" -> AgentRunPhase.DELEGATING.compactLabelResource()
        "waiting for approval", "waiting approval", "approval required", "needs approval", "waitingonapproval" ->
            AgentRunPhase.WAITING_APPROVAL.compactLabelResource()
        "waiting for input", "waiting input", "awaiting input", "waitingonuserinput" -> AgentRunPhase.WAITING_INPUT.compactLabelResource()
        "compacting", "compacting context" -> AgentRunPhase.COMPACTING.compactLabelResource()
        "retrying", "retrying model request" -> AgentRunPhase.RETRYING.compactLabelResource()
        "rate limited", "rate-limited" -> AgentRunPhase.RATE_LIMITED.compactLabelResource()
        "reconnecting" -> AgentRunPhase.RECONNECTING.compactLabelResource()
        "canceling", "cancelling", "stopping", "interrupting", "正在取消" -> R.string.agclio_chat_run_status_canceling
        "analyzing", "analyzing results" -> R.string.agclio_chat_run_status_analyzing
        "continuing" -> R.string.agclio_chat_run_status_continuing
        "running hook" -> R.string.agclio_chat_run_status_hook
        "completed", "done", "finished", "success" -> AgentRunPhase.COMPLETED.compactLabelResource()
        "interrupted" -> AgentRunPhase.INTERRUPTED.compactLabelResource()
        "failed", "error" -> AgentRunPhase.FAILED.compactLabelResource()
        "canceled", "cancelled" -> AgentRunPhase.CANCELED.compactLabelResource()
        else -> null
    }
}

@Composable
private fun formatLocalizedRetryLabel(snapshot: AgentRunSnapshot, nowMs: Long): String {
    val base = stringResource(snapshot.phase.compactLabelResource())
    val remainSec = snapshot.retryAtEpochMs?.let { ((it - nowMs) / 1000L).coerceAtLeast(0L) }
    val attemptPart = when {
        snapshot.retryAttempt > 0 && snapshot.maxRetries > 0 -> "(${snapshot.retryAttempt}/${snapshot.maxRetries})"
        snapshot.retryAttempt > 0 -> "(#${snapshot.retryAttempt})"
        else -> null
    }
    val countdown = remainSec?.takeIf { it > 0L }?.let {
        stringResource(R.string.agclio_chat_run_status_retry_countdown, it)
    }
    return buildString {
        append(base)
        if (countdown != null) append(" · $countdown")
        if (attemptPart != null) append(" $attemptPart")
    }
}

/** Localized live status label formatter synced with the app's configured language. */
@Composable
fun localizedWorkingStatusLabel(
    snapshot: AgentRunSnapshot?,
    fallback: String,
    summarizeTools: Boolean = false,
): String {
    if (snapshot == null) return fallback
    if (snapshot.isCanceling) return stringResource(R.string.agclio_chat_run_status_canceling)
    if (
        (snapshot.phase == AgentRunPhase.RETRYING || snapshot.phase == AgentRunPhase.RATE_LIMITED) &&
        (snapshot.retryAtEpochMs != null || snapshot.retryAttempt > 0)
    ) {
        val retryAt = snapshot.retryAtEpochMs
        var nowMs by remember(retryAt) { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(retryAt) {
            if (retryAt == null) return@LaunchedEffect
            while (isActive && System.currentTimeMillis() < retryAt + 1000L) {
                nowMs = System.currentTimeMillis()
                delay(1000L)
            }
            nowMs = System.currentTimeMillis()
        }
        return formatLocalizedRetryLabel(snapshot, nowMs)
    }
    val hookName = snapshot.activeHookName
    val rawLabel = snapshot.label.trim()
    if (rawLabel.isNotEmpty() && rawLabel != snapshot.phase.defaultLabel() && rawLabel != snapshot.phase.compactLabel()) {
        val bgCount = BG_OBSERVING_COUNT_REGEX.matchEntire(rawLabel)?.groupValues?.get(1)?.toIntOrNull()
        val localized = when {
            rawLabel == "正在启动" -> stringResource(R.string.runtime_host_starting)
            rawLabel == "后台观察中" -> stringResource(R.string.agclio_chat_tool_action_background_observing)
            bgCount != null -> stringResource(R.string.agclio_chat_tool_action_background_observing_count, bgCount)
            rawLabel == "正在执行钩子" && !hookName.isNullOrBlank() ->
                stringResource(R.string.agclio_chat_run_status_hook_named, hookName)
            rawLabel == "正在执行钩子" -> stringResource(R.string.agclio_chat_run_status_hook)
            rawLabel == "正在执行指令" || rawLabel.startsWith("正在执行 /") ->
                stringResource(R.string.agclio_chat_run_status_slash_command)
            rawLabel == "分析结果中" -> stringResource(R.string.agclio_chat_run_status_analyzing)
            rawLabel == "继续执行中" -> stringResource(R.string.agclio_chat_run_status_continuing)
            else -> mapRawStatusLabelResource(rawLabel)?.let {
                stringResource(workingLabelResource(it, summarizeTools))
            }
        }
        if (localized != null) return localized
    }
    // The live row is system chrome. Unrecognized native status/detail stays in the
    // snapshot and trajectory; don't show it (or a provider enum) as an app phase.
    if (
        !hookName.isNullOrBlank() &&
        (snapshot.phase == AgentRunPhase.RUNNING_COMMAND || snapshot.phase == AgentRunPhase.WAITING_MODEL)
    ) {
        return stringResource(R.string.agclio_chat_run_status_hook_named, hookName)
    }
    val phaseLabel = stringResource(workingLabelResource(snapshot.phase.compactLabelResource(), summarizeTools))
    return if (snapshot.phase == AgentRunPhase.DELEGATING && snapshot.activeSubagentCount > 1) {
        "$phaseLabel (${snapshot.activeSubagentCount})"
    } else {
        phaseLabel
    }
}

/** Live turn status at the timeline tail when no active Trace group is hosting the live header. */
@Composable
fun AgentWorkingSpinner(modifier: Modifier = Modifier, snapshot: AgentRunSnapshot? = null) {
    val active = snapshot?.isActive ?: true
    val needsAttention = snapshot?.phase?.needsAttention == true
    val isAnimating = active && !needsAttention && !AgclioDesign.reducedMotion
    val label = localizedWorkingStatusLabel(snapshot, stringResource(R.string.agent_working_spinner_running))
    val foreground = workingForeground(active, snapshot?.presentationPhase)
    val sharedPhase = AppMotion.repeatingPhase(
        isAnimating,
        AppMotion.Durations.AGENT_LABEL_SHIMMER_CYCLE,
        "agent_working_shimmer"
    )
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
            imageVector = workingPhaseIcon(snapshot?.presentationPhase),
            contentDescription = null,
            tint = foreground,
            modifier = Modifier
                .size(AgclioDesign.sizes.agentExecutionIcon)
                .agentIconShimmer(active = isAnimating, color = foreground, phase = sharedPhase)
        )
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            DsRollingText(
                text = label,
                style = textStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.agentLabelShimmer(active = isAnimating, color = foreground, phase = sharedPhase)
            )
        }
    }
}

/** Draw-phase horizontal text shimmer using SrcIn so alpha modulation actually applies to glyph strokes. */
@Composable
fun Modifier.agentLabelShimmer(
    active: Boolean,
    color: Color,
    phase: State<Float>? = null,
): Modifier {
    val animate = active && !AgclioDesign.reducedMotion
    val shimmerPhase = phase ?: AppMotion.repeatingPhase(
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
        .drawWithCache {
            val halfBandPx = (size.width * 0.45f).coerceIn(24.dp.toPx(), 72.dp.toPx())
            val travelPx = size.width + halfBandPx * 2f
            val brush = Brush.linearGradient(
                colors = shimmerColors,
                start = Offset(-halfBandPx, 0f),
                end = Offset(halfBandPx, 0f)
            )
            onDrawWithContent {
                drawContent()
                val shift = shimmerPhase.value * travelPx - halfBandPx
                withTransform({ translate(left = shift) }) {
                    drawRect(
                        brush = brush,
                        topLeft = Offset(-shift, 0f),
                        size = size,
                        blendMode = BlendMode.SrcIn
                    )
                }
            }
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
    phase: State<Float>? = null,
): Modifier {
    val animate = active && !AgclioDesign.reducedMotion
    val shimmerPhase = phase ?: AppMotion.repeatingPhase(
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
        .drawWithCache {
            val span = size.maxDimension
            val band = span * 0.65f
            val travel = span * 2f + band * 2f
            val brush = Brush.linearGradient(
                colors = shimmerColors,
                start = Offset(-band, -band),
                end = Offset(band, band)
            )
            onDrawWithContent {
                drawContent()
                val shift = shimmerPhase.value * travel - band
                withTransform({ translate(left = shift, top = shift) }) {
                    drawRect(
                        brush = brush,
                        topLeft = Offset(-shift, -shift),
                        size = size,
                        blendMode = BlendMode.SrcIn
                    )
                }
            }
        }
}
