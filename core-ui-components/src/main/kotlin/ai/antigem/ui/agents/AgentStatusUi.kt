package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One agent's health: drives the split status dot, its popup, the accounts dialog and the empty chat. */
data class AgentStatusEntry(
    val agent: AgentKind,
    val label: String,
    val color: Color,
    val detail: String? = null,
    val action: AgentStatusAction? = null,
    /** Transitional (starting, checking, signing in): the dot pulses. */
    val pending: Boolean = false,
    val isReady: Boolean = false,
    val isSignedOut: Boolean = false,
    val secondaryAction: AgentStatusAction? = null
)

class AgentStatusAction(val label: String, val onClick: () -> Unit)

/**
 * Connection dot for up to three agents, one slice each in the order given (Antigravity, Claude Code, OpenCode):
 * one agent is a solid dot, two are an upper and a lower half, three are thirds (top, lower right, lower left).
 * Agents in the same state draw one solid dot.
 */
@Composable
fun AgentStatusDot(colors: List<Color>, modifier: Modifier = Modifier, size: Dp = 11.dp, pulsing: Boolean = false) {
    val alpha = AppMotion.statusPulseAlpha(pulsing)
    val slices = colors.ifEmpty { listOf(MaterialTheme.colorScheme.onSurfaceVariant) }
    Canvas(modifier.size(size).graphicsLayer { this.alpha = alpha?.value ?: 1f }) {
        when {
            slices.distinct().size == 1 -> drawCircle(slices.first())
            slices.size == 2 -> {
                drawArc(slices[0], startAngle = 180f, sweepAngle = 180f, useCenter = true)
                drawArc(slices[1], startAngle = 0f, sweepAngle = 180f, useCenter = true)
            }
            else -> {
                // the first slice is centred on top (-90°), then clockwise
                val sweep = 360f / slices.size
                slices.forEachIndexed { i, c -> drawArc(c, startAngle = -90f - sweep / 2 + i * sweep, sweepAngle = sweep, useCenter = true) }
            }
        }
    }
}

/** One agent row: mark, name, state, detail and its action. */
@Composable
fun AgentStatusRow(entry: AgentStatusEntry, modifier: Modifier = Modifier, onActionDone: () -> Unit = {}) {
    val statusTextColor = if (entry.isReady || entry.pending) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        entry.color
    }
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        AgentMark(entry.agent, size = 34.dp, statusColor = if (entry.isReady) null else statusTextColor)
        Spacer(Modifier.width(AgclioDesign.spacing.listItemGap))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                Text(
                    text = entry.agent.label(),
                    style = AgclioDesign.typography.sectionTitle.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                DsStatusPill(label = entry.label, dotColor = entry.color)
            }
            entry.detail?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        entry.action?.let { action ->
            Spacer(Modifier.width(AgclioDesign.spacing.sm))
            DsButton(
                text = action.label,
                kind = DsButtonKind.TEXT,
                size = DsButtonSize.COMPACT,
                onClick = {
                    action.onClick()
                    onActionDone()
                }
            )
        }
    }
}

/**
 * The agents' status popup (each agent's state with its fix, the server logs and, with [onRestartServer], a restart
 * of the server, which many did not find inside the logs); anchored to its parent.
 */
@Composable
fun AgentStatusMenu(
    entries: List<AgentStatusEntry>,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onOpenServerLogs: () -> Unit,
    onRestartServer: (() -> Unit)? = null
) {
    DsAnchoredPopup(
        expanded = expanded,
        onDismissRequest = onDismiss,
        maxMenuWidth = 300.dp
    ) {
        Text(
            text = "智能体",
            style = AgclioDesign.typography.sectionTitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(
                horizontal = AgclioDesign.spacing.md,
                vertical = AgclioDesign.spacing.xs
            )
        )
        Column(
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            entries.forEach { AgentStatusRow(it) { onDismiss() } }
        }
        DsHairlineDivider(Modifier.padding(top = AgclioDesign.spacing.md))
        DsActionItem(
            text = { Text(stringResource(R.string.agent_status_ui_server_logs)) },
            leadingIcon = { Icon(DsRoundedIcons.Terminal, null, modifier = Modifier.size(AgclioDesign.iconSizes.sm)) },
            trailingIcon = {
                Icon(
                    DsRoundedIcons.Right,
                    null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(AgclioDesign.iconSizes.sm)
                )
            },
            onClick = {
                onDismiss()
                onOpenServerLogs()
            }
        )
        if (onRestartServer != null) {
            DsActionItem(
                text = { Text(stringResource(R.string.agent_status_ui_restart_server)) },
                leadingIcon = { Icon(DsRoundedIcons.Refresh, null, modifier = Modifier.size(AgclioDesign.iconSizes.sm)) },
                onClick = {
                    onDismiss()
                    onRestartServer()
                }
            )
        }
    }
}

/** Shared engine status and actions for an empty conversation. */
@Composable
fun AgentSetupPrompt(
    entry: AgentStatusEntry,
    onServerLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        AgentMark(entry.agent, size = 48.dp)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            AgentStatusDot(listOf(entry.color), pulsing = entry.pending, size = AgclioDesign.spacing.sm)
            Text(
                text = entry.label,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
        }
        entry.detail?.takeIf { it.isNotBlank() }?.let {
            SelectionContainer {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
        entry.action?.let { action ->
            DsButton(text = action.label, onClick = action.onClick, kind = DsButtonKind.PRIMARY)
        }
        entry.secondaryAction?.let { action ->
            DsButton(text = action.label, onClick = action.onClick, kind = DsButtonKind.TEXT)
        }
        val context = LocalContext.current
        val showDevDebug by remember(context) {
            ai.antigem.data.preferences.DeveloperDebugPrefs.ensureInit(context)
            ai.antigem.data.preferences.DeveloperDebugPrefs.enabled
        }.collectAsState()
        if (showDevDebug) {
            DsButton(
                text = stringResource(R.string.agent_status_ui_server_logs),
                onClick = onServerLogs,
                kind = DsButtonKind.TEXT
            )
        }
    }
}
