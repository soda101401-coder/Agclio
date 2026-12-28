package com.agclio.ui.chat

import com.agclio.ui.designsystem.DsRoundedIcons

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agclio.data.remote.SlashCommandItem
import com.agclio.theme.AgclioDesign

@androidx.annotation.StringRes
private fun groupTitle(type: String): Int = when (type) {
    "app" -> R.string.main_ui_opens_in_the_app
    "command" -> R.string.main_ui_commands
    "custom" -> R.string.main_ui_custom_commands
    else -> R.string.main_ui_skills_plugins
}

private fun commandIcon(item: SlashCommandItem): ImageVector = when {
    item.type == "app" -> DsRoundedIcons.External
    item.type == "custom" -> DsRoundedIcons.Command
    item.type == "plugin" || item.pluginName != null -> DsRoundedIcons.Extensions
    item.type == "command" -> DsRoundedIcons.Terminal
    else -> DsRoundedIcons.Bolt
}

/**
 * The `/` command picker above the input: commands grouped by kind, each with its argument hint and description.
 * [runsOnTap] tells whether a tap runs the command right away (shown as "runs") or puts it in the input.
 */
@Composable
fun SlashCommandOverlay(
    items: List<SlashCommandItem>,
    query: String,
    runsOnTap: (SlashCommandItem) -> Boolean,
    onPick: (SlashCommandItem) -> Unit,
    modifier: Modifier = Modifier,
    agent: com.agclio.domain.model.AgentKind? = null
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val order = listOf("command", "app", "custom")
    val grouped = items.groupBy { if (it.type in order) it.type else "skill" }
        .toList()
        .sortedBy { (type, _) -> order.indexOf(type).let { if (it < 0) order.size else it } }

    com.agclio.ui.designsystem.DsFloatingPopover(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(0.dp),
        backdrop = false,
        elasticPress = false
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
            contentPadding = PaddingValues(vertical = 6.dp)
        ) {
            grouped.forEach { (type, list) ->
                item(key = "h_$type") {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            stringResource(groupTitle(type)).uppercase(),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            modifier = Modifier.weight(1f)
                        )
                        Text("${list.size}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f))
                    }
                }
                items(list, key = { "${it.type}_${it.command}_${it.path}" }) { item ->
                    SlashRow(item, slashCommandPresentation(context, agent, item), query, runsOnTap(item)) { onPick(item) }
                }
            }
        }
    }
}

@Composable
private fun SlashRow(item: SlashCommandItem, presentation: SlashCommandPresentation, query: String, runs: Boolean, onClick: () -> Unit) {
    val title = listOfNotNull(item.command, presentation.label).joinToString(" · ")
    val subtitle = listOf(item.argumentHint, presentation.description).filter { it.isNotBlank() }.joinToString("  ")
    val highlightRanges = if (query.isBlank()) emptyList() else ComposerFuzzyMatcher.match(query, title)?.titleRanges.orEmpty()
    val tag = item.pluginName ?: when {
        item.type == "app" -> stringResource(R.string.slash_action_open)
        runs -> stringResource(R.string.slash_action_run)
        else -> null
    }
    com.agclio.ui.designsystem.DsCompactRow(
        title = title, subtitle = subtitle.takeIf { it.isNotBlank() }, onClick = onClick,
        titleHighlightRanges = highlightRanges,
        leading = {
            Icon(commandIcon(item), contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(DsRoundedIcons.fileTreeSize))
        },
        trailing = tag?.let { label -> {
            Text(label, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        } }
    )
}
