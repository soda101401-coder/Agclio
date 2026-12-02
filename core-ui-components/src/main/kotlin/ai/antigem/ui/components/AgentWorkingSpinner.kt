package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.theme.AppMotion
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.LocalReducedMotion
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos

/** A-style slender four-point star: 180-degree rotation and alternating arm lengths.
 * Fixed 16dp drawing area; animation state is read only in the drawing phase.
 */
@Composable
internal fun AgentWorkingGlyph(
    modifier: Modifier = Modifier,
    active: Boolean = true,
    runPhase: AgentRunPhase? = null
) {
    val color = if (active || runPhase != null) chatContentColors().runIndicator(runPhase, agentThinkingForeground()) else agentThinkingForeground()
    val animate = active && !LocalReducedMotion.current
    val progress = if (animate) {
        rememberInfiniteTransition(label = "agent_star").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(AppMotion.Durations.ACTIVITY_RING_CYCLE, easing = LinearEasing)),
            label = "agent_star_phase"
        )
    } else null
    val path = remember { Path() }
    Canvas(modifier.size(AntiGemDesign.sizes.agentExecutionIcon)) {
        val phase = progress?.value ?: 0f
        val stretch = ((1.0 - cos(phase * 2.0 * PI)) * 0.5).toFloat()
        val unit = size.minDimension / 24f
        val x = center.x
        val y = center.y
        val horizontal = 11f * unit
        val vertical = (11f - 3f * stretch) * unit
        val waist = (0.8f + 0.7f * stretch) * unit
        path.reset()
        path.moveTo(x, y - vertical)
        path.quadraticBezierTo(x + waist, y - waist, x + horizontal, y)
        path.quadraticBezierTo(x + waist, y + waist, x, y + vertical)
        path.quadraticBezierTo(x - waist, y + waist, x - horizontal, y)
        path.quadraticBezierTo(x - waist, y - waist, x, y - vertical)
        path.close()
        rotate(phase * 180f, pivot = center) {
            drawPath(path, color)
        }
    }
}

/** Fallback for a working turn that has no visible active execution group yet. */
@Composable
fun AgentWorkingSpinner(modifier: Modifier = Modifier, snapshot: AgentRunSnapshot? = null) {
    val active = snapshot?.isActive ?: true
    val label = snapshot?.phase?.compactLabel()
        ?: stringResource(R.string.agent_working_spinner_running)
    Row(
        modifier = modifier.padding(horizontal = AntiGemDesign.spacing.lg).fillMaxWidth().heightIn(min = AntiGemDesign.sizes.agentExecutionCompactRow).padding(horizontal = AntiGemDesign.spacing.md),
        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AgentWorkingGlyph(active = active && snapshot?.phase?.needsAttention != true, runPhase = snapshot?.phase)
        Text(label, color = if (active || snapshot?.phase != null) chatContentColors().runIndicator(snapshot?.phase, agentThinkingForeground()) else agentThinkingForeground(), fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}
