@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.DsLabeledDivider

import ai.antigem.theme.AppMotion

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppIconImage
import ai.antigem.ui.agents.AgentSetupPrompt
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.collectAsState
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.theme.*
import ai.antigem.ui.components.ActiveContextSummaryCard
import ai.antigem.ui.components.LiveSummarizingCard
import ai.antigem.ui.components.MessageBubble
import ai.antigem.ui.components.MarkdownBlock
import ai.antigem.ui.components.MarkdownBlockView
import ai.antigem.ui.components.UserMessageBubble
import ai.antigem.ui.components.AssistantMessageFooter
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.InteractiveUiMenuAction
import ai.antigem.ui.components.responseTextForActions
import ai.antigem.ui.designsystem.DsConfirmDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import ai.antigem.ui.components.ThinkingAccordion
import ai.antigem.ui.components.LocalFileLinkHandler
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import androidx.compose.foundation.ScrollState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.data.checkpoint.CheckpointSummary
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.SlashCommandsCache
import ai.antigem.data.agent.paseo.PaseoSubmission


@Stable
internal data class ChatTimelineUiState(
    val currentConv: Conversation?,
    val conversations: List<Conversation>,
    val messages: List<ChatMessage>,
    val canonicalMessages: List<ChatMessage>,
    val feedItems: List<ChatFeedItem>,
    val artifacts: List<ArtifactSnapshot>,
    val attachments: List<ai.antigem.domain.model.ChatAttachment>,
    val messageCheckpoints: Map<String, CheckpointSummary>,
    val expandedToolRuns: Set<String>,
    val activeConversationKey: String,
    val agyHubUrl: String,
    val isAgyChat: Boolean,
    val isClaudeChat: Boolean,
    val isOpenCodeChat: Boolean,
    val isCodexChat: Boolean,
    val isDshChat: Boolean = false,
    val isReadOnlyChat: Boolean,
    val isActivelyRunning: Boolean,
    val systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    val conversationError: String?,
    val connectingAcp: Boolean,
    val engineStatus: ai.antigem.ui.agents.AgentStatusEntry?,
    val paseoSubmissions: Map<String, PaseoSubmission>,
    val effectiveSlashCommands: List<SlashCommandItem>,
    val slashTrigger: SlashTrigger?,
    val mentionTrigger: MentionTrigger?,
    val isAtBottom: Boolean,
    val shouldAutoScroll: Boolean,
    val isUserDragging: Boolean,
    val showScrollButton: Boolean,
    val showWorkingRow: Boolean,
    val backgroundTaskCount: Int? = null,
    val visibleRunSnapshot: ai.antigem.domain.model.AgentRunSnapshot? = null,
    val dockedQuestionId: String? = null,
    val showToolResults: Boolean = true
)

@Stable
internal class ChatTimelineCallbacks(
    val handleClaudeCommand: (ai.antigem.data.agent.claude.ClaudeAppCommand) -> Unit,
    val handleCodexCommand: (ai.antigem.data.agent.codex.CodexChatBackend.AppCommand) -> Unit,
    val onOpenLocalServerOutput: () -> Unit,
    val onShowRawPayload: ((String) -> Unit)?,
    val onOpenReplyTelemetry: (ChatMessage) -> Unit,
    val onPendingMessageAction: (PendingMessageAction?) -> Unit,
    val onRestoreCheckpoint: (Pair<ChatMessage, CheckpointSummary>?) -> Unit,
    val onOpenArtifactsDrawer: () -> Unit,
    val onSetExpandedToolRuns: (Set<String>) -> Unit,
    val onUserSentMessage: () -> Unit,
    val onResumeFollowTail: () -> Unit,
    val onPauseFollowTail: () -> Unit,
    val onQuote: (String) -> Unit,
    val onOpenAgyNativeChild: (String) -> Unit = {},
    val onOpenCodexNativeChild: (String) -> Unit = {},
    val onOpenBackgroundTasks: (() -> Unit)? = null
)

/**
 * Chat message timeline, empty/welcome state, connection/agent banners, and scroll-to-bottom control.
 * Subscribes directly to timeline-only flows ([ChatViewModel.bridgeStatusMessage], [ChatViewModel.isReconnecting],
 * [ChatViewModel.chatFontScale]) so [ChatScreen] does not capture them.
 */
