package ai.antigem.ui.components

import ai.antigem.theme.chatContentColors

import ai.antigem.theme.AgclioDesign


import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsExpandableContent

import ai.antigem.theme.AppColors

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import coil.compose.AsyncImage
import android.net.Uri
import android.content.Intent
import java.io.File
import ai.antigem.data.remote.HubMediaResolver
import kotlinx.coroutines.launch
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import java.util.Locale

@Composable
fun MessageBubble(
    message: ChatMessage,
    modelId: String = "gemini",
    isDevModeEnabled: Boolean = false,
    onEdit: (ChatMessage) -> Unit = {},
    onRetry: (ChatMessage) -> Unit = {},
    onApproveTool: ((ai.antigem.domain.model.ToolCall, String) -> Unit)? = null,
    onRejectTool: ((ai.antigem.domain.model.ToolCall, String) -> Unit)? = null,
    onTerminateTool: ((ai.antigem.domain.model.ToolCall, String) -> Unit)? = null,
    onSubmitChoices: ((ai.antigem.domain.model.ToolCall, String, List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>, String) -> Unit)? = null,
    onSkipChoices: ((ai.antigem.domain.model.ToolCall, String, List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>) -> Unit)? = null,
    onUpdateSummary: ((String) -> Unit)? = null,
    onDeleteSummary: (() -> Unit)? = null,
    onViewRawPayload: ((String) -> Unit)? = null,
    onShowArtifacts: (() -> Unit)? = null,
    artifactsCount: Int = 0,
    summarizingModelName: String = "AI",
    pendingQueuedUserMessage: String? = null,
    modifier: Modifier = Modifier,
    canRetry: Boolean = true
) {
    val context = LocalContext.current

    if (message.role == MessageRole.SUMMARY) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            if (message.isStreaming) {
                LiveSummarizingCard(
                    modelName = summarizingModelName,
                    pendingQueuedMessage = pendingQueuedUserMessage
                )
            } else {
                ActiveContextSummaryCard(
                    summaryText = message.content,
                    onEditSummary = onUpdateSummary,
                    onDeleteSummary = onDeleteSummary
                )
            }
        }
        return
    }

    val isUser = message.role == MessageRole.USER
    var showUserActions by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = 16.dp,
                end = 16.dp,
                top = if (isUser) 20.dp else 4.dp,
                bottom = if (isUser) 6.dp else 10.dp
            ),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        val hasActiveRunningTool = message.toolCalls.any { it.status == "RUNNING" || it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE" }

        // Thinking block (for assistant responses)
        val msgThought = message.thoughtText
        if (!isUser && !msgThought.isNullOrEmpty()) {
            ThinkingAccordion(
                thoughtText = msgThought,
                durationMs = message.thoughtDurationMs,
                isStreaming = message.isStreaming && !hasActiveRunningTool
            )
            Spacer(modifier = Modifier.height(4.dp))
        }

        // Context Compaction / Summary Banner (if this turn contains a summary)
        val msgSummary = message.contextSummary
        if (!msgSummary.isNullOrBlank() && msgSummary != "null") {
            ContextSummaryCheckpointBanner(summaryText = msgSummary)
        }

        // Message Content Bubble
        if (isUser) {
            Column(horizontalAlignment = Alignment.End) {
                val userBubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp)
                Box(
                    modifier = Modifier
                        .widthIn(max = 320.dp)
                        .clip(userBubbleShape)
                        .background(ai.antigem.theme.AppColors.userBubble)
                        .then(if (ai.antigem.theme.isAppInDarkTheme()) Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f), userBubbleShape) else Modifier)
                        .clickable { showUserActions = !showUserActions }
                        .padding(horizontal = 16.dp, vertical = 11.dp)
                ) {
                    SelectionContainer {
                        Text(
                            text = message.content,
                            fontSize = 15.5.sp,
                            lineHeight = 23.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                // Action icons shown on tap/press below sent user message
                DsExpandableContent(
                    expanded = showUserActions
                ) {
                    Row(
                        modifier = Modifier.padding(top = 4.dp, end = 2.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Copy Prompt
                        DsIconButton(
                            icon = DsRoundedIcons.Copy,
                            label = stringResource(R.string.copy_text),
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val clip = ClipData.newPlainText("Copied Prompt", message.content)
                                clipboard.setPrimaryClip(clip)
                                AppToastHelper.showToast(context.getString(R.string.message_bubble_copied_prompt), ChatToastType.SUCCESS)
                                showUserActions = false
                            },
                            modifier = Modifier.size(32.dp),
                            tint = DsRoundedIcons.foreground(),
                            iconSize = DsRoundedIcons.messageSize
                        )

                        Spacer(modifier = Modifier.width(4.dp))

                        // Edit Prompt
                        DsIconButton(
                            icon = DsRoundedIcons.Edit,
                            label = stringResource(R.string.message_bubble_edit_prompt),
                            onClick = {
                                onEdit(message)
                                showUserActions = false
                            },
                            modifier = Modifier.size(32.dp),
                            tint = DsRoundedIcons.foreground(),
                            iconSize = DsRoundedIcons.messageSize
                        )

                        Spacer(modifier = Modifier.width(4.dp))

                        // Retry Prompt
                        DsIconButton(
                            icon = DsRoundedIcons.Refresh,
                            label = stringResource(R.string.message_bubble_retry_prompt),
                            onClick = {
                                onRetry(message)
                                showUserActions = false
                            },
                            modifier = Modifier.size(32.dp),
                            tint = DsRoundedIcons.foreground(),
                            iconSize = DsRoundedIcons.messageSize
                        )

                        val payloadToShow = message.rawContent ?: message.rawPayload
                        if (isDevModeEnabled && !payloadToShow.isNullOrBlank()) {
                            Spacer(modifier = Modifier.width(4.dp))
                            DsIconButton(
                                icon = DsRoundedIcons.Code,
                                label = stringResource(R.string.message_bubble_view_raw_request_payload),
                                onClick = {
                                    onViewRawPayload?.invoke(payloadToShow)
                                    showUserActions = false
                                },
                                modifier = Modifier.size(32.dp),
                                tint = DsRoundedIcons.foreground(),
                                iconSize = DsRoundedIcons.messageSize
                            )
                        }
                    }
                }
            }
        } else {
            // Assistant response
            Column(modifier = Modifier.fillMaxWidth()) {
                val diagnosticText = remember(message) {
                    if (!message.isStreaming && message.content.contains("error", ignoreCase = true)) {
                        val diagnostics = parseMarkdownBlocks(message.content, message.toolCalls)
                            .filterIsInstance<MarkdownBlock.AgentError>()
                        diagnosticOnlyFooterText(message, diagnostics.singleOrNull()?.diagnosticText())
                    } else null
                }
                if (message.content.isNotEmpty() || message.toolCalls.isNotEmpty()) {
                    SelectionContainer {
                        CompositionLocalProvider(LocalDiagnosticActionsInFooter provides (diagnosticText != null)) {
                            MarkdownContent(
                                content = message.content,
                                toolCalls = message.toolCalls,
                                onApproveTool = if (onApproveTool != null) { toolCall -> onApproveTool(toolCall, message.id) } else null,
                                onRejectTool = if (onRejectTool != null) { toolCall -> onRejectTool(toolCall, message.id) } else null,
                                onTerminateTool = if (onTerminateTool != null) { toolCall -> onTerminateTool(toolCall, message.id) } else null,
                                onSubmitChoices = if (onSubmitChoices != null) { toolCall, responses, summary -> onSubmitChoices(toolCall, message.id, responses, summary) } else null,
                                onSkipChoices = if (onSkipChoices != null) { toolCall, responses -> onSkipChoices(toolCall, message.id, responses) } else null
                            )
                        }
                    }

                } else if (message.isStreaming && !hasActiveRunningTool && message.content.isEmpty() && message.thoughtText.isNullOrEmpty() && message.toolCalls.isEmpty()) {
                    ModelTypingIndicator(modelId = modelId)
                }

                if (!message.isStreaming && message.content.isNotEmpty()) {
                    AssistantMessageFooter(
                        message = message,
                        isDevModeEnabled = isDevModeEnabled,
                        onRetry = onRetry,
                        onViewRawPayload = onViewRawPayload,
                        onShowArtifacts = onShowArtifacts,
                        artifactsCount = artifactsCount,
                        canRetry = canRetry,
                        diagnosticText = diagnosticText,
                        modifier = if (diagnosticText != null) Modifier else Modifier.padding(top = 6.dp)
                    )
                }
            }
        }
    }
}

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
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val supplement = message.isSupplement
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

        val audioAtts = remember(message.attachments) { message.attachments.filter { it.isAudio } }
        val imageAtts = remember(message.attachments) {
            message.attachments.filter {
                // an image sent only by path (too big to shrink, TIFF, …) is a file card that opens it
                !(it.reference && it.base64.isNullOrBlank()) && (
                    it.isImage || it.name.endsWith(".jpg", true) || it.name.endsWith(".png", true) ||
                        it.name.endsWith(".jpeg", true) || it.name.endsWith(".webp", true) ||
                        it.name.endsWith(".gif", true) || it.mimeType?.startsWith("image/") == true
                )
            }
        }
        val docAtts = remember(message.attachments, imageAtts) {
            message.attachments.filter { !it.isAudio && !imageAtts.contains(it) }
        }
        val displayContent = remember(message.content) { formatUserDisplayContent(message.content) }
        val hasTextContent = displayContent.isNotBlank() &&
            !(audioAtts.isNotEmpty() && (displayContent == "Voice note" || displayContent == "Voice message"))
        val hasBubbleBody = supplement || audioAtts.isNotEmpty() || docAtts.isNotEmpty() ||
            message.viaVoice || !message.voiceLine.isNullOrBlank() || hasTextContent

        if (!supplement && imageAtts.isNotEmpty()) {
            UserMessageImagesGrid(
                attachments = imageAtts,
                onImageClick = { previewImageUrl = it }
            )
            if (hasBubbleBody) {
                Spacer(modifier = Modifier.height(6.dp))
            }
        }

        val userBubbleShape = if (supplement) RoundedCornerShape(AgclioDesign.radii.md) else
            RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp)
        if (hasBubbleBody) {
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

                // 3. Document / other attachments
                if (docAtts.isNotEmpty()) {
                    for (doc in docAtts) {
                        UserMessageDocumentItem(attachment = doc)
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
                if (displayContent.isNotBlank() && !(audioAtts.isNotEmpty() && (displayContent == "Voice note" || displayContent == "Voice message"))) {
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

        // Action icons shown on tap/press below sent user message
        DsExpandableContent(
            expanded = showUserActions
        ) {
            Row(
                modifier = Modifier.padding(top = 4.dp, end = 2.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Copy Prompt
                DsIconButton(
                    icon = DsIconKind.Copy.vector,
                    label = stringResource(R.string.copy_text),
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("Copied Prompt", message.content)
                        clipboard.setPrimaryClip(clip)
                        AppToastHelper.showToast(context.getString(R.string.message_bubble_copied_prompt), ChatToastType.SUCCESS)
                        showUserActions = false
                    },
                    tint = DsRoundedIcons.foreground(),
                    iconSize = DsRoundedIcons.messageSize,
                    modifier = Modifier.size(32.dp)
                )

                // The full prompt as sent, hidden parts included (developer mode only)
                if (isDevModeEnabled) {
                    Spacer(modifier = Modifier.width(4.dp))
                    DsIconButton(
                        icon = DsRoundedIcons.Eye,
                        label = stringResource(R.string.message_bubble_view_full_prompt),
                        onClick = {
                            showFullPrompt = true
                            showUserActions = false
                        },
                        tint = DsRoundedIcons.foreground(),
                        iconSize = DsRoundedIcons.messageSize,
                        modifier = Modifier.size(32.dp)
                    )
                }

                // Edit Prompt
                if (canEdit) Spacer(modifier = Modifier.width(4.dp))
                if (canEdit) DsIconButton(
                    icon = DsIconKind.Edit.vector,
                    label = stringResource(R.string.message_bubble_undo_and_edit_prompt),
                    onClick = {
                        onEdit(message)
                        showUserActions = false
                    },
                    tint = DsRoundedIcons.foreground(),
                    iconSize = DsRoundedIcons.messageSize,
                    modifier = Modifier.size(32.dp)
                )

                // Go back to the project checkpoint saved before this message
                if (checkpoint != null && onRestoreCheckpoint != null) {
                    Spacer(modifier = Modifier.width(4.dp))
                    DsIconButton(
                        icon = DsRoundedIcons.History,
                        label = stringResource(R.string.message_bubble_restore_to_before_this_message),
                        onClick = {
                            onRestoreCheckpoint(message)
                            showUserActions = false
                        },
                        tint = DsRoundedIcons.foreground(),
                        iconSize = DsRoundedIcons.messageSize,
                        modifier = Modifier.size(32.dp)
                    )
                }

                val payloadToShow = message.rawContent ?: message.rawPayload
                if (isDevModeEnabled && !payloadToShow.isNullOrBlank()) {
                    Spacer(modifier = Modifier.width(4.dp))
                    DsIconButton(
                        icon = DsRoundedIcons.Code,
                        label = stringResource(R.string.message_bubble_view_raw_request_payload),
                        onClick = {
                            onViewRawPayload?.invoke(payloadToShow)
                            showUserActions = false
                        },
                        tint = DsRoundedIcons.foreground(),
                        iconSize = DsRoundedIcons.messageSize,
                        modifier = Modifier.size(32.dp)
                    )
                }
            }
        }
    }
}

/** Same action sizing, spacing and copy semantics for replies and execution details. */
@Composable
internal fun MessageActionIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    DsIconButton(icon = icon, label = label, onClick = onClick,
        tint = DsRoundedIcons.foreground().copy(alpha = 0.84f), iconSize = DsRoundedIcons.messageSize,
        modifier = Modifier.size(32.dp))
}

@Composable
internal fun MessageContentActionBar(
    text: String,
    modifier: Modifier = Modifier,
    showSelection: Boolean = false,
    quoteText: String? = null,
    copyLabel: Int = R.string.copy_text,
    copiedLabel: Int = R.string.code_block_copied,
    fillWidth: Boolean = true,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    val context = LocalContext.current
    val quote = LocalAgentQuoteHandler.current
    var showSelectText by remember { mutableStateOf(false) }
    Row(if (fillWidth) modifier.fillMaxWidth() else modifier, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (fillWidth) AgclioDesign.spacing.xs else 0.dp)) {
        if (text.isNotBlank()) {
            MessageActionIcon(DsIconKind.Copy.vector, stringResource(copyLabel)) {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Message", text))
                AppToastHelper.showToast(context.getString(copiedLabel), ChatToastType.SUCCESS)
            }
            if (showSelection) MessageActionIcon(DsIconKind.SelectAll.vector,
                stringResource(R.string.message_bubble_select_text)) { showSelectText = true }
        }
        if (quote != null && !quoteText.isNullOrBlank()) {
            MessageActionIcon(DsRoundedIcons.Reply, stringResource(R.string.agclio_gesture_quote)) {
                quote(quoteText)
            }
        }
        trailing()
    }
    if (showSelectText) SelectTextSheet(content = text) { showSelectText = false }
}

