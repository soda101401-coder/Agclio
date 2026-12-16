package ai.antigem.ui.components

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsStatusContentColor
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import ai.antigem.ui.designsystem.DsSpacedColumn

/**
 * Shared request surface for approval and questions, placed above the composer by its existing
 * host. Does not interpret permission modes, select defaults, submit answers or manage the queue.
 */
@Composable
fun AgentRequestFrame(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    counter: String? = null,
    icon: ImageVector? = null,
    tone: DsStatusTone = DsStatusTone.NEUTRAL,
    actions: @Composable ColumnScope.() -> Unit = {},
    headerTrailing: (@Composable () -> Unit)? = null,
    iconColor: Color? = null,
    sourceBadge: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val trimmedTitle = title.trim()
    val cleanedSubtitleLines = subtitle
        ?.lines()
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() && !it.equals(trimmedTitle, ignoreCase = true) }
        ?.distinctBy { it.lowercase() }
        .orEmpty()

    val explicitBadge = sourceBadge?.trim()?.takeIf { it.isNotEmpty() && !it.equals(trimmedTitle, ignoreCase = true) }
    val promotedBadge = if (explicitBadge == null && cleanedSubtitleLines.isNotEmpty() && isShortSourceLabel(cleanedSubtitleLines.first())) {
        cleanedSubtitleLines.first()
    } else {
        null
    }
    val resolvedBadge = explicitBadge ?: promotedBadge
    val bodySubtitle = (if (promotedBadge != null) cleanedSubtitleLines.drop(1) else cleanedSubtitleLines)
        .filter { !it.equals(resolvedBadge, ignoreCase = true) }
        .joinToString("\n")
        .takeIf { it.isNotBlank() }

    DsGroupedCard(modifier = modifier) {
        DsSpacedColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            verticalSpacing = AgclioDesign.spacing.md
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    if (icon != null) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = iconColor ?: dsStatusContentColor(tone),
                            modifier = Modifier.size(AgclioDesign.iconSizes.md)
                        )
                    }
                    Text(
                        text = trimmedTitle,
                        modifier = Modifier.weight(1f),
                        style = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (resolvedBadge != null) {
                        DsStatusPill(label = resolvedBadge)
                    }
                    if (!counter.isNullOrBlank()) {
                        Text(
                            text = counter,
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    headerTrailing?.invoke()
                }
                if (bodySubtitle != null) {
                    Text(
                        text = bodySubtitle,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            DsHairlineDivider()
            content()
            actions()
        }
    }
}

private fun isShortSourceLabel(text: String): Boolean {
    if (text.length !in 1..24) return false
    if (text.contains("秒后")) return false
    return text.none { it in ".,。?？!！:：;；" }
}
