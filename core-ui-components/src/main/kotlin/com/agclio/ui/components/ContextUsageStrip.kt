package com.agclio.ui.components

import com.agclio.theme.AgclioDesign
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agclio.domain.model.MetricSource
import com.agclio.theme.AppColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun formatTelemetryTokens(tokens: Long): String = when {
    tokens >= 1_000_000L -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0).replace(".0M", "M")
    tokens >= 1_000L -> String.format(Locale.US, "%.1fk", tokens / 1_000.0).replace(".0k", "k")
    else -> tokens.toString()
}

internal fun formatTelemetryTokens(tokens: Int): String = formatTelemetryTokens(tokens.toLong())

internal fun formatTelemetryDuration(ms: Long, unknownNonPositive: Boolean = false): String = when {
    unknownNonPositive && ms <= 0L -> "未知"
    ms < 1000 -> "$ms 毫秒"
    ms < 60_000 -> {
        val sec = ms / 1000.0
        if (sec >= 10.0) "${sec.toInt()} 秒" else String.format(Locale.US, "%.1f 秒", sec)
    }
    else -> "${ms / 60_000} 分 ${(ms % 60_000) / 1000} 秒"
}

internal fun formatTelemetryTime(ms: Long): String {
    if (ms <= 0L) return ""
    return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))
}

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
    val badgeShape = RoundedCornerShape(AgclioDesign.radii.xs)
    Box(
        modifier = modifier
            .clip(badgeShape)
            .background(tint.copy(alpha = 0.12f), badgeShape)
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
