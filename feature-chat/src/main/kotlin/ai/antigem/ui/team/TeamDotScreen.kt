package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.components.copyPlainTextToClipboard
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsFloatingAction
import ai.antigem.ui.designsystem.DsFloatingActionPopup
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsTypingDotsIndicator
import ai.antigem.ui.designsystem.dsSheetHeightCap
import ai.antigem.ui.settings.AgentMemoryScreen
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSolidFloatingSurface
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsWorkspaceTopBar
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsAgentStatusEnter
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsMessageSendEnter
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class HeaderActionSlot { STOP, CALL, NONE }
private enum class ComposerActionSlot { SEND, VOICE, NONE }

private val MARKDOWN_SIGNAL_REGEX = Regex("""(?m)(^#{1,6}\s|^[-*+]\s|^\d+\.\s|```|`|(\*\*|__)[^\s])""")

private fun hasMarkdownFormatting(text: String): Boolean =
    text.length >= 4 && MARKDOWN_SIGNAL_REGEX.containsMatchIn(text)

private const val REPLY_SNIPPET_MAX_CHARS = 120

private fun trimReplySnippet(raw: String): String {
    val singleLine = raw.replace(Regex("""\s+"""), " ").trim()
    return if (singleLine.length <= REPLY_SNIPPET_MAX_CHARS) singleLine
    else singleLine.take(REPLY_SNIPPET_MAX_CHARS - 1).trimEnd() + "…"
}

private fun buildReplyRef(
    item: TeamDotThreadItem,
    defaultDotName: String,
    selfLabel: String,
): TeamDotReplyRef? = when (item) {
    is TeamDotThreadItem.UserBubble -> {
        val snippet = trimReplySnippet(item.text)
        if (snippet.isEmpty()) null
        else TeamDotReplyRef(
            messageId = item.id,
            senderName = selfLabel,
            snippet = snippet,
        )
    }
    is TeamDotThreadItem.DotBubble -> {
        val snippet = trimReplySnippet(item.text)
        if (snippet.isEmpty()) null
        else TeamDotReplyRef(
            messageId = item.id,
            senderName = item.senderName?.takeIf { it.isNotBlank() } ?: defaultDotName,
            snippet = snippet,
            groupMemberId = item.groupMemberId,
            senderAgent = item.senderAgent,
        )
    }
    is TeamDotThreadItem.TopicDivider -> null
}

private fun isMentionedInDraft(draft: String, handle: String): Boolean {
    if (draft.isBlank() || handle.isBlank()) return false
    val pattern = Regex("""(?:^|\s)@${Regex.escape(handle)}(?:\s|$)""", RegexOption.IGNORE_CASE)
    return pattern.containsMatchIn(draft)
}

private fun toggleMentionInDraft(draft: String, handle: String): String {
    val token = "@$handle"
    if (isMentionedInDraft(draft, handle)) {
        val pattern = Regex("""(?:^|\s)@${Regex.escape(handle)}(?=\s|$)""", RegexOption.IGNORE_CASE)
        return pattern.replace(draft, " ").replace(Regex("""\s{2,}"""), " ").trimStart()
    }
    val prefix = draft.trimEnd().let { if (it.isEmpty()) "" else "$it " }
    return "$prefix$token "
}

/**
 * Pure Dots-style dual-sided IM screen.
 * Clean 3-point floating header (Back | Center Avatar + Name pill | Call) +
 * pure right/left chat bubbles + clean floating pill composer.
 */
