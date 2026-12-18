package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsRollingText
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.sin

/** Exact 24x24 silhouette from core-ui-resources/src/main/assets/marks/gemini.svg. */
private const val GEMINI_SPARK_SVG_PATH =
    "M20.616 10.835a14.147 14.147 0 01-4.45-3.001 14.111 14.111 0 01-3.678-6.452.503.503 0 00-.975 0 14.134 14.134 0 01-3.679 6.452 14.155 14.155 0 01-4.45 3.001c-.65.28-1.318.505-2.002.678a.502.502 0 000 .975c.684.172 1.35.397 2.002.677a14.147 14.147 0 014.45 3.001 14.112 14.112 0 013.679 6.453.502.502 0 00.975 0c.172-.685.397-1.351.677-2.003a14.145 14.145 0 013.001-4.45 14.113 14.113 0 016.453-3.678.503.503 0 000-.975 13.245 13.245 0 01-2.003-.678z"

private val GeminiSparkBasePath by lazy {
    PathParser().parsePathString(GEMINI_SPARK_SVG_PATH).toPath()
}

/** Shared foreground for live turn status indicators and labels, matching ChatContentColors. */
@Composable
private fun workingForeground(active: Boolean, phase: AgentRunPhase?) =
    if (active) chatContentColors().runIndicator(phase, agentThinkingForeground(true)) else agentThinkingForeground(false)

/**
 * Full-bodied 4-point Gemini sparkle for the single live tail status row, using the repo's exact marks/gemini.svg path.
 * Performs a smooth elastic 90-degree quarter-turn with gentle bloom (3.2s cycle); static when reduced motion or attention is active.
 */
@Composable
internal fun AgentWorkingSpark(
    modifier: Modifier = Modifier,
    active: Boolean = true,
    runPhase: AgentRunPhase? = null,
) {
    val color = workingForeground(active, runPhase)
    val animate = active && !AgclioDesign.reducedMotion
    val progress = AppMotion.repeatingPhase(
        animate,
        AppMotion.Durations.AGENT_SPARK_CYCLE,
        "agent_working_spark"
    )
    Canvas(modifier.size(AgclioDesign.sizes.agentExecutionIcon)) {
        val t = if (animate) (progress?.value ?: 0f) else 0f
        val halfT = (t * 2f) % 1f
        val easedTurn = if (halfT < 0.72f) {
            val u = halfT / 0.72f
            val inv = 1f - u
            1f - inv * inv * inv * (1f - 0.14f * sin(u * PI).toFloat())
        } else {
            1f
        }
        val baseTurn = if (t < 0.5f) 0f else 90f
        val degrees = if (animate) baseTurn + easedTurn * 90f else 0f
        val bloom = if (animate) sin(halfT * PI).toFloat().coerceAtLeast(0f) else 0f
        val breathScale = if (animate) 0.90f + 0.14f * bloom else 1f
        val alpha = if (animate) 0.78f + 0.22f * bloom else if (active) 0.92f else 0.72f

        val fitScale = (size.minDimension / 24f) * breathScale
        rotate(degrees = degrees, pivot = center) {
            translate(left = center.x - 12f, top = center.y - 12f) {
                scale(scale = fitScale, pivot = Offset(12f, 12f)) {
                    drawPath(path = GeminiSparkBasePath, color = color.copy(alpha = alpha))
                }
            }
        }
    }
}

/** Live turn status at the timeline tail, independent of historical execution groups and plans. */
@Composable
fun AgentWorkingSpinner(modifier: Modifier = Modifier, snapshot: AgentRunSnapshot? = null) {
    val active = snapshot?.isActive ?: true
    val needsAttention = snapshot?.phase?.needsAttention == true
    val isAnimating = active && !needsAttention && !AgclioDesign.reducedMotion
    // Keep tool details in the execution history, while honoring explicit run labels and retry/subagent counts.
    val label = when {
        snapshot == null -> stringResource(R.string.agent_working_spinner_running)
        snapshot.label.isNotBlank() -> snapshot.label
        snapshot.phase == AgentRunPhase.RETRYING && snapshot.retryAttempt > 0 -> {
            if (snapshot.maxRetries > 0) "${snapshot.phase.defaultLabel()} (${snapshot.retryAttempt}/${snapshot.maxRetries})"
            else "${snapshot.phase.defaultLabel()} (#${snapshot.retryAttempt})"
        }
        snapshot.phase == AgentRunPhase.DELEGATING && snapshot.activeSubagentCount > 1 ->
            "${snapshot.phase.defaultLabel()} (${snapshot.activeSubagentCount})"
        else -> snapshot.effectiveLabel
    }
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
        AgentWorkingSpark(active = active && !needsAttention, runPhase = snapshot?.phase)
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
