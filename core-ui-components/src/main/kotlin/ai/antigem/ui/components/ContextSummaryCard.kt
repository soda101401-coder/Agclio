package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsModalDialog
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/**
 * Collapsible & Editable Summary Card shown at the top of the chat
 * when the conversation has an active condensed context summary.
 */
@Composable
fun ActiveContextSummaryCard(
    summaryText: String,
    onEditSummary: ((String) -> Unit)? = null,
    onDeleteSummary: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var isExpanded by remember { mutableStateOf(false) }
    var showEditDialog by remember { mutableStateOf(false) }

    AgentExecutionGroup(
        title = stringResource(R.string.context_summary_card_context_memory),
        summary = stringResource(R.string.context_summary_card_active_summary),
        expanded = isExpanded,
        onToggle = { isExpanded = !isExpanded },
        compact = true,
        modifier = modifier,
        leading = {
            Icon(
                imageVector = DsRoundedIcons.Context,
                contentDescription = null,
                tint = agentThinkingForeground(),
                modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
            )
        }
    ) {
        SelectionContainer {
            Text(
                text = summaryText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (onEditSummary != null || onDeleteSummary != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onEditSummary != null) {
                    DsIconButton(
                        icon = DsRoundedIcons.Edit,
                        label = stringResource(R.string.context_summary_card_edit_summary),
                        onClick = { showEditDialog = true },
                        iconSize = DsRoundedIcons.messageSize
                    )
                }
                if (onDeleteSummary != null) {
                    DsIconButton(
                        icon = DsRoundedIcons.Delete,
                        label = stringResource(R.string.context_summary_card_delete_summary),
                        onClick = onDeleteSummary,
                        tint = AppColors.danger,
                        iconSize = DsRoundedIcons.messageSize
                    )
                }
            }
        }
    }

    if (showEditDialog && onEditSummary != null) {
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
 * Live Progress Banner shown while AI is actively summarizing context.
 */
@Composable
fun LiveSummarizingCard(
    modelName: String,
    pendingQueuedMessage: String? = null,
    modifier: Modifier = Modifier
) {
    AgentExecutionSurface(active = true, modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(
                horizontal = AgclioDesign.spacing.md,
                vertical = AgclioDesign.spacing.sm
            )
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Context,
                    contentDescription = null,
                    tint = agentThinkingForeground(true),
                    modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
                )
                Text(
                    text = stringResource(R.string.context_summary_card_summarizing_context_with, modelName),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = agentThinkingForeground(true)
                )
            }

            if (!pendingQueuedMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
                Text(
                    text = stringResource(
                        R.string.context_summary_card_queued_will_send_immediately_after_summary,
                        pendingQueuedMessage.take(80),
                        if (pendingQueuedMessage.length > 80) "..." else ""
                    ),
                    style = MaterialTheme.typography.bodySmall,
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

    DsModalDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier
            .fillMaxWidth(0.95f)
            .fillMaxHeight(0.75f)
            .padding(AgclioDesign.spacing.lg)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(AgclioDesign.spacing.lg)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = DsRoundedIcons.Edit,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(DsRoundedIcons.popoverSize)
                )
                Spacer(modifier = Modifier.width(AgclioDesign.spacing.sm))
                Text(
                    text = stringResource(R.string.context_summary_card_edit_context_memory),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
            Text(
                text = stringResource(R.string.context_summary_card_modify_or_add_custom_notes_to_this),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(AgclioDesign.spacing.md))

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

            Spacer(modifier = Modifier.height(AgclioDesign.spacing.md))

            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = stringResource(R.string.context_summary_card_save_summary),
                onSecondary = onDismiss,
                onPrimary = { onSave(editedText.trim()) }
            )
        }
    }
}
