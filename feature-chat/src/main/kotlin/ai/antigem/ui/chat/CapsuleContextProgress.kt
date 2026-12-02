package ai.antigem.ui.chat

import ai.antigem.domain.model.ContextWindowState
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/** A passive context meter follows the entire capsule outline; the whole capsule owns the gesture. */
@Composable
internal fun Modifier.capsuleContextProgress(state: ContextWindowState): Modifier {
    val current = state.currentTokens.value
    val threshold = state.autoCompactionThresholdTokens.value?.takeIf { it > 0 }
    val fraction = state.usageFraction ?: 0f
    val target = when {
        state.isCompacting -> AppColors.warning
        fraction >= .90f || (current != null && threshold != null && current >= threshold) -> AppColors.danger
        fraction >= .75f || (current != null && threshold != null && current >= threshold * .85f) -> AppColors.warning
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .8f)
    }
    val reduced = AntiGemDesign.reducedMotion
    val progress by animateFloatAsState(fraction, AppMotion.standardTween(AppMotion.Durations.NORMAL, reduced), label = "capsule_context_progress")
    val color by animateColorAsState(target, AppMotion.standardTween(AppMotion.Durations.FAST, reduced), label = "capsule_context_color")
    return drawWithCache {
        val inset = 1.5.dp.toPx()
        val h = size.height - 2 * inset
        val w = size.width - 2 * inset
        if (h <= 0f || w < h) return@drawWithCache onDrawWithContent { drawContent() }
        val r = h / 2
        val y = inset + h
        val path = Path().apply {
            arcTo(Rect(inset, inset, inset + h, y), 180f, -90f, true)
            lineTo(inset + w - r, y)
            arcTo(Rect(inset + w - h, inset, inset + w, y), 90f, -90f, false)
            arcTo(Rect(inset + w - h, inset, inset + w, y), 0f, -90f, false)
            lineTo(inset + r, inset)
            arcTo(Rect(inset, inset, inset + h, y), 270f, -90f, false)
            close()
        }
        val measure = PathMeasure().apply { setPath(path, false) }
        val part = Path()
        val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        onDrawWithContent {
            drawContent()
            val fill = progress.coerceIn(0f, 1f)
            if (fill > 0f) {
                part.reset()
                measure.getSegment(0f, measure.length * fill, part, true)
                drawPath(part, color, style = stroke)
            }
        }
    }
}
