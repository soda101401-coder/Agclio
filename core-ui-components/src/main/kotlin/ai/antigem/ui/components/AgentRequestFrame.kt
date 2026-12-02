package ai.antigem.ui.components

import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector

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
    iconColor: androidx.compose.ui.graphics.Color? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    DsGroupedCard(modifier = modifier) {
        Column(
            Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                if (icon != null) androidx.compose.material3.Icon(icon, null,
                    tint = iconColor ?: dsStatusContentColor(tone), modifier = Modifier.size(AntiGemDesign.iconSizes.lg))
                Text(title, Modifier.weight(1f), style = AntiGemDesign.typography.rowTitle,
                    color = iconColor ?: MaterialTheme.colorScheme.onSurface)
                if (counter != null) Text(counter, style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                headerTrailing?.invoke()
            }
            if (!subtitle.isNullOrBlank()) Text(subtitle, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
            actions()
        }
    }
}
