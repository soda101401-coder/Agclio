@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.chat

import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsAgentStatusEnter
import com.agclio.ui.designsystem.dsObjectItemMotion
import com.agclio.ui.designsystem.DsLabeledDivider
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind


import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.graphics.graphicsLayer
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AppIconImage
import com.agclio.ui.components.LocalChatDisplayMode
import com.agclio.domain.model.ChatDisplayMode
import com.agclio.ui.components.localizedWorkingStatusLabel
import com.agclio.ui.components.ArtifactDeliveryGroupFrame
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.agents.AgentSetupPrompt
import com.agclio.ui.designsystem.DsEmptyState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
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
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolType
import com.agclio.theme.*
import com.agclio.ui.components.ActiveContextSummaryCard
import com.agclio.ui.components.LiveSummarizingCard
import com.agclio.ui.components.MessageBubble
import com.agclio.ui.components.MarkdownBlock
import com.agclio.ui.components.MarkdownBlockView
import com.agclio.ui.components.UserMessageBubble
import com.agclio.ui.components.AssistantMessageFooter
import com.agclio.ui.components.InteractiveUiMenuAction
import com.agclio.ui.components.responseTextForActions
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.components.ThinkingAccordion
import com.agclio.ui.components.LocalFileLinkHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.foundation.ScrollState
import com.agclio.ui.components.copyPlainTextToClipboard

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
    bottomOverlayPadding: PaddingValues = PaddingValues(0.dp),
    topOverlayPadding: androidx.compose.ui.unit.Dp = 0.dp,
    previewRouteVisible: Boolean = true,
    onPullUpNewChat: () -> Unit = {}
) {
    val context = LocalContext.current
    val fileLinkHandler = LocalFileLinkHandler.current
    val scope = rememberCoroutineScope()
    val renderExecutionRecord = executionRecordRenderer(viewModel, state, callbacks)
    val chatFontScale by viewModel.chatFontScale.collectAsStateWithLifecycle(initialValue = 1.0f)

    val currentConv = state.currentConv
    val linkedOperation = rememberLinkedVoiceOperation(viewModel, currentConv)
    val messages = state.messages
    val lastMessageId = messages.lastOrNull()?.id
    val feedItems = state.feedItems
    val timelineDerived by produceState(
        initialValue = Pair<String?, ChatTimelineRowMetadata>(null, ChatTimelineRowMetadata(emptyMap(), emptySet(), emptySet())),
        feedItems,
        state.isActivelyRunning,
    ) {
        value = withContext(Dispatchers.Default) {
            val hiddenTailKey = if (!state.isActivelyRunning) null else {
                feedItems.asReversed().asSequence()
                    .takeWhile { it !is ChatFeedItem.User || it.message.isSupplement }
                    .firstOrNull { it is ChatFeedItem.TurnDiffSummary }
                    ?.key
            }
            hiddenTailKey to chatTimelineRowMetadata(feedItems)
        }
    }
    val hiddenTailDiffSummaryKey = timelineDerived.first
    val (artifactGroups, hiddenArtifactRows, diagnosticFooterIds) = timelineDerived.second
    val artifacts = state.artifacts
    val messageCheckpoints = state.messageCheckpoints
    val expandedToolRuns = state.expandedToolRuns
    val isAgyChat = state.isAgyChat
    val isReadOnlyChat = state.isReadOnlyChat
    val historyBackend = currentConv?.let(viewModel.backendRegistry::rustBackendFor)
    val historyObservation = remember(historyBackend, currentConv?.id) {
        currentConv?.id?.let { historyBackend?.observeFocusedSnapshot(it)?.map { snapshot -> snapshot?.historyWindow }?.distinctUntilChanged() }
            ?: kotlinx.coroutines.flow.flowOf(null)
    }
    val historyWindow by historyObservation.collectAsStateWithLifecycle(initialValue = null)
    val oldAnchor = remember(currentConv?.id) { ConversationScrollCache.get(currentConv?.id) }
    LaunchedEffect(historyWindow, currentConv?.id, oldAnchor) {
        // A saved non-tail viewport may reference an omitted page. Use the
        // existing complete-history route instead of clamping to a different row.
        val id = currentConv?.id ?: return@LaunchedEffect
        if (historyWindow != null && oldAnchor?.isNearBottom == false &&
            (oldAnchor.itemKey == null || feedItems.none { it.key == oldAnchor.itemKey })) {
            historyBackend?.restoreCurrentHistory(id)
        }
    }
    val forkFromReply = rememberNativeReplyFork(viewModel, currentConv?.takeUnless { isReadOnlyChat || it.acpProvider == null }?.id, messages, isReadOnlyChat)
    val isLoadingConversation by viewModel.isLoadingConversation.collectAsStateWithLifecycle()
    val isNetworkConnected by viewModel.isNetworkConnectedState.collectAsStateWithLifecycle()
    val conversationError = state.conversationError
    val isAtBottom = state.isAtBottom
    val showScrollButton = state.showScrollButton
    val standardMode = LocalChatDisplayMode.current == ChatDisplayMode.STANDARD
    val workingSnapshot = state.workingSnapshot
    val activeTraceKey = remember(feedItems, workingSnapshot) {
        activeTailTraceKey(feedItems, workingSnapshot)
    }
    val showTailWorkingSpinner = remember(feedItems, workingSnapshot, activeTraceKey) {
        needsTailWorkingRow(feedItems, workingSnapshot, activeTraceKey)
    }
    val reducedMotion = com.agclio.theme.LocalReducedMotion.current

    fun rejectTool(toolCall: ToolCall, messageId: String) {
        if (toolCall.toolType == ToolType.ASK_CHOICE) viewModel.cancelUserChoices(toolCall, messageId)
        else viewModel.rejectTerminalTool(toolCall, messageId)
    }

                val pullUpState = rememberChatPullUpNewChatState(onTrigger = onPullUpNewChat)
                val trackerConversationKey = currentConv?.firstPromptHandoff?.draftId ?: currentConv?.id ?: "new"
                val convSwitchProgress = remember { Animatable(1f) }
                var lastAnimatedConvKey by remember { mutableStateOf(trackerConversationKey) }
                LaunchedEffect(trackerConversationKey, reducedMotion) {
                    if (trackerConversationKey != lastAnimatedConvKey) {
                        lastAnimatedConvKey = trackerConversationKey
                        if (reducedMotion) {
                            convSwitchProgress.snapTo(1f)
                        } else {
                            convSwitchProgress.snapTo(0f)
                            convSwitchProgress.animateTo(1f, AppMotion.Springs.listRowEnter(false))
                        }
                    }
                }
                Box(
                    modifier = modifier.graphicsLayer {
                        val p = convSwitchProgress.value
                        if (p < 0.999f) {
                            alpha = 0.25f + 0.75f * p
                            translationY = (1f - p) * 10.dp.toPx()
                        }
                    }
                ) {
                    val isExistingConversation = state.isExistingConversation
                    val latestMessages by rememberUpdatedState(messages)
                    val messagesProvider = remember { { latestMessages } }
                    val userEnterTracker = remember { ChatUserEnterTracker() }
                    LaunchedEffect(trackerConversationKey, feedItems, isExistingConversation, isLoadingConversation) {
                        userEnterTracker.onFeedUpdated(
                            conversationKey = trackerConversationKey,
                            feedItems = feedItems,
                            isExistingConversation = isExistingConversation,
                            isLoadingConversation = isLoadingConversation
                        )
                    }
                    val engineStatus = state.engineStatus?.takeUnless { it.isReady }
                    val acpStripHandlesError = currentConv?.acpProvider != null && !isReadOnlyChat
                    val loadError = conversationError?.takeIf { it.isNotBlank() && currentConv != null && !acpStripHandlesError }

                    val historyPlaceholder = if (feedItems.isEmpty() && linkedOperation == null) {
                        chatHistoryPlaceholder(currentConv, isExistingConversation, isLoadingConversation,
                            messages.any { it.role == MessageRole.USER }, engineStatus != null || loadError != null,
                            hasLocalAcpHistoryMessages = state.hasLocalAcpHistoryMessages)
                    } else ChatHistoryPlaceholder.DEFAULT
                    if (historyPlaceholder == ChatHistoryPlaceholder.SKELETON) {
                        com.agclio.ui.components.ConversationLoadingSkeleton(Modifier.padding(top = topOverlayPadding))
                    } else if (feedItems.isEmpty() && linkedOperation == null && historyPlaceholder != ChatHistoryPlaceholder.QUIET) {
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
                                    ChatWelcome()
                                } else {
                                    AppIconImage(
                                        contentDescription = null,
                                        modifier = Modifier.size(64.dp),
                                        showBackground = false
                                    )
                                }
                                Spacer(Modifier.height(AgclioDesign.spacing.lg))

                                if (!isNetworkConnected) {
                                    com.agclio.ui.components.NewChatOfflinePromptCard(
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
                    } else if (feedItems.isNotEmpty() || linkedOperation != null) {
                        val backgroundCount = state.backgroundTaskCount
                        val hasBackgroundTasks = backgroundCount != null && backgroundCount > 0
                        val showWorkingRow = showTailWorkingSpinner && workingSnapshot != null && !hasBackgroundTasks
                        val bottomIndex = feedItems.size + (if (showWorkingRow) 1 else 0) +
                            (if (hasBackgroundTasks) 1 else 0) + (if (linkedOperation != null) 1 else 0)
                        val tailAnchor = remember(listState) { ChatTailAnchorRequests() }
                        // Observe the actual completed layout, not the requested dock padding.
                        // Geometry-only changes need correction only if the previously followed list
                        // no longer reaches the bottom after its natural inset-driven measure.
                        val currentDensity = androidx.compose.ui.platform.LocalDensity.current
                        val requestTail by rememberUpdatedState<() -> Unit> {
                            val layout = listState.layoutInfo
                            if (tailAnchor.shouldRequest(
                                    feedItems, bottomIndex,
                                    with(currentDensity) { layout.beforeContentPadding.toDp() },
                                    with(currentDensity) { layout.afterContentPadding.toDp() },
                                    chatFontScale,
                                    state.shouldAutoScroll && !state.isUserDragging && !listState.isScrollInProgress,
                                    isAtBottom = layout.totalItemsCount > 0 && !listState.canScrollForward,
                                    viewportHeightPx = layout.viewportSize.height,
                                )) {
                                listState.requestScrollToItem(bottomIndex)
                            }
                        }
                        SideEffect { requestTail() }
                        LaunchedEffect(listState) {
                            snapshotFlow {
                                val layout = listState.layoutInfo
                                Triple(layout.beforeContentPadding, layout.afterContentPadding, layout.viewportSize.height)
                            }.collect { requestTail() }
                        }
                        val timelinePadding = remember(bottomOverlayPadding, topOverlayPadding) {
                            bottomOverlayPadding.withChatOffsets(top = 8.dp + topOverlayPadding, bottom = 8.dp)
                        }
                        val customDensity = remember(currentDensity, chatFontScale) {
                            androidx.compose.ui.unit.Density(
                                density = currentDensity.density,
                                fontScale = currentDensity.fontScale * chatFontScale
                            )
                        }

                        // web views of this chat's blocks stay alive while the chat is open; all destroyed when it is left
                        val chatWebViewCache = remember(viewModel.chatSessionKeyFor(currentConv), currentConv?.workingDirectory, currentConv?.workspaceUri) {
                            com.agclio.ui.components.ChatWebViewCache(context)
                        }
                        DisposableEffect(chatWebViewCache) { onDispose { chatWebViewCache.close() } }

                        val readRustAttachment: suspend (com.agclio.domain.model.ChatAttachment) -> com.agclio.domain.model.ChatAttachment? = remember(viewModel) {
                            { attachment ->
                                viewModel.backendRegistry.rustBackendFor(viewModel.currentConversation.value)?.readAttachmentPreview(attachment)
                            }
                        }
                        CompositionLocalProvider(
                            com.agclio.ui.components.LocalRustAttachmentPreview provides readRustAttachment,
                            androidx.compose.ui.platform.LocalDensity provides customDensity,
                            com.agclio.ui.components.LocalDockedQuestionId provides state.dockedQuestionId,
                            com.agclio.ui.components.LocalQuestionInteractionEnabled provides !isReadOnlyChat,
                            com.agclio.ui.components.LocalChatWebViewCache provides chatWebViewCache,
                            com.agclio.ui.components.LocalChatMarkdownStatusPalette provides true,
                            com.agclio.ui.components.LocalAgentQuoteHandler provides if (isReadOnlyChat) null else callbacks.onQuote
                        ) {
                                // iOS-style vertical bounce at the top and bottom (also for a short chat that cannot scroll);
                                // only this list: code blocks and other sideways scrollers keep Android's own edge effect
                                val chatBounce = pullUpState.rememberChatBounce(listState)
                                val visibleIndexSnapshot = remember(listState, previewRouteVisible) {
                                    derivedStateOf {
                                        if (!previewRouteVisible) {
                                            ChatVisibleIndexWindow.EMPTY
                                        } else {
                                            val layout = listState.layoutInfo
                                            ChatVisibleIndexWindow.from(
                                                layout.visibleItemsInfo, layout.viewportStartOffset, layout.viewportEndOffset,
                                                listState.isScrollInProgress,
                                            )
                                        }
                                    }
                                }
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier.fillMaxSize().then(chatBounce.modifier),
                                    contentPadding = timelinePadding,
                                    userScrollEnabled = chatBounce.userScrollEnabled,
                                    overscrollEffect = chatBounce.overscrollEffect
                                ) {
                                    itemsIndexed(
                                        items = feedItems,
                                        key = { _, item -> item.key },
                                        contentType = { _, item -> item.contentType }
                                    ) { index, feedItem ->
                                        // Keep the existing item indices/scroll anchors: this
                                        // lightweight action is part of the first visible row,
                                        // rather than an extra indexed timeline item.
                                        if (index == 0 && historyWindow != null) {
                                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                                DsButton(
                                                    text = stringResource(R.string.chat_history_load_older),
                                                    kind = DsButtonKind.TEXT,
                                                    onClick = { currentConv?.id?.let { historyBackend?.loadOlderFocusedHistory(it) } },
                                                )
                                            }
                                        }
                                        val previewWindow = remember(visibleIndexSnapshot, index, previewRouteVisible) {
                                            derivedStateOf {
                                                if (!previewRouteVisible) return@derivedStateOf com.agclio.ui.components.ChatPreviewWindow(false, false)
                                                val window = visibleIndexSnapshot.value
                                                com.agclio.ui.components.previewWindow(
                                                    index,
                                                    window.minIndex,
                                                    window.maxIndex,
                                                    window.visible,
                                                    window.scrolling,
                                                )
                                            }
                                        }
                                        CompositionLocalProvider(com.agclio.ui.components.LocalChatPreviewWindow provides previewWindow) {
                                        when (feedItem) {
                                        is ChatFeedItem.Summary -> {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 6.dp)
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
                                                    onDispose { userEnterTracker.markFinished(feedItem.key) }
                                                }
                                            }
                                            val willDeleteOutput = lastMessageId != feedItem.message.id
                                            UserMessageBubble(
                                                message = feedItem.message,
                                                isLastUserMessage = true,
                                                isDevModeEnabled = com.agclio.data.preferences.AppBuildConfig.isDebug,
                                                canEdit = !feedItem.message.isSupplement && !isReadOnlyChat && (state.currentConv?.let { it.acpProvider == null } != false),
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
                                        }
                                        is ChatFeedItem.AssistantThinking -> {
                                            val animateThinkingEnter = feedItem.isStreaming && userEnterTracker.shouldAnimateThinking(feedItem.key)
                                            val thinkingMotion = if (animateThinkingEnter) {
                                                Modifier.dsAgentStatusEnter(
                                                    animate = true,
                                                    enterKey = feedItem.key,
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
                                                    stateKey = feedItem.key,
                                                )
                                            }
                                        }
                                        is ChatFeedItem.CompletedTools -> {
                                            val isLiveTrace = feedItem.key == activeTraceKey && workingSnapshot != null
                                            val hasRecords = feedItem.records.isNotEmpty()
                                            val isExpanded = resolveTraceExpanded(
                                                hasRecords = hasRecords,
                                                feedExpanded = feedItem.expanded,
                                                firstBlockKey = feedItem.firstBlockKey,
                                                expandedToolRuns = expandedToolRuns,
                                            )
                                            val recent = remember(isLiveTrace, standardMode, feedItem.records) {
                                                if (isLiveTrace && standardMode) recentExecutionWindow(feedItem.records)
                                                else emptyList()
                                            }
                                            if (isLiveTrace || hasRecords || feedItem.count > 0 || isExpanded) {
                                                val liveSummary = if (isLiveTrace) {
                                                    localizedWorkingStatusLabel(
                                                        workingSnapshot,
                                                        stringResource(R.string.agent_working_spinner_running),
                                                        summarizeTools = recent.isNotEmpty()
                                                    )
                                                } else ""
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 16.dp, vertical = 3.dp)
                                                        .then(dsObjectItemMotion(appearanceOnly = true))
                                                ) {
                                                    com.agclio.ui.components.TurnExecutionSummaryCard(
                                                        summaryText = liveSummary,
                                                        stepCount = feedItem.count,
                                                        categoryCounts = feedItem.categoryCounts,
                                                        thinkingCount = feedItem.thinkingCount,
                                                        noticeCount = feedItem.noticeCount,
                                                        activePhase = if (isLiveTrace) workingSnapshot?.presentationPhase else null,
                                                        failureCount = feedItem.failureCount,
                                                        hasDetails = hasRecords,
                                                        expanded = isExpanded,
                                                        isRunning = isLiveTrace,
                                                        showRecent = recent.isNotEmpty(),
                                                        recentContent = {
                                                            key(state.activeConversationKey, feedItem.key) {
                                                                RecentExecutionRows(recent, renderExecutionRecord)
                                                            }
                                                        },
                                                        onToggle = {
                                                            callbacks.onSetExpandedToolRuns(
                                                                if (isExpanded) expandedToolRuns - feedItem.firstBlockKey
                                                                else expandedToolRuns + feedItem.firstBlockKey
                                                            )
                                                        }
                                                    ) {
                                                        ExecutionRecordDetails(
                                                            feedItem.records,
                                                            renderExecutionRecord
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        is ChatFeedItem.Structured -> if (feedItem.key !in hiddenArtifactRows) {
                                            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
                                                CompositionLocalProvider(
                                                    com.agclio.ui.components.LocalDiagnosticActionsInFooter provides (feedItem.messageId in diagnosticFooterIds)
                                                ) {
                                                    val group = artifactGroups[feedItem.key]
                                                    if (group == null) {
                                                        renderExecutionRecord(feedItem)
                                                    } else {
                                                        ArtifactDeliveryGroupFrame(
                                                            count = group.size,
                                                            blocks = group.mapNotNull { it.block as? com.agclio.domain.model.StructuredBlock.ArtifactDelivery },
                                                        ) {
                                                            group.forEachIndexed { index, record ->
                                                                key(record.key) {
                                                                    if (index > 0) DsHairlineDivider()
                                                                    renderExecutionRecord(record)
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
                                                val replyStyle = com.agclio.ui.components.LocalChatVisualStyle.current
                                                val isProcess = isTool ||
                                                    isThought || feedItem.block is MarkdownBlock.AgentError
                                                CompositionLocalProvider(
                                                    com.agclio.ui.components.LocalWebViewSlot provides feedItem.key,
                                                    com.agclio.ui.components.LocalChatVisualStyle provides if (isProcess) null else replyStyle,
                                                    com.agclio.ui.components.LocalChatContentMuted provides isProcess,
                                                    com.agclio.ui.components.LocalDiagnosticActionsInFooter provides (feedItem.messageId in diagnosticFooterIds)
                                                ) {
                                                    ChatBlockCopyActions(
                                                        item = feedItem,
                                                        messagesProvider = messagesProvider,
                                                        onQuote = if (isReadOnlyChat) null else callbacks.onQuote,
                                                        onSwipeQuote = callbacks.onSwipeQuote,
                                                        resolveForkFromHere = forkFromReply,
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
                                                    com.agclio.ui.components.TurnFileDiffSummaryBar(block = feedItem.block)
                                                }
                                            }
                                        }
                                        is ChatFeedItem.AssistantFooter -> {
                                            if (feedItem.message.attachments.isNotEmpty()) {
                                                com.agclio.ui.components.UserMessageDocumentsCard(
                                                    attachments = feedItem.message.attachments,
                                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                                )
                                            }
                                            val autoPreviewWorkspace = state.currentConv?.workingDirectory ?: state.currentConv?.workspaceUri
                                            val previewState = if (feedItem.message.isReplyFragment) null
                                                else rememberFooterPreview(feedItem.message, autoPreviewWorkspace)
                                            val canRetry = !isReadOnlyChat && (state.currentConv?.let { it.acpProvider == null } != false)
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
                                                                    copyPlainTextToClipboard(
                                                                        ctx,
                                                                        "Response",
                                                                        responseText,
                                                                        copiedToast,
                                                                    )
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
                                                        com.agclio.ui.components.LocalWebViewSlot provides "${feedItem.key}:auto_preview"
                                                    ) {
                                                        com.agclio.ui.components.InteractiveUiView(
                                                            htmlCode = "",
                                                            title = previewMatch.title,
                                                            complete = true,
                                                            filePath = previewMatch.htmlFilePath,
                                                            extraMenuActions = foldedActions
                                                        )
                                                    }
                                                }
                                                feedItem.message.replyDurationMs?.let { duration ->
                                                    Box(
                                                        Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.lg),
                                                        contentAlignment = Alignment.CenterEnd
                                                    ) {
                                                        com.agclio.ui.components.ReplyFooterDurationLink(
                                                            durationMs = duration,
                                                            onClick = { callbacks.onOpenReplyTelemetry(feedItem.message) }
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
                                    }

                                    if (showWorkingRow && workingSnapshot != null) {
                                        item(key = "working_spinner", contentType = "working_spinner") {
                                            com.agclio.ui.components.AgentWorkingSpinner(
                                                snapshot = workingSnapshot,
                                                modifier = dsObjectItemMotion(appearanceOnly = true)
                                            )
                                        }
                                    }

                                    if (hasBackgroundTasks) {
                                        item(key = "background_task_status", contentType = "background_task_status") {
                                            com.agclio.ui.components.BackgroundTaskStatusCard(
                                                count = backgroundCount,
                                                onOpen = callbacks.onOpenBackgroundTasks,
                                                modifier = Modifier.padding(horizontal = 16.dp),
                                                summary = state.backgroundTaskSummary,
                                            )
                                        }
                                    }

                                    linkedOperation?.let { operation ->
                                        item(key = "linked-operation:${operation.worker.conversationId}:${operation.transactionId}",
                                            contentType = "linked-operation") {
                                            ChatLinkedOperationCard(viewModel, operation, Modifier.padding(horizontal = 16.dp))
                                        }
                                    }

                                    // Bottom spacer to ensure scrolling reaches comfortably above the input box
                                    item(key = "bottom_anchor") {
                                        Spacer(modifier = Modifier.height(8.dp))
                                    }
                                }
                        }
                    }

                    TimelineAnchorScrubber(feedItems, listState, topOverlayPadding, bottomOverlayPadding,
                        onPauseFollowTail = callbacks.onPauseFollowTail, modifier = Modifier.align(Alignment.CenterEnd))

                    TimelineSlashSuggestions(
                        viewModel = viewModel,
                        inputState = inputState,
                        slash = state.slashTrigger,
                        currentConv = currentConv,
                        isClaudeChat = state.isClaudeChat,
                        isCodexChat = state.isCodexChat,
                        isOpenCodeChat = state.isOpenCodeChat,
                        isDshChat = state.isDshChat,
                        isAgyChat = isAgyChat,
                        isActivelyRunning = state.isActivelyRunning,
                        hasAttachments = state.attachments.isNotEmpty(),
                        effectiveSlashCommands = state.effectiveSlashCommands,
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

internal data class ChatVisibleIndexWindow(
    val visible: Set<Int>,
    val minIndex: Int?,
    val maxIndex: Int?,
    val scrolling: Boolean,
) {
    companion object {
        val EMPTY = ChatVisibleIndexWindow(emptySet(), null, null, false)
        fun from(items: List<LazyListItemInfo>, viewportStart: Int, viewportEnd: Int, scrolling: Boolean): ChatVisibleIndexWindow {
            var minIndex = Int.MAX_VALUE
            var maxIndex = Int.MIN_VALUE
            val visible = buildSet(items.size) {
                items.forEach { item ->
                    if (item.offset < viewportEnd && item.offset + item.size > viewportStart) {
                        add(item.index)
                        if (item.index < minIndex) minIndex = item.index
                        if (item.index > maxIndex) maxIndex = item.index
                    }
                }
            }
            return ChatVisibleIndexWindow(visible, minIndex.takeUnless { visible.isEmpty() },
                maxIndex.takeUnless { visible.isEmpty() }, scrolling)
        }
    }
}
