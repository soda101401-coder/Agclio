package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsFullScreenDialog
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsModalDialog
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties

@Composable
fun SharedChatViewerModal(
    data: SharedConversationData,
    onDismiss: () -> Unit
) {
    val ownerKey = data.conversationId to data.exportedAt
    val focusMotion = rememberDsFocusOverlayState(ownerKey)
    val latestDismiss by rememberUpdatedState(onDismiss)
    val animateBody = remember(data.messages) { data.messages.all(::sharedViewerBodySupportsFocusMotion) }
    DsFullScreenDialog(
        onDismissRequest = { latestDismiss() },
        systemBarSurfaceColor = MaterialTheme.colorScheme.background,
        focusOverlayMotion = focusMotion,
    ) {
        DsPageFrame(
            focusOverlayMotion = focusMotion,
            focusOverlayBodyEnabled = animateBody,
            containerColor = MaterialTheme.colorScheme.background,
            overlayHeader = true,
            header = {
                DsTopBar(
                    title = data.title.ifBlank { stringResource(R.string.shared_chat_viewer_modal_title) },
                    navigationIcon = DsRoundedIcons.Close,
                    navigationDescription = stringResource(R.string.accounts_ui_close),
                    onNavigateBack = { focusMotion.dismiss { latestDismiss() } },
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
            val listState = key(ownerKey) { rememberLazyListState() }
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

/** MessageBubble renders USER content as Text; assistant fenced/HTML/image
 * blocks and tool cards may mount AndroidView, video, or interactive previews.
 * Keep those hosts static rather than introducing a second parser or animating
 * native surfaces. Only the backdrop/header are animated in that case.
 */
internal fun sharedViewerBodySupportsFocusMotion(message: ChatMessage): Boolean =
    !message.isStreaming && message.toolCalls.isEmpty() &&
        (message.role == MessageRole.USER || message.role == MessageRole.SUMMARY ||
            (!message.content.contains("```") && !message.content.contains("~~~") &&
                !message.content.contains("![") && !message.content.contains('<')))

@Composable
fun SharedChatLoadingDialog(
    onCancel: () -> Unit = {}
) {
    DsModalDialog(
        onDismissRequest = onCancel,
        modifier = Modifier.fillMaxWidth(),
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true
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
