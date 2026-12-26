package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height

/**
 * Top status summary card for data-backed settings hubs (Runtime, Codex, DSH, Checkpoints).
 * Uses a single borderless grouped surface and Agclio's existing theme tokens.
 */
@Composable
fun DsStatusHeroCard(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    statusLabel: String? = null,
    tone: DsStatusTone = DsStatusTone.NEUTRAL,
    lifecycleDot: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    containerColor: Color = dsGroupedCardColor(),
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    val isDark = isAppInDarkTheme()
    val readableOnSurface = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface)
    val readableMuted = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurfaceVariant)
    val statusColor = dsStatusContentColor(tone)
    val cardShape = DsSquircleShape(AgclioDesign.radii.cardGroup)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .dsSurfaceInnerRim(
                shape = cardShape,
                tier = DsSurfaceRimTier.TACTILE,
                enabled = containerColor.alpha > 0.01f,
            ),
        shape = cardShape,
        color = containerColor,
        contentColor = readableOnSurface,
        border = null,
        tonalElevation = AgclioDesign.elevation.flat,
        shadowElevation = dsStaticCardShadow(isDark, containerColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AgclioDesign.spacing.cardPadding),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                if (leading != null) {
                    leading()
                } else if (statusLabel == null) {
                    Box(
                        modifier = Modifier
                            .size(AgclioDesign.spacing.sm)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = readableOnSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = readableMuted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (!statusLabel.isNullOrBlank()) {
                    DsStatusPill(
                        label = statusLabel,
                        tone = tone,
                        lifecycleDot = lifecycleDot
                    )
                }
                if (trailing != null) {
                    trailing()
                }
            }
            if (content != null) {
                content()
            }
        }
    }
}

/** Immutable data item for a single tile inside [DsMetricTileRow]. */
data class DsMetricTileData(
    val label: String,
    val value: String,
    val caption: String? = null,
    val tone: DsStatusTone = DsStatusTone.NEUTRAL
)

/**
 * Clean 2-column KPI tile grid for 2-4 real runtime metrics.
 * Defaults to [dsGroupedCanvasColor] so tiles sit crisply inside [DsStatusHeroCard];
 * pass [dsGroupedCardColor] when placed directly on the page canvas.
 */
@Composable
fun DsMetricTileRow(
    items: List<DsMetricTileData>,
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCanvasColor()
) {
    if (items.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        items.chunked(2).forEach { rowItems ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                rowItems.forEach { item ->
                    DsDashboardMetricTile(
                        item = item,
                        containerColor = containerColor,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                }
                if (rowItems.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun DsDashboardMetricTile(
    item: DsMetricTileData,
    containerColor: Color,
    modifier: Modifier = Modifier
) {
    val readableOnSurface = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface)
    val readableMuted = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurfaceVariant)
    val valueColor = if (item.tone == DsStatusTone.NEUTRAL) {
        readableOnSurface
    } else {
        dsReadableForeground(containerColor, dsStatusContentColor(item.tone), 3f)
    }
    Surface(
        modifier = modifier,
        color = containerColor,
        contentColor = readableOnSurface,
        shape = RoundedCornerShape(AgclioDesign.radii.md),
        border = null,
        tonalElevation = AgclioDesign.elevation.flat
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Text(
                text = item.label,
                style = MaterialTheme.typography.labelMedium,
                color = readableMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = item.value,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFeatureSettings = "tnum",
                    fontWeight = FontWeight.SemiBold
                ),
                color = valueColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            if (!item.caption.isNullOrBlank()) {
                Text(
                    text = item.caption,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = readableMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
