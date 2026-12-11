package ai.antigem.ui.designsystem

import ai.antigem.theme.AntiGemDesign
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow

/**
 * Fixed header and optional footer around a bounded content area. Use the host's original
 * renderer and scroll state. Apply safe drawing/IME insets once at the outermost owner.
 */
@Composable
fun DsPageFrame(
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCanvasColor(),
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    insets: WindowInsets = WindowInsets.safeDrawing,
    header: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    Surface(modifier.fillMaxSize(), color = containerColor, contentColor = contentColor) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(insets)) {
            header?.invoke()
            Box(Modifier.weight(1f).fillMaxWidth(), content = content)
            footer?.invoke()
        }
    }
}

/** One data tile; caller supplies formatted, localized value and provenance. */
@Composable
fun DsMetricTile(label: String, value: String, modifier: Modifier = Modifier, detail: String? = null) {
    Surface(modifier = modifier, color = dsGroupedCanvasColor(),
        shape = RoundedCornerShape(AntiGemDesign.radii.md)) {
        Column(Modifier.padding(AntiGemDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Null/invalid fraction is unknown, never a fabricated zero. Tone comes from provider policy. */
@Composable
fun DsMetricBar(
    label: String,
    value: String,
    fraction: Float?,
    modifier: Modifier = Modifier,
    tone: DsStatusTone = DsStatusTone.NEUTRAL
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
        ) {
            Text(
                text = label,
                modifier = Modifier.weight(1f),
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = AntiGemDesign.typography.rowSubtitle.copy(fontFeatureSettings = "tnum"),
                color = if (tone == DsStatusTone.NEUTRAL) MaterialTheme.colorScheme.onSurface else dsStatusContentColor(tone),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (fraction != null && fraction.isFinite() && fraction in 0f..1f) DsProgress(fraction, tone = tone)
    }
}
