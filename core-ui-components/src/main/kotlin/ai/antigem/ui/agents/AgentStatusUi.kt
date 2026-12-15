package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Shared agent state for the chat and account controls. */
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
    val secondaryAction: AgentStatusAction? = null,
    val needsInstall: Boolean = false,
) {
    val requiresSetup: Boolean get() = !isReady && (needsInstall || isSignedOut)
}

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
