package ai.antigem.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.TurnUsageStats
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import java.util.Locale

internal fun formatTelemetryTokens(tokens: Long): String = when {
    tokens >= 1_000_000L -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0).replace(".0M", "M")
    tokens >= 1_000L -> String.format(Locale.US, "%.1fk", tokens / 1_000.0).replace(".0k", "k")
    else -> tokens.toString()
}

internal fun formatTelemetryTokens(tokens: Int): String = formatTelemetryTokens(tokens.toLong())

internal fun metricSourceLabel(source: MetricSource): String = when (source) {
    MetricSource.EXACT -> "实际"
    MetricSource.ESTIMATED -> "估算"
    MetricSource.LAST_KNOWN -> "最近已知"
    MetricSource.UNKNOWN -> "未知"
}

@Composable
internal fun metricSourceColor(source: MetricSource): Color = when (source) {
    MetricSource.EXACT -> MaterialTheme.colorScheme.onSurfaceVariant
    MetricSource.ESTIMATED -> AppColors.warning
    MetricSource.LAST_KNOWN -> AppColors.info
    MetricSource.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
internal fun MetricSourceBadge(
    source: MetricSource,
    modifier: Modifier = Modifier
) {
    val tint = metricSourceColor(source)
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(4.dp),
        color = tint.copy(alpha = 0.12f)
    ) {
        Text(
            text = metricSourceLabel(source),
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            color = tint,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
        )
    }
}

/**
 * Minimal developer-tool context indicator near the chat composer:
 * a single compact ring + neutral monospace occupancy text (e.g. `◯ 13.0k / 256k`).
 * No card background, no horizontal bar, no duplicated turn input/output/cache counts.
 */
@Composable
fun ContextUsageStrip(
    contextState: ContextWindowState,
    turnUsage: TurnUsageStats? = null,
    sessionUsage: SessionUsageSummary = SessionUsageSummary.EMPTY,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val fraction = contextState.usageFraction
    val trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
    val ringColor = when {
        contextState.isCompacting -> AppColors.warning
        fraction != null && fraction >= 0.90f -> AppColors.danger
        fraction != null && fraction >= 0.75f -> AppColors.warning
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val labelText = when {
        contextState.isCompacting -> "正在压缩上下文…"
        contextState.currentTokens.isKnown && contextState.maxContextTokens.isKnown -> {
            val used = contextState.currentTokens.value ?: 0
            val max = contextState.maxContextTokens.value ?: 0
            "${formatTelemetryTokens(used)} / ${formatTelemetryTokens(max)}"
        }
        contextState.currentTokens.isKnown -> {
            val used = contextState.currentTokens.value ?: 0
            formatTelemetryTokens(used)
        }
        else -> return
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Canvas(modifier = Modifier.size(13.dp)) {
            val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round)
            drawArc(
                color = trackColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                style = stroke
            )
            val sweep = ((fraction ?: 0.25f) * 360f).coerceIn(18f, 360f)
            drawArc(
                color = ringColor,
                startAngle = -90f,
                sweepAngle = sweep,
                useCenter = false,
                style = stroke
            )
        }
        Text(
            text = labelText,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            color = if (contextState.isCompacting || (fraction != null && fraction >= 0.75f)) {
                ringColor
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