@Composable
internal fun TeamDotScreen(
    controller: TeamDotController,
    onBackToChat: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val state by controller.uiState.collectAsStateWithLifecycle()
    var draft by rememberSaveable(state.activeThreadId) { mutableStateOf("") }
    val inGroup = state.mode == TeamDotMode.GROUP_CHAT
    val memberOptions = state.groupModelOptions.mapTo(hashSetOf()) { it.groupMemberId }
    val members = state.groupMembers.filter { it.memberId in memberOptions }
    val sendEnabled = if (inGroup) members.size >= 2 else !state.isSending
    val startVoiceCall = onStartVoiceCall.takeUnless { inGroup }
    var showHubSheet by rememberSaveable { mutableStateOf(false) }
    var showDotMemorySheet by rememberSaveable { mutableStateOf(false) }
    var replyTarget by remember(state.activeThreadId) { mutableStateOf<TeamDotReplyRef?>(null) }
    var highlightedMessageId by remember(state.activeThreadId) { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val composerFocusRequester = remember { FocusRequester() }
    val selfLabel = stringResource(R.string.team_dot_reply_self)

    LaunchedEffect(highlightedMessageId) {
        if (highlightedMessageId != null) {
            delay(1200L)
            highlightedMessageId = null
        }
    }

    val selectReplyTarget: (TeamDotReplyRef) -> Unit = { target ->
        replyTarget = target
        runCatching { composerFocusRequester.requestFocus() }
    }
    val jumpToMessage: (String) -> Unit = { targetId ->
        val idx = state.timeline.indexOfFirst { it.id == targetId }
        if (idx >= 0) {
            coroutineScope.launch {
                listState.animateScrollToItem(idx)
                highlightedMessageId = targetId
            }
        }
    }

    // Seed seen keys per thread so history never re-animates, while newly arriving messages animate in.
    val animatedIds = remember(state.activeThreadId) {
        state.timeline.mapTo(hashSetOf()) { item ->
            (item as? TeamDotThreadItem.DotBubble)?.stableKey ?: item.id
        }
    }

    val visibleItemCount = state.timeline.size
    val density = LocalDensity.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val isNearBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total == 0) true
            else {
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= (total - 2).coerceAtLeast(0)
            }
        }
    }

    // Always jump to bottom when switching threads.
    LaunchedEffect(state.activeThreadId) {
        if (visibleItemCount > 0) {
            listState.scrollToItem(visibleItemCount - 1)
        }
    }

    // Follow newly arriving bubbles or typing indicator only when user is already near bottom.
    LaunchedEffect(visibleItemCount) {
        if (visibleItemCount > 0 && isNearBottom) {
            listState.animateScrollToItem(visibleItemCount - 1)
        }
    }

    // Follow IME opening when user is already near bottom.
    LaunchedEffect(imeBottomPx) {
        if (imeBottomPx > 0 && visibleItemCount > 0 && isNearBottom) {
            listState.scrollToItem(visibleItemCount - 1, scrollOffset = Int.MAX_VALUE / 2)
        }
    }

    // Follow growing streaming replies while the user is already near the bottom.
    val lastStreamingLength = (state.timeline.lastOrNull() as? TeamDotThreadItem.DotBubble)
        ?.takeIf { it.groupStatus == GroupBubbleStatus.STREAMING }
        ?.text
        ?.length
        ?: 0
    LaunchedEffect(state.activeThreadId, state.timeline.size, lastStreamingLength) {
        if (lastStreamingLength > 0 && state.timeline.isNotEmpty() && isNearBottom) {
            listState.scrollToItem(state.timeline.lastIndex, scrollOffset = Int.MAX_VALUE / 2)
        }
    }

    DsPageFrame(
        modifier = modifier.fillMaxSize(),
        overlayHeader = true,
        header = {
            TeamDotTopHeader(
                state = state,
                members = members,
                onBackToChat = onBackToChat,
                onOpenHub = { showHubSheet = true },
                onStopReply = if (inGroup) controller::pauseGroupChat else controller::stopCoordinatorReply,
                onStartVoiceCall = startVoiceCall,
            )
        },
        footer = {
            TeamDotComposerFooter(
                draft = draft,
                onDraftChange = { draft = it },
                sendEnabled = sendEnabled,
                inGroup = inGroup,
                members = members,
                replyTarget = replyTarget,
                onClearReplyTarget = { replyTarget = null },
                composerFocusRequester = composerFocusRequester,
                onOpenHub = { showHubSheet = true },
                onSend = {
                    val toSend = draft.trim()
                    if (sendEnabled && toSend.isNotEmpty()) {
                        val activeReply = replyTarget
                        draft = ""
                        replyTarget = null
                        controller.sendMessage(toSend, replyTo = activeReply)
                    }
                },
                onStartVoiceCall = startVoiceCall,
            )
        },
    ) {
        val headerHeight = LocalPageHeaderHeight.current
        if (state.timeline.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        top = headerHeight + AgclioDesign.spacing.lg,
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
                        { showHubSheet = true }
                    } else null,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    top = headerHeight + AgclioDesign.spacing.sm,
                    bottom = AgclioDesign.spacing.lg,
                    start = AgclioDesign.spacing.screenHorizontal,
                    end = AgclioDesign.spacing.screenHorizontal,
                ),
            ) {
                itemsIndexed(
                    items = state.timeline,
                    key = { _, it -> (it as? TeamDotThreadItem.DotBubble)?.stableKey ?: it.id },
                ) { index, item ->
                    val prev = state.timeline.getOrNull(index - 1)
                    val sameSenderAsPrev = isSameBubbleSender(prev, item)
                    val topGap = when {
                        index == 0 -> 0.dp
                        sameSenderAsPrev -> 3.dp
                        else -> 10.dp
                    }
                    val stableKey = (item as? TeamDotThreadItem.DotBubble)?.stableKey ?: item.id
                    val shouldAnimate = remember(stableKey) { stableKey !in animatedIds }
                    val itemModifier = dsObjectItemMotion().padding(top = topGap)
                    when (item) {
                        is TeamDotThreadItem.UserBubble -> TeamDotUserBubble(
                            item = item,
                            isHighlighted = highlightedMessageId == item.id,
                            animateEnter = shouldAnimate,
                            onEnterFinished = { animatedIds.add(stableKey) },
                            onReply = {
                                buildReplyRef(item, state.coordinatorDisplayName, selfLabel)
                                    ?.let(selectReplyTarget)
                            },
                            onJumpToMessage = jumpToMessage,
                            modifier = itemModifier,
                        )
                        is TeamDotThreadItem.DotBubble -> TeamDotLeftBubble(
                            item = item,
                            showSenderHeader = !sameSenderAsPrev,
                            isHighlighted = highlightedMessageId == item.id,
                            animateEnter = shouldAnimate,
                            onEnterFinished = { animatedIds.add(stableKey) },
                            onReply = {
                                buildReplyRef(item, state.coordinatorDisplayName, selfLabel)
                                    ?.let(selectReplyTarget)
                            },
                            modifier = itemModifier,
                        )
                        is TeamDotThreadItem.TopicDivider -> TeamDotTopicDividerRow(
                            modifier = itemModifier,
                        )
                    }
                }
            }
        }
    }

    if (showHubSheet) {
        TeamDotHubSheet(
            state = state,
            onSetMode = controller::setMode,
            onToggleGroupMember = controller::toggleGroupMember,
            onSetRoutingPolicy = controller::setGroupRoutingPolicy,
            onSetMaxRelayRounds = controller::setMaxRelayRounds,
            onSelectModel = { option ->
                controller.selectModel(option)
            },
            onSelectReasoningTier = controller::selectReasoningTier,
            onSelectAutoReasoning = controller::selectAutoReasoningTier,
            onSelectChatStyle = controller::setDotChatStyle,
            onUpdateCustomInstructions = controller::setDotCustomInstructions,
            onOpenDotMemory = {
                showHubSheet = false
                showDotMemorySheet = true
            },
            onStartNewTopic = controller::startNewTopic,
            onCancelNode = controller::cancelNode,
            onDismissNode = controller::dismissNode,
            onResolveApproval = controller::resolveApproval,
            onHoldMailbox = controller::holdRootMailbox,
            onResumeMailbox = controller::resumeRootMailbox,
            onFlushWakeups = controller::flushPendingWakeups,
            onResetRoot = controller::resetRootState,
            onDismiss = { showHubSheet = false },
        )
    }

    if (showDotMemorySheet) {
        DsBottomSheet(
            onDismiss = { showDotMemorySheet = false },
            skipPartiallyExpanded = true,
        ) {
            DsSheetHeader(
                title = stringResource(R.string.team_dot_memory_title),
                subtitle = stringResource(R.string.team_dot_memory_sheet_subtitle),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .dsSheetHeightCap(0.84f),
            ) {
                AgentMemoryScreen(namespace = MemoryBridgeClient.DOT_NAMESPACE)
            }
        }
    }
}

