@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsAgentStatusEnter
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.DsLabeledDivider


import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppIconImage
import ai.antigem.ui.components.ArtifactDeliveryGroupFrame
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.agents.AgentSetupPrompt
import ai.antigem.ui.designsystem.DsEmptyState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.collectAsState
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import androidx.compose.foundation.ScrollState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.data.checkpoint.CheckpointSummary
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.agent.paseo.PaseoSubmission

@Stable
internal data class ChatTimelineUiState(
    val currentConv: Conversation?,
    val conversations: List<Conversation>,
    val messages: List<ChatMessage>,
    val canonicalMessages: List<ChatMessage>,
    val hasLocalAcpHistoryMessages: Boolean,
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
    val backgroundTaskCount: Int? = null,
    val workingSnapshot: ai.antigem.domain.model.AgentRunSnapshot? = null,
    val dockedQuestionId: String? = null,
    val showToolResults: Boolean = true,
    val speakingMessageId: String? = null
)

@Stable
internal data class ChatTimelineCallbacks(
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
    val onOpenBackgroundTasks: (() -> Unit)? = null,
    val onToggleSpeak: (ChatMessage, String) -> Unit = { _, _ -> }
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
    val hasSubmissions = state.paseoSubmissions.isNotEmpty()
    val canonicalMessageIds = remember(canonicalMessages, hasSubmissions) {
        if (hasSubmissions) canonicalMessages.mapTo(HashSet()) { it.id } else emptySet()
    }
    val feedItems = state.feedItems
    val hiddenTailDiffSummaryKey = remember(feedItems, state.isActivelyRunning) {
        if (!state.isActivelyRunning) null else {
            feedItems.asReversed().asSequence()
                .takeWhile { it !is ChatFeedItem.User || it.message.isSupplement }
                .firstOrNull { it is ChatFeedItem.TurnDiffSummary }
                ?.key
        }
    }
    val diagnosticFooterIds = remember(feedItems) {
        val visibleDiagnostics = feedItems.mapNotNullTo(HashSet()) { item ->
            when (item) {
                is ChatFeedItem.AssistantBlock -> item.messageId.takeIf { item.block is MarkdownBlock.AgentError }
                is ChatFeedItem.Structured -> item.messageId.takeIf { item.block is ai.antigem.domain.model.StructuredBlock.RawEventFallback }
                else -> null
            }
        }
        if (visibleDiagnostics.isEmpty()) emptySet() else feedItems.mapNotNullTo(HashSet()) { item ->
            if (item is ChatFeedItem.AssistantFooter && item.diagnosticText != null &&
                item.message.id in visibleDiagnostics
            ) item.message.id else null
        }
    }
    val artifacts = state.artifacts
    val messageCheckpoints = state.messageCheckpoints
    val expandedToolRuns = state.expandedToolRuns
    val isAgyChat = state.isAgyChat
    val isReadOnlyChat = state.isReadOnlyChat
    val forkAgyReply = rememberAgyReplyFork(viewModel, currentConv?.takeUnless { isReadOnlyChat || it.acpProvider == null }?.id, messages)
    val isLoadingConversation by viewModel.isLoadingConversation.collectAsStateWithLifecycle()
    val isDevModeEnabled by viewModel.isDevModeEnabled.collectAsStateWithLifecycle()
    val isNetworkConnected by viewModel.isNetworkConnectedState.collectAsStateWithLifecycle()
    val conversationError = state.conversationError
    val paseoSubmissions = state.paseoSubmissions
    val isAtBottom = state.isAtBottom
    val showScrollButton = state.showScrollButton
    val workingSnapshot = state.workingSnapshot
    val activeTraceKey = remember(feedItems, workingSnapshot) {
        activeTailTraceKey(feedItems, workingSnapshot)
    }
    val showTailWorkingSpinner = remember(feedItems, workingSnapshot, activeTraceKey) {
        workingSnapshot != null && activeTraceKey == null && !isStreamingProseAtTail(feedItems, workingSnapshot)
    }
    var collapsedLiveTraceKeys by remember(currentConv?.id) { mutableStateOf(emptySet<String>()) }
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
                    val userEnterTracker = remember { ChatUserEnterTracker() }
                    userEnterTracker.onFeedUpdated(
                        conversationKey = currentConv?.firstPromptHandoff?.draftId ?: currentConv?.id ?: "new",
                        feedItems = feedItems,
                        isExistingConversation = isExistingConversation,
                        isLoadingConversation = isLoadingConversation
                    )
                    val engineStatus = state.engineStatus?.takeUnless { it.isReady }
                    val acpStripHandlesError = currentConv?.acpProvider != null && !isReadOnlyChat
                    val loadError = conversationError?.takeIf { it.isNotBlank() && currentConv != null && !acpStripHandlesError }

                    val historyPlaceholder = if (feedItems.isEmpty()) {
                        chatHistoryPlaceholder(currentConv, isExistingConversation, isLoadingConversation,
                            messages.any { it.role == MessageRole.USER }, engineStatus != null || loadError != null,
                            hasLocalAcpHistoryMessages = state.hasLocalAcpHistoryMessages)
                    } else ChatHistoryPlaceholder.DEFAULT
                    if (historyPlaceholder == ChatHistoryPlaceholder.SKELETON) {
                        ai.antigem.ui.components.ConversationLoadingSkeleton(Modifier.padding(top = topOverlayPadding))
                    } else if (feedItems.isEmpty() && historyPlaceholder != ChatHistoryPlaceholder.QUIET) {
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
                                    state.connectingAcp -> {
                                        DsEmptyState(
                                            icon = DsRoundedIcons.Refresh,
                                            title = stringResource(R.string.notification_connecting)
                                        )
                                    }
                                }
                            }
                        }
                    } else if (feedItems.isNotEmpty()) {
                        val bottomIndex = feedItems.size + (if (showTailWorkingSpinner) 1 else 0) +
                            (if ((state.backgroundTaskCount ?: 0) > 0) 1 else 0)
                        val tailAnchor = remember(listState) { ChatTailAnchorRequests() }
                        // One layout-time owner for initial open, send, streaming, footer replacement
                        // and composer/IME insets. Unrelated recompositions never cancel a scroll.
                        SideEffect {
                            if (tailAnchor.shouldRequest(
                                    feedItems, bottomIndex, topOverlayPadding, bottomOverlayPadding,
                                    chatFontScale, state.shouldAutoScroll && !state.isUserDragging,
                                    isAtBottom = state.isAtBottom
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
                            ai.antigem.ui.components.LocalChatMarkdownStatusPalette provides true,
                            ai.antigem.ui.components.LocalAgentQuoteHandler provides if (isReadOnlyChat) null else callbacks.onQuote
                        ) {
                                // iOS-style vertical bounce at the top and bottom (also for a short chat that cannot scroll);
                                // only this list: code blocks and other sideways scrollers keep Android's own edge effect
                                val (artifactGroups, hiddenArtifactRows) = remember(feedItems) { artifactDeliveryGroups(feedItems) }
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
                                            val animateUserEnter = userEnterTracker.shouldAnimate(feedItem.key)
                                            if (animateUserEnter) {
                                                DisposableEffect(feedItem.key) {
                                                    userEnterTracker.markBubbleMounted(feedItem.key)
                                                    onDispose { userEnterTracker.markFinished(feedItem.key) }
                                                }
                                            }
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
                                                },
                                                animateEnter = animateUserEnter,
                                                onEnterAnimationFinished = { userEnterTracker.markFinished(feedItem.key) }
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
                                            val thinkingEnter = userEnterTracker.thinkingEnterSpec(feedItem.key).takeIf { feedItem.isStreaming }
                                            val thinkingMotion = if (thinkingEnter != null) {
                                                Modifier.dsAgentStatusEnter(
                                                    animate = true,
                                                    enterKey = thinkingEnter.enterKey,
                                                    awaitPreviousBubble = { userEnterTracker.awaitBubbleEntrance(thinkingEnter.bubbleKey) },
                                                    onFinished = { userEnterTracker.markThinkingFinished(feedItem.key) }
                                                )
                                            } else {
                                                dsObjectItemMotion(appearanceOnly = true)
                                            }
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(start = 16.dp, end = 16.dp)
                                                    .then(thinkingMotion)
                                            ) {
                                                ThinkingAccordion(
                                                    thoughtText = feedItem.thoughtText,
                                                    durationMs = feedItem.durationMs,
                                                    isStreaming = feedItem.isStreaming,
                                                    standalone = true
                                                )
                                            }
                                        }
                                        is ChatFeedItem.CompletedTools -> {
                                            val isLiveTrace = feedItem.key == activeTraceKey && workingSnapshot != null
                                            val hasRecords = feedItem.records.isNotEmpty()
                                            val isExpanded = resolveTraceExpanded(
                                                isLiveTrace = isLiveTrace,
                                                hasRecords = hasRecords,
                                                feedExpanded = feedItem.expanded,
                                                firstBlockKey = feedItem.firstBlockKey,
                                                expandedToolRuns = expandedToolRuns,
                                                collapsedLiveTraceKeys = collapsedLiveTraceKeys
                                            )
                                            if (isLiveTrace || feedItem.count > 0 || isExpanded) {
                                                val liveSummary = if (isLiveTrace) {
                                                    liveTraceHeadline(
                                                        records = feedItem.records,
                                                        snapshot = workingSnapshot,
                                                        fallback = androidx.compose.ui.res.stringResource(ai.antigem.core.resources.R.string.agent_working_spinner_running)
                                                    )
                                                } else ""
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 16.dp, vertical = 3.dp)
                                                        .then(dsObjectItemMotion(appearanceOnly = true))
                                                ) {
                                                    ai.antigem.ui.components.TurnExecutionSummaryCard(
                                                        summaryText = liveSummary,
                                                        stepCount = feedItem.count,
                                                        categoryCounts = feedItem.categoryCounts,
                                                        thinkingCount = feedItem.thinkingCount,
                                                        noticeCount = feedItem.noticeCount,
                                                        activePhase = if (isLiveTrace) workingSnapshot?.phase else null,
                                                        failureCount = feedItem.failureCount,
                                                        hasDetails = hasRecords,
                                                        expanded = isExpanded,
                                                        isRunning = isLiveTrace,
                                                        onToggle = {
                                                            if (isLiveTrace) {
                                                                collapsedLiveTraceKeys =
                                                                    if (isExpanded) collapsedLiveTraceKeys + feedItem.firstBlockKey
                                                                    else collapsedLiveTraceKeys - feedItem.firstBlockKey
                                                            } else {
                                                                callbacks.onSetExpandedToolRuns(
                                                                    if (isExpanded) expandedToolRuns - feedItem.firstBlockKey
                                                                    else expandedToolRuns + feedItem.firstBlockKey
                                                                )
                                                            }
                                                        }
                                                    ) {
                                                        ExecutionRecordDetails(
                                                            feedItem.records,
                                                            renderExecutionRecord,
                                                            modifier = Modifier.heightIn(max = if (isLiveTrace) 220.dp else 420.dp),
                                                            bounded = true
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        is ChatFeedItem.Structured -> if (feedItem.key !in hiddenArtifactRows) {
                                            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
                                                CompositionLocalProvider(
                                                    ai.antigem.ui.components.LocalDiagnosticActionsInFooter provides (feedItem.messageId in diagnosticFooterIds)
                                                ) {
                                                    val group = artifactGroups[feedItem.key]
                                                    if (group == null) {
                                                        renderExecutionRecord(feedItem, null)
                                                    } else {
                                                        ArtifactDeliveryGroupFrame(
                                                            count = group.size,
                                                            blocks = group.mapNotNull { it.block as? ai.antigem.domain.model.StructuredBlock.ArtifactDelivery },
                                                        ) {
                                                            group.forEachIndexed { index, record ->
                                                                key(record.key) {
                                                                    if (index > 0) DsHairlineDivider()
                                                                    renderExecutionRecord(record, null)
                                                                }
                                                            }
                                                        }
                                                    }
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
                                                val replyStyle = ai.antigem.ui.components.LocalChatVisualStyle.current
                                                val isProcess = isTool ||
                                                    isThought || feedItem.block is MarkdownBlock.AgentError
                                                CompositionLocalProvider(
                                                    ai.antigem.ui.components.LocalWebViewSlot provides feedItem.key,
                                                    ai.antigem.ui.components.LocalChatVisualStyle provides if (isProcess) null else replyStyle,
                                                    ai.antigem.ui.components.LocalChatContentMuted provides isProcess,
                                                    ai.antigem.ui.components.LocalDiagnosticActionsInFooter provides (feedItem.messageId in diagnosticFooterIds)
                                                ) {
                                                    ChatBlockCopyActions(
                                                        item = feedItem,
                                                        messages = messages,
                                                        onQuote = if (isReadOnlyChat) null else callbacks.onQuote,
                                                        onForkFromHere = forkAgyReply(feedItem.messageId),
                                                        content = blockView
                                                    )
                                                }
                                            }
                                        }
                                        // with the working animation on, the working row below replaces these dots
                                        // progress shows in the working row under the reply (the working animation is always on)
                                        is ChatFeedItem.AssistantTyping -> Unit
                                        is ChatFeedItem.TurnDiffSummary -> {
                                            if (feedItem.key != hiddenTailDiffSummaryKey) {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 2.dp)
                                                        .then(dsObjectItemMotion(appearanceOnly = true))
                                                ) {
                                                    ai.antigem.ui.components.TurnFileDiffSummaryBar(block = feedItem.block)
                                                }
                                            }
                                        }
                                        is ChatFeedItem.AssistantFooter -> {
                                            val autoPreviewWorkspace = state.currentConv?.workingDirectory ?: state.currentConv?.workspaceUri
                                            val previewState = rememberFooterPreview(feedItem.message, autoPreviewWorkspace)
                                            val canRetry = !isReadOnlyChat && (state.currentConv?.let { it.acpProvider == null && !it.paseo } != false)
                                            val diagnosticText = feedItem.diagnosticText.takeIf { feedItem.message.id in diagnosticFooterIds }
                                            val previewMatch = previewState?.match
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
                                            } else if (previewState != null) {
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
                                                    onOpenReplyTelemetry = callbacks.onOpenReplyTelemetry,
                                                    isSpeaking = state.speakingMessageId == feedItem.message.id,
                                                    onToggleSpeak = callbacks.onToggleSpeak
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

                                    if (showTailWorkingSpinner && workingSnapshot != null) {
                                        item(key = "working_spinner", contentType = "working_spinner") {
                                            val workingEnter = userEnterTracker.workingRowEnterSpec(workingSnapshot.phase)
                                            val workingModifier = if (workingEnter != null) {
                                                Modifier.dsAgentStatusEnter(
                                                    animate = true,
                                                    enterKey = workingEnter.enterKey,
                                                    awaitPreviousBubble = { userEnterTracker.awaitBubbleEntrance(workingEnter.bubbleKey) },
                                                    onFinished = { userEnterTracker.markWorkingRowFinished(workingEnter.enterKey) }
                                                )
                                            } else {
                                                dsObjectItemMotion(appearanceOnly = true)
                                            }
                                            ai.antigem.ui.components.AgentWorkingSpinner(
                                                snapshot = workingSnapshot,
                                                modifier = workingModifier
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
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .padding(
                                    top = topOverlayPadding + 8.dp,
                                    bottom = bottomOverlayPadding + 52.dp
                                )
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
                        viewModel = viewModel,
                        currentConv = currentConv,
                        isDshChat = state.isDshChat,
                        isReadOnlyChat = state.isReadOnlyChat,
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

/**
 * Returns the key of the trailing CompletedTools group in the active turn if no prose
 * has started after it yet. Once prose (AssistantBlock) or AssistantFooter appears after
 * a tool group, or the turn settles, that group folds in place instead of staying live.
 */
internal fun activeTailTraceKey(
    feedItems: List<ChatFeedItem>,
    workingSnapshot: ai.antigem.domain.model.AgentRunSnapshot?
): String? {
    if (workingSnapshot == null) return null
    for (i in feedItems.lastIndex downTo 0) {
        when (val item = feedItems[i]) {
            is ChatFeedItem.User -> if (!item.message.isSupplement) return null
            is ChatFeedItem.CompletedTools -> return item.key
            is ChatFeedItem.AssistantBlock,
            is ChatFeedItem.AssistantFooter -> return null
            else -> Unit
        }
    }
    return null
}

/**
 * True when the active turn is already streaming prose at the timeline tail, so a separate
 * bottom "Generating" spinner is unnecessary while tokens are visibly arriving.
 */
internal fun isStreamingProseAtTail(
    feedItems: List<ChatFeedItem>,
    workingSnapshot: ai.antigem.domain.model.AgentRunSnapshot?
): Boolean {
    if (workingSnapshot == null || workingSnapshot.phase != ai.antigem.domain.model.AgentRunPhase.GENERATING) {
        return false
    }
    for (i in feedItems.lastIndex downTo 0) {
        when (val item = feedItems[i]) {
            is ChatFeedItem.User -> if (!item.message.isSupplement) return false
            is ChatFeedItem.AssistantBlock -> return true
            is ChatFeedItem.CompletedTools,
            is ChatFeedItem.AssistantFooter -> return false
            else -> Unit
        }
    }
    return false
}

/**
 * Builds a precise, truthful live headline for an active Trace header directly from the
 * currently running ToolCall or streaming AssistantThinking record, falling back to the
 * run snapshot label when the model does not expose step details.
 */
internal fun liveTraceHeadline(
    records: List<ChatFeedItem>,
    snapshot: ai.antigem.domain.model.AgentRunSnapshot?,
    fallback: String
): String {
    val runningTool = records.asReversed().firstNotNullOfOrNull { item ->
        val block = (item as? ChatFeedItem.Structured)?.block as? ai.antigem.domain.model.StructuredBlock.ToolExecution
        block?.toolCall?.takeIf { it.status.equals("RUNNING", ignoreCase = true) }
    }
    if (runningTool != null) {
        val rawTarget = runningTool.filePaths.firstOrNull()
            ?.trim()
            ?.trimEnd('/', '\\')
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }
            ?: runningTool.actionTitle?.trim()?.takeIf { it.isNotBlank() }
            ?: runningTool.command.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotBlank() }
        val target = rawTarget?.let { if (it.length > 32) it.take(31) + "…" else it }
        return when (runningTool.toolType) {
            ToolType.VIEW_FILE -> if (target != null) "读取 $target" else "读取文件"
            ToolType.EDIT_FILE -> if (target != null) "编辑 $target" else "编辑文件"
            ToolType.LIST_DIR -> if (target != null) "查看 $target" else "查看目录"
            ToolType.GREP_SEARCH, ToolType.FIND -> if (target != null) "搜索 $target" else "搜索代码"
            ToolType.BASH -> if (target != null) "执行 $target" else "执行命令"
            ToolType.SEARCH_WEB -> if (target != null) "搜索 $target" else "联网搜索"
            ToolType.READ_URL -> if (target != null) "读取 $target" else "读取网页"
            ToolType.MCP -> "调用 ${runningTool.name.ifBlank { "MCP 工具" }}"
            ToolType.GENERATE_IMAGE -> "生成图片"
            else -> target ?: ai.antigem.ui.components.agentWorkingStatusLabel(snapshot, fallback)
        }
    }

    val streamingThought = records.asReversed().firstNotNullOfOrNull { item ->
        (item as? ChatFeedItem.AssistantThinking)?.takeIf { it.isStreaming }?.thoughtText
    }
    if (!streamingThought.isNullOrBlank()) {
        val headline = streamingThought.lineSequence()
            .map { line ->
                line.trim()
                    .trimStart('#', '*', '-', '>', ' ')
                    .trimEnd('*', ' ')
            }
            .lastOrNull { it.isNotBlank() }
        if (!headline.isNullOrBlank()) {
            return if (headline.length > 36) headline.take(35) + "…" else headline
        }
    }

    return ai.antigem.ui.components.agentWorkingStatusLabel(snapshot, fallback)
}

/**
 * Determines whether a unified Trace block should display its vertical-rail step list:
 * - While actively running at the turn tail with at least one record, it auto-expands
 *   so the user can watch steps live unless manually collapsed.
 * - The instant prose begins after the block or the turn settles, it auto-folds shut in place
 *   unless explicitly expanded in settled history.
 */
internal fun resolveTraceExpanded(
    isLiveTrace: Boolean,
    hasRecords: Boolean,
    feedExpanded: Boolean,
    firstBlockKey: String,
    expandedToolRuns: Set<String>,
    collapsedLiveTraceKeys: Set<String>
): Boolean {
    if (isLiveTrace && hasRecords) {
        return firstBlockKey !in collapsedLiveTraceKeys
    }
    return feedExpanded || firstBlockKey in expandedToolRuns
}
