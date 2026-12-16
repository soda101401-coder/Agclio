package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.QueuedMessageDelivery
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp

/** Shared pending-message presentation. The agent owns delivery and action availability. */
@Composable
fun QueuedMessagesCard(
    messages: List<QueuedMessage>,
    onSendNow: (String) -> Unit,
    onDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
    bottomSpacing: Dp = 0.dp
) {
    DsExpandableContent(
        expanded = messages.isNotEmpty(),
        modifier = modifier
    ) {
        DsGroupedCard(modifier = if (bottomSpacing > 0.dp) Modifier.padding(bottom = bottomSpacing) else Modifier) {
            Column(
                modifier = Modifier.padding(
                    start = AgclioDesign.spacing.md,
                    end = AgclioDesign.spacing.md,
                    top = AgclioDesign.spacing.xs,
                    bottom = AgclioDesign.spacing.sm
                )
            ) {
                val count = if (messages.size == 1) {
                    stringResource(R.string.queued_messages_card_1_queued_message)
                } else {
                    stringResource(R.string.queued_messages_card_queued_messages, messages.size.toString())
                }
                messages.forEachIndexed { index, msg ->
                    key(msg.id) {
                        if (index > 0) {
                            DsHairlineDivider(
                                modifier = Modifier.padding(vertical = AgclioDesign.spacing.xs)
                            )
                        }
                        val delivery = stringResource(when (msg.delivery) {
                            QueuedMessageDelivery.AFTER_TURN -> R.string.queued_messages_card_sends_when_the_agent_is_done
                            QueuedMessageDelivery.NEXT_MODEL_CALL -> R.string.queued_delivery_next_call
                            QueuedMessageDelivery.WAITING -> R.string.queued_delivery_waiting
                            QueuedMessageDelivery.SYNC_PENDING -> R.string.queued_delivery_sync_pending
                            QueuedMessageDelivery.SUBMITTING -> R.string.queued_delivery_submitting
                        })
                        QueuedRow(
                            msg = msg,
                            status = if (index == 0) "$count · $delivery" else delivery,
                            onSendNow = onSendNow,
                            onDelete = onDelete
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QueuedRow(
    msg: QueuedMessage,
    status: String,
    onSendNow: (String) -> Unit,
    onDelete: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    // Expanded command instructions are not part of the visible user message.
    val label = PromptExpansion.collapse(msg.text).trim().ifBlank {
        pluralStringResource(R.plurals.queued_message_attachment_count, msg.attachmentCount, msg.attachmentCount)
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    Text(
                        text = status,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    if (msg.isPending) {
                        if (AgclioDesign.reducedMotion) {
                            Text(
                                stringResource(R.string.queued_messages_card_pending),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = colors.onSurfaceVariant
                            )
                        } else {
                            DsActivityIndicator(
                                diameter = AgclioDesign.iconSizes.sm,
                                strokeWidth = 1.5.dp,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                }
                Text(
                    text = label.replace(Regex("\\s+"), " ").trim(),
                    style = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Normal),
                    color = if (msg.text.isBlank()) colors.onSurfaceVariant else colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (msg.canDelete) {
                DsIconButton(
                    icon = DsRoundedIcons.Close,
                    label = stringResource(R.string.queued_messages_card_delete, msg.text.take(60)),
                    onClick = { onDelete(msg.id) },
                    tint = colors.onSurfaceVariant,
                    iconSize = AgclioDesign.iconSizes.sm
                )
            }
        }
        if (msg.canSendNow) {
            DsButton(
                text = stringResource(if (msg.interruptsCurrentTurn) R.string.queued_messages_card_interrupt_and_send else R.string.queued_messages_card_send_early),
                onClick = { onSendNow(msg.id) },
                modifier = Modifier.align(Alignment.End),
                kind = DsButtonKind.TEXT,
                contentColor = chatContentColors().interaction,
                leadingIcon = DsRoundedIcons.SendEarly,
                size = DsButtonSize.COMPACT
            )
        }
    }
}