@Composable
fun AssistantMessageFooter(
    message: ChatMessage,
    isDevModeEnabled: Boolean = false,
    onRetry: (ChatMessage) -> Unit = {},
    onViewRawPayload: ((String) -> Unit)? = null,
    onShowArtifacts: (() -> Unit)? = null,
    artifactsCount: Int = 0,
    /** false in a read-only chat: no "regenerate". */
    canRetry: Boolean = true,
    modifier: Modifier = Modifier,
    agent: ai.antigem.domain.model.AgentKind? = null,
    displayModel: String? = null,
    diagnosticText: String? = null,
    onOpenReplyTelemetry: ((ChatMessage) -> Unit)? = null
) {
    val usage = message.tokenUsage
    val responseText = remember(message.content, message.structuredBlocks) { responseTextForActions(message) }
    val payload = message.rawContent ?: message.rawPayload
    val viewPayload = onViewRawPayload?.let { open ->
        payload?.takeIf(String::isNotBlank)?.let { raw -> { open(raw) } }
    }
    MessageContentActionBar(
        text = diagnosticText ?: responseText,
        modifier = modifier.padding(
            start = AgclioDesign.spacing.lg,
            end = AgclioDesign.spacing.xxl + AgclioDesign.spacing.sm,
            top = AgclioDesign.spacing.xxs,
            bottom = AgclioDesign.spacing.xxs
        ),
        showSelection = diagnosticText == null,
        quoteText = diagnosticText,
        copyLabel = if (diagnosticText == null) R.string.message_bubble_copy_message else R.string.markdown_content_copy_error_details,
        copiedLabel = if (diagnosticText == null) R.string.message_bubble_copied_response else R.string.markdown_content_error_details_copied
    ) {
        // a mistaken tap must not replace the reply: ask first
        var confirmRetry by remember { mutableStateOf(false) }
        if (canRetry) MessageActionIcon(
            icon = DsRoundedIcons.Refresh,
            label = stringResource(R.string.message_bubble_regenerate_response),
            onClick = { confirmRetry = true }
        )
        if (confirmRetry) {
            DsConfirmDialog(
                title = stringResource(R.string.message_bubble_regenerate_response_2),
                message = stringResource(R.string.message_bubble_the_same_message_is_sent_again_and),
                confirmLabel = stringResource(R.string.chat_screen_regenerate),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                onConfirm = {
                    confirmRetry = false
                    onRetry(message)
                },
                onDismiss = { confirmRetry = false }
            )
        }

        if (usage == null && viewPayload != null) {
            DsIconButton(
                icon = DsRoundedIcons.Code,
                label = stringResource(R.string.message_bubble_view_raw_request_payload),
                onClick = viewPayload,
                tint = DsRoundedIcons.foreground().copy(alpha = 0.84f),
                iconSize = DsRoundedIcons.messageSize,
                modifier = Modifier.size(32.dp)
            )
        }

        if (onShowArtifacts != null && artifactsCount > 0) {
            DsIconButton(
                icon = DsRoundedIcons.Runtime,
                label = stringResource(R.string.message_bubble_view_artifacts, artifactsCount.toString()),
                onClick = onShowArtifacts,
                tint = DsRoundedIcons.foreground().copy(alpha = 0.84f),
                iconSize = DsRoundedIcons.messageSize,
                modifier = Modifier.size(32.dp)
            )
        }
        if (message.nativeReportedTokens != null || usage != null || message.replyDurationMs != null) {
            Spacer(Modifier.weight(1f))
            ReplyUsageLink(message, usage, viewPayload, onOpenReplyTelemetry = onOpenReplyTelemetry)
        }
    }
}

