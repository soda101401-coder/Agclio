package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.data.remote.PromptExpansion
import com.agclio.domain.model.QueuedMessage
import com.agclio.domain.model.QueuedMessageDelivery
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.theme.Ios27Motion
import com.agclio.theme.chatContentColors
import com.agclio.theme.isAppInDarkTheme
import com.agclio.theme.pressScaleFeedback
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight
import com.agclio.ui.designsystem.dsSurfaceInnerRim
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

private val QUEUED_WHITESPACE_REGEX = Regex("\\s+")

/**
 * Shared pending-message deck above the composer:
 * - Collapses multi-message queues into a tactile stacked card deck with peeking back cards.
 * - Tapping anywhere on the folded deck fans it open using [Ios27Motion] springs.
 * - Tapping an expanded (or single) message body recalls it back into the composer when deletable.
 */
@Composable
fun QueuedMessagesCard(
    messages: List<QueuedMessage>,
    onSendNow: (String) -> Unit,
    onDelete: (String) -> Unit,
    onRecall: ((QueuedMessage) -> Unit)? = null,
    modifier: Modifier = Modifier,
    bottomSpacing: Dp = 0.dp,
    onResume: (() -> Unit)? = null
) {
    var deckExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(messages.size) {
        if (messages.size <= 1) deckExpanded = false
    }

    DsExpandableContent(
        expanded = messages.isNotEmpty(),
        modifier = modifier
    ) {
        val leadMessage = messages.firstOrNull() ?: return@DsExpandableContent
        val colors = MaterialTheme.colorScheme
        val isDark = isAppInDarkTheme()
        val reducedMotion = AgclioDesign.reducedMotion
        val isStacked = messages.size > 1
        val isFolded = isStacked && !deckExpanded
        val cardGroupRadius = AgclioDesign.radii.cardGroup
        val groupShape = remember(cardGroupRadius) { DsSquircleShape(cardGroupRadius) }

        val stackSpring = if (isFolded) {
            Ios27Motion.popupOpenSpring(reducedMotion)
        } else {
            Ios27Motion.popupCloseSpring(reducedMotion)
        }
        val firstPeek by animateFloatAsState(
            targetValue = if (isFolded) 1f else 0f,
            animationSpec = stackSpring,
            label = "queued_deck_peek_1"
        )
        val secondPeek by animateFloatAsState(
            targetValue = if (isFolded && messages.size >= 3) 1f else 0f,
            animationSpec = stackSpring,
            label = "queued_deck_peek_2"
        )
        val topPeekDp = (firstPeek * 8f + secondPeek * 7f).dp

        val count = if (messages.size == 1) {
            stringResource(R.string.queued_messages_card_1_queued_message)
        } else {
            stringResource(R.string.queued_messages_card_queued_messages, messages.size.toString())
        }

        val backCard1Color = if (isDark) colors.surfaceContainerHigh else dsGroupedCardColor()
        val backCard2Color = if (isDark) colors.surfaceContainer else colors.surfaceContainerLow

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = topPeekDp, bottom = bottomSpacing)
        ) {
            if (secondPeek > 0.01f) {
                Surface(
                    modifier = Modifier
                        .matchParentSize()
                        .padding(horizontal = 24.dp)
                        .graphicsLayer {
                            translationY = -(firstPeek * 8.dp.toPx() + secondPeek * 7.dp.toPx())
                            alpha = secondPeek * (if (isDark) 0.56f else 0.72f)
                        }
                        .dsSurfaceInnerRim(
                            shape = groupShape,
                            tier = DsSurfaceRimTier.TACTILE,
                            enabled = true,
                        ),
                    shape = groupShape,
                    color = backCard2Color,
                    tonalElevation = AgclioDesign.elevation.flat,
                    shadowElevation = if (isDark) 0.dp else 0.5.dp,
                    content = {}
                )
            }

            if (firstPeek > 0.01f) {
                Surface(
                    modifier = Modifier
                        .matchParentSize()
                        .padding(horizontal = 12.dp)
                        .graphicsLayer {
                            translationY = -(firstPeek * 8.dp.toPx())
                            alpha = firstPeek * (if (isDark) 0.78f else 0.88f)
                        }
                        .dsSurfaceInnerRim(
                            shape = groupShape,
                            tier = DsSurfaceRimTier.TACTILE,
                            enabled = true,
                        ),
                    shape = groupShape,
                    color = backCard1Color,
                    tonalElevation = AgclioDesign.elevation.flat,
                    shadowElevation = if (isDark) 0.dp else 1.dp,
                    content = {}
                )
            }

            DsGroupedCard(tactile = true) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateContentSize(
                            animationSpec = Ios27Motion.unfoldSpring(
                                reducedMotion = reducedMotion,
                                visibilityThreshold = IntSize.VisibilityThreshold,
                            )
                        )
                ) {
                    key(leadMessage.id) {
                        val delivery = queuedDeliveryLabel(leadMessage.delivery)
                        QueuedRow(
                            msg = leadMessage,
                            status = "$count · $delivery",
                            isStacked = isStacked,
                            isDeckExpanded = deckExpanded,
                            onToggleDeck = if (isStacked) { { deckExpanded = !deckExpanded } } else null,
                            onSendNow = onSendNow,
                            onDelete = onDelete,
                            onRecall = onRecall,
                        )
                    }

                    AnimatedVisibility(
                        visible = deckExpanded && messages.size > 1,
                        enter = fadeIn(AppMotion.Optical.fadeIn(reducedMotion = reducedMotion)) +
                            expandVertically(
                                animationSpec = Ios27Motion.unfoldSpring(
                                    reducedMotion = reducedMotion,
                                    visibilityThreshold = IntSize.VisibilityThreshold,
                                ),
                                expandFrom = Alignment.Top,
                            ),
                        exit = fadeOut(
                            AppMotion.Optical.fadeOut(
                                durationMs = AppMotion.Durations.MICRO,
                                reducedMotion = reducedMotion,
                            )
                        ) + shrinkVertically(
                            animationSpec = Ios27Motion.unfoldSpring(
                                reducedMotion = reducedMotion,
                                visibilityThreshold = IntSize.VisibilityThreshold,
                            ),
                            shrinkTowards = Alignment.Top,
                        ),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            messages.drop(1).forEachIndexed { secondaryIndex, msg ->
                                key(msg.id) {
                                    DsInsetDivider(startIndent = 14.dp)
                                    QueuedSecondaryRowEnter(
                                        orderIndex = secondaryIndex,
                                        reducedMotion = reducedMotion,
                                    ) {
                                        QueuedRow(
                                            msg = msg,
                                            status = queuedDeliveryLabel(msg.delivery),
                                            isStacked = false,
                                            isDeckExpanded = true,
                                            onToggleDeck = null,
                                            onSendNow = onSendNow,
                                            onDelete = onDelete,
                                            onRecall = onRecall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (onResume != null) {
                        DsInsetDivider(startIndent = 14.dp)
                        Text(
                            text = stringResource(R.string.queued_messages_card_resume),
                            color = chatContentColors().interaction,
                            style = AgclioDesign.typography.rowTitle,
                            modifier = Modifier.fillMaxWidth()
                                .clickable(role = Role.Button, onClick = onResume)
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QueuedSecondaryRowEnter(
    orderIndex: Int,
    reducedMotion: Boolean,
    content: @Composable () -> Unit
) {
    val progress = remember { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(orderIndex, reducedMotion) {
        if (reducedMotion) {
            progress.snapTo(1f)
            return@LaunchedEffect
        }
        val staggerMs = (orderIndex * 28L).coerceAtMost(112L)
        if (staggerMs > 0L) delay(staggerMs)
        progress.animateTo(1f, AppMotion.Springs.listRowEnter(reducedMotion = false))
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                val p = progress.value
                alpha = p
                translationY = (1f - p) * (-6.dp.toPx())
            }
    ) {
        content()
    }
}

@Composable
private fun queuedDeliveryLabel(delivery: QueuedMessageDelivery): String =
    stringResource(
        when (delivery) {
            QueuedMessageDelivery.AFTER_TURN -> R.string.queued_messages_card_sends_when_the_agent_is_done
            QueuedMessageDelivery.NEXT_MODEL_CALL -> R.string.queued_delivery_next_call
            QueuedMessageDelivery.WAITING -> R.string.queued_delivery_waiting
            QueuedMessageDelivery.SYNC_PENDING -> R.string.queued_delivery_sync_pending
            QueuedMessageDelivery.SUBMITTING -> R.string.queued_delivery_submitting
        }
    )

@Composable
private fun QueuedRow(
    msg: QueuedMessage,
    status: String,
    isStacked: Boolean,
    isDeckExpanded: Boolean,
    onToggleDeck: (() -> Unit)?,
    onSendNow: (String) -> Unit,
    onDelete: (String) -> Unit,
    onRecall: ((QueuedMessage) -> Unit)?
) {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val isFoldedLead = isStacked && !isDeckExpanded
    // Expanded command instructions are not part of the visible user message.
    val collapsedLabel = remember(msg.id, msg.text) {
        PromptExpansion.collapse(msg.text).trim().replace(QUEUED_WHITESPACE_REGEX, " ").trim()
    }
    val label = collapsedLabel.ifBlank {
        pluralStringResource(R.plurals.queued_message_attachment_count, msg.attachmentCount, msg.attachmentCount)
    }
    val canRecall = !isFoldedLead && msg.canDelete && onRecall != null && collapsedLabel.isNotBlank()
    val expandLabel = stringResource(R.string.notice_expand_details)
    val collapseLabel = stringResource(R.string.notice_collapse_details)
    val recallLabel = stringResource(R.string.queued_messages_card_recall)

    val rowInteraction = remember { MutableInteractionSource() }
    val rowModifier = if (isFoldedLead && onToggleDeck != null) {
        Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = rowInteraction,
                indication = null,
                onClickLabel = expandLabel,
                onClick = onToggleDeck
            )
            .dsRowPressHighlight()
    } else {
        Modifier.fillMaxWidth()
    }

    Column(
        modifier = rowModifier.padding(
            start = 14.dp,
            end = 10.dp,
            top = 11.dp,
            bottom = 8.dp
        ),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        // Content-first full-width message body (never squeezed by trailing action buttons).
        val bodyInteraction = remember { MutableInteractionSource() }
        val bodyModifier = if (canRecall) {
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(AgclioDesign.radii.xs))
                .clickable(
                    interactionSource = bodyInteraction,
                    indication = null,
                    onClickLabel = recallLabel,
                    onClick = { onRecall?.invoke(msg) }
                )
                .dsRowPressHighlight()
                .padding(end = 4.dp)
        } else {
            Modifier
                .fillMaxWidth()
                .padding(end = 4.dp)
        }
        Text(
            text = label,
            style = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Normal),
            color = if (msg.text.isBlank()) colors.onSurfaceVariant else colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = bodyModifier
        )

        // Balanced bottom meta/action row: status (+ disclosure chevron when stacked) left, icon actions right.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val statusInteraction = remember { MutableInteractionSource() }
            val statusModifier = if (isStacked && !isFoldedLead && onToggleDeck != null) {
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(AgclioDesign.radii.xs))
                    .clickable(
                        interactionSource = statusInteraction,
                        indication = null,
                        onClickLabel = collapseLabel,
                        onClick = onToggleDeck
                    )
                    .padding(vertical = 2.dp)
            } else {
                Modifier.weight(1f)
            }
            Row(
                modifier = statusModifier,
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
                        DsBlockScanIndicator(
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
                if (isStacked) {
                    val chevronRotation = AppMotion.disclosureRotation(expanded = isDeckExpanded)
                    Icon(
                        imageVector = DsRoundedIcons.Right,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier
                            .size(13.dp)
                            .graphicsLayer { rotationZ = chevronRotation.value }
                    )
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
                        Box(
                            modifier = Modifier
                                .heightIn(min = 28.dp)
                                .pressScaleFeedback(sendInteraction, pressedScale = 0.94f)
                                .clip(CircleShape)
                                .background(pillBg)
                                .semantics { contentDescription = sendLabel }
                                .clickable(
                                    interactionSource = sendInteraction,
                                    indication = LocalIndication.current,
                                    role = Role.Button,
                                    onClick = { onSendNow(msg.id) }
                                )
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.SendEarly,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(12.dp)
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
