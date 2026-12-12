package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsModalDialog
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties

@Composable
fun SharedChatViewerModal(
    data: SharedConversationData,
    onDismiss: () -> Unit
) {
    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = MaterialTheme.colorScheme.background
    ) {
        DsPageFrame(
            containerColor = MaterialTheme.colorScheme.background,
            overlayHeader = true,
            header = {
                DsTopBar(
                    title = data.title.ifBlank { stringResource(R.string.shared_chat_viewer_modal_title) },
                    navigationIcon = DsRoundedIcons.Close,
                    navigationDescription = stringResource(R.string.accounts_ui_close),
                    onNavigateBack = onDismiss,
                    containerColor = MaterialTheme.colorScheme.background,
                    actions = {
                        DsStatusPill(
                            label = stringResource(R.string.shared_chat_viewer_modal_read_only),
                            tone = DsStatusTone.NEUTRAL
                        )
                    }
                )
            }
        ) {
            val headerHeight = LocalPageHeaderHeight.current
            // Chat Messages Feed
            val listState = rememberLazyListState()
            if (data.messages.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = headerHeight),
                    contentAlignment = Alignment.Center
                ) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Chat,
                        title = stringResource(R.string.shared_chat_viewer_modal_no_messages_found_in_this_trajectory)
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        top = headerHeight + AgclioDesign.spacing.md,
                        bottom = AgclioDesign.spacing.md
                    )
                ) {
                    item(key = "shared_chat_meta") {
                        Text(
                            text = stringResource(R.string.shared_chat_viewer_modal_messages_agclio_shared_trajectory, data.messages.size.toString()),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs)
                        )
                    }
                    items(data.messages, key = { it.id }) { msg ->
                        MessageBubble(
                            message = msg
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SharedChatLoadingDialog(
    onCancel: () -> Unit = {}
) {
    DsModalDialog(
        onDismissRequest = onCancel,
        modifier = Modifier.fillMaxWidth(),
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        ),
        border = BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AgclioDesign.spacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            DsLoadingRow(
                label = stringResource(R.string.shared_chat_viewer_modal_opening_shared_chat)
            )
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.md))

            DsButton(
                text = stringResource(R.string.shared_chat_viewer_modal_don_t_open),
                onClick = onCancel,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
