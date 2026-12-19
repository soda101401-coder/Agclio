package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSolidFloatingSurface
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsWorkspaceTopBar
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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
    val listState = rememberLazyListState()

    LaunchedEffect(state.activeThreadId, state.timeline.size) {
        if (state.timeline.isNotEmpty()) {
            listState.animateScrollToItem(state.timeline.lastIndex)
        }
    }

    DsPageFrame(
        modifier = modifier.fillMaxSize(),
        overlayHeader = true,
        header = {
            TeamDotTopHeader(
                state = state,
                onBackToChat = onBackToChat,
                onOpenHub = { showHubSheet = true },
                onPauseGroup = controller::pauseGroupChat,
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
                onOpenHub = { showHubSheet = true },
                onSend = {
                    val toSend = draft.trim()
                    if (sendEnabled && toSend.isNotEmpty()) {
                        draft = ""
                        controller.sendMessage(toSend)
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
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(
                    items = state.timeline,
                    key = { it.id },
                ) { item ->
                    when (item) {
                        is TeamDotThreadItem.UserBubble -> TeamDotUserBubble(item)
                        is TeamDotThreadItem.DotBubble -> TeamDotLeftBubble(item)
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
            onCreateNewThread = controller::createNewThread,
            onSwitchThread = controller::switchThread,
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
}

@Composable
private fun TeamDotTopHeader(
    state: TeamDotUiState,
    onBackToChat: () -> Unit,
    onOpenHub: () -> Unit,
    onPauseGroup: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
) {
    val isDark = isAppInDarkTheme()
    val controlBg = dsElevatedFloatingSurfaceColor()
    val controlBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.09f else 0.055f),
    )

    DsWorkspaceTopBar(
        title = {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                        .background(controlBg)
                        .border(controlBorder, RoundedCornerShape(AgclioDesign.radii.pill))
                        .clickable(onClick = onOpenHub)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.mode == TeamDotMode.COORDINATOR) Box(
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
                    Text(
                        text = if (state.mode == TeamDotMode.GROUP_CHAT) {
                            stringResource(R.string.team_dot_group_title_count, state.groupMembers.size)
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
            if (state.mode == TeamDotMode.GROUP_CHAT && state.groupRunning) {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Stop,
                    contentDescription = stringResource(R.string.team_dot_group_pause_cd),
                    onClick = onPauseGroup,
                    containerColor = controlBg,
                    border = controlBorder,
                    separatedSurface = true,
                    modifier = Modifier.padding(end = AgclioDesign.spacing.md),
                )
            } else if (onStartVoiceCall != null) {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Headset,
                    contentDescription = stringResource(R.string.team_dot_call_cd),
                    onClick = onStartVoiceCall,
                    containerColor = controlBg,
                    border = controlBorder,
                    separatedSurface = true,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(end = AgclioDesign.spacing.md),
                )
            }
        },
    )
}

@Composable
private fun TeamDotUserBubble(item: TeamDotThreadItem.UserBubble) {
    val isDark = isAppInDarkTheme()
    val shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp)
    val borderMod = if (isDark) {
        Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f), shape)
    } else {
        Modifier
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 310.dp)
                .clip(shape)
                .background(AppColors.userBubble)
                .then(borderMod)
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
    }
}

@Composable
private fun TeamDotLeftBubble(item: TeamDotThreadItem.DotBubble) {
    val shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 6.dp, bottomEnd = 20.dp)
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.Start,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 310.dp)
                .clip(shape)
                .background(dsGroupedCardColor())
                .padding(horizontal = 16.dp, vertical = 11.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                item.senderName?.let { name ->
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
                val displayText = when {
                    item.groupStatus == GroupBubbleStatus.STREAMING || item.groupStatus == GroupBubbleStatus.QUEUED ->
                        item.text.ifBlank { stringResource(R.string.team_dot_group_member_replying) }
                    item.failed || item.groupStatus == GroupBubbleStatus.FAILED ->
                        item.errorReason?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.team_dot_group_member_unavailable)
                    item.groupStatus == GroupBubbleStatus.ABORTED ->
                        item.text.ifBlank { stringResource(R.string.team_dot_group_member_aborted) }
                    else -> item.text.ifBlank { stringResource(R.string.team_dot_call_summary_empty) }
                }
                val textColor = when {
                    item.failed || item.groupStatus == GroupBubbleStatus.FAILED -> MaterialTheme.colorScheme.error
                    item.groupStatus == GroupBubbleStatus.STREAMING && item.text.isBlank() -> MaterialTheme.colorScheme.onSurfaceVariant
                    item.groupStatus == GroupBubbleStatus.ABORTED && item.text.isBlank() -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.onSurface
                }
                Text(
                    text = displayText,
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.5.sp, lineHeight = 23.sp),
                    color = textColor,
                )
            }
        }
    }
}

@Composable
private fun TeamDotComposerFooter(
    draft: String,
    onDraftChange: (String) -> Unit,
    sendEnabled: Boolean,
    inGroup: Boolean,
    members: List<GroupMemberConfig>,
    onOpenHub: () -> Unit,
    onSend: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .imePadding()
            .navigationBarsPadding()
            .padding(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.sm,
            ),
    ) {
        DsSolidFloatingSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(AgclioDesign.radii.composer),
        ) {
            Column {
                if (inGroup && members.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                            .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    ) {
                        members.forEach { member ->
                            DsPresetChip(
                                label = "@${member.mentionHandle}",
                                selected = false,
                                onClick = {
                                    val prefix = draft.trimEnd().let { if (it.isEmpty()) "" else "$it " }
                                    onDraftChange("$prefix@${member.mentionHandle} ")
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
                        modifier = Modifier.weight(1f),
                        placeholder = stringResource(if (inGroup) R.string.team_dot_group_composer_placeholder else R.string.team_dot_composer_placeholder),
                        singleLine = false,
                        minLines = 1,
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { onSend() }),
                    )
                    val canSend = draft.isNotBlank() && sendEnabled
                    if (canSend) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.ArrowUp,
                            contentDescription = stringResource(R.string.team_dot_send_cd),
                            onClick = onSend,
                            size = AgclioDesign.sizes.composerActionButton,
                            iconSize = 18.dp,
                            containerColor = dsHighContrastFill(),
                            contentColor = dsOnHighContrastFill(),
                        )
                    } else if (onStartVoiceCall != null) {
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
                }
            }
        }
    }
}