@Composable
fun ModelTypingIndicator(
    modelId: String,
    modifier: Modifier = Modifier
) {
    AgentWorkingSpinner(modifier = modifier)
}

fun formatDuration(durationMs: Long): String {
    if (durationMs <= 0) return ""
    val totalSeconds = (durationMs + 500) / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return when {
        minutes > 0 && seconds > 0 -> "${minutes}m ${seconds}s"
        minutes > 0 -> "${minutes}m"
        durationMs < 1000 -> "${durationMs}ms"
        totalSeconds < 10 -> String.format(Locale.US, "%.1fs", durationMs / 1000f)
        else -> "${seconds}s"
    }
}

@Composable
fun ContextSummaryCheckpointBanner(
    summaryText: String,
    modifier: Modifier = Modifier
) {
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    var expanded by remember(summaryText, detailed) { mutableStateOf(detailed) }
    AgentExecutionGroup(
        title = stringResource(R.string.message_bubble_context_compacted_history_summarized),
        expanded = expanded, onToggle = { expanded = !expanded },
        modifier = modifier, compact = true,
        leading = { Icon(DsRoundedIcons.Context, null, tint = agentThinkingForeground(), modifier = Modifier.size(16.dp)) }
    ) {
        SelectionContainer {
            Text(summaryText, style = AgclioDesign.typography.rowSubtitle)
        }
    }
}

