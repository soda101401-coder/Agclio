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
import ai.antigem.ui.components.SelectTextSheet
import ai.antigem.ui.components.copyPlainTextToClipboard
import android.os.Build
import ai.antigem.ui.designsystem.DsBottomSheet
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
import ai.antigem.ui.designsystem.DsWorkspaceTopBar
import ai.antigem.ui.designsystem.LocalPageFooterHeight
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsAgentStatusEnter
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsMessageSendEnter
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.dsOnHighContrastFill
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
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

private enum class HeaderActionSlot { STOP, CALL, NONE }
private enum class ComposerActionSlot { SEND, VOICE, NONE }

private val MARKDOWN_SIGNAL_REGEX = Regex("""(?m)(^#{1,6}\s|^[-*+]\s|^\d+\.\s|```|`|(\*\*|__)[^\s])""")

private fun hasMarkdownFormatting(text: String): Boolean =
    text.length >= 4 && MARKDOWN_SIGNAL_REGEX.containsMatchIn(text)

internal fun isMentionedInDraft(draft: String, handle: String): Boolean {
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
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun TeamDotScreen(
    controller: TeamDotController,
    onBackToChat: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val state by controller.uiState.collectAsStateWithLifecycle()
    var draft by rememberSaveable(state.activeThreadId) { mutableStateOf("") }
    var replyTarget by remember(state.activeThreadId) { mutableStateOf<TeamDotReplyRef?>(null) }
    var contextTarget by remember { mutableStateOf<TeamDotMessageMenuTarget?>(null) }
    var selectTextContent by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val selfSenderLabel = stringResource(R.string.team_dot_you)
    val inGroup = state.mode == TeamDotMode.GROUP_CHAT
    val memberOptions = state.groupModelOptions.mapTo(hashSetOf()) { it.groupMemberId }
    val members = state.groupMembers.filter { it.memberId in memberOptions }
    val sendEnabled = if (inGroup) members.size >= 2 else !state.isSending
    val startVoiceCall = onStartVoiceCall.takeUnless { inGroup }
    var showHubSheet by rememberSaveable { mutableStateOf(false) }
    var hubInitialPage by remember { mutableStateOf(DotHubPage.PROFILE) }
    var showDotMemorySheet by rememberSaveable { mutableStateOf(false) }
    var showDotBuiltInPromptSheet by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()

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

    val blurModifier = if (contextTarget != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Modifier.blur(12.dp)
    } else {
        Modifier
    }

    DsPageFrame(
        modifier = modifier.fillMaxSize().then(blurModifier),
        overlayHeader = true,
        header = {
            TeamDotTopHeader(
                state = state,
                members = members,
                onBackToChat = onBackToChat,
                onOpenHub = {
                    hubInitialPage = DotHubPage.PROFILE
                    showHubSheet = true
                },
                onStopReply = if (inGroup) controller::pauseGroupChat else controller::stopCoordinatorReply,
                onStartVoiceCall = startVoiceCall,
            )
        },
        footer = {
            TeamDotComposerFooter(
                draft = draft,
                onDraftChange = { draft = it },
                replyTo = replyTarget,
                onClearReply = { replyTarget = null },
                sendEnabled = sendEnabled,
                inGroup = inGroup,
                members = members,
                onOpenHub = {
                    hubInitialPage = DotHubPage.SETTINGS
                    showHubSheet = true
                },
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
        val footerHeight = LocalPageFooterHeight.current
        if (state.timeline.isEmpty()) {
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
                        {
                            hubInitialPage = DotHubPage.MODEL_PROVIDERS
                            showHubSheet = true
                        }
                    } else null,
                )
            }
        } else {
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
                            animateEnter = shouldAnimate,
                            onEnterFinished = { animatedIds.add(stableKey) },
                            onLongPress = { text ->
                                contextTarget = TeamDotMessageMenuTarget(
                                    messageId = item.id,
                                    senderName = selfSenderLabel,
                                    text = text,
                                    isUser = true,
                                )
                            },
                            modifier = itemModifier,
                        )
                        is TeamDotThreadItem.DotBubble -> TeamDotLeftBubble(
                            item = item,
                            showSenderHeader = !sameSenderAsPrev,
                            animateEnter = shouldAnimate,
                            onEnterFinished = { animatedIds.add(stableKey) },
                            onLongPress = { text ->
                                contextTarget = TeamDotMessageMenuTarget(
                                    messageId = item.id,
                                    senderName = item.senderName?.takeIf { it.isNotBlank() } ?: state.coordinatorDisplayName,
                                    text = text,
                                    isUser = false,
                                    groupMemberId = item.groupMemberId,
                                    senderAgent = item.senderAgent ?: state.coordinatorAgent,
                                )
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

    contextTarget?.let { target ->
        TeamDotMessageContextOverlay(
            target = target,
            onReply = {
                replyTarget = TeamDotReplyRef(
                    messageId = target.messageId,
                    senderName = target.senderName,
                    snippet = buildReplySnippet(target.text),
                    groupMemberId = target.groupMemberId,
                    senderAgent = target.senderAgent,
                )
                contextTarget = null
            },
            onCopy = {
                copyPlainTextToClipboard(context, target.text, label = "Dot")
                AppToastHelper.showToast(context.getString(R.string.code_block_copied), ChatToastType.SUCCESS)
                contextTarget = null
            },
            onSelectText = {
                selectTextContent = target.text
                contextTarget = null
            },
            onDismiss = { contextTarget = null },
        )
    }

    selectTextContent?.let { content ->
        SelectTextSheet(
            content = content,
            onDismiss = { selectTextContent = null },
        )
    }

    if (showHubSheet) {
        TeamDotHubSheet(
            state = state,
            initialPage = hubInitialPage,
            onTogglePinnedModel = controller::togglePinnedModel,
            onSetMode = controller::setMode,
            onToggleGroupMember = controller::toggleGroupMember,
            onSetRoutingPolicy = controller::setGroupRoutingPolicy,
            onSetMaxRelayRounds = controller::setMaxRelayRounds,
            onSelectModel = { option ->
                controller.selectModel(option)
            },
            onSelectReasoningTier = controller::selectReasoningTier,
            onSelectAutoReasoning = controller::selectAutoReasoningTier,
            onSetWorkProfile = controller::setDotWorkProfile,
            onSetBuiltInEnabled = controller::setDotBuiltInEnabled,
            onOpenBuiltInPrompt = {
                showHubSheet = false
                showDotBuiltInPromptSheet = true
            },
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
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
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

    if (showDotBuiltInPromptSheet) {
        TeamDotBuiltInPromptSheet(
            state = state,
            onSave = controller::setDotBuiltInTemplate,
            onDismiss = { showDotBuiltInPromptSheet = false },
        )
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamDotUserBubble(
    item: TeamDotThreadItem.UserBubble,
    animateEnter: Boolean,
    onEnterFinished: () -> Unit,
    onLongPress: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp)
    val borderMod = if (isDark) {
        Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f), shape)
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
    ) {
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
                            onLongPress(item.text)
                        }
                    },
                )
                .padding(horizontal = 16.dp, vertical = 11.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item.replyTo?.let { quote ->
                    TeamDotQuotedReplyChip(replyTo = quote)
                }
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
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamDotLeftBubble(
    item: TeamDotThreadItem.DotBubble,
    showSenderHeader: Boolean,
    animateEnter: Boolean,
    onEnterFinished: () -> Unit,
    onLongPress: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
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
        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = 72.dp, minHeight = 41.dp)
                .widthIn(max = 310.dp)
                .clip(shape)
                .background(dsGroupedCardColor())
                .combinedClickable(
                    interactionSource = remember(item.stableKey) { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                    onLongClick = {
                        if (!isTypingOnly && displayText.isNotBlank()) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onLongPress(displayText)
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
    replyTo: TeamDotReplyRef?,
    onClearReply: () -> Unit,
    sendEnabled: Boolean,
    inGroup: Boolean,
    members: List<GroupMemberConfig>,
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
    val mentionQuery = remember(draft, inGroup) {
        if (inGroup) activeMentionQuery(draft) else null
    }
    val showMentionCard = inGroup && members.isNotEmpty() && mentionQuery != null && (
        filterMentionMembers(members, mentionQuery).isNotEmpty() ||
            (members.size >= 2 && (mentionQuery.isEmpty() || "all".contains(mentionQuery.lowercase()) || "所有人".contains(mentionQuery)))
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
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
        DsExpandableContent(expanded = showMentionCard) {
            TeamDotMentionCard(
                draft = draft,
                query = mentionQuery.orEmpty(),
                members = members,
                onSelectHandle = { handle ->
                    onDraftChange(applyMentionSelection(draft, handle))
                },
            )
        }
        DsExpandableContent(expanded = replyTo != null) {
            replyTo?.let { quote ->
                TeamDotReplyPreviewBar(
                    replyTo = quote,
                    onClear = onClearReply,
                )
            }
        }
        DsSolidFloatingSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(AgclioDesign.radii.composer),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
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
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier
                        .weight(1f)
                        .padding(vertical = AgclioDesign.spacing.xs),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() }),
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (draft.isEmpty()) {
                                Text(
                                    text = stringResource(
                                        if (inGroup) R.string.team_dot_group_composer_placeholder
                                        else R.string.team_dot_composer_placeholder
                                    ),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                )
                if (inGroup && members.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable { onDraftChange(appendAtTrigger(draft)) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "@",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (showMentionCard) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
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
