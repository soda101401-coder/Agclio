package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.ui.chat.HudPull
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsObjectItemMotion
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ExecutionState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private fun isSameBubbleSender(prev: TeamDotThreadItem?, curr: TeamDotThreadItem): Boolean = when {
    prev is TeamDotThreadItem.UserBubble && curr is TeamDotThreadItem.UserBubble -> true
    prev is TeamDotThreadItem.DotBubble && curr is TeamDotThreadItem.DotBubble ->
        !prev.isCallSummary && !curr.isCallSummary &&
            prev.groupMemberId == curr.groupMemberId &&
            prev.senderName == curr.senderName
    else -> false
}

@Composable
private fun TeamDotImeBottomFollower(
    listState: LazyListState,
    shouldFollow: () -> Boolean,
) {
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val latestShouldFollow = rememberUpdatedState(shouldFollow)
    LaunchedEffect(listState, density, ime) {
        snapshotFlow { ime.getBottom(density) }
            .distinctUntilChanged()
            .collect { imeBottomPx ->
                val total = listState.layoutInfo.totalItemsCount
                if (imeBottomPx > 0 && total > 0 && latestShouldFollow.value()) {
                    listState.scrollToItem(total - 1, scrollOffset = Int.MAX_VALUE / 2)
                }
            }
    }
}

@Composable
private fun TeamDotReadReceiptPillHost(
    controller: TeamDotController,
    messageId: String,
    members: List<GroupMemberConfig>,
    hasLaterReply: Boolean,
    onClick: () -> Unit,
) {
    val presence by controller.groupPresenceFlow.collectAsStateWithLifecycle()
    val msgReceipts = presence.receipts[messageId].orEmpty()
    if (members.isNotEmpty() && (msgReceipts.isNotEmpty() || !hasLaterReply)) {
        TeamDotUserReadReceiptPill(
            members = members,
            receipts = msgReceipts,
            onClick = onClick,
        )
    }
}