private fun formatUserDisplayContent(content: String): String {
    return content.trim()
}

@Composable
private fun UserMessageImageItem(
    attachment: ai.antigem.domain.model.ChatAttachment,
    modifier: Modifier = Modifier,
    onImageClick: (String) -> Unit
) {
    val context = LocalContext.current
    val rawUri: String = remember(attachment) {
        val path = attachment.path
        val localUri = attachment.localUri
        val attUrl = attachment.url
        when {
            !localUri.isNullOrBlank() -> localUri
            !attUrl.isNullOrBlank() -> ai.antigem.data.preferences.AuthPreferences.rebaseBridgeUrl(attUrl)
            path.startsWith("data:image/") || path.startsWith("http://") || path.startsWith("https://") || path.startsWith("content://") -> path
            path.startsWith("file://") -> path
            path.isNotBlank() -> "file://$path"
            else -> ""
        }
    }
    val memKey = remember(rawUri) { HubMediaResolver.normalizeKey(rawUri) }
    var resolvedUri by remember(rawUri) {
        mutableStateOf(if (rawUri.isNotBlank()) HubMediaResolver.getResolvedUriSync(context, rawUri) else "")
    }

    LaunchedEffect(rawUri) {
        if (rawUri.isNotBlank() && !HubMediaResolver.isLocalOrCached(context, rawUri)) {
            val res = HubMediaResolver.resolveMediaUri(context, rawUri)
            if (res.isNotBlank()) {
                resolvedUri = res
            }
        }
    }

    // a bridge file needs the authenticated fetch above; Coil alone would be refused
    val finalUri = resolvedUri.ifBlank { if (HubMediaResolver.isBridgeFileUrl(rawUri)) "" else rawUri }
    val coilData: Any? = remember(finalUri, attachment.base64, memKey) {
        val cachedBytes = HubMediaResolver.getImageBytes(memKey)
        when {
            cachedBytes != null -> cachedBytes
            finalUri.startsWith("data:image/") -> {
                try {
                    val b64 = finalUri.substringAfter("base64,")
                    android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                } catch (e: Exception) {
                    finalUri
                }
            }
            !attachment.base64.isNullOrBlank() -> {
                try {
                    android.util.Base64.decode(attachment.base64, android.util.Base64.DEFAULT)
                } catch (e: Exception) {
                    finalUri
                }
            }
            finalUri.isNotBlank() -> finalUri
            else -> null
        }
    }

    val thumbShape = RoundedCornerShape(16.dp)
    Box(
        modifier = modifier
            .clip(thumbShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f), thumbShape)
            .clickable {
                when {
                    finalUri.isNotBlank() -> onImageClick(finalUri)
                    // image kept only as data (e.g. a reopened Claude chat)
                    !attachment.base64.isNullOrBlank() -> onImageClick("data:${attachment.mimeType ?: "image/jpeg"};base64,${attachment.base64}")
                }
            },
        contentAlignment = Alignment.Center
    ) {
        if (coilData != null) {
            AsyncImage(
                model = coil.request.ImageRequest.Builder(context)
                    .data(coilData)
                    .memoryCacheKey(memKey.ifBlank { null })
                    .crossfade(false)
                    .listener(
                        onSuccess = { _, _ -> android.util.Log.d("ANTI_MEDIA", "AsyncImage: Loaded successfully for ${attachment.name}") },
                        onError = { _, res -> android.util.Log.e("ANTI_MEDIA", "AsyncImage: Failed for ${attachment.name}: ${res.throwable.message}") }
                    )
                    .build(),
                contentDescription = attachment.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = DsRoundedIcons.Image,
                contentDescription = attachment.name,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier.size(26.dp)
            )
        }
    }
}

