package ai.antigem.ui.components

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Neutral foreground for thinking and the animated working row, independent of accent color. */
@Composable
internal fun agentThinkingForeground(): Color =
    if (isAppInDarkTheme()) Color(0xFFA6A6A6) else Color(0xFF696969)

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
    headerContentColor: Color? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    Column(modifier.fillMaxWidth()) {
        DsDisclosureHeader(
            title = title, expanded = expanded, onToggle = onToggle, summary = summary,
            modifier = Modifier,
            leading = leading, compact = compact, contentColor = headerContentColor,
            minHeight = if (compact) 30.dp else 36.dp
        )
        if (content != null) DsExpandableContent(expanded) {
            Column(
                Modifier.fillMaxWidth().padding(
                    start = AntiGemDesign.spacing.md, end = AntiGemDesign.spacing.xs,
                    bottom = AntiGemDesign.spacing.xxs
                ),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs),
                content = content
            )
        }
    }
}

/** A compact execution card; the host decides expansion and preserves user overrides. */
@Composable
fun AgentThinkingDisclosure(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    content: @Composable () -> Unit
) {
    val foreground = agentThinkingForeground()
    AgentExecutionGroup(
        title = title,
        expanded = expanded,
        onToggle = onToggle,
        modifier = modifier,
        leading = { AgentWorkingGlyph(active = isStreaming) },
        compact = true,
        headerContentColor = foreground
    ) {
        content()
    }
}