@Composable
internal fun ChatTimeline(
    modifier: Modifier,
    viewModel: ChatViewModel,
    listState: LazyListState,
    emptyScrollState: ScrollState,
    inputState: androidx.compose.foundation.text.input.TextFieldState,
    state: ChatTimelineUiState,
    callbacks: ChatTimelineCallbacks,
    bottomOverlayPadding: androidx.compose.ui.unit.Dp = 0.dp,
    topOverlayPadding: androidx.compose.ui.unit.Dp = 0.dp,
    onPullUpNewChat: () -> Unit = {}
) {
    val context = LocalContext.current
    val fileLinkHandler = LocalFileLinkHandler.current
    val scope = rememberCoroutineScope()
    val renderExecutionRecord = executionRecordRenderer(viewModel, state, callbacks)
    val chatFontScale by viewModel.chatFontScale.collectAsState(initial = 1.0f)

    val currentConv = state.currentConv
    val conversations = state.conversations
    val messages = state.messages
    val lastMessageId = messages.lastOrNull()?.id
    val canonicalMessages = state.canonicalMessages
    val canonicalMessageIds = remember(canonicalMessages) { canonicalMessages.mapTo(HashSet()) { it.id } }
    val feedItems = state.feedItems
    val diagnosticFooterIds = remember(feedItems) {
        val visibleDiagnostics = feedItems.mapNotNullTo(HashSet()) { item ->
            when (item) {
                is ChatFeedItem.AssistantBlock -> item.messageId.takeIf { item.block is MarkdownBlock.AgentError }
                is ChatFeedItem.Structured -> item.messageId.takeIf { item.block is ai.antigem.domain.model.StructuredBlock.RawEventFallback }
                else -> null
            }
        }
        feedItems.filterIsInstance<ChatFeedItem.AssistantFooter>()
            .filter { it.diagnosticText != null && it.message.id in visibleDiagnostics }
            .mapTo(HashSet()) { it.message.id }
    }
    val artifacts = state.artifacts
    val messageCheckpoints = state.messageCheckpoints
    val expandedToolRuns = state.expandedToolRuns
    val isAgyChat = state.isAgyChat
    val isReadOnlyChat = state.isReadOnlyChat
    val isLoadingConversation by viewModel.isLoadingConversation.collectAsStateWithLifecycle()
    val isDevModeEnabled by viewModel.isDevModeEnabled.collectAsStateWithLifecycle()
    val isNetworkConnected by viewModel.isNetworkConnectedState.collectAsStateWithLifecycle()
    val conversationError = state.conversationError
    val paseoSubmissions = state.paseoSubmissions
    val isAtBottom = state.isAtBottom
    val showScrollButton = state.showScrollButton
    val showWorkingRow = state.showWorkingRow
    val reducedMotion = ai.antigem.theme.LocalReducedMotion.current

    fun rejectTool(toolCall: ToolCall, messageId: String) {
        if (toolCall.toolType == ToolType.ASK_CHOICE) viewModel.cancelUserChoices(toolCall, messageId)
        else viewModel.rejectTerminalTool(toolCall, messageId)
    }

                val pullUpState = rememberChatPullUpNewChatState(onTrigger = onPullUpNewChat)
                Box(
                    modifier = modifier
                ) {
                    val isExistingConversation = currentConv != null && currentConv.title != "New Chat" &&
                        conversations.any { it.id == currentConv.id }
                    val engineStatus = state.engineStatus?.takeUnless { it.isReady }
                    val isExistingChat = isExistingConversation && isLoadingConversation

                    val loadError = conversationError?.takeIf { it.isNotBlank() && currentConv != null }

                    // The feed is projected asynchronously. Never mount an empty message list
                    // between accepting a message and receiving its first renderable item.
                    if (engineStatus == null && loadError == null && feedItems.isEmpty() && isExistingChat) {
                        ai.antigem.ui.components.ConversationLoadingSkeleton(Modifier.padding(top = topOverlayPadding))
                    } else if (feedItems.isEmpty()) {
                        BoxWithConstraints(
                            modifier = Modifier.fillMaxSize().padding(top = topOverlayPadding)
                        ) {
                            val minHeight = maxHeight
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(pullUpState.emptyScrollModifier(emptyScrollState))
                                    .heightIn(min = minHeight)
                                    .padding(horizontal = 24.dp, vertical = 24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                val showGreeting = engineStatus == null && loadError == null && !state.connectingAcp
                                if (showGreeting) {
                                    if (state.currentConv?.paseo == true) {
                                        PaseoChatWelcome(seed = state.currentConv?.id.orEmpty())
                                    } else {
                                        ChatWelcome()
                                    }
                                } else {
                                    AppIconImage(
                                        contentDescription = null,
                                        modifier = Modifier.size(64.dp),
                                        showBackground = false
                                    )
                                }
                                Spacer(Modifier.height(AgclioDesign.spacing.lg))

                                if (!isNetworkConnected) {
                                    ai.antigem.ui.components.NewChatOfflinePromptCard(
                                        modifier = Modifier.padding(bottom = 20.dp)
                                    )
                                }

                                when {
                                    engineStatus != null -> {
                                        AgentSetupPrompt(
                                            entry = engineStatus,
                                            onServerLogs = callbacks.onOpenLocalServerOutput
                                        )
                                    }
                                    loadError != null -> {
                                        SelectionContainer {
                                            DsEmptyState(
                                                icon = DsRoundedIcons.Disconnected,
                                                title = stringResource(R.string.chat_screen_unable_to_load_chat),
                                                subtitle = loadError,
                                                actionLabel = stringResource(R.string.chat_screen_retry_loading),
                                                onAction = {
                                                    val id = currentConv?.id
                                                    if (id.isNullOrBlank()) viewModel.retryConnections()
                                                    else viewModel.selectConversation(id)
                                                }
                                            )
                                        }
                                    }
                                    state.connectingAcp -> {
                                        DsEmptyState(
                                            icon = DsRoundedIcons.Refresh,
                                            title = stringResource(R.string.notification_connecting)
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        val bottomIndex = feedItems.size + (if (showWorkingRow) 1 else 0) +
                            (if ((state.backgroundTaskCount ?: 0) > 0) 1 else 0)
                        val tailAnchor = remember(listState) { ChatTailAnchorRequests() }
                        // One layout-time owner for initial open, send, streaming, footer replacement
                        // and composer/IME insets. Unrelated recompositions never cancel a scroll.
                        SideEffect {
                            if (tailAnchor.shouldRequest(
                                    feedItems, bottomIndex, topOverlayPadding, bottomOverlayPadding,
                                    chatFontScale, state.shouldAutoScroll && !state.isUserDragging
                                )) {
                                listState.requestScrollToItem(bottomIndex)
                            }
                        }
                        val currentDensity = androidx.compose.ui.platform.LocalDensity.current
                        val customDensity = remember(currentDensity, chatFontScale) {
                            androidx.compose.ui.unit.Density(
                                density = currentDensity.density,
                                fontScale = currentDensity.fontScale * chatFontScale
                            )
                        }

                        // web views of this chat's blocks stay alive while the chat is open; all destroyed when it is left
                        val chatWebViewCache = remember(currentConv?.id) { ai.antigem.ui.components.ChatWebViewCache(context) }
                        DisposableEffect(chatWebViewCache) { onDispose { chatWebViewCache.close() } }

                        CompositionLocalProvider(

                            androidx.compose.ui.platform.LocalDensity provides customDensity,
                            ai.antigem.ui.components.LocalDockedQuestionId provides state.dockedQuestionId,
                            ai.antigem.ui.components.LocalQuestionInteractionEnabled provides !isReadOnlyChat,
                            ai.antigem.ui.components.LocalChatWebViewCache provides chatWebViewCache,
                            ai.antigem.ui.components.LocalAgentQuoteHandler provides if (isReadOnlyChat) null else callbacks.onQuote
                        ) {
                                // iOS-style vertical bounce at the top and bottom (also for a short chat that cannot scroll);
                                // only this list: code blocks and other sideways scrollers keep Android's own edge effect
                                val chatBounce = pullUpState.rememberChatBounce(listState)
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier.fillMaxSize().then(chatBounce.modifier),
                                    contentPadding = PaddingValues(top = 8.dp + topOverlayPadding, bottom = 8.dp + bottomOverlayPadding),
                                    userScrollEnabled = chatBounce.userScrollEnabled,
                                    overscrollEffect = chatBounce.overscrollEffect
                                ) {
                                    items(
                                        items = feedItems,
                                        key = { it.key },
                                        contentType = { it.contentType }
                                    ) { feedItem ->
                                        when (feedItem) {
                                        is ChatFeedItem.Summary -> {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                                            ) {
                                                if (feedItem.message.isStreaming) {
                                                    LiveSummarizingCard(
                                                        modelName = feedItem.message.modelId.orEmpty()
                                                    )
                                                } else {
                                                    ActiveContextSummaryCard(
                                                        summaryText = feedItem.message.content
                                                    )
                                                }
                                            }
                                        }
                                        is ChatFeedItem.Divider -> DsLabeledDivider(label = feedItem.label)
                                        is ChatFeedItem.User -> {
                                            val willDeleteOutput = lastMessageId != feedItem.message.id
                                            val submission = paseoSubmissions[feedItem.message.id]
                                                ?.takeIf { it.id !in canonicalMessageIds }
                                            UserMessageBubble(
                                                message = feedItem.message,
                                                isLastUserMessage = true,
                                                isDevModeEnabled = isDevModeEnabled,
                                                canEdit = !feedItem.message.isSupplement && !isReadOnlyChat && (state.currentConv?.let { it.acpProvider == null && !it.paseo } != false) && submission == null,
                                                onEdit = { targetMsg ->
                                                    if (willDeleteOutput) {
                                                        callbacks.onPendingMessageAction(PendingMessageAction(MessageActionType.EDIT, targetMsg))
                                                    } else {
                                                        viewModel.revertAndEditLastUserMessage(targetMsg) { restoredText ->
                                                            inputState.setTextAndPlaceCursorAtEnd(restoredText)
                                                        }
                                                    }
                                                },
                                                onViewRawPayload = callbacks.onShowRawPayload,
                                                checkpoint = messageCheckpoints[feedItem.message.id].takeUnless { feedItem.message.isSupplement },
                                                onRestoreCheckpoint = { msg ->
                                                    messageCheckpoints[msg.id]?.let { callbacks.onRestoreCheckpoint(msg to it) }
                                                }
                                            )
                                            if (submission != null) {
                                                PaseoSubmissionStatus(submission, canRestore = inputState.text.isEmpty()) {
                                                    inputState.setTextAndPlaceCursorAtEnd(submission.text)
                                                    submission.attachments.forEach(viewModel::addAttachment)
                                                    viewModel.paseoBackend.dismissSubmission(submission.id)
                                                }
                                            }
                                        }
                                        is ChatFeedItem.AssistantThinking -> {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(start = 16.dp, end = 16.dp)
                                            ) {
                                                ThinkingAccordion(
                                                    thoughtText = feedItem.thoughtText,
                                                    durationMs = feedItem.durationMs,
                                                    isStreaming = feedItem.isStreaming
                                                )
                                            }
                                        }
                                        is ChatFeedItem.CompletedTools -> {
                                            val isExpanded = feedItem.expanded || feedItem.firstBlockKey in expandedToolRuns
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 4.dp)
                                            ) {
                                                ai.antigem.ui.components.TurnExecutionSummaryCard(
                                                    summaryText = "",
                                                    stepCount = feedItem.count,
                                                    categoryCounts = feedItem.categoryCounts,
                                                    thinkingCount = feedItem.thinkingCount,
                                                    noticeCount = feedItem.noticeCount,
                                                    failureCount = feedItem.failureCount,
                                                    expanded = isExpanded,
                                                    isRunning = false,
                                                    activePhase = null,
                                                    onToggle = {
                                                        callbacks.onSetExpandedToolRuns(
                                                            if (isExpanded) expandedToolRuns - feedItem.firstBlockKey
                                                            else expandedToolRuns + feedItem.firstBlockKey
                                                        )
                                                    }
                                                ) {
                                                    ExecutionRecordDetails(feedItem.records, renderExecutionRecord,
                                                        modifier = Modifier.heightIn(max = 420.dp), bounded = true)
                                                }
                                            }
                                        }
                                        is ChatFeedItem.Structured -> {
                                            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
                                                CompositionLocalProvider(
                                                    ai.antigem.ui.components.LocalDiagnosticActionsInFooter provides (feedItem.messageId in diagnosticFooterIds)
                                                ) {
                                                    renderExecutionRecord(feedItem, null)
                                                }
                                            }
                                        }
                                        is ChatFeedItem.AssistantBlock -> {
                                            val isTool = feedItem.block is MarkdownBlock.AgentTool
                                            val isThought = feedItem.block is MarkdownBlock.AgentThought
                                            val verticalPadding = if (isTool || isThought) 0.dp else 2.dp
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(start = 16.dp, end = 16.dp, top = verticalPadding, bottom = verticalPadding)
                                            ) {
                                                val blockView: @Composable () -> Unit = {
                                                    MarkdownBlockView(
                                                        block = feedItem.block,
                                                        onApproveTool = if (isTool) { { toolCall -> viewModel.approveAndExecuteTerminalTool(toolCall, feedItem.messageId) } } else null,
                                                        onRejectTool = if (isTool) { { toolCall -> rejectTool(toolCall, feedItem.messageId) } } else null,
                                                        onTerminateTool = if (isTool) { { toolCall -> viewModel.terminateRunningTerminalTool(toolCall, feedItem.messageId) } } else null,
                                                        onSubmitChoices = if (isTool) { { toolCall, responses, summaryPayload -> viewModel.submitUserChoices(toolCall, feedItem.messageId, responses, summaryPayload) } } else null,
                                                        onSkipChoices = if (isTool) { { toolCall, responses -> viewModel.skipUserChoices(toolCall, feedItem.messageId, responses) } } else null
                                                    )
                                                }
                                                // Text is selectable per block: each list item has its own selection container, so a
                                                // selection never outlives the item when it scrolls away (one container spanning many
                                                // items crashed). Interactive blocks (tool cards, web views, media) keep their own gestures.
                                                val selectable = when (feedItem.block) {
                                                    is MarkdownBlock.Paragraph, is MarkdownBlock.Header, is MarkdownBlock.Bullet,
                                                    is MarkdownBlock.Numbered, is MarkdownBlock.Task, is MarkdownBlock.Blockquote,
                                                    is MarkdownBlock.Alert, is MarkdownBlock.Table -> true
                                                    else -> false
                                                }
                                                val replyStyle = ai.antigem.ui.components.LocalChatVisualStyle.current
                                                val isProcess = isTool ||
                                                    isThought || feedItem.block is MarkdownBlock.AgentError
                                                CompositionLocalProvider(
                                                    ai.antigem.ui.components.LocalWebViewSlot provides feedItem.key,
                                                    ai.antigem.ui.components.LocalChatVisualStyle provides if (isProcess) null else replyStyle,
                                                    ai.antigem.ui.components.LocalChatContentMuted provides isProcess,
                                                    ai.antigem.ui.components.LocalDiagnosticActionsInFooter provides (feedItem.messageId in diagnosticFooterIds)
                                                ) {
                                                    val quote = when (val block = feedItem.block) {
                                                        is MarkdownBlock.Paragraph -> block.text
                                                        is MarkdownBlock.Header -> block.text
                                                        is MarkdownBlock.Bullet -> block.text
                                                        is MarkdownBlock.Numbered -> block.text
                                                        is MarkdownBlock.Blockquote -> block.text
                                                        else -> null
                                                    }
                                                    if (!isReadOnlyChat && !quote.isNullOrBlank()) {
                                                        SwipeQuoteContent(quote, callbacks.onQuote) {
                                                            SelectionContainer { blockView() }
                                                        }
                                                    } else if (selectable) SelectionContainer { blockView() } else blockView()
                                                }
                                            }
                                        }
                                        // with the working animation on, the working row below replaces these dots
                                        // progress shows in the working row under the reply (the working animation is always on)
                                        is ChatFeedItem.AssistantTyping -> Unit
                                        is ChatFeedItem.AssistantFooter -> {
                                            val autoPreviewWorkspace = state.currentConv?.workingDirectory ?: state.currentConv?.workspaceUri
                                            val autoPreview by produceState<AutoLivePreviewMatch?>(
                                                initialValue = null,
                                                feedItem.message.id,
                                                feedItem.message.structuredBlocks.size,
                                                feedItem.message.toolCalls.size,
                                                autoPreviewWorkspace
                                            ) {
                                                value = withContext(Dispatchers.IO) {
                                                    resolveAutoLivePreview(feedItem.message, autoPreviewWorkspace)
                                                }
                                            }
                                            val canRetry = !isReadOnlyChat && (state.currentConv?.let { it.acpProvider == null && !it.paseo } != false)
                                            val diagnosticText = feedItem.diagnosticText.takeIf { feedItem.message.id in diagnosticFooterIds }
                                            val previewMatch = autoPreview
                                            if (previewMatch != null) {
                                                val ctx = LocalContext.current
                                                var confirmRetry by remember(feedItem.message.id) { mutableStateOf(false) }
                                                val copyLabel = stringResource(
                                                    if (diagnosticText == null) R.string.message_bubble_copy_message
                                                    else R.string.markdown_content_copy_error_details
                                                )
                                                val copiedToast = stringResource(
                                                    if (diagnosticText == null) R.string.message_bubble_copied_response
                                                    else R.string.markdown_content_error_details_copied
                                                )
                                                val retryLabel = stringResource(R.string.message_bubble_regenerate_response)
                                                val rawLabel = stringResource(R.string.message_bubble_view_raw_request_payload)
                                                val responseText = remember(feedItem.message.content, feedItem.message.structuredBlocks, diagnosticText) {
                                                    diagnosticText ?: responseTextForActions(feedItem.message)
                                                }
                                                val rawPayload = (feedItem.message.rawContent ?: feedItem.message.rawPayload)?.takeIf(String::isNotBlank)
                                                val foldedActions = buildList {
                                                    if (responseText.isNotBlank()) {
                                                        add(
                                                            InteractiveUiMenuAction(
                                                                label = copyLabel,
                                                                icon = DsRoundedIcons.Copy,
                                                                onClick = {
                                                                    val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                                    clipboard.setPrimaryClip(ClipData.newPlainText("Response", responseText))
                                                                    AppToastHelper.showToast(copiedToast)
                                                                }
                                                            )
                                                        )
                                                    }
                                                    if (canRetry) {
                                                        add(
                                                            InteractiveUiMenuAction(
                                                                label = retryLabel,
                                                                icon = DsRoundedIcons.Refresh,
                                                                onClick = { confirmRetry = true }
                                                            )
                                                        )
                                                    }
                                                    val showRawPayload = callbacks.onShowRawPayload
                                                    if (rawPayload != null && showRawPayload != null) {
                                                        add(
                                                            InteractiveUiMenuAction(
                                                                label = rawLabel,
                                                                icon = DsRoundedIcons.Code,
                                                                onClick = { showRawPayload(rawPayload) }
                                                            )
                                                        )
                                                    }
                                                }
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 6.dp)
                                                ) {
                                                    CompositionLocalProvider(
                                                        ai.antigem.ui.components.LocalWebViewSlot provides "${feedItem.key}:auto_preview"
                                                    ) {
                                                        ai.antigem.ui.components.InteractiveUiView(
                                                            htmlCode = "",
                                                            title = previewMatch.title,
                                                            complete = true,
                                                            filePath = previewMatch.htmlFilePath,
                                                            extraMenuActions = foldedActions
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
                                                            viewModel.retryMessage(feedItem.message)
                                                            callbacks.onUserSentMessage()
                                                        },
                                                        onDismiss = { confirmRetry = false }
                                                    )
                                                }
                                            } else {
                                                AssistantMessageFooter(
                                                    message = feedItem.message,
                                                    // fades in where the working row fades out (no pop-in at the end of a turn)
                                                    modifier = dsObjectItemMotion(appearanceOnly = true),
                                                    canRetry = canRetry,
                                                    diagnosticText = diagnosticText,
                                                    onRetry = { targetMsg ->
                                                        viewModel.retryMessage(targetMsg)
                                                        callbacks.onUserSentMessage()
                                                    },
                                                    onViewRawPayload = callbacks.onShowRawPayload,
                                                    onShowArtifacts = callbacks.onOpenArtifactsDrawer,
                                                    artifactsCount = artifacts.size,
                                                    onOpenReplyTelemetry = callbacks.onOpenReplyTelemetry
                                                )
                                            }
                                        }
                                        is ChatFeedItem.StreamingMessage -> {
                                            MessageBubble(
                                                message = feedItem.message,
                                                onApproveTool = { toolCall, msgId ->
                                                    viewModel.approveAndExecuteTerminalTool(toolCall, msgId)
                                                },
                                                onRejectTool = ::rejectTool,
                                                onTerminateTool = { toolCall, msgId ->
                                                    viewModel.terminateRunningTerminalTool(toolCall, msgId)
                                                },
                                                onSubmitChoices = { toolCall, msgId, responses, summaryPayload ->
                                                    viewModel.submitUserChoices(toolCall, msgId, responses, summaryPayload)
                                                },
                                                onSkipChoices = { toolCall, msgId, responses ->
                                                    viewModel.skipUserChoices(toolCall, msgId, responses)
                                                },
                                                summarizingModelName = feedItem.message.modelId.orEmpty(),
                                                onShowArtifacts = callbacks.onOpenArtifactsDrawer,
                                                artifactsCount = artifacts.size
                                            )
                                        }
                                        }
                                    }

                                    if (showWorkingRow) {
                                        item(key = "working_spinner", contentType = "working_spinner") {
                                            ai.antigem.ui.components.AgentWorkingSpinner(
                                                snapshot = state.visibleRunSnapshot,
                                                // leaves in the frame the reply's footer arrives, which fades in in its place
                                                modifier = dsObjectItemMotion(appearanceOnly = true)
                                            )
                                        }
                                    }

                                    val backgroundCount = state.backgroundTaskCount
                                    if (backgroundCount != null && backgroundCount > 0) {
                                        item(key = "background_task_status", contentType = "background_task_status") {
                                            ai.antigem.ui.components.BackgroundTaskStatusCard(
                                                count = backgroundCount,
                                                onOpen = callbacks.onOpenBackgroundTasks,
                                                modifier = Modifier.padding(horizontal = 16.dp)
                                            )
                                        }
                                    }

                                    // Bottom spacer to ensure scrolling reaches comfortably above the input box
                                    item(key = "bottom_anchor") {
                                        Spacer(modifier = Modifier.height(8.dp))
                                    }
                                }
                        }
                    }

                    if (feedItems.isNotEmpty()) {
                        MessageAnchorScrubber(
                            feedItems = feedItems, listState = listState,
                            onJump = { key ->
                                val index = feedItems.indexOfFirst { it.key == key }
                                if (index >= 0) {
                                    callbacks.onPauseFollowTail()
                                    scope.launch { listState.scrollToItem(index) }
                                }
                            },
                            modifier = Modifier.align(Alignment.CenterEnd)
                        )
                    }

                    // Floating Scroll-to-Bottom Button (Instant Movement)
                    val isVisible = showScrollButton && !isAtBottom && messages.isNotEmpty() && feedItems.size > 2

                    androidx.compose.animation.AnimatedVisibility(
                        visible = isVisible,
                        enter = androidx.compose.animation.fadeIn(
                            AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)
                        ) + androidx.compose.animation.scaleIn(
                            initialScale = 0.78f,
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f),
                            animationSpec = AppMotion.Springs.snappy(reducedMotion)
                        ) + androidx.compose.animation.slideInVertically(
                            animationSpec = AppMotion.Springs.snappy(reducedMotion)
                        ) { it / 2 },
                        exit = androidx.compose.animation.fadeOut(
                            AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)
                        ) + androidx.compose.animation.scaleOut(
                            targetScale = 0.78f,
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f),
                            animationSpec = AppMotion.Springs.snappy(reducedMotion)
                        ) + androidx.compose.animation.slideOutVertically(
                            animationSpec = AppMotion.Springs.snappy(reducedMotion)
                        ) { it / 2 },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 24.dp + bottomOverlayPadding)
                    ) {
                        ai.antigem.ui.designsystem.DsCircleIconButton(
                            icon = DsRoundedIcons.ArrowDown,
                            contentDescription = stringResource(R.string.chat_screen_jump_to_bottom),
                            onClick = {
                                callbacks.onResumeFollowTail()
                            }
                        )
                    }

                    TimelineSlashSuggestions(
                        viewModel = viewModel,
                        inputState = inputState,
                        slash = state.slashTrigger,
                        currentConv = currentConv,
                        isExistingConversation = isExistingConversation,
                        isClaudeChat = state.isClaudeChat,
                        isCodexChat = state.isCodexChat,
                        isOpenCodeChat = state.isOpenCodeChat,
                        isDshChat = state.isDshChat,
                        isAgyChat = isAgyChat,
                        isActivelyRunning = state.isActivelyRunning,
                        hasAttachments = state.attachments.isNotEmpty(),
                        effectiveSlashCommands = state.effectiveSlashCommands,
                        systemConnectionState = state.systemConnectionState,
                        agyHubUrl = state.agyHubUrl,
                        activeConversationKey = state.activeConversationKey,
                        bottomOverlayPadding = bottomOverlayPadding,
                        topOverlayPadding = topOverlayPadding,
                        callbacks = callbacks
                    )
                    TimelineMentionSuggestions(
                        inputState = inputState,
                        mention = state.mentionTrigger,
                        bottomOverlayPadding = bottomOverlayPadding,
                        topOverlayPadding = topOverlayPadding
                    )
                    ChatPullUpNewChatOverlay(state = pullUpState, bottomOverlayPadding = bottomOverlayPadding)
                }

    AgyTimelineConnectionBanners(
        viewModel = viewModel,
        isAgyChat = isAgyChat,
        hasMessages = messages.isNotEmpty()
    )
}