@Composable
private fun UserMessageImagesGrid(
    attachments: List<ai.antigem.domain.model.ChatAttachment>,
    onImageClick: (String) -> Unit,
    alignment: Alignment.Horizontal = Alignment.End
) {
    if (attachments.isEmpty()) return

    val thumbSize = 88.dp
    val chunks = remember(attachments) { attachments.chunked(3) }
    Column(
        horizontalAlignment = alignment,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        for (row in chunks) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (att in row) {
                    UserMessageImageItem(
                        attachment = att,
                        modifier = Modifier.size(thumbSize),
                        onImageClick = onImageClick
                    )
                }
            }
        }
    }
}

@Composable
private fun UserMessageDocumentItem(
    attachment: ai.antigem.domain.model.ChatAttachment
) {
    val context = LocalContext.current
    val fileLinkHandler = LocalFileLinkHandler.current
    val scope = rememberCoroutineScope()

    val isText = remember(attachment) {
        val mime = attachment.mimeType?.lowercase() ?: ""
        val ext = (attachment.name.ifBlank { attachment.path }).substringAfterLast('.', "").lowercase()
        mime.startsWith("text/") || mime.contains("json") || mime.contains("javascript") ||
                mime.contains("xml") || mime.contains("yaml") || mime.contains("toml") ||
                mime.contains("markdown") || ext in listOf(
            "txt", "md", "markdown", "kt", "kts", "java", "py", "js", "ts", "jsx", "tsx",
            "html", "css", "json", "xml", "yaml", "yml", "toml", "sh", "bash", "c", "cpp",
            "h", "hpp", "rs", "go", "sql", "gradle", "properties", "conf", "ini", "log", "env"
        )
    }

    Surface(
        shape = RoundedCornerShape(AgclioDesign.radii.md),
        color = MaterialTheme.colorScheme.background.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .clickable {
                if (attachment.reference && attachment.path.isNotBlank()) {
                    // a file on the agent's machine (sent by path): opened like any file link (encoded, the handler decodes)
                    fileLinkHandler.onOpenFile(java.net.URLEncoder.encode(attachment.path, "UTF-8"))
                    return@clickable
                }
                if (!attachment.localUri.isNullOrBlank() || !attachment.base64.isNullOrBlank()) {
                    scope.launch {
                        openChatLocalAttachment(context, attachment)
                    }
                    return@clickable
                }
                val bridgeUrl = attachment.url?.takeIf { HubMediaResolver.isBridgeFileUrl(it) }
                if (bridgeUrl != null && attachment.localUri.isNullOrBlank()) {
                    // saved on the bridge (Claude chat): fetch it, then open like a local file
                    scope.launch {
                        val file = HubMediaResolver.downloadBridgeFile(context, bridgeUrl, attachment.name)
                        if (file == null) {
                            AppToastHelper.showToast(context.getString(R.string.message_bubble_attachment_unavailable, attachment.name), ChatToastType.ERROR)
                        } else if (isText) {
                            fileLinkHandler.onOpenFile(file.absolutePath)
                        } else {
                            try {
                                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                val intent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(uri, attachment.mimeType ?: "*/*")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(intent, attachment.name))
                            } catch (e: Exception) {
                                AppToastHelper.showToast(context.getString(R.string.message_bubble_cannot_open, e.message.orEmpty()), ChatToastType.ERROR)
                            }
                        }
                    }
                    return@clickable
                }
                if (isText) {
                    val targetPath = when {
                        attachment.path.isNotBlank() -> attachment.path
                        !attachment.localUri.isNullOrBlank() -> attachment.localUri.orEmpty()
                        else -> ""
                    }
                    if (targetPath.isNotBlank()) fileLinkHandler.onOpenFile(targetPath)
                    else AppToastHelper.showToast(context.getString(R.string.message_bubble_attachment_unavailable, attachment.name), ChatToastType.ERROR)
                } else {
                    try {
                        val uri = when {
                            !attachment.localUri.isNullOrBlank() -> Uri.parse(attachment.localUri)
                            attachment.path.isNotBlank() && File(attachment.path).exists() -> {
                                val file = File(attachment.path)
                                androidx.core.content.FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    file
                                )
                            }
                            else -> null
                        }
                        if (uri != null) {
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, attachment.mimeType ?: "*/*")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(intent, attachment.name))
                        } else {
                            AppToastHelper.showToast(context.getString(R.string.message_bubble_attachment_unavailable, attachment.name), ChatToastType.ERROR)
                        }
                    } catch (e: Exception) {
                        AppToastHelper.showToast(context.getString(R.string.message_bubble_cannot_open, e.message.orEmpty()), ChatToastType.ERROR)
                    }
                }
            }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = DsRoundedIcons.File,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = attachment.name,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = chatContentColors().link,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (attachment.size > 0L) {
                    val sizeKb = attachment.size / 1024.0
                    val sizeStr = if (sizeKb >= 1024) String.format("%.1f MB", sizeKb / 1024.0) else String.format("%.0f KB", sizeKb)
                    Text(
                        text = sizeStr,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
            }
        }
    }
}


/** Shared draft/history preview for phone-owned attachments. Never route their URI through a guest runtime. */
internal suspend fun openChatLocalAttachment(context: Context, attachment: ai.antigem.domain.model.ChatAttachment) {
    try {
        val uri = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            ai.antigem.data.files.AttachedFiles.previewUri(context, attachment)
        } ?: error(context.getString(R.string.message_bubble_attachment_unavailable, attachment.name))
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, context.contentResolver.getType(uri) ?: attachment.mimeType ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, attachment.name))
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        AppToastHelper.showToast(context.getString(R.string.message_bubble_cannot_open, failure.message.orEmpty()), ChatToastType.ERROR)
    }
}
