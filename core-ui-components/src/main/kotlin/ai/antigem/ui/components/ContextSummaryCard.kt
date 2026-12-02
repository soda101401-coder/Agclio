package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.ui.designsystem.DsModalDialog
import ai.antigem.theme.QuotaGreen

/**
 * Collapsible & Editable Summary Card shown at the top of the chat
 * when the conversation has an active condensed context summary.
 */
@Composable
fun ActiveContextSummaryCard(
    summaryText: String,
    onEditSummary: (String) -> Unit,
    onDeleteSummary: () -> Unit,
    modifier: Modifier = Modifier
) {
    var isExpanded by remember { mutableStateOf(false) }
    var showEditDialog by remember { mutableStateOf(false) }

    DsGroupedCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.sm)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            DsSettingsRow(
                title = stringResource(R.string.context_summary_card_context_memory),
                subtitle = stringResource(R.string.context_summary_card_active_summary),
                icon = DsRoundedIcons.Context,
                expanded = isExpanded,
                onClick = { isExpanded = !isExpanded },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DsIconButton(
                            icon = DsRoundedIcons.Edit,
                            label = stringResource(R.string.context_summary_card_edit_summary),
                            onClick = { showEditDialog = true },
                            iconSize = DsRoundedIcons.messageSize
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = stringResource(R.string.context_summary_card_delete_summary),
                            onClick = onDeleteSummary,
                            tint = MaterialTheme.colorScheme.error,
                            iconSize = DsRoundedIcons.messageSize
                        )
                    }
                }
            )

            DsExpandableContent(expanded = isExpanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 14.dp, bottom = 12.dp)
                ) {
                    DsHairlineDivider()
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }

    if (showEditDialog) {
        EditSummaryDialog(
            initialText = summaryText,
            onSave = {
                onEditSummary(it)
                showEditDialog = false
            },
            onDismiss = { showEditDialog = false }
        )
    }
}

/**
 * In-Chat Alert Banner displayed when message threshold X is exceeded.
 */
@Composable
fun ContextSummarizeAlertBanner(
    messageCount: Int,
    windowLimit: Int,
    onSummarizeNow: () -> Unit,
    onPostpone: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var showPostponeMenu by remember { mutableStateOf(false) }

    DsGroupedCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.sm)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = DsRoundedIcons.Context,
                    contentDescription = null,
                    tint = DsRoundedIcons.foreground(),
                    modifier = Modifier.size(DsRoundedIcons.messageSize)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.context_summary_card_context_threshold_reached_msgs, messageCount.toString()),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.context_summary_card_summarizing_older_conversation_turns_keeps_replies_fas, windowLimit.toString()),
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box {
                    DsButton(
                        text = stringResource(R.string.context_summary_card_not_now),
                        onClick = { showPostponeMenu = true },
                        kind = DsButtonKind.TEXT,
                        minHeight = 36.dp
                    )

                    DsAnchoredPopup(
                        expanded = showPostponeMenu,
                        onDismissRequest = { showPostponeMenu = false }
                    ) {
                        DsActionItem(
                            text = { Text(stringResource(R.string.context_summary_card_ask_after_5_messages)) },
                            onClick = {
                                onPostpone(5)
                                showPostponeMenu = false
                            }
                        )
                        DsActionItem(
                            text = { Text(stringResource(R.string.context_summary_card_ask_after_10_messages)) },
                            onClick = {
                                onPostpone(10)
                                showPostponeMenu = false
                            }
                        )
                        DsActionItem(
                            text = { Text(stringResource(R.string.context_summary_card_ask_after_20_messages)) },
                            onClick = {
                                onPostpone(20)
                                showPostponeMenu = false
                            }
                        )
                        DsActionItem(
                            text = { Text(stringResource(R.string.context_summary_card_never_for_this_session)) },
                            onClick = {
                                onPostpone(1000)
                                showPostponeMenu = false
                            }
                        )
                    }
                }

                DsButton(
                    text = stringResource(R.string.context_summary_card_summarize),
                    onClick = onSummarizeNow,
                    kind = DsButtonKind.PRIMARY,
                    leadingIcon = DsRoundedIcons.Agent,
                    minHeight = 36.dp
                )
            }
        }
    }
}

/**
 * Live Progress Banner shown while AI is actively summarizing context.
 */
@Composable
fun LiveSummarizingCard(
    modelName: String,
    pendingQueuedMessage: String? = null,
    modifier: Modifier = Modifier
) {
    DsGroupedCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.sm)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            DsLoadingRow(
                label = stringResource(R.string.context_summary_card_summarizing_context_with, modelName)
            )

            if (!pendingQueuedMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.context_summary_card_queued_will_send_immediately_after_summary, (pendingQueuedMessage.take(80)), (if (pendingQueuedMessage.length > 80) "..." else "")),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Dialog to edit the summary text directly.
 */
@Composable
fun EditSummaryDialog(
    initialText: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var editedText by remember { mutableStateOf(initialText) }

    DsModalDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.75f)
                .padding(AntiGemDesign.spacing.lg)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(AntiGemDesign.spacing.lg)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = DsRoundedIcons.Edit,
                        contentDescription = null,
                        tint = DsRoundedIcons.foreground(),
                        modifier = Modifier.size(DsRoundedIcons.popoverSize)
                    )
                    Spacer(modifier = Modifier.width(AntiGemDesign.spacing.sm))
                    Text(
                        text = stringResource(R.string.context_summary_card_edit_context_memory),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.sm))
                Text(
                    text = stringResource(R.string.context_summary_card_modify_or_add_custom_notes_to_this),
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.md))

                DsTextField(
                    value = editedText,
                    onValueChange = { editedText = it },
                    singleLine = false,
                    minLines = 8,
                    maxLines = 20,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.md))

                DsActionPair(
                    secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                    primaryLabel = stringResource(R.string.context_summary_card_save_summary),
                    onSecondary = onDismiss,
                    onPrimary = { onSave(editedText.trim()) }
                )
            }
        }
    }
}