private fun isSameBubbleSender(prev: TeamDotThreadItem?, curr: TeamDotThreadItem): Boolean = when {
    prev is TeamDotThreadItem.UserBubble && curr is TeamDotThreadItem.UserBubble -> true
    prev is TeamDotThreadItem.DotBubble && curr is TeamDotThreadItem.DotBubble ->
        !prev.isCallSummary && !curr.isCallSummary &&
            prev.groupMemberId == curr.groupMemberId &&
            prev.senderName == curr.senderName
    else -> false
}

@Composable
private fun TeamDotTopHeader(
    state: TeamDotUiState,
    members: List<GroupMemberConfig>,
    onBackToChat: () -> Unit,
    onOpenHub: () -> Unit,
    onStopReply: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
) {
    val isDark = isAppInDarkTheme()
    val controlBg = dsElevatedFloatingSurfaceColor()
    val controlBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.09f else 0.055f),
    )
    val pillInteraction = remember { MutableInteractionSource() }
    val actionSlot = when {
        state.mode == TeamDotMode.GROUP_CHAT && state.groupRunning -> HeaderActionSlot.STOP
        state.mode == TeamDotMode.COORDINATOR && (state.coordinatorTyping || state.coordinatorRunning) -> HeaderActionSlot.STOP
        onStartVoiceCall != null -> HeaderActionSlot.CALL
        else -> HeaderActionSlot.NONE
    }

    DsWorkspaceTopBar(
        title = {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .pressScaleFeedback(pillInteraction)
                        .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                        .background(controlBg)
                        .border(controlBorder, RoundedCornerShape(AgclioDesign.radii.pill))
                        .clickable(
                            interactionSource = pillInteraction,
                            indication = null,
                            onClick = onOpenHub,
                        )
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.mode == TeamDotMode.COORDINATOR) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            AgentBrandLogo(
                                agent = state.coordinatorAgent,
                                size = 18.dp,
                            )
                        }
                    } else if (members.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy((-6).dp),
                        ) {
                            members.take(3).forEach { member ->
                                Box(
                                    modifier = Modifier
                                        .size(20.dp)
                                        .clip(CircleShape)
                                        .background(controlBg)
                                        .border(controlBorder, CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    AgentBrandLogo(
                                        agent = member.agentKind,
                                        size = 14.dp,
                                    )
                                }
                            }
                        }
                    }
                    DsRollingText(
                        text = if (state.mode == TeamDotMode.GROUP_CHAT) {
                            stringResource(R.string.team_dot_group_title_count, members.size)
                        } else state.coordinatorDisplayName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        navigationIcon = {
            DsCircleIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.team_dot_back_cd),
                onClick = onBackToChat,
                containerColor = controlBg,
                border = controlBorder,
                separatedSurface = true,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(start = AgclioDesign.spacing.sm),
            )
        },
        expandedHeight = 60.dp,
        containerColor = Color.Transparent, // ui-native: transparent floating IM header
        actions = {
            DsMorphingContent(
                targetState = actionSlot,
                contentAlignment = Alignment.Center,
                modifier = Modifier.padding(end = AgclioDesign.spacing.md),
                label = "team_dot_header_action",
            ) { slot ->
                when (slot) {
                    HeaderActionSlot.STOP -> DsCircleIconButton(
                        icon = DsRoundedIcons.Stop,
                        contentDescription = stringResource(
                            if (state.mode == TeamDotMode.GROUP_CHAT) R.string.team_dot_group_pause_cd
                            else R.string.team_dot_stop_reply_cd,
                        ),
                        onClick = onStopReply,
                        containerColor = controlBg,
                        border = controlBorder,
                        separatedSurface = true,
                    )
                    HeaderActionSlot.CALL -> if (onStartVoiceCall != null) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Headset,
                            contentDescription = stringResource(R.string.team_dot_call_cd),
                            onClick = onStartVoiceCall,
                            containerColor = controlBg,
                            border = controlBorder,
                            separatedSurface = true,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    HeaderActionSlot.NONE -> Spacer(Modifier.size(1.dp))
                }
            }
        },
    )
}

