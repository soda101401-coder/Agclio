package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.data.local.TeamControlNode
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLabeledDivider
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsWorkspaceTopBar
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.DsSolidFloatingSurface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Standalone Dots-style dual-sided IM screen for multi-model Team coordination.
 * Mounted as the right-hand page alongside single-agent ChatScreen.
 */
@Composable
internal fun TeamDotScreen(
    controller: TeamDotController,
    onBackToChat: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val state by controller.uiState.collectAsStateWithLifecycle()
    var draft by rememberSaveable { mutableStateOf("") }
    var showActivitySheet by rememberSaveable { mutableStateOf(false) }
    var showRosterSheet by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(state.timeline.size) {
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
                onOpenActivity = { showActivitySheet = true },
                onOpenRoster = { showRosterSheet = true },
                onStartVoiceCall = onStartVoiceCall,
            )
        },
        footer = {
            TeamDotComposerFooter(
                draft = draft,
                onDraftChange = { draft = it },
                isSending = state.isSending,
                onSend = {
                    val toSend = draft.trim()
                    if (toSend.isNotEmpty()) {
                        draft = ""
                        controller.sendMessage(toSend)
                    }
                },
                onStartVoiceCall = onStartVoiceCall,
            )
        },
    ) {
        val headerHeight = LocalPageHeaderHeight.current
        Column(modifier = Modifier.fillMaxSize()) {
            if (state.degradedToQueueNotice) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            top = headerHeight + AgclioDesign.spacing.xs,
                            start = AgclioDesign.spacing.screenHorizontal,
                            end = AgclioDesign.spacing.screenHorizontal,
                        )
                ) {
                    DsHintBanner(
                        text = stringResource(R.string.team_dot_degraded_queue_hint),
                        icon = DsRoundedIcons.Clock,
                        tone = DsStatusTone.NEUTRAL,
                        actionLabel = stringResource(R.string.team_dot_approval_resolved_approved),
                        onAction = { controller.dismissDegradedQueueNotice() },
                    )
                }
            }

            if (state.timeline.isEmpty()) {
                TeamDotEmptyLanding(
                    topPadding = if (state.degradedToQueueNotice) AgclioDesign.spacing.md else headerHeight + AgclioDesign.spacing.lg,
                    onQuickPrompt = { prompt -> controller.sendMessage(prompt) },
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        top = if (state.degradedToQueueNotice) AgclioDesign.spacing.sm else headerHeight + AgclioDesign.spacing.sm,
                        bottom = AgclioDesign.spacing.lg,
                        start = AgclioDesign.spacing.screenHorizontal,
                        end = AgclioDesign.spacing.screenHorizontal,
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                ) {
                    items(
                        items = state.timeline,
                        key = { it.id },
                    ) { item ->
                        when (item) {
                            is TeamDotThreadItem.UserBubble -> TeamDotUserBubble(item)
                            is TeamDotThreadItem.CoordinatorBubble -> TeamDotCoordinatorBubble(item)
                            is TeamDotThreadItem.DispatchNotice -> TeamDotDispatchRow(
                                item = item,
                                canceling = item.childSessionId in state.cancelingNodeIds,
                                onCancel = {
                                    state.activeNodes.firstOrNull { it.sessionId == item.childSessionId }
                                        ?.let(controller::cancelNode)
                                },
                            )
                            is TeamDotThreadItem.CoalescedUpdate -> TeamDotCoalescedRow(item)
                            is TeamDotThreadItem.ApprovalPrompt -> TeamDotApprovalRow(
                                item = item,
                                onApprove = { controller.resolveApproval(item.sessionId, true) },
                                onReject = { controller.resolveApproval(item.sessionId, false) },
                            )
                            is TeamDotThreadItem.CallSummary -> TeamDotCallSummaryRow(item)
                        }
                    }
                }
            }
        }
    }

    if (showActivitySheet) {
        TeamDotActivitySheet(
            state = state,
            onDismiss = { showActivitySheet = false },
            onCancelNode = controller::cancelNode,
            onDismissNode = controller::dismissNode,
            onResolveApproval = controller::resolveApproval,
            onHoldMailbox = controller::holdRootMailbox,
            onResumeMailbox = controller::resumeRootMailbox,
            onFlushWakeups = controller::flushPendingWakeups,
            onResetRoot = controller::resetRootState,
        )
    }

    if (showRosterSheet) {
        TeamDotRosterSheet(
            state = state,
            onSelectCoordinator = { agent ->
                controller.selectCoordinator(agent)
                showRosterSheet = false
            },
            onDismiss = { showRosterSheet = false },
        )
    }
}

