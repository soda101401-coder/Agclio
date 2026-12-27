package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsRoundedIcons
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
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
    canRetry: Boolean = true,
    isSpeaking: Boolean = false,
    onToggleSpeak: ((ChatMessage, String) -> Unit)? = null
) {
    val context = LocalContext.current

    if (message.role == MessageRole.SUMMARY) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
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
                val diagnosticText = remember(message.content, message.isStreaming, message.toolCalls) {
                    if (!message.isStreaming && message.content.contains("error", ignoreCase = true)) {
                        val diagnostics = MarkdownBlockCache.getOrParse(message.content, message.toolCalls, "default")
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
                        isSpeaking = isSpeaking,
                        onToggleSpeak = onToggleSpeak,
                        modifier = if (diagnosticText != null) Modifier else Modifier.padding(top = 6.dp)
                    )
                }
            }
        }
    }
}

/** Quiet, optically balanced action button for reply footers and execution details. */
@Composable
internal fun MessageActionIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    iconSize: Dp = DsRoundedIcons.messageSize,
    onClick: () -> Unit
) {
    DsIconButton(
        icon = icon,
        label = label,
        onClick = onClick,
        tint = tint,
        iconSize = iconSize,
        modifier = Modifier.size(32.dp)
    )
}

@Composable
internal fun MessageContentActionBar(
    text: String,
    modifier: Modifier = Modifier,
    showSelection: Boolean = false,
    readingModeCopy: Boolean = false,
    quoteText: String? = null,
    copyLabel: Int = R.string.copy_text,
    copiedLabel: Int = R.string.code_block_copied,
    fillWidth: Boolean = true,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    val context = LocalContext.current
    val quote = LocalAgentQuoteHandler.current
    var showSelectText by remember { mutableStateOf(false) }
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500L)
            copied = false
        }
    }
    Row(
        if (fillWidth) modifier.fillMaxWidth() else modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (fillWidth) AgclioDesign.spacing.xs else 0.dp)
    ) {
        if (text.isNotBlank()) {
            MessageActionIcon(
                icon = if (copied) DsRoundedIcons.Check else DsIconKind.Copy.vector,
                label = stringResource(copyLabel),
                tint = if (copied) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            ) {
                if (readingModeCopy) {
                    copyReadingMarkdownToClipboard(context, text, label = "Message")
                } else {
                    copyPlainTextToClipboard(context, text, label = "Message")
                }
                copied = true
                AppToastHelper.showToast(context.getString(copiedLabel), ChatToastType.SUCCESS)
            }
            if (showSelection) MessageActionIcon(
                icon = DsIconKind.SelectAll.vector,
                label = stringResource(R.string.message_bubble_select_text)
            ) { showSelectText = true }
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
    onOpenReplyTelemetry: ((ChatMessage) -> Unit)? = null,
    isSpeaking: Boolean = false,
    onToggleSpeak: ((ChatMessage, String) -> Unit)? = null
) {
    val usage = message.tokenUsage ?: message.turnUsage?.toTokenUsage()
    val responseText = remember(message.content, message.structuredBlocks) { responseTextForActions(message) }
    val payload = message.rawContent ?: message.rawPayload
    val viewPayload = onViewRawPayload?.let { open ->
        payload?.takeIf(String::isNotBlank)?.let { raw -> { open(raw) } }
    }
    val responseDurationMs = message.replyDurationMs
        ?: message.turnUsage?.durationMs?.takeIf { it > 0L }
        ?: usage?.durationMs?.takeIf { it > 0L }
    val hasTelemetry = message.nativeReportedTokens != null || usage != null || (responseDurationMs != null && responseDurationMs > 0L)
    val canSelectText = diagnosticText == null && responseText.isNotBlank()
    val hasDetailsSheet = hasTelemetry || viewPayload != null || (onShowArtifacts != null && artifactsCount > 0) || onOpenReplyTelemetry != null

    var showDetailsSheet by remember(message.id) { mutableStateOf(false) }
    var confirmRetry by remember(message.id) { mutableStateOf(false) }
    var showOfficeStudio by remember(message.id) { mutableStateOf(false) }

    val showDurationLink = diagnosticText == null && responseDurationMs != null && responseDurationMs > 0L

    MessageContentActionBar(
        text = diagnosticText ?: responseText,
        // Optical left alignment: 32dp button with 20dp icon has 6dp inner padding, so start = 10dp aligns icon edge with 16dp body text.
        modifier = modifier.padding(
            start = AgclioDesign.spacing.lg - 6.dp,
            end = AgclioDesign.spacing.lg,
            top = AgclioDesign.spacing.xxs,
            bottom = AgclioDesign.spacing.xxs
        ),
        showSelection = canSelectText,
        readingModeCopy = diagnosticText == null,
        quoteText = diagnosticText,
        copyLabel = if (diagnosticText == null) R.string.message_bubble_copy_message else R.string.markdown_content_copy_error_details,
        copiedLabel = if (diagnosticText == null) R.string.message_bubble_copied_response else R.string.markdown_content_error_details_copied
    ) {
        val speakText = responseText
        if (diagnosticText == null && onToggleSpeak != null && speakText.isNotBlank()) {
            MessageActionIcon(
                icon = if (isSpeaking) DsRoundedIcons.Stop else DsRoundedIcons.VolumeUp,
                label = stringResource(if (isSpeaking) R.string.voice_stop_reading else R.string.voice_read_aloud),
                tint = if (isSpeaking) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                onClick = { onToggleSpeak(message, speakText) }
            )
        }
        if (diagnosticText == null && responseText.isNotBlank()) {
            MessageActionIcon(
                icon = DsRoundedIcons.File,
                label = stringResource(R.string.office_studio_open_action),
                onClick = { showOfficeStudio = true }
            )
        }
        // a mistaken tap must not replace the reply: ask first
        if (canRetry) MessageActionIcon(
            icon = DsRoundedIcons.Refresh,
            label = stringResource(R.string.message_bubble_regenerate_response),
            onClick = { confirmRetry = true }
        )
        if (showDurationLink) {
            Spacer(Modifier.weight(1f))
            ReplyFooterDurationLink(
                durationMs = responseDurationMs,
                onClick = { showDetailsSheet = true }
            )
        } else if (hasDetailsSheet) {
            Spacer(Modifier.weight(1f))
            MessageActionIcon(
                icon = DsRoundedIcons.Usage,
                label = stringResource(R.string.reply_usage_title),
                onClick = { showDetailsSheet = true }
            )
        }
    }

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

    if (showDetailsSheet) {
        ReplyActionsAndDetailsSheet(
            message = message,
            usage = usage,
            onShowArtifacts = onShowArtifacts,
            artifactsCount = artifactsCount,
            onViewPayload = viewPayload,
            onOpenFullTelemetry = onOpenReplyTelemetry?.let { open -> { open(message) } },
            onDismiss = { showDetailsSheet = false }
        )
    }

    if (showOfficeStudio) {
        val defaultTitle = stringResource(R.string.office_studio_default_title)
        val docTitle = remember(responseText, defaultTitle) {
            extractOfficeDocumentTitle(responseText, defaultTitle)
        }
        OfficeStudioDialog(
            markdown = responseText,
            title = docTitle,
            onDismiss = { showOfficeStudio = false }
        )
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
    ChatInlineStatusCard(
        icon = DsRoundedIcons.Context,
        title = stringResource(R.string.message_bubble_context_compacted_history_summarized),
        iconTint = agentThinkingForeground(),
        expanded = expanded,
        onToggle = { expanded = !expanded },
        modifier = modifier,
        expandedContent = {
            SelectionContainer {
                Text(
                    text = summaryText,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm)
                )
            }
        }
    )
}