@Composable
private fun TeamDotInstagramQuoteHeader(
    replyTo: TeamDotReplyRef,
    selfLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val headerText = if (replyTo.senderName == selfLabel) {
        stringResource(R.string.team_dot_replied_self)
    } else {
        stringResource(R.string.team_dot_replied_to, replyTo.senderName)
    }
    val previewBg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.075f else 0.045f)
    val railColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.7f)
    val previewShape = RoundedCornerShape(16.dp)

    Column(
        modifier = modifier.widthIn(max = 280.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = headerText,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(end = 6.dp),
        )
        Row(
            modifier = Modifier
                .height(IntrinsicSize.Min)
                .clickable(onClick = onClick),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clip(previewShape)
                    .background(previewBg)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = replyTo.snippet,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .width(2.5.dp)
                    .fillMaxHeight()
                    .padding(vertical = 2.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(railColor),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamDotUserBubble(
    item: TeamDotThreadItem.UserBubble,
    isHighlighted: Boolean,
    animateEnter: Boolean,
    onEnterFinished: () -> Unit,
    onReply: () -> Unit,
    onJumpToMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val reducedMotion = AgclioDesign.reducedMotion
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var menuExpanded by remember(item.id) { mutableStateOf(false) }
    val replyLabel = stringResource(R.string.team_dot_reply_action)
    val copyLabel = stringResource(R.string.team_dot_copy_action)
    val selfLabel = stringResource(R.string.team_dot_reply_self)
    val shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp)
    val baseBorderColor = if (isDark) {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    } else {
        Color.Transparent
    }
    val highlightBorderColor by animateColorAsState(
        targetValue = if (isHighlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.72f) else baseBorderColor,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "user_bubble_highlight",
    )
    val borderMod = if (isHighlighted || isDark) {
        Modifier.border(if (isHighlighted) 1.5.dp else 0.5.dp, highlightBorderColor, shape)
    } else {
        Modifier
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .dsMessageSendEnter(
                animate = animateEnter,
                onFinished = onEnterFinished,
            ),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item.replyTo?.let { quoted ->
            TeamDotInstagramQuoteHeader(
                replyTo = quoted,
                selfLabel = selfLabel,
                onClick = { onJumpToMessage(quoted.messageId) },
            )
        }
        Box {
            Box(
                modifier = Modifier
                    .widthIn(max = 310.dp)
                    .clip(shape)
                    .background(AppColors.userBubble)
                    .then(borderMod)
                    .combinedClickable(
                        interactionSource = remember(item.id) { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                        onLongClick = {
                            if (item.text.isNotBlank()) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                menuExpanded = true
                            }
                        },
                    )
                    .padding(horizontal = 16.dp, vertical = 11.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (item.fromVoice) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Headset,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = stringResource(R.string.team_dot_voice_tag),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        text = item.text,
                        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.5.sp, lineHeight = 23.sp),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            DsFloatingActionPopup(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                alignment = Alignment.End,
                actions = listOf(
                    DsFloatingAction(
                        label = replyLabel,
                        icon = DsRoundedIcons.Reply,
                        onClick = onReply,
                    ),
                    DsFloatingAction(
                        label = copyLabel,
                        icon = DsRoundedIcons.Copy,
                        onClick = {
                            copyPlainTextToClipboard(context, item.text, label = "Dot")
                            AppToastHelper.showToast(context.getString(R.string.code_block_copied), ChatToastType.SUCCESS)
                        },
                    ),
                ),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamDotLeftBubble(
    item: TeamDotThreadItem.DotBubble,
    showSenderHeader: Boolean,
    isHighlighted: Boolean,
    animateEnter: Boolean,
    onEnterFinished: () -> Unit,
    onReply: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var menuExpanded by remember(item.stableKey) { mutableStateOf(false) }
    val replyLabel = stringResource(R.string.team_dot_reply_action)
    val copyLabel = stringResource(R.string.team_dot_copy_action)
    val shape = RoundedCornerShape(20.dp)
    val isLiveStreaming = item.groupStatus == GroupBubbleStatus.STREAMING || item.groupStatus == GroupBubbleStatus.QUEUED
    val isTypingOnly = isLiveStreaming && item.text.isBlank()
    val isFailed = item.failed || item.groupStatus == GroupBubbleStatus.FAILED
    val isPlaceholder = (isLiveStreaming || item.groupStatus == GroupBubbleStatus.ABORTED) && item.text.isBlank()

    val displayText = when {
        isTypingOnly -> ""
        isLiveStreaming -> item.text
        isFailed -> item.errorReason?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.team_dot_group_member_unavailable)
        item.groupStatus == GroupBubbleStatus.ABORTED ->
            item.text.ifBlank { stringResource(R.string.team_dot_group_member_aborted) }
        else -> item.text.ifBlank { stringResource(R.string.team_dot_call_summary_empty) }
    }
    val textColor = when {
        isFailed -> MaterialTheme.colorScheme.error
        isPlaceholder -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurface
    }
    val renderMarkdown = !isFailed && !isPlaceholder && hasMarkdownFormatting(displayText)
    val bodyTextStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.5.sp, lineHeight = 23.sp)
    val canQuote = !isTypingOnly && !isFailed && item.text.isNotBlank()
    val highlightBorderColor by animateColorAsState(
        targetValue = if (isHighlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.72f) else Color.Transparent,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "left_bubble_highlight",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .dsAgentStatusEnter(
                animate = animateEnter,
                enterKey = item.stableKey,
                onFinished = onEnterFinished,
            ),
        horizontalAlignment = Alignment.Start,
    ) {
        Box {
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 72.dp, minHeight = 41.dp)
                    .widthIn(max = 310.dp)
                    .clip(shape)
                    .background(dsGroupedCardColor())
                    .then(
                        if (isHighlighted) Modifier.border(1.5.dp, highlightBorderColor, shape)
                        else Modifier
                    )
                    .combinedClickable(
                        interactionSource = remember(item.stableKey) { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                        onLongClick = {
                            if (!isTypingOnly && displayText.isNotBlank()) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                menuExpanded = true
                            }
                        },
                    )
                    .animateContentSize(animationSpec = AppMotion.Springs.gentle(reducedMotion))
                    .padding(horizontal = 16.dp, vertical = 11.dp),
                contentAlignment = if (isTypingOnly && !(showSenderHeader && item.senderName != null)) {
                    Alignment.Center
                } else {
                    Alignment.CenterStart
                },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (showSenderHeader) item.senderName?.let { name ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            item.senderAgent?.let { agent ->
                                AgentBrandLogo(agent = agent, size = 14.dp)
                            }
                            Text(
                                text = name,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (item.isCallSummary) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Headset,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = stringResource(R.string.team_dot_call_summary_title) +
                                    " · " + stringResource(R.string.team_dot_call_summary_duration, item.callDurationSec),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    DsMorphingContent(
                        targetState = isTypingOnly,
                        contentAlignment = Alignment.CenterStart,
                        label = "team_dot_bubble_body",
                    ) { typing ->
                        if (typing) {
                            Box(
                                modifier = Modifier.defaultMinSize(minWidth = 40.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                DsTypingDotsIndicator(
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        } else if (renderMarkdown) {
                            MarkdownContent(content = displayText)
                        } else {
                            Text(
                                text = displayText,
                                style = bodyTextStyle,
                                color = textColor,
                            )
                        }
                    }
                }
            }
            DsFloatingActionPopup(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                alignment = Alignment.Start,
                actions = buildList {
                    if (canQuote) {
                        add(
                            DsFloatingAction(
                                label = replyLabel,
                                icon = DsRoundedIcons.Reply,
                                onClick = onReply,
                            )
                        )
                    }
                    add(
                        DsFloatingAction(
                            label = copyLabel,
                            icon = DsRoundedIcons.Copy,
                            onClick = {
                                copyPlainTextToClipboard(context, displayText, label = "Dot")
                                AppToastHelper.showToast(context.getString(R.string.code_block_copied), ChatToastType.SUCCESS)
                            },
                        )
                    )
                },
            )
        }
    }
}

@Composable
private fun TeamDotTopicDividerRow(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = AgclioDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(AgclioDesign.borders.hairline)
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        )
        Text(
            text = stringResource(R.string.team_dot_topic_divider_label),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(AgclioDesign.borders.hairline)
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        )
    }
}

@Composable
private fun TeamDotComposerFooter(
    draft: String,
    onDraftChange: (String) -> Unit,
    sendEnabled: Boolean,
    inGroup: Boolean,
    members: List<GroupMemberConfig>,
    replyTarget: TeamDotReplyRef?,
    onClearReplyTarget: () -> Unit,
    composerFocusRequester: FocusRequester,
    onOpenHub: () -> Unit,
    onSend: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
) {
    val canSend = draft.isNotBlank() && sendEnabled
    val actionSlot = when {
        canSend -> ComposerActionSlot.SEND
        onStartVoiceCall != null -> ComposerActionSlot.VOICE
        else -> ComposerActionSlot.NONE
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .imePadding()
            .navigationBarsPadding()
            .padding(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.sm,
            ),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        DsExpandableContent(expanded = inGroup && members.size < 2) {
            DsHintBanner(
                text = stringResource(R.string.team_dot_group_members_hint),
                icon = DsRoundedIcons.Model,
                tone = DsStatusTone.WARNING,
                actionLabel = stringResource(R.string.team_dot_group_members_section),
                onAction = onOpenHub,
            )
        }
        DsSolidFloatingSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(AgclioDesign.radii.composer),
        ) {
            Column {
                DsExpandableContent(expanded = replyTarget != null) {
                    replyTarget?.let { target ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = AgclioDesign.spacing.md,
                                    end = AgclioDesign.spacing.xs,
                                    top = AgclioDesign.spacing.sm,
                                    bottom = AgclioDesign.spacing.xxs,
                                )
                                .height(IntrinsicSize.Min),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(2.5.dp)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(MaterialTheme.colorScheme.primary),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(1.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.team_dot_replying_to, target.senderName),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = target.snippet,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            DsCircleIconButton(
                                icon = DsRoundedIcons.Close,
                                contentDescription = stringResource(R.string.team_dot_cancel_reply_cd),
                                onClick = onClearReplyTarget,
                                size = 28.dp,
                                iconSize = 15.dp,
                                containerColor = Color.Transparent, // ui-native: inline dismiss reply icon
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                DsExpandableContent(expanded = inGroup && members.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    ) {
                        members.forEach { member ->
                            DsPresetChip(
                                label = "@${member.mentionHandle}",
                                selected = isMentionedInDraft(draft, member.mentionHandle),
                                onClick = {
                                    onDraftChange(toggleMentionInDraft(draft, member.mentionHandle))
                                },
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Add,
                        contentDescription = stringResource(R.string.team_dot_roster_cd),
                        onClick = onOpenHub,
                        size = AgclioDesign.sizes.composerActionButton,
                        iconSize = 18.dp,
                        containerColor = Color.Transparent, // ui-native: clean inline composer icon
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    DsTextField(
                        value = draft,
                        onValueChange = onDraftChange,
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(composerFocusRequester),
                        placeholder = stringResource(if (inGroup) R.string.team_dot_group_composer_placeholder else R.string.team_dot_composer_placeholder),
                        singleLine = false,
                        minLines = 1,
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { onSend() }),
                    )
                    DsMorphingContent(
                        targetState = actionSlot,
                        contentAlignment = Alignment.Center,
                        label = "team_dot_composer_action",
                    ) { slot ->
                        when (slot) {
                            ComposerActionSlot.SEND -> DsCircleIconButton(
                                icon = DsRoundedIcons.ArrowUp,
                                contentDescription = stringResource(R.string.team_dot_send_cd),
                                onClick = onSend,
                                size = AgclioDesign.sizes.composerActionButton,
                                iconSize = 18.dp,
                                containerColor = dsHighContrastFill(),
                                contentColor = dsOnHighContrastFill(),
                            )
                            ComposerActionSlot.VOICE -> if (onStartVoiceCall != null) {
                                DsCircleIconButton(
                                    icon = DsRoundedIcons.Mic,
                                    contentDescription = stringResource(R.string.team_dot_call_cd),
                                    onClick = onStartVoiceCall,
                                    size = AgclioDesign.sizes.composerActionButton,
                                    iconSize = 18.dp,
                                    containerColor = Color.Transparent, // ui-native: clean inline composer icon
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            ComposerActionSlot.NONE -> Spacer(Modifier.size(1.dp))
                        }
                    }
                }
            }
        }
    }
}
