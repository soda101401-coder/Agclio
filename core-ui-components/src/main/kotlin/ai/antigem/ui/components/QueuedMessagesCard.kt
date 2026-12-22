package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.QueuedMessageDelivery
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val QUEUED_WHITESPACE_REGEX = Regex("\\s+")

/** Shared pending-message presentation (full-width content first, balanced bottom meta/action bar). */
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
            val count = if (messages.size == 1) {
                stringResource(R.string.queued_messages_card_1_queued_message)
            } else {
                stringResource(R.string.queued_messages_card_queued_messages, messages.size.toString())
            }
            messages.forEachIndexed { index, msg ->
                key(msg.id) {
                    if (index > 0) {
                        DsInsetDivider(startIndent = 14.dp)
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

@Composable
private fun QueuedRow(
    msg: QueuedMessage,
    status: String,
    onSendNow: (String) -> Unit,
    onDelete: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    // Expanded command instructions are not part of the visible user message.
    val collapsedLabel = remember(msg.id, msg.text) {
        PromptExpansion.collapse(msg.text).trim().replace(QUEUED_WHITESPACE_REGEX, " ").trim()
    }
    val label = collapsedLabel.ifBlank {
        pluralStringResource(R.plurals.queued_message_attachment_count, msg.attachmentCount, msg.attachmentCount)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = 14.dp,
                end = 10.dp,
                top = 11.dp,
                bottom = 8.dp
            ),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        // Content-first full-width message body (never squeezed by trailing action buttons).
        Text(
            text = label,
            style = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Normal),
            color = if (msg.text.isBlank()) colors.onSurfaceVariant else colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = 4.dp)
        )

        // Balanced bottom meta/action row: status left, compact send pill + delete icon right.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = status,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (msg.isPending) {
                    if (AgclioDesign.reducedMotion) {
                        Text(
                            text = stringResource(R.string.queued_messages_card_pending),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = colors.onSurfaceVariant,
                            maxLines = 1
                        )
                    } else {
                        ai.antigem.ui.designsystem.DsBlockScanIndicator(
                            color = colors.onSurfaceVariant,
                            blockCount = 3,
                            blockWidth = 3.dp,
                            blockHeight = 5.dp,
                            blockSpacing = 1.5.dp,
                            lift = 1.5.dp,
                            cornerRadius = 1.dp,
                        )
                    }
                }
            }

            if (msg.canSendNow || msg.canDelete) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (msg.canSendNow) {
                        val accent = if (msg.interruptsCurrentTurn) AppColors.warning else chatContentColors().interaction
                        val pillBg = accent.copy(alpha = if (isDark) 0.18f else 0.10f)
                        val sendInteraction = remember { MutableInteractionSource() }
                        val sendLabel = stringResource(
                            if (msg.interruptsCurrentTurn) R.string.queued_messages_card_interrupt_and_send
                            else R.string.queued_messages_card_send_early
                        )
                        Row(
                            modifier = Modifier
                                .heightIn(min = 28.dp)
                                .pressScaleFeedback(sendInteraction, pressedScale = 0.94f)
                                .clip(CircleShape)
                                .background(pillBg)
                                .clickable(
                                    interactionSource = sendInteraction,
                                    indication = LocalIndication.current,
                                    role = Role.Button,
                                    onClick = { onSendNow(msg.id) }
                                )
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.SendEarly,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = sendLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = accent,
                                maxLines = 1
                            )
                        }
                    }

                    if (msg.canDelete) {
                        val deleteLabel = stringResource(R.string.queued_messages_card_delete, msg.text.take(60))
                        val deleteInteraction = remember { MutableInteractionSource() }
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .pressScaleFeedback(deleteInteraction, pressedScale = 0.90f)
                                .clip(CircleShape)
                                .semantics { contentDescription = deleteLabel }
                                .clickable(
                                    interactionSource = deleteInteraction,
                                    indication = LocalIndication.current,
                                    role = Role.Button,
                                    onClick = { onDelete(msg.id) }
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Close,
                                contentDescription = null,
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
