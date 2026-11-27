package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind

/**
 * Messages sent while the agent was working, waiting to be delivered (above the input box).
 * Each row offers "Send now" (interrupts the current work and delivers it) and "Delete" when the agent allows them.
 */
@Composable
fun QueuedMessagesCard(
    messages: List<QueuedMessage>,
    onSendNow: (String) -> Unit,
    onDelete: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    DsExpandableContent(
        expanded = messages.isNotEmpty(),
        modifier = modifier
    ) {
        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(start = AntiGemDesign.spacing.md, end = AntiGemDesign.spacing.xs, top = AntiGemDesign.spacing.sm, bottom = AntiGemDesign.spacing.xs)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = DsRoundedIcons.History,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(DsRoundedIcons.messageSize)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (messages.size == 1) stringResource(R.string.queued_messages_card_1_queued_message) else stringResource(R.string.queued_messages_card_queued_messages, messages.size.toString()),
                        style = AntiGemDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = stringResource(R.string.queued_messages_card_sends_when_the_agent_is_done),
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                messages.forEach { msg ->
                    DsHairlineDivider()
                    QueuedRow(msg, onSendNow, onDelete)
                }
            }
        }
    }
}

@Composable
private fun QueuedRow(msg: QueuedMessage, onSendNow: (String) -> Unit, onDelete: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = AntiGemDesign.sizes.touchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        // hidden instructions (expanded commands) are not part of what the user wrote
        val label = ai.antigem.data.remote.PromptExpansion.collapse(msg.text).trim().ifBlank {
            if (msg.attachmentCount == 1) "1 attachment" else "${msg.attachmentCount} attachments"
        }
        Text(
            text = label.replace(Regex("\\s+"), " ").trim(),
            style = AntiGemDesign.typography.rowTitle,
            color = if (msg.text.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 4.dp)
        )
        if (msg.isPending && !AntiGemDesign.reducedMotion) {
            // sent from here, not confirmed by the agent yet
            CircularProgressIndicator(
                strokeWidth = 1.5.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .size(14.dp)
            )
        }
        if (msg.canSendNow) {
            DsIconButton(
                icon = DsRoundedIcons.Send,
                label = stringResource(R.string.queued_messages_card_send_now, (msg.text.take(60))),
                onClick = { onSendNow(msg.id) },
                tint = MaterialTheme.colorScheme.onSurface,
                iconSize = DsRoundedIcons.messageSize
            )
        }
        if (msg.canDelete) {
            DsIconButton(
                icon = DsIconKind.Close.vector,
                label = stringResource(R.string.queued_messages_card_delete, (msg.text.take(60))),
                onClick = { onDelete(msg.id) },
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                iconSize = DsRoundedIcons.messageSize
            )
        }
    }
}
