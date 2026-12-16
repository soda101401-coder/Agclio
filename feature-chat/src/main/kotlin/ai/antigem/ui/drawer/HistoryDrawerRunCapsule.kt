package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.dsDockCollapseUpperStatus
import ai.antigem.ui.designsystem.dsFloatingControlBorder
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import ai.antigem.ui.designsystem.dsMaterialBackdrop
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
import ai.antigem.ui.designsystem.dsSubtleSpecularHighlight
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun HistoryDrawerRunCapsule(
    targets: List<DrawerRunTarget>,
    collapseProgress: Float,
    card: Color,
    isOpen: Boolean,
    onSelectConversation: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (targets.isEmpty()) return
    val single = targets.singleOrNull()
    var expanded by remember(isOpen, single != null) { mutableStateOf(false) }
    val p = collapseProgress.coerceIn(0f, 1f)
    val glass = dsMaterialHasBackdrop()
    val colors = MaterialTheme.colorScheme
    val waiting = targets.count { it.kind.needsUser }
    val working = targets.size - waiting
    val waitingText = waiting.takeIf { it > 0 }?.let {
        pluralStringResource(R.plurals.drawer_sessions_need_you, it, it)
    }
    val workingText = working.takeIf { it > 0 }?.let {
        pluralStringResource(R.plurals.drawer_sessions_working, it, it)
    }
    val summary = if (waitingText != null && workingText != null) {
        stringResource(R.string.drawer_sessions_summary, waitingText, workingText)
    } else waitingText ?: workingText.orEmpty()
    val pulseAlpha = AppMotion.statusPulseAlpha(active = isOpen && waiting == 0)

    Box(
        modifier
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .padding(bottom = 54.dp)
            .fillMaxWidth(1f - 0.28f * p)
            .dsDockCollapseUpperStatus(progress = { p }, sinkDistanceDp = 54.dp)
    ) {
        Surface(
            onClick = {
                if (single != null) onSelectConversation(single.conversation.id) else expanded = !expanded
            },
            shape = CircleShape,
            color = if (glass) Color.Transparent else dsMaterialCardColor(card),
            border = dsFloatingControlBorder(),
            shadowElevation = 0.dp,
            modifier = Modifier
                .dsFloatingControlElevation(shape = CircleShape, isDark = isAppInDarkTheme())
                .then(
                    if (glass) Modifier.dsMaterialBackdrop(CircleShape, card, pressedScale = 1.03f)
                    else Modifier.dsSubtleSpecularHighlight(CircleShape, enabled = true)
                )
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 42.dp)
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RunStatusDot(waiting > 0, pulseAlpha, Modifier.padding(end = 8.dp))
                Text(
                    text = if (single != null) single.conversation.drawerDisplayName() else summary,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (single != null) {
                    Text(
                        text = if (single.kind.needsUser) stringResource(single.kind.label())
                        else stringResource(R.string.drawer_running_session_view),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.primary,
                        maxLines = 1,
                        modifier = Modifier.padding(start = 8.dp)
                    )
                }
            }
        }
        DsAnchoredPopup(
            expanded = expanded && isOpen && single == null,
            preferAbove = true,
            onDismissRequest = { expanded = false }
        ) {
            targets.forEach { target ->
                val conversation = target.conversation
                key(conversation.id) {
                    DsActionItem(
                        leadingIcon = { RunStatusDot(target.kind.needsUser) },
                        text = {
                            Column {
                                Text(conversation.drawerDisplayName(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    stringResource(target.kind.label()),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.onSurfaceVariant
                                )
                            }
                        },
                        onClick = {
                            expanded = false
                            onSelectConversation(conversation.id)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun RunStatusDot(needsUser: Boolean, alpha: State<Float>? = null, modifier: Modifier = Modifier) {
    val color = if (needsUser) AppColors.warning else AppColors.success
    Box(modifier.size(8.dp).drawBehind { drawCircle(color.copy(alpha = alpha?.value ?: 1f)) })
}

private fun ai.antigem.domain.model.Conversation.drawerDisplayName(): String =
    title.ifBlank { subagentRole.orEmpty().ifBlank { id } }

private fun DrawerRunKind.label(): Int = when (this) {
    DrawerRunKind.APPROVAL -> R.string.agclio_execution_state_waiting_approval
    DrawerRunKind.REPLY -> R.string.agclio_execution_state_waiting_input
    DrawerRunKind.NEEDS_USER -> R.string.drawer_session_needs_you
    DrawerRunKind.WORKING -> R.string.drawer_session_working
}