@Composable
private fun BoxScope.TimelineSlashSuggestions(
    viewModel: ChatViewModel,
    inputState: TextFieldState,
    slash: SlashTrigger?,
    currentConv: Conversation?,
    isExistingConversation: Boolean,
    isClaudeChat: Boolean,
    isCodexChat: Boolean,
    isOpenCodeChat: Boolean,
    isDshChat: Boolean,
    isAgyChat: Boolean,
    isActivelyRunning: Boolean,
    hasAttachments: Boolean,
    effectiveSlashCommands: List<SlashCommandItem>,
    systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    agyHubUrl: String,
    activeConversationKey: String,
    bottomOverlayPadding: Dp,
    topOverlayPadding: Dp,
    callbacks: ChatTimelineCallbacks
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val claudeBackend = viewModel.claudeBackend
    val openCodeBackend = viewModel.openCodeBackend
    val codexBackend = viewModel.codexBackend
    val latestConversationKey by rememberUpdatedState(activeConversationKey)
    fun dismissKeyboard() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
    // Floating Slash Commands & Skills Autocomplete Suggestions
    val slashIndex = slash?.index ?: -1
    val isSlashActive = slash != null
    val slashQuery = slash?.query ?: ""

    // opening the "/" menu reads the agent's skills again (at most every 10 s), so ones added meanwhile show
    var lastSlashRefresh by remember(currentConv?.id, currentConv?.workspaceUri, currentConv?.cloudProjectId) { mutableStateOf(0L) }
    LaunchedEffect(isSlashActive, currentConv?.id, currentConv?.workspaceUri, currentConv?.cloudProjectId) {
        if (!isSlashActive) return@LaunchedEffect
        val now = System.currentTimeMillis()
        if (now - lastSlashRefresh < 10_000) return@LaunchedEffect
        lastSlashRefresh = now
        when {
            isClaudeChat -> claudeBackend.refreshInfoForChat()
            isCodexChat -> codexBackend.refreshSkills(includeExtensions = true)
            isOpenCodeChat -> openCodeBackend.refreshSlashCommands()
            isDshChat -> viewModel.dshBackend.refreshSlashCommands()
            isAgyChat && systemConnectionState.isHubOnline -> SlashCommandsCache.refresh(agyHubUrl,
                scope = SlashCommandsCache.Scope(
                    agyHubUrl,
                    currentConv?.id.orEmpty().takeIf { isExistingConversation }.orEmpty(),
                    currentConv?.workspaceUri.orEmpty().let {
                        if (it.isBlank() || it.startsWith("file://")) it else "file://$it"
                    },
                    currentConv?.cloudProjectId.orEmpty()
                ))
        }
    }

    val customCommands = ai.antigem.data.remote.CustomSlashCommands.commands.toList()
    val slashAgent = when {
        currentConv?.paseo == true -> ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider)
        currentConv?.acpProvider != null -> when (currentConv?.acpProvider?.lowercase()) {
            "agy" -> ai.antigem.domain.model.AgentKind.AGY
            "codex" -> ai.antigem.domain.model.AgentKind.CODEX
            "claude" -> ai.antigem.domain.model.AgentKind.CLAUDE
            "opencode" -> ai.antigem.domain.model.AgentKind.OPENCODE
            else -> null
        }
        else -> currentConv?.agent
    }
    val slashLocale = androidx.compose.ui.platform.LocalConfiguration.current.locales.toLanguageTags()
    val canOpenSlashPage = slash?.nothingBefore == true && !hasAttachments
    val agySlashAtStart = slash?.nothingBefore == true
    val slashSuggestions = remember(slashQuery, effectiveSlashCommands, isSlashActive, customCommands, slashAgent, slashLocale, canOpenSlashPage, isCodexChat, isDshChat, agySlashAtStart) {
        if (!isSlashActive) emptyList()
        else {
            val custom = ai.antigem.data.remote.PromptExpansion.baseSlashItems().filterNot { candidate ->
                (isCodexChat || isDshChat || slashAgent == ai.antigem.domain.model.AgentKind.AGY) &&
                    effectiveSlashCommands.any { it.command.equals(candidate.command, ignoreCase = true) }
            }
            (custom + effectiveSlashCommands).filter { item ->
                val agyPositionValid = slashAgent != ai.antigem.domain.model.AgentKind.AGY || agySlashAtStart ||
                    (item.type == "custom" && customCommands.any { it.name == item.name && it.pluginId.isBlank() && it.skill.isBlank() })
                agyPositionValid && (item.type != "app" || canOpenSlashPage) &&
                    slashCommandPresentation(context, slashAgent, item).matches(item, slashQuery)
            }
        }
    }

    // a Claude command that needs no argument runs on tap (when nothing else is typed and no turn runs)
    val slashRunsOnTap: (SlashCommandItem) -> Boolean = { item ->
        (isClaudeChat || ((isCodexChat || isDshChat) && item.type == "command")) && item.type != "app" && item.type != "plugin" && item.type != "custom" && item.argumentHint.isBlank() &&
            (slash == null || slash.nothingBefore) && !isActivelyRunning && !hasAttachments
    }
    DsExpandableContent(
        expanded = slashSuggestions.isNotEmpty(),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(start = 12.dp, end = 12.dp, top = topOverlayPadding + 8.dp, bottom = bottomOverlayPadding + 6.dp)
    ) {
        SlashCommandOverlay(
            items = slashSuggestions,
            query = slashQuery,
            agent = slashAgent,
            runsOnTap = slashRunsOnTap,
            onPick = { item ->
                val before = inputState.text.substring(0, slashIndex)
                val appCmd = if (canOpenSlashPage && isClaudeChat && item.type == "app") claudeBackend.appCommand(item.command) else null
                val codexCmd = if (canOpenSlashPage && isCodexChat && item.type == "app") codexBackend.appCommand(item.command) else null
                when {
                    codexCmd != null -> {
                        inputState.setTextAndPlaceCursorAtEnd(before)
                        dismissKeyboard()
                        callbacks.handleCodexCommand(codexCmd)
                    }
                    appCmd != null -> {
                        inputState.setTextAndPlaceCursorAtEnd(before)
                        dismissKeyboard()
                        callbacks.handleClaudeCommand(appCmd)
                    }
                    slashRunsOnTap(item) -> {
                        // e.g. /compact: Claude Code runs a command sent as a message
                        val originKey = activeConversationKey
                        val originalText = inputState.text.toString()
                        viewModel.sendMessage(item.command) { result ->
                            if (result == SendMessageResult.SUBMITTED) {
                                callbacks.onUserSentMessage()
                                val liveDraft = if (latestConversationKey == originKey)
                                    androidx.compose.ui.text.input.TextFieldValue(inputState.text.toString(), inputState.selection) else null
                                if (viewModel.finishSubmittedDraft(originKey, originalText, liveDraft)) {
                                    inputState.clearText()
                                    dismissKeyboard()
                                }
                            }
                        }
                    }
                    else -> {
                        // "/plu:" and "/plu:<plugin>:" keep the picker open for the next level
                        val nativeSelection = if (isCodexChat) ai.antigem.data.agent.codex.CodexExtensionSelection.selection(item) else null
                        val newText = if (nativeSelection != null) "$before$nativeSelection "
                            else if (item.command.endsWith(":")) "$before${item.command}" else "$before${item.command} "
                        inputState.setTextAndPlaceCursorAtEnd(newText)
                    }
                }
            }
        )
    }
}

