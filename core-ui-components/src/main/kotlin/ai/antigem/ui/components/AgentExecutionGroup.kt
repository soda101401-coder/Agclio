package ai.antigem.ui.components

import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow

/**
 * One contiguous group of execution records. The timeline owns ordering and grouping;
 * this presentation never merges events across text, user requests or approval boundaries.
 * Existing tool cards, child tasks and approval panels can be supplied as content.
 */
@Composable
fun AgentExecutionGroup(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    leading: @Composable () -> Unit = { DsIcon(DsIconKind.Terminal) },
    compact: Boolean = false,
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    DsGroupedCard(modifier = modifier) {
        DsDisclosureHeader(
            title = title, expanded = expanded, onToggle = onToggle, summary = summary,
            modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.xs),
            leading = leading, compact = compact
        )
        if (content != null) DsExpandableContent(expanded) {
            Column(
                Modifier.fillMaxWidth().padding(
                    start = AntiGemDesign.spacing.md, end = AntiGemDesign.spacing.md,
                    bottom = AntiGemDesign.spacing.md
                ),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs),
                content = content
            )
        }
    }
}

/** Inline, quiet thinking summary; the host decides auto-expansion and preserves user overrides. */
@Composable
fun AgentThinkingDisclosure(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Column(modifier.fillMaxWidth()) {
        DsDisclosureHeader(title, expanded, onToggle, compact = true)
        DsExpandableContent(expanded) {
            Box(Modifier.padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.xs)) { content() }
        }
    }
}

/** Concise operation row for the grouped view. Detail can open the existing tool record. */
@Composable
fun AgentExecutionStepRow(
    title: String,
    detail: String?,
    status: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    onOpen: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    if (onOpen != null) {
        DsCompactRow(
            title = title, subtitle = detail, onClick = onOpen, modifier = modifier,
            leading = status, trailing = { DsIcon(DsIconKind.More, tint = colors.onSurfaceVariant) }
        )
    } else {
        Row(
            modifier.fillMaxWidth().heightIn(min = AntiGemDesign.sizes.touchTarget)
                .padding(horizontal = AntiGemDesign.spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(AntiGemDesign.iconSizes.lg), contentAlignment = Alignment.Center) { status() }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xxs)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!detail.isNullOrBlank()) Text(detail, style = AntiGemDesign.typography.rowSubtitle,
                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
