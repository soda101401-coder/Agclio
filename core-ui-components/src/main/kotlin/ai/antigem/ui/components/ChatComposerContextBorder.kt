package ai.antigem.ui.components

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun Modifier.composerContextBorder(
    contextState: ai.antigem.domain.model.ContextWindowState,
    cornerRadius: Dp,
    atTop: Boolean,
    insetFromGlow: Boolean
): Modifier {
    val current = contextState.currentTokens.value
    val threshold = contextState.autoCompactionThresholdTokens.value
    val rawFraction = contextState.usageFraction
        ?: if (current != null && threshold != null && threshold > 0) {
            current.toFloat() / threshold.toFloat()
        } else null

    // Preserve the actual fraction; an unknown value has no filled progress.
    val knownFraction = rawFraction?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
    val targetFraction = knownFraction ?: 0f

    val trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    val normalColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    val warningColor = ai.antigem.theme.AppColors.warning
    val criticalColor = ai.antigem.theme.AppColors.danger

    val isCritical = contextState.isCompacting ||
        (threshold != null && current != null && current >= threshold) ||
        (knownFraction != null && knownFraction >= 0.90f)
    val isWarning = !isCritical && (
        (threshold != null && current != null && current >= (threshold * 0.85f).toInt()) ||
            (knownFraction != null && knownFraction >= 0.75f)
        )

    val targetColor = when {
        isCritical -> criticalColor
        isWarning -> warningColor
        else -> normalColor
    }

    val animatedFraction = animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
        label = "composer_context_fraction"
    )
    val animatedColor = animateColorAsState(
        targetValue = targetColor,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
        label = "composer_context_color"
    )

    return drawWithCache {
        val strokeWidth = 2.dp.toPx()
        val inset = if (insetFromGlow) 3.dp.toPx() else strokeWidth / 2f
        val left = inset
        val right = size.width - inset
        val top = inset
        val bottom = size.height - inset
        val radius = (cornerRadius.toPx() - inset).coerceAtMost(
            minOf(right - left, bottom - top) / 2f
        )
        val path = if (radius > 0f) {
            // 75° of each corner, mirrored vertically for the bottom position.
            Path().apply {
                if (atTop) {
                    arcTo(Rect(left, top, left + 2 * radius, top + 2 * radius), 195f, 75f, true)
                    lineTo(right - radius, top)
                    arcTo(Rect(right - 2 * radius, top, right, top + 2 * radius), 270f, 75f, false)
                } else {
                    arcTo(Rect(left, bottom - 2 * radius, left + 2 * radius, bottom), 165f, -75f, true)
                    lineTo(right - radius, bottom)
                    arcTo(Rect(right - 2 * radius, bottom - 2 * radius, right, bottom), 90f, -75f, false)
                }
            }
        } else null
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round)
        val measure = path?.let { p -> PathMeasure().apply { setPath(p, false) } }
        val segment = Path()
        onDrawWithContent {
            drawContent()
            if (path == null || measure == null) return@onDrawWithContent
            drawPath(path, trackColor, style = stroke)
            val fraction = animatedFraction.value.coerceIn(0f, 1f)
            if (knownFraction != null && fraction > 0f) {
                segment.reset()
                measure.getSegment(0f, measure.length * fraction, segment, true)
                drawPath(segment, animatedColor.value, style = stroke)
            }
        }
    }
}