@Composable
private fun BoxScope.TimelineMentionSuggestions(
    inputState: TextFieldState,
    mention: MentionTrigger?,
    bottomOverlayPadding: Dp,
    topOverlayPadding: Dp
) {
    val activeChatProject by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val mentionProjectPath = activeChatProject?.path
    // Floating File Autocomplete Suggestions when user types @
    val atIndex = mention?.index ?: -1
    val isAtMentioning = mention != null
    val atQuery = mention?.query ?: ""

    // Nothing is loaded before an @mention: the bridge searches the project's files and folders by name
    // (by path when the text has a "/") once something is typed. A new keystroke (or removing the @,
    // sending, leaving) cancels the running search.
    var fileSuggestions by remember { mutableStateOf<List<ai.antigem.data.files.ExplorerEntry>>(emptyList()) }
    LaunchedEffect(isAtMentioning, atQuery, mentionProjectPath) {
        if (!isAtMentioning || atQuery.isBlank() || mentionProjectPath.isNullOrBlank()) {
            fileSuggestions = emptyList()
            return@LaunchedEffect
        }
        delay(250) // wait for a pause in typing
        fileSuggestions = ai.antigem.data.files.FileExplorerApi.searchFileNames(mentionProjectPath, atQuery, filesOnly = false)
    }

    DsExpandableContent(
        expanded = fileSuggestions.isNotEmpty(),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(start = 14.dp, end = 14.dp, top = topOverlayPadding + 8.dp, bottom = bottomOverlayPadding + 6.dp)
    ) {
        ai.antigem.ui.designsystem.DsFloatingPopover(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(vertical = AgclioDesign.spacing.xs)
        ) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
                items(fileSuggestions, key = { file -> file.path }) { file ->
                    ai.antigem.ui.designsystem.DsCompactRow(
                        title = file.name, subtitle = file.path,
                        leading = {
                            Icon(if (file.isDir) DsRoundedIcons.Folder else DsRoundedIcons.File,
                                null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(DsRoundedIcons.messageSize))
                        },
                        onClick = {
                            val newText = inputState.text.substring(0, atIndex) + "@${file.path} "
                            inputState.setTextAndPlaceCursorAtEnd(newText)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun AgyTimelineConnectionBanners(
    viewModel: ChatViewModel,
    isAgyChat: Boolean,
    hasMessages: Boolean
) {
    val isServerOnline = if (isAgyChat) viewModel.isServerOnline.collectAsStateWithLifecycle().value else null
    val bridgeStatusMessage = if (isAgyChat) viewModel.bridgeStatusMessage.collectAsStateWithLifecycle().value else null
    val isReconnecting = isAgyChat && viewModel.isReconnecting.collectAsStateWithLifecycle().value

    // Dynamic Bridge / Project / Model Initialization Banner
    DsExpandableContent(
        expanded = isAgyChat && !bridgeStatusMessage.isNullOrBlank() && !isReconnecting && isServerOnline != false
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 3.dp),
            shape = RoundedCornerShape(AgclioDesign.radii.md),
            color = dsSoftSelectedFill(),
            border = BorderStroke(
                AgclioDesign.borders.hairline,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
            )
        ) {
            DsLoadingRow(
                label = bridgeStatusMessage ?: "",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
            )
        }
    }

    // Disconnection / Reconnecting Inline Banner (Compact, non-intrusive with Reconnect action)
    DsExpandableContent(
        expanded = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
            isAgyChat && (isServerOnline == false || isReconnecting) && hasMessages
    ) {
        DsHintBanner(
            text = if (isReconnecting) stringResource(R.string.chat_screen_connecting_to_antigravity) else stringResource(R.string.chat_screen_antigravity_disconnected),
            icon = if (isReconnecting) DsRoundedIcons.Refresh else DsRoundedIcons.Disconnected,
            tone = if (isReconnecting) DsStatusTone.NEUTRAL else DsStatusTone.DANGER,
            actionLabel = if (!isReconnecting) stringResource(R.string.chat_screen_reconnect) else null,
            onAction = if (!isReconnecting) { { viewModel.retryConnections() } } else null,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 3.dp)
        )
    }
}