@Composable
private fun TeamDotTopHeader(
    state: TeamDotUiState,
    onBackToChat: () -> Unit,
    onOpenActivity: () -> Unit,
    onOpenRoster: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
) {
    val isDark = isAppInDarkTheme()
    val controlBg = dsElevatedFloatingSurfaceColor()
    val controlBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.09f else 0.055f),
    )
    val pulseAlpha = AppMotion.statusPulseAlpha(active = state.activeNodes.isNotEmpty())

    val statusLabel: String
    val statusTone: DsStatusTone
    when {
        state.waitingApprovalNodes.isNotEmpty() -> {
            statusLabel = stringResource(R.string.team_dot_status_waiting_approval, state.waitingApprovalNodes.size)
            statusTone = DsStatusTone.WARNING
        }
        state.interruptedNodes.isNotEmpty() -> {
            statusLabel = stringResource(R.string.team_dot_status_interrupted, state.interruptedNodes.size)
            statusTone = DsStatusTone.WARNING
        }
        state.activeNodes.isNotEmpty() -> {
            statusLabel = stringResource(R.string.team_dot_status_online_busy, state.roster.size, state.activeNodes.size)
            statusTone = DsStatusTone.SUCCESS
        }
        state.roster.isNotEmpty() -> {
            statusLabel = stringResource(R.string.team_dot_status_online_idle, state.roster.size)
            statusTone = if (state.controlPlaneConnected) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
        }
        else -> {
            statusLabel = stringResource(R.string.team_dot_status_offline)
            statusTone = DsStatusTone.NEUTRAL
        }
    }

    DsWorkspaceTopBar(
        title = {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                    .clickable(onClick = onOpenActivity)
                    .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(dsGroupedCardColor())
                        .border(controlBorder, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    AgentBrandLogo(
                        agent = state.coordinatorAgent,
                        size = 20.dp,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = agentDisplayName(state.coordinatorAgent) + " · " + stringResource(R.string.team_dot_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    DsStatusPill(
                        label = statusLabel,
                        tone = statusTone,
                        lifecycleDot = state.activeNodes.isNotEmpty(),
                        modifier = Modifier.alpha(pulseAlpha?.value ?: 1f),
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
        containerColor = Color.Transparent, // ui-native: transparent glass top bar overlay
        actions = {
            Row(
                modifier = Modifier.padding(end = AgclioDesign.spacing.md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Model,
                    contentDescription = stringResource(R.string.team_dot_roster_cd),
                    onClick = onOpenRoster,
                    containerColor = controlBg,
                    border = controlBorder,
                    separatedSurface = true,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
                if (onStartVoiceCall != null) {
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Headset,
                        contentDescription = stringResource(R.string.team_dot_call_cd),
                        onClick = onStartVoiceCall,
                        containerColor = dsHighContrastFill(),
                        contentColor = dsOnHighContrastFill(),
                        separatedSurface = true,
                    )
                }
            }
        },
    )
}

@Composable
private fun TeamDotEmptyLanding(
    topPadding: androidx.compose.ui.unit.Dp,
    onQuickPrompt: (String) -> Unit,
) {
    val quick1 = stringResource(R.string.team_dot_quick_brief)
    val quick2 = stringResource(R.string.team_dot_quick_review)
    val quick3 = stringResource(R.string.team_dot_quick_plan)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                top = topPadding,
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
            ),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        DsEmptyState(
            icon = DsRoundedIcons.Hub,
            title = stringResource(R.string.team_dot_empty_title),
            subtitle = stringResource(R.string.team_dot_empty_subtitle),
        )
        Spacer(modifier = Modifier.height(AgclioDesign.spacing.lg))
        Column(
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DsPresetChip(label = quick1, selected = false, onClick = { onQuickPrompt(quick1) })
            DsPresetChip(label = quick2, selected = false, onClick = { onQuickPrompt(quick2) })
            DsPresetChip(label = quick3, selected = false, onClick = { onQuickPrompt(quick3) })
        }
    }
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
                .widthIn(max = 330.dp)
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
private fun TeamDotCoordinatorBubble(item: TeamDotThreadItem.CoordinatorBubble) {
    val shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 6.dp, bottomEnd = 20.dp)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 4.dp)
                .size(28.dp)
                .clip(CircleShape)
                .background(dsGroupedCardColor()),
            contentAlignment = Alignment.Center,
        ) {
            AgentBrandLogo(
                agent = item.agentKind,
                size = 18.dp,
            )
        }
        Spacer(modifier = Modifier.width(AgclioDesign.spacing.sm))
        Column(
            modifier = Modifier.widthIn(max = 310.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = item.modelLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
            Box(
                modifier = Modifier
                    .clip(shape)
                    .background(dsGroupedCardColor())
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    text = item.text,
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun TeamDotDispatchRow(
    item: TeamDotThreadItem.DispatchNotice,
    canceling: Boolean,
    onCancel: () -> Unit,
) {
    DsCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = AgclioDesign.radii.lg,
        contentPadding = PaddingValues(AgclioDesign.spacing.md),
        flat = true,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            AgentBrandLogo(agent = item.agentKind, size = 18.dp)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.team_dot_dispatch_label, agentDisplayName(item.agentKind)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.summary.isNotBlank()) {
                    Text(
                        text = item.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            DsStatusPill(
                label = nodeStatusLabel(item.status),
                tone = nodeStatusTone(item.status),
                lifecycleDot = item.status.isActive,
            )
            if (item.status.isActive) {
                DsIconButton(
                    icon = DsRoundedIcons.Stop,
                    label = stringResource(R.string.team_dot_dispatch_stop_cd),
                    onClick = onCancel,
                    loading = canceling,
                )
            }
        }
    }
}

@Composable
private fun TeamDotCoalescedRow(item: TeamDotThreadItem.CoalescedUpdate) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        DsLabeledDivider(
            label = stringResource(R.string.team_dot_wakeup_batch_count, item.noticeCount),
            icon = DsRoundedIcons.Clock,
        )
        DsCard(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = AgclioDesign.radii.lg,
            contentPadding = PaddingValues(AgclioDesign.spacing.md),
            flat = true,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    Text(
                        text = stringResource(R.string.team_dot_wakeup_batch_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    DsStatusPill(
                        label = stringResource(R.string.team_dot_wakeup_batch_count, item.noticeCount),
                        tone = DsStatusTone.SUCCESS,
                    )
                }
                Text(
                    text = item.body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun TeamDotApprovalRow(
    item: TeamDotThreadItem.ApprovalPrompt,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    DsCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = AgclioDesign.radii.lg,
        contentPadding = PaddingValues(AgclioDesign.spacing.md),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsHintBanner(
                text = stringResource(R.string.team_dot_approval_title) + " · " + item.title,
                icon = DsRoundedIcons.Warning,
                tone = DsStatusTone.WARNING,
            )
            if (item.detail.isNotBlank()) {
                Text(
                    text = item.detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            if (item.resolved) {
                DsStatusPill(
                    label = if (item.approved == true) {
                        stringResource(R.string.team_dot_approval_resolved_approved)
                    } else {
                        stringResource(R.string.team_dot_approval_resolved_rejected)
                    },
                    tone = if (item.approved == true) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                )
            } else {
                DsActionPair(
                    secondaryLabel = stringResource(R.string.team_dot_approval_reject),
                    primaryLabel = stringResource(R.string.team_dot_approval_approve),
                    onSecondary = onReject,
                    onPrimary = onApprove,
                )
            }
        }
    }
}

@Composable
private fun TeamDotCallSummaryRow(item: TeamDotThreadItem.CallSummary) {
    DsCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = AgclioDesign.radii.lg,
        contentPadding = PaddingValues(AgclioDesign.spacing.md),
        flat = true,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Headset,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(R.string.team_dot_call_summary_title) + " · " + item.coordinatorLabel,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                DsStatusPill(
                    label = stringResource(R.string.team_dot_call_summary_duration, item.durationSec),
                    tone = DsStatusTone.NEUTRAL,
                    numeric = true,
                )
            }
            Text(
                text = item.summaryText.ifBlank { stringResource(R.string.team_dot_call_summary_empty) },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TeamDotComposerFooter(
    draft: String,
    onDraftChange: (String) -> Unit,
    isSending: Boolean,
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
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            DsTextField(
                value = draft,
                onValueChange = onDraftChange,
                modifier = Modifier.weight(1f),
                placeholder = stringResource(R.string.team_dot_composer_placeholder),
                singleLine = false,
                minLines = 1,
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
            )
            val canSend = draft.isNotBlank() && !isSending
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
                    icon = DsRoundedIcons.Headset,
                    contentDescription = stringResource(R.string.team_dot_call_cd),
                    onClick = onStartVoiceCall,
                    size = AgclioDesign.sizes.composerActionButton,
                    iconSize = 18.dp,
                    containerColor = dsElevatedFloatingSurfaceColor(),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        }
    }
}
