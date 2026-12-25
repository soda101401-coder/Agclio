package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageDeliveryFeedback
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsFloatingAction
import ai.antigem.ui.designsystem.DsFloatingActionPopup
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsMessageSendEnter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun UserMessageBubble(
    message: ChatMessage,
    isLastUserMessage: Boolean = false,
    isDevModeEnabled: Boolean = false,
    onEdit: (ChatMessage) -> Unit = {},
    onRetry: (ChatMessage) -> Unit = {},
    onViewRawPayload: ((String) -> Unit)? = null,
    /** false in a read-only chat: no "undo and edit". */
    canEdit: Boolean = true,
    /** The project checkpoint saved right before this message (Settings → Project checkpoints), if any. */
    checkpoint: ai.antigem.data.checkpoint.CheckpointSummary? = null,
    /** Opens "go back to before this message" (files and/or chat). */
    onRestoreCheckpoint: ((ChatMessage) -> Unit)? = null,
    /** Plays the live-send enter spring once when this message was just sent in the active chat. */
    animateEnter: Boolean = false,
    onEnterAnimationFinished: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val supplement = message.isSupplement
    val sendActions = LocalMessageSendActions.current?.takeIf { it.conversationId == message.conversationId }
    var showUserActions by remember { mutableStateOf(false) }
    var previewImageUrl by remember { mutableStateOf<String?>(null) }
    // the prompt as it was sent, hidden parts included (for debugging)
    var showFullPrompt by remember { mutableStateOf(false) }
    if (showFullPrompt) {
        FullPromptDialog(prompt = fullPromptOf(message), attachmentCount = message.attachments.size, onDismiss = { showFullPrompt = false })
    }

    if (previewImageUrl != null) {
        FullScreenImageDialog(
            imageUrl = previewImageUrl!!,
            title = stringResource(R.string.message_bubble_image_preview),
            onDismiss = { previewImageUrl = null }
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = if (supplement) 24.dp else 16.dp, end = 16.dp, top = if (supplement) 4.dp else 20.dp, bottom = 6.dp),
        horizontalAlignment = if (supplement) Alignment.Start else Alignment.End
    ) {
        val userMsgSummary = message.contextSummary
        if (!userMsgSummary.isNullOrBlank() && userMsgSummary != "null") {
            ContextSummaryCheckpointBanner(summaryText = userMsgSummary)
        }

        // After "Show less" on a message taller than the screen, the list would otherwise be left
        // scrolled past it, so collapsing looks like it did nothing
        val bubbleBringIntoView = remember { BringIntoViewRequester() }
        var collapseRequests by remember { mutableIntStateOf(0) }
        LaunchedEffect(collapseRequests) {
            if (collapseRequests > 0) {
                withFrameNanos { }
                bubbleBringIntoView.bringIntoView()
            }
        }

        val (audioAtts, imageAtts, docAtts) = remember(message.attachments) {
            val audio = mutableListOf<ai.antigem.domain.model.ChatAttachment>()
            val images = mutableListOf<ai.antigem.domain.model.ChatAttachment>()
            val docs = mutableListOf<ai.antigem.domain.model.ChatAttachment>()
            for (att in message.attachments) {
                val hasMediaSource = !att.localUri.isNullOrBlank() || !att.base64.isNullOrBlank() ||
                    !att.url.isNullOrBlank() || att.path.isNotBlank()
                when {
                    // The native transcript can report an attachment without a readable host source.
                    // Use the existing file card (which already reports unavailable on open), not a blank player/grid.
                    !hasMediaSource -> docs.add(att)
                    att.isAudio -> audio.add(att)
                    // an image sent only by path (too big to shrink, TIFF, …) is a file card that opens it
                    !(att.reference && att.base64.isNullOrBlank()) && (
                        att.isImage || att.name.endsWith(".jpg", true) || att.name.endsWith(".png", true) ||
                            att.name.endsWith(".jpeg", true) || att.name.endsWith(".webp", true) ||
                            att.name.endsWith(".gif", true) || att.mimeType?.startsWith("image/") == true
                    ) -> images.add(att)
                    else -> docs.add(att)
                }
            }
            Triple(audio, images, docs)
        }
        val displayContent = remember(message.content) { formatUserDisplayContent(message.content) }
        val isPlaceholderOnly = isAttachmentPlaceholderText(
            displayContent = displayContent,
            hasAudio = audioAtts.isNotEmpty(),
            hasImage = imageAtts.isNotEmpty(),
            hasDoc = docAtts.isNotEmpty(),
        )
        val hasTextContent = displayContent.isNotBlank() && !isPlaceholderOnly
        val hasBubbleBody = supplement || audioAtts.isNotEmpty() ||
            message.viaVoice || !message.voiceLine.isNullOrBlank() || hasTextContent

        Column(
            modifier = Modifier
                .then(if (supplement) Modifier.fillMaxWidth() else Modifier)
                .dsMessageSendEnter(
                    animate = animateEnter,
                    isSupplement = supplement,
                    onFinished = onEnterAnimationFinished
                ),
            horizontalAlignment = if (supplement) Alignment.Start else Alignment.End
        ) {
        if (!supplement && imageAtts.isNotEmpty()) {
            UserMessageImagesGrid(
                attachments = imageAtts,
                onImageClick = { previewImageUrl = it }
            )
            if (docAtts.isNotEmpty() || hasBubbleBody) {
                Spacer(modifier = Modifier.height(6.dp))
            }
        }
        val copyLabel = stringResource(R.string.copy_text)
        val editShortLabel = stringResource(R.string.chat_screen_edit)
        val editFullLabel = stringResource(R.string.message_bubble_undo_and_edit_prompt)
        val restoreShortLabel = stringResource(R.string.message_bubble_action_restore)
        val restoreFullLabel = stringResource(R.string.message_bubble_restore_to_before_this_message)
        val fullPromptLabel = stringResource(R.string.message_bubble_view_full_prompt)
        val rawPayloadLabel = stringResource(R.string.message_bubble_view_raw_request_payload)
        val canUndoAndEdit = canEdit &&
            (message.deliveryFeedback as? MessageDeliveryFeedback.NotSent)?.canRetry != true
        val payloadToShow = message.rawContent ?: message.rawPayload
        val userActions = if (showUserActions) buildList {
            add(
                DsFloatingAction(
                    label = copyLabel,
                    icon = DsIconKind.Copy.vector,
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("Copied Prompt", message.content)
                        clipboard.setPrimaryClip(clip)
                        AppToastHelper.showToast(context.getString(R.string.message_bubble_copied_prompt), ChatToastType.SUCCESS)
                    }
                )
            )
            if (canUndoAndEdit) {
                add(
                    DsFloatingAction(
                        label = editShortLabel,
                        fullLabel = editFullLabel,
                        icon = DsIconKind.Edit.vector,
                        onClick = { onEdit(message) }
                    )
                )
            }
            if (checkpoint != null && onRestoreCheckpoint != null) {
                add(
                    DsFloatingAction(
                        label = restoreShortLabel,
                        fullLabel = restoreFullLabel,
                        icon = DsRoundedIcons.History,
                        onClick = { onRestoreCheckpoint(message) }
                    )
                )
            }
            if (isDevModeEnabled) {
                add(
                    DsFloatingAction(
                        label = fullPromptLabel,
                        icon = DsRoundedIcons.Eye,
                        onClick = { showFullPrompt = true }
                    )
                )
            }
            if (isDevModeEnabled && !payloadToShow.isNullOrBlank()) {
                add(
                    DsFloatingAction(
                        label = rawPayloadLabel,
                        icon = DsRoundedIcons.Code,
                        onClick = { onViewRawPayload?.invoke(payloadToShow) }
                    )
                )
            }
        } else emptyList()
        val popupAlignment = if (supplement) Alignment.Start else Alignment.End

        if (!supplement && docAtts.isNotEmpty()) {
            Box {
                UserMessageDocumentsCard(
                    attachments = docAtts,
                    onLongClick = { showUserActions = !showUserActions }
                )
                if (!hasBubbleBody) {
                    DsFloatingActionPopup(
                        expanded = showUserActions,
                        actions = userActions,
                        onDismissRequest = { showUserActions = false },
                        alignment = popupAlignment
                    )
                }
            }
            if (hasBubbleBody) {
                Spacer(modifier = Modifier.height(6.dp))
            }
        }

        val supplementRadius = AgclioDesign.radii.md
        val userBubbleShape = remember(supplement, supplementRadius) {
            if (supplement) RoundedCornerShape(supplementRadius)
            else RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp)
        }
        if (hasBubbleBody) {
        Box {
        Box(
            modifier = Modifier
                .then(if (supplement) Modifier.fillMaxWidth() else Modifier.widthIn(max = 330.dp))
                .bringIntoViewRequester(bubbleBringIntoView)
                .clip(userBubbleShape)
                .background(if (supplement) MaterialTheme.colorScheme.surfaceContainerLow else AppColors.userBubble)
                .then(if (supplement || ai.antigem.theme.isAppInDarkTheme()) Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f), userBubbleShape) else Modifier)
                .clickable { showUserActions = !showUserActions }
                .padding(horizontal = if (supplement) 12.dp else 16.dp, vertical = if (supplement) 8.dp else 11.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(if (supplement) 4.dp else 8.dp)) {
                if (supplement) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.chat_supplement_instruction), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.weight(1f))
                        val delivery = message.supplementDelivery
                        Text(
                            stringResource(
                                when (delivery) {
                                    ai.antigem.domain.model.SupplementDelivery.SENDING -> R.string.chat_supplement_sending
                                    ai.antigem.domain.model.SupplementDelivery.WAITING_FOR_AGENT -> R.string.chat_supplement_waiting
                                    ai.antigem.domain.model.SupplementDelivery.UNCONFIRMED -> R.string.chat_supplement_unconfirmed
                                    ai.antigem.domain.model.SupplementDelivery.REQUEUED -> R.string.chat_supplement_requeued
                                    ai.antigem.domain.model.SupplementDelivery.QUEUED -> R.string.chat_team_supplement_queued
                                    ai.antigem.domain.model.SupplementDelivery.NOT_SENT -> R.string.chat_team_supplement_not_sent
                                    null -> R.string.chat_supplement_received
                                }
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (delivery == null) chatContentColors().success else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (imageAtts.isNotEmpty()) {
                        UserMessageImagesGrid(
                            attachments = imageAtts,
                            onImageClick = { previewImageUrl = it },
                            alignment = Alignment.Start
                        )
                    }
                }
                // 1. Audio attachments player
                for (att in audioAtts) {
                    ChatAudioPlayer(attachment = att)
                }

                // 3. Document / other attachments (only inside supplement bubbles; normal sends render above as a unified card)
                if (supplement && docAtts.isNotEmpty()) {
                    for (doc in docAtts) {
                        UserMessageDocumentItem(
                            attachment = doc,
                            onLongClick = { showUserActions = !showUserActions }
                        )
                    }
                }

                // a request said in an Antigravity voice call (the bubble shows what was said, not the call's prompt)
                if (message.viaVoice) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = DsRoundedIcons.Headset,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.message_bubble_voice), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                // 4. Text content (if not just placeholder "Voice note")
                val secretMask = remember(displayContent) { SecretMasking.mask(displayContent) }
                var revealSecrets by remember(message.id, displayContent) { mutableStateOf(false) }
                val visibleContent = if (secretMask.hasSecrets && !revealSecrets) secretMask.maskedText else displayContent
                val lineCount = remember(visibleContent) { visibleContent.lines().size }
                // Keyed on the message so an edited/resent prompt always starts collapsed
                var isTextExpanded by remember(message.id, displayContent) { mutableStateOf(false) }
                // Measured, not guessed: wrapped lines count too, and short text never gets the toggle
                var isTextOverflowing by remember(message.id, displayContent) { mutableStateOf(false) }

                // Slash commands that expanded (plugins, custom commands) stand out from the typed text
                val technicalColor = chatContentColors().inlineCode
                val styledContent = remember(visibleContent, technicalColor) {
                    val ranges = ai.antigem.data.remote.PromptExpansion.commandRanges(visibleContent)
                    androidx.compose.ui.text.buildAnnotatedString {
                        append(visibleContent)
                        ranges.forEach {
                            addStyle(
                                androidx.compose.ui.text.SpanStyle(
                                    color = technicalColor,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                it.first, it.last + 1
                            )
                        }
                    }
                }
                if (hasTextContent) {
                    Column {
                        SelectionContainer {
                            Text(
                                text = styledContent,
                                fontSize = 15.5.sp,
                                lineHeight = 23.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = if (isTextExpanded) Int.MAX_VALUE else 6,
                                overflow = TextOverflow.Ellipsis,
                                onTextLayout = { if (!isTextExpanded) isTextOverflowing = it.hasVisualOverflow }
                            )
                        }
                        if (secretMask.hasSecrets) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                    .clickable { revealSecrets = !revealSecrets }
                                    .padding(vertical = 2.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = if (revealSecrets) DsRoundedIcons.EyeOff else DsRoundedIcons.Eye,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = if (revealSecrets) "隐藏已显示密钥" else "已隐藏 ${secretMask.secretCount} 处敏感密钥 · 点击查看",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (isTextExpanded || isTextOverflowing) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                    .clickable {
                                        if (isTextExpanded) collapseRequests++
                                        isTextExpanded = !isTextExpanded
                                    }
                                    .padding(vertical = 2.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (isTextExpanded) stringResource(R.string.message_bubble_show_less) else stringResource(R.string.message_bubble_show_more_lines, lineCount.toString()),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = chatContentColors().link
                                )
                            }
                        }
                    }
                }
                // what the voice said while handing the request to the agent
                if (message.viaVoice && !message.voiceLine.isNullOrBlank()) {
                    Text(
                        text = "“${message.voiceLine}…”",
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                        fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                    )
                }
            }
        }
        DsFloatingActionPopup(
            expanded = showUserActions,
            actions = userActions,
            onDismissRequest = { showUserActions = false },
            alignment = popupAlignment
        )
        }
        }
        }

        message.deliveryFeedback?.let { feedback ->
            MessageSendFeedbackRow(feedback, sendActions?.let { actions -> { actions.retry(message.id) } })
        }

        // a project checkpoint was saved right before this message: one tap to go back to it
        if (checkpoint != null && onRestoreCheckpoint != null) {
            Row(
                modifier = Modifier
                    .padding(top = 5.dp, end = 2.dp)
                    .clip(RoundedCornerShape(50))
                    .clickable { onRestoreCheckpoint(message) }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = DsRoundedIcons.History,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                    modifier = Modifier.size(12.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.message_bubble_restore_point),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                )
            }
        }

    }
}

private fun isAttachmentPlaceholderText(
    displayContent: String,
    hasAudio: Boolean,
    hasImage: Boolean,
    hasDoc: Boolean,
): Boolean {
    if (hasAudio && (displayContent == "Voice note" || displayContent == "Voice message")) return true
    if (hasImage && displayContent == "Image") return true
    if ((hasDoc || hasImage || hasAudio) && displayContent == "Attachment") return true
    return false
}

private fun formatUserDisplayContent(content: String): String {
    return content.trim()
}
