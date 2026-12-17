package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow

/** Shared foreground for the compact working glyph and its label, matching the active ChatContentColors palette. */
@Composable
private fun workingForeground(active: Boolean, phase: AgentRunPhase?) =
    if (active) chatContentColors().runIndicator(phase, agentThinkingForeground(true)) else agentThinkingForeground(false)

/** Breathing halo dot indicator (Scheme 1), tinted by the current chat status palette.
 * Fixed 16dp drawing area; animation state is read only in the drawing phase.
 */
@Composable
internal fun AgentWorkingGlyph(
    modifier: Modifier = Modifier,
    active: Boolean = true,
    runPhase: AgentRunPhase? = null
) {
    val color = workingForeground(active, runPhase)
    val reducedMotion = AgclioDesign.reducedMotion
    val animate = active && !reducedMotion
    val progress = AppMotion.repeatingPhase(animate, AppMotion.Durations.AGENT_BREATH_DOT_CYCLE, "agent_breath_dot")
    Canvas(modifier.size(AgclioDesign.sizes.agentExecutionIcon)) {
        val phase = progress?.value ?: 0f
        val baseRadius = size.minDimension * 0.22f
        if (animate) {
            // Outer halo expands smoothly with cubic-out ease during the first 68% of the cycle.
            val haloT = (phase / 0.68f).coerceIn(0f, 1f)
            val easedHalo = 1f - (1f - haloT).pow(3)
            val haloAlpha = (1f - easedHalo) * 0.42f
            if (haloAlpha > 0.005f) {
                val haloRadius = baseRadius * (0.95f + 1.55f * easedHalo)
                drawCircle(
                    color = color.copy(alpha = haloAlpha),
                    radius = haloRadius,
                    center = center
                )
            }
            // Inner core breathes symmetrically via cosine wave.
            val breath = ((1.0 - cos(phase * 2.0 * PI)) * 0.5).toFloat()
            val coreScale = 0.88f + 0.18f * breath
            val coreAlpha = 0.76f + 0.24f * breath
            drawCircle(
                color = color.copy(alpha = coreAlpha),
                radius = baseRadius * coreScale,
                center = center
            )
        } else {
            drawCircle(
                color = color.copy(alpha = if (active) 0.92f else 0.75f),
                radius = baseRadius,
                center = center
            )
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
        color = foreground
    )
    Row(
        modifier = modifier
            .padding(horizontal = AgclioDesign.spacing.lg)
            .fillMaxWidth()
            .heightIn(min = AgclioDesign.sizes.agentExecutionCompactRow)
            .padding(horizontal = AgclioDesign.spacing.md),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AgentWorkingGlyph(active = active && !needsAttention, runPhase = snapshot?.phase)
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            Text(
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
internal fun Modifier.agentLabelShimmer(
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