@Composable
internal fun TeamDotReadReceiptSheetHost(
    controller: TeamDotController,
    messageId: String,
    members: List<GroupMemberConfig>,
    onNudgeMember: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val presence by controller.groupPresenceFlow.collectAsStateWithLifecycle()
    val msgReceipts = presence.receipts[messageId].orEmpty()
    TeamDotReadReceiptSheet(
        members = members,
        receipts = msgReceipts,
        onNudgeMember = onNudgeMember,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun TeamDotPullDownHudHost(
    pull: HudPull,
    chromeState: TeamDotUiState,
    controller: TeamDotController,
    members: List<GroupMemberConfig>,
    onSwitchMode: (TeamDotMode) -> Unit,
    onSelectRoom: ((String) -> Unit)? = null,
    onOpenSettings: () -> Unit,
    onNudgeMember: ((String) -> Unit)? = null,
) {
    if (!pull.mounted) {
        TeamDotPullDownHudOverlay(
            pull = pull,
            state = chromeState,
            members = members,
            onSwitchMode = onSwitchMode,
            onSelectRoom = onSelectRoom,
            onOpenSettings = onOpenSettings,
            onNudgeMember = onNudgeMember,
        )
        return
    }
    val presence by controller.groupPresenceFlow.collectAsStateWithLifecycle()
    val hudState = remember(chromeState, presence) {
        chromeState.copy(
            groupReadingMemberIds = presence.readingMemberIds.takeIf { presence.roomId == chromeState.activeThreadId }.orEmpty(),
            groupReceipts = presence.receipts.takeIf { presence.roomId == chromeState.activeThreadId }.orEmpty(),
        )
    }
    TeamDotPullDownHudOverlay(
        pull = pull,
        state = hudState,
        members = members,
        onSwitchMode = onSwitchMode,
        onSelectRoom = onSelectRoom,
        onOpenSettings = onOpenSettings,
        onNudgeMember = onNudgeMember,
    )
}

@Composable
internal fun TeamDotTimelineHost(
    controller: TeamDotController,
    activeThreadId: String,
    inGroup: Boolean,
    selfSenderLabel: String,
    coordinatorDisplayName: String,
    coordinatorAgent: AgentKind,
    bubbleStyle: DotBubbleStyle,
    members: List<GroupMemberConfig>,
    membersById: Map<String, GroupMemberConfig>,
    animatedIds: MutableSet<String>,
    listState: LazyListState,
    replyFromSwipe: Boolean,
    headerHeight: Dp,
    footerHeight: Dp,
    runtimeHomePath: String?,
    onMentionMember: (TeamDotThreadItem.DotBubble) -> Unit,
    onOpenGroupInfo: () -> Unit,
    onSelectReply: (TeamDotMessageMenuTarget, Boolean) -> Unit,
    onOpenContext: (TeamDotMessageMenuTarget) -> Unit,
    onOpenReceiptSheet: (String) -> Unit,
    onOpenAttachment: (TeamDotAttachment) -> Unit,
    onOpenOutputFile: (TeamDotOutputFile) -> Unit,
    onSaveOutputFile: (TeamDotOutputFile) -> Unit,
    onShareOutputFile: (TeamDotOutputFile) -> Unit,
    activeVideoProject: DotVideoProjectRef? = null,
    videoLive: com.agclio.core.video.VideoLivePreviewState? = null,
    onTakeOverVideoStudio: ((DotVideoProjectRef, Boolean) -> Unit)? = null,
    browserPreviewVisible: Boolean = false,
    browserOwnerMatches: ((com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner) -> Boolean)? = null,
    reactionCoordinator: TeamDotReactionFlightCoordinator? = null,
    onToggleReaction: ((String, String) -> Unit)? = null,
    hiddenMessage: TeamDotMessageMenuTarget? = null,
) {
    val scopedTimeline = remember(controller, activeThreadId) {
        controller.timelineMessagesFlow.mapNotNull { it.messagesFor(activeThreadId) }.distinctUntilChanged()
    }
    val timeline by key(activeThreadId) {
        scopedTimeline.collectAsStateWithLifecycle(
            initialValue = controller.timelineMessagesFlow.value.messagesFor(activeThreadId).orEmpty(),
        )
    }
    val scopedGroupExecutionsFlow = remember(controller, activeThreadId) {
        controller.group.executions.forDotExecutionRoom(activeThreadId)
    }
    val groupExecutions by key(activeThreadId) {
        scopedGroupExecutionsFlow.collectAsStateWithLifecycle(
            initialValue = controller.group.executions.value.filterValues { it.roomId == activeThreadId },
        )
    }
    val hasPendingNativeRequests = remember(groupExecutions, activeThreadId) {
        groupExecutions.values.any { it.roomId == activeThreadId && it.state.requests.isNotEmpty() }
    }
    val lastUserBubbleIndex = remember(timeline) {
        timeline.indexOfLast { it is TeamDotThreadItem.UserBubble }
    }
    val lastUserBubbleId = timeline.getOrNull(lastUserBubbleIndex)?.id
    val lastUserHasLaterReply = remember(timeline, lastUserBubbleIndex) {
        lastUserBubbleIndex >= 0 && timeline.drop(lastUserBubbleIndex + 1).any { it is TeamDotThreadItem.DotBubble }
    }
    // An old attachment alone is not a live preview. Only the matching host receipt
    // can announce a running edit, a confirmed frame or a real capture error.
    // Anchor the video preview card to the turn's Dot reply bubble so finished previews
    // remain available for acceptance while scrolling naturally with the conversation.
    val visibleVideoProject = activeVideoProject?.takeIf {
        videoLive != null && onTakeOverVideoStudio != null && (videoLive.running || videoLive.version > 0)
    }
    var anchoredVideoBubbleKey by rememberSaveable(activeThreadId, visibleVideoProject?.planId) {
        mutableStateOf<String?>(null)
    }
    val resolvedVideoAnchorKey = remember(
        timeline,
        lastUserBubbleIndex,
        visibleVideoProject?.planId,
        videoLive?.running,
        videoLive?.version,
        videoLive?.updatedAtMs,
        anchoredVideoBubbleKey,
    ) {
        if (visibleVideoProject == null || videoLive == null) {
            null
        } else if (videoLive.running) {
            val runningCandidates = if (lastUserBubbleIndex >= 0) {
                timeline.drop(lastUserBubbleIndex + 1)
            } else {
                timeline
            }
            runningCandidates.lastOrNull { it is TeamDotThreadItem.DotBubble }
                ?.let { (it as TeamDotThreadItem.DotBubble).stableKey }
        } else {
            val existing = anchoredVideoBubbleKey?.takeIf { key ->
                timeline.any { it is TeamDotThreadItem.DotBubble && it.stableKey == key }
            }
            if (existing != null) {
                existing
            } else {
                val firstUserAfterUpdate = timeline.indexOfFirst {
                    it is TeamDotThreadItem.UserBubble && it.timestampMs > videoLive.updatedAtMs
                }
                val candidates = if (firstUserAfterUpdate >= 0) {
                    timeline.subList(0, firstUserAfterUpdate)
                } else {
                    timeline
                }
                candidates.lastOrNull { it is TeamDotThreadItem.DotBubble }
                    ?.let { (it as TeamDotThreadItem.DotBubble).stableKey }
            }
        }
    }
    LaunchedEffect(activeThreadId, visibleVideoProject?.planId, resolvedVideoAnchorKey, videoLive?.running) {
        if (visibleVideoProject == null || videoLive == null) {
            anchoredVideoBubbleKey = null
        } else if (resolvedVideoAnchorKey != null) {
            anchoredVideoBubbleKey = resolvedVideoAnchorKey
        } else if (videoLive.running) {
            anchoredVideoBubbleKey = null
        }
    }
    val showTrailingVideoBubble = visibleVideoProject != null &&
        videoLive != null &&
        onTakeOverVideoStudio != null &&
        videoLive.running &&
        resolvedVideoAnchorKey == null
    val visibleItemCount = timeline.size +
        (if (hasPendingNativeRequests) 1 else 0) +
        (if (showTrailingVideoBubble) 1 else 0) +
        (if (browserPreviewVisible && browserOwnerMatches != null) 1 else 0)
    var isUserDragging by remember { mutableStateOf(false) }
    var shouldAutoScroll by rememberSaveable(activeThreadId) { mutableStateOf(!listState.canScrollForward) }
    val isAtBottom by remember {
        derivedStateOf { listState.layoutInfo.totalItemsCount > 0 && !listState.canScrollForward }
    }

    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    isUserDragging = true
                    shouldAutoScroll = false
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    isUserDragging = false
                    shouldAutoScroll = !listState.canScrollForward
                }
            }
        }
    }

    LaunchedEffect(isAtBottom, isUserDragging) {
        if (!isUserDragging && isAtBottom) {
            shouldAutoScroll = true
        }
    }

    // New rooms and rooms already following the tail settle directly. A
    // restored reader away from the tail keeps their saved index/offset.
    LaunchedEffect(activeThreadId) {
        if (shouldAutoScroll && visibleItemCount > 0) listState.scrollToItem(visibleItemCount - 1)
    }

    // Follow newly arriving bubbles or typing indicator only when anchored and user is not scrolling.
    LaunchedEffect(visibleItemCount) {
        if (visibleItemCount > 0 && shouldAutoScroll && !isUserDragging && !listState.isScrollInProgress) {
            listState.animateScrollToItem(visibleItemCount - 1)
        }
    }

    // Follow IME opening when anchored and user is not dragging.
    TeamDotImeBottomFollower(
        listState = listState,
        shouldFollow = { shouldAutoScroll && !isUserDragging },
    )

    // Keep the completed reply in view when it replaces the typing bubble.
    val lastCompletedReplyId = (timeline.lastOrNull() as? TeamDotThreadItem.DotBubble)
        ?.takeIf { it.groupStatus == GroupBubbleStatus.COMPLETED && it.text.isNotBlank() }
        ?.stableKey
    LaunchedEffect(activeThreadId, visibleItemCount, lastCompletedReplyId) {
        if (lastCompletedReplyId != null && timeline.isNotEmpty() && shouldAutoScroll && !isUserDragging && !listState.isScrollInProgress) {
            listState.scrollToItem((visibleItemCount - 1).coerceAtLeast(0), scrollOffset = Int.MAX_VALUE / 2)
        }
    }

    if (timeline.isEmpty() && !hasPendingNativeRequests) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = headerHeight + AgclioDesign.spacing.lg,
                    bottom = footerHeight + AgclioDesign.spacing.lg,
                    start = AgclioDesign.spacing.screenHorizontal,
                    end = AgclioDesign.spacing.screenHorizontal,
                ),
            contentAlignment = Alignment.Center,
        ) {
            DsEmptyState(
                icon = DsRoundedIcons.Chat,
                title = stringResource(R.string.team_dot_empty_title),
                subtitle = stringResource(if (inGroup) R.string.team_dot_group_members_hint else R.string.team_dot_empty_subtitle),
                actionLabel = if (inGroup && members.size < 2) {
                    stringResource(R.string.team_dot_group_members_section)
                } else null,
                onAction = if (inGroup && members.size < 2) {
                    onOpenGroupInfo
                } else null,
            )
        }
    } else {
        com.agclio.ui.components.ColorDetailSheetHost {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = headerHeight + AgclioDesign.spacing.md,
                bottom = footerHeight + AgclioDesign.spacing.md,
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
            ),
        ) {
            itemsIndexed(
                items = timeline,
                key = { _, it -> (it as? TeamDotThreadItem.DotBubble)?.stableKey ?: it.id },
                contentType = { _, it ->
                    when (it) {
                        is TeamDotThreadItem.UserBubble -> "user"
                        is TeamDotThreadItem.DotBubble -> "dot"
                        is TeamDotThreadItem.TopicDivider -> "divider"
                        is TeamDotThreadItem.SystemNotice -> "system"
                    }
                },
            ) { index, item ->
                val prev = timeline.getOrNull(index - 1)
                val next = timeline.getOrNull(index + 1)
                val sameSenderAsPrev = isSameBubbleSender(prev, item)
                val sameSenderAsNext = next != null && isSameBubbleSender(item, next)
                val topGap = when {
                    index == 0 -> 0.dp
                    sameSenderAsPrev -> 3.dp
                    else -> 10.dp
                }
                val stableKey = (item as? TeamDotThreadItem.DotBubble)?.stableKey ?: item.id
                val shouldAnimate = remember(stableKey) { stableKey !in animatedIds }
                val itemModifier = dsObjectItemMotion().padding(top = topGap)
                when (item) {
                    is TeamDotThreadItem.UserBubble -> {
                        fun target(text: String) = TeamDotMessageMenuTarget(
                            messageId = item.id,
                            senderName = selfSenderLabel,
                            text = text,
                            isUser = true,
                            timestampMs = item.timestampMs,
                            reactionEligible = item.canReact(),
                            isFirstInCluster = !sameSenderAsPrev,
                            isLastInCluster = !sameSenderAsNext,
                        )
                        TeamDotSwipeReply(
                            text = item.text,
                            enabled = true,
                            onReply = { onSelectReply(target(it), true) },
                        ) {
                            Column(modifier = itemModifier) {
                                TeamDotUserBubble(
                                    item = item,
                                    bubbleStyle = bubbleStyle,
                                    isFirstInCluster = !sameSenderAsPrev,
                                    isLastInCluster = !sameSenderAsNext,
                                    animateEnter = shouldAnimate,
                                    onEnterFinished = { animatedIds.add(stableKey) },
                                    onLongPress = { text, bounds, canLift -> onOpenContext(target(text).copy(anchor = bounds.center, sourceBubbleBounds = bounds.takeIf { canLift })) },
                                    onOpenAttachment = onOpenAttachment,
                                    inGroup = inGroup,
                                    reactionCoordinator = reactionCoordinator,
                                    onToggleReaction = onToggleReaction?.let { toggle -> { emoji -> toggle(item.id, emoji) } },
                                    hideBubbleBody = hiddenMessage?.messageId == item.id && hiddenMessage.text == item.text,
                                )
                                if (inGroup && item.id == lastUserBubbleId) {
                                    TeamDotReadReceiptPillHost(
                                        controller = controller,
                                        messageId = item.id,
                                        members = members,
                                        hasLaterReply = lastUserHasLaterReply,
                                        onClick = { onOpenReceiptSheet(item.id) },
                                    )
                                }
                            }
                        }
                    }
                    is TeamDotThreadItem.DotBubble -> {
                        fun target(text: String) = TeamDotMessageMenuTarget(
                            messageId = item.id,
                            senderName = item.senderName?.takeIf { it.isNotBlank() } ?: coordinatorDisplayName,
                            text = text,
                            isUser = false,
                            groupMemberId = item.groupMemberId,
                            senderAgent = item.senderAgent ?: coordinatorAgent,
                            timestampMs = item.timestampMs,
                            reactionEligible = item.canReact(),
                            isFirstInCluster = !sameSenderAsPrev,
                            isLastInCluster = !sameSenderAsNext,
                        )
                        Column(modifier = itemModifier) {
                            TeamDotSwipeReply(
                                text = item.text,
                                enabled = !item.failed && item.groupStatus != GroupBubbleStatus.FAILED &&
                                    item.groupStatus != GroupBubbleStatus.STREAMING &&
                                    item.groupStatus != GroupBubbleStatus.QUEUED &&
                                    !remember(item.text) { hasTeamDotHorizontalContent(item.text) },
                                onReply = { onSelectReply(target(it), true) },
                            ) {
                                val isTypingIndicator = item.text.isBlank() &&
                                    (item.groupStatus == GroupBubbleStatus.STREAMING || item.groupStatus == GroupBubbleStatus.QUEUED)
                                val publication = groupExecutions[item.id]?.takeIf { it.roomId == activeThreadId }
                                val nativeTools = if (isTypingIndicator) publication?.state?.tools ?: item.executionTools else emptyList()
                                val activeTool = remember(isTypingIndicator, nativeTools) {
                                    if (isTypingIndicator) visibleDotExecutionTools(nativeTools)
                                        .lastOrNull { ExecutionState.fromLegacyStatus(it.status).isActive }
                                    else null
                                }
                                val activeToolIcon = remember(activeTool) { activeTool?.let(::resolveDotToolIcon) }
                                val hasRequest = publication?.state?.requests?.isNotEmpty() == true
                                val activeToolNotoCodepoint = remember(isTypingIndicator, hasRequest, activeTool) {
                                    if (isTypingIndicator) resolveDotTypingNotoCodepoint(hasRequest, activeTool) else null
                                }
                                TeamDotLeftBubble(
                                    item = item,
                                    bubbleStyle = bubbleStyle,
                                    memberConfig = item.groupMemberId?.let { membersById[it] },
                                    showSenderHeader = inGroup && !sameSenderAsPrev,
                                    isFirstInCluster = !sameSenderAsPrev,
                                    isLastInCluster = !sameSenderAsNext,
                                    animateEnter = shouldAnimate,
                                    onEnterFinished = { animatedIds.add(stableKey) },
                                    onNudgeMember = if (inGroup) { memberId ->
                                        val thread = controller.convStore.threads.value.firstOrNull { it.id == activeThreadId }
                                        val cfg = controller.prefs.config.value
                                        val current = thread?.takeIf {
                                            it.mode == TeamDotMode.GROUP_CHAT && cfg.forRoomProjection(it) === cfg
                                        }?.let { cfg.groupMembers.firstOrNull { m -> m.memberId == memberId } }
                                        if (controller.convStore.activeThreadId.value == activeThreadId &&
                                            resolveDotBubbleMention(item, current) != null) {
                                            controller.nudgeGroupMember(memberId)
                                        }
                                    } else null,
                                    onMentionMember = if (inGroup) onMentionMember else null,
                                    onLongPress = { text, bounds, canLift -> onOpenContext(target(text).copy(anchor = bounds.center, sourceBubbleBounds = bounds.takeIf { canLift })) },
                                    runtimeHomePath = runtimeHomePath,
                                    onOpenOutputFile = onOpenOutputFile,
                                    onSaveOutputFile = onSaveOutputFile,
                                    onShareOutputFile = onShareOutputFile,
                                    onReplyOutputFile = { file ->
                                        val sizeSuffix = formatDotFileSize(file.sizeBytes)
                                        val label = if (sizeSuffix.isNotBlank()) "${file.name} · $sizeSuffix" else file.name
                                        onSelectReply(target(label).copy(outputFile = file), true)
                                    },
                                    activeToolIcon = activeToolIcon,
                                    activeToolNotoCodepoint = activeToolNotoCodepoint,
                                    hideBubbleBody = hiddenMessage?.messageId == item.id && hiddenMessage.text == item.text,
                                    inGroup = inGroup,
                                    reactionCoordinator = reactionCoordinator,
                                    onToggleReaction = onToggleReaction?.let { toggle -> { emoji -> toggle(item.id, emoji) } },
                                    modifier = Modifier,
                                )
                            }
                            if (visibleVideoProject != null && videoLive != null && onTakeOverVideoStudio != null &&
                                resolvedVideoAnchorKey == item.stableKey) {
                                TeamDotVideoLiveBubbleHost(
                                    project = visibleVideoProject,
                                    liveState = videoLive,
                                    onTakeOver = onTakeOverVideoStudio,
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                            }
                        }
                    }
                    is TeamDotThreadItem.TopicDivider -> TeamDotTopicDividerRow(
                        modifier = itemModifier,
                    )
                    is TeamDotThreadItem.SystemNotice -> TeamDotSystemNoticeRow(
                        item = item,
                        modifier = itemModifier,
                    )
                }
            }
            if (hasPendingNativeRequests) {
                item(key = "dot_group_native_requests") {
                    TeamDotGroupNativeRequests(
                        controller = controller,
                        roomId = activeThreadId,
                        modifier = dsObjectItemMotion().padding(top = 10.dp),
                    )
                }
            }
            if (showTrailingVideoBubble && visibleVideoProject != null && videoLive != null && onTakeOverVideoStudio != null) {
                item(key = "dot_video_live_preview_${visibleVideoProject.planId}") {
                    TeamDotVideoLiveBubbleHost(
                        project = visibleVideoProject,
                        liveState = videoLive,
                        onTakeOver = onTakeOverVideoStudio,
                        modifier = dsObjectItemMotion().padding(top = 10.dp),
                    )
                }
            }
            if (browserPreviewVisible && browserOwnerMatches != null) {
                item(key = "dot_agent_browser_inline_preview") {
                    com.agclio.ui.components.OwnedAgentBrowserInlinePreviewHost(
                        visible = true,
                        ownerMatches = browserOwnerMatches,
                        renderTakeoverSheet = false,
                        cardPadding = PaddingValues(vertical = 4.dp),
                        modifier = dsObjectItemMotion().padding(top = 10.dp),
                    )
                }
            }
        }
        }
    }
}


internal fun Flow<Map<String, GroupExecutionPublication>>.forDotExecutionRoom(roomId: String): Flow<Map<String, GroupExecutionPublication>> =
    map { all -> all.filterValues { it.roomId == roomId } }.distinctUntilChanged()
