package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
 * Connection dot for one or two agents. With two different states the upper half is [top] (Antigravity) and the
 * lower half [bottom] (Claude Code); the same state (or one agent) draws one solid dot.
 */
@Composable
fun AgentStatusDot(top: Color, bottom: Color?, modifier: Modifier = Modifier, size: Dp = 11.dp, pulsing: Boolean = false) =
    AgentStatusDot(listOfNotNull(top, bottom), modifier, size, pulsing)

/**
 * Connection dot for up to three agents, one slice each in the order given (Antigravity, Claude Code, OpenCode):
 * one agent is a solid dot, two are an upper and a lower half, three are thirds (top, lower right, lower left).
 * Agents in the same state draw one solid dot.
 */
@Composable
fun AgentStatusDot(colors: List<Color>, modifier: Modifier = Modifier, size: Dp = 11.dp, pulsing: Boolean = false) {
    val alpha = ai.antigem.theme.AppMotion.statusPulseAlpha(pulsing)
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
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(entry.agent.label(), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.width(6.dp))
                DsStatusPill(label = entry.label, dotColor = entry.color)
            }
            entry.detail?.let {
                Text(
                    it,
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        entry.action?.let { action ->
            Spacer(Modifier.width(8.dp))
            DsButton(text = action.label, kind = DsButtonKind.TEXT, onClick = {
                action.onClick()
                onActionDone()
            })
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
            "智能体",
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 8.dp)
        )
        Column(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            entries.forEach { AgentStatusRow(it) { onDismiss() } }
        }
        DsHairlineDivider(Modifier.padding(top = 12.dp))
        DsActionItem(
            text = { Text(stringResource(R.string.agent_status_ui_server_logs)) },
            leadingIcon = { Icon(DsRoundedIcons.Terminal, null, modifier = Modifier.size(18.dp)) },
            trailingIcon = { Icon(DsRoundedIcons.Right, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp)) },
            onClick = {
                onDismiss()
                onOpenServerLogs()
            }
        )
        if (onRestartServer != null) {
            DsActionItem(
                text = { Text(stringResource(R.string.agent_status_ui_restart_server)) },
                leadingIcon = { Icon(DsRoundedIcons.Refresh, null, modifier = Modifier.size(18.dp)) },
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
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
    ) {
        AgentMark(entry.agent, size = 48.dp)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AgentStatusDot(listOf(entry.color), pulsing = entry.pending, size = 8.dp)
            Text(entry.label, style = MaterialTheme.typography.titleMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
        entry.detail?.takeIf { it.isNotBlank() }?.let {
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }
        }
        entry.action?.let { action ->
            DsButton(text = action.label, onClick = action.onClick, kind = DsButtonKind.PRIMARY)
        }
        entry.secondaryAction?.let { action ->
            DsButton(text = action.label, onClick = action.onClick, kind = DsButtonKind.TEXT)
        }
        val context = androidx.compose.ui.platform.LocalContext.current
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
