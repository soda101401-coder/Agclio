package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.MaterialTheme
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
    val reducedMotion = AntiGemDesign.reducedMotion
    val animate = active && !reducedMotion
    val progress = AppMotion.repeatingPhase(animate, 1900, "agent_breath_dot")
    Canvas(modifier.size(AntiGemDesign.sizes.agentExecutionIcon)) {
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
    val isAnimating = active && !needsAttention && !AntiGemDesign.reducedMotion
    val label = snapshot?.effectiveLabel
        ?: stringResource(R.string.agent_working_spinner_running)
    val foreground = workingForeground(active, snapshot?.phase)
    val shimmerPhase = AppMotion.repeatingPhase(isAnimating, 2100, "agent_label_shimmer")
    val textStyle = if (isAnimating && shimmerPhase != null) {
        val shift = (shimmerPhase.value * 2.4f - 0.7f) * 260f
        TextStyle(
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            brush = Brush.linearGradient(
                colors = listOf(
                    foreground.copy(alpha = 0.46f),
                    foreground.copy(alpha = 0.98f),
                    foreground.copy(alpha = 0.46f)
                ),
                start = Offset(shift - 120f, 0f),
                end = Offset(shift + 120f, 0f)
            )
        )
    } else {
        TextStyle(
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = foreground
        )
    }
    Row(
        modifier = modifier
            .padding(horizontal = AntiGemDesign.spacing.lg)
            .fillMaxWidth()
            .heightIn(min = AntiGemDesign.sizes.agentExecutionCompactRow)
            .padding(horizontal = AntiGemDesign.spacing.md),
        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AgentWorkingGlyph(active = active && !needsAttention, runPhase = snapshot?.phase)
        Column(Modifier.weight(1f)) {
            Text(text = label, style = textStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            snapshot?.targetObject?.trim()?.takeIf { it.isNotBlank() && it != label }?.let { target ->
                Text(text = target, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
