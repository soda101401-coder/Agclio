package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.ui.designsystem.DsModalDialog
import androidx.compose.ui.window.DialogProperties

@Composable
fun SharedChatViewerModal(
    data: SharedConversationData,
    onDismiss: () -> Unit
) {
    DsModalDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        DsPageFrame(
            containerColor = MaterialTheme.colorScheme.background,
            header = {
                Surface(
                    color = dsGroupedCardColor(),
                    tonalElevation = AntiGemDesign.elevation.flat
                ) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = data.title.ifBlank { stringResource(R.string.shared_chat_viewer_modal_title) },
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Spacer(modifier = Modifier.width(AntiGemDesign.spacing.xs))
                                    DsStatusPill(label = stringResource(R.string.shared_chat_viewer_modal_read_only), tone = DsStatusTone.NEUTRAL)
                                }

                                Text(
                                    text = stringResource(R.string.shared_chat_viewer_modal_messages_antigem_shared_trajectory, data.messages.size.toString()),
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Spacer(modifier = Modifier.width(AntiGemDesign.spacing.sm))

                            DsIconButton(
                                icon = DsIconKind.Close.vector,
                                label = stringResource(R.string.accounts_ui_close),
                                onClick = onDismiss,
                                iconSize = DsRoundedIcons.toolbarSize
                            )
                        }
                        DsHairlineDivider()
                    }
                }
            }
        ) {
            // Chat Messages Feed
            val listState = rememberLazyListState()
            if (data.messages.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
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
                    contentPadding = PaddingValues(vertical = AntiGemDesign.spacing.md)
                ) {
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
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            border = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
            tonalElevation = AntiGemDesign.elevation.flat,
            modifier = Modifier
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AntiGemDesign.spacing.lg),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                DsLoadingRow(
                    label = stringResource(R.string.shared_chat_viewer_modal_opening_shared_chat)
                )
                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.md))

                DsButton(
                    text = stringResource(R.string.shared_chat_viewer_modal_don_t_open),
                    onClick = onCancel,
                    kind = DsButtonKind.SECONDARY,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
