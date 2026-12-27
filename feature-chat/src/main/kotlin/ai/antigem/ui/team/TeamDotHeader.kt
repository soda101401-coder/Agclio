package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.chat.HudPull
import ai.antigem.ui.chat.topBarPullDownHud
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import androidx.compose.foundation.layout.height
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsWorkspaceTopBar
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

private enum class HeaderActionSlot { STOP, CALL, NONE }
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TeamDotTopHeader(
    state: TeamDotUiState,
    members: List<GroupMemberConfig>,
    onBackToChat: () -> Unit,
    onOpenHub: () -> Unit,
    onStopReply: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
    onSwitchMode: (TeamDotMode) -> Unit = {},
    onLongPressCapsule: () -> Unit = onOpenHub,
    hudPull: HudPull? = null,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val controlBg = dsElevatedFloatingSurfaceColor()
    val pillInteraction = remember { MutableInteractionSource() }
    val switchThresholdPx = with(density) { 36.dp.toPx() }
    val maxDragPx = with(density) { 78.dp.toPx() }

    var rawDragPx by remember { mutableFloatStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }
    var crossedThreshold by remember { mutableStateOf(false) }
    var lastSwipeDir by remember { mutableIntStateOf(1) }

    val latestMode by rememberUpdatedState(state.mode)
    val latestSwitchMode by rememberUpdatedState(onSwitchMode)

    val displayOffsetPx by animateFloatAsState(
        targetValue = if (isDragging) rawDragPx else 0f,
        animationSpec = AppMotion.Springs.snappy(isDragging || reducedMotion),
        label = "dot_capsule_swipe_offset",
    )
    val dragScale by animateFloatAsState(
        targetValue = if (isDragging && !reducedMotion) 1.035f else 1f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "dot_capsule_drag_scale",
    )
    val actionSlot = when {
        state.mode == TeamDotMode.GROUP_CHAT && state.groupRunning -> HeaderActionSlot.STOP
        state.mode == TeamDotMode.COORDINATOR && (state.coordinatorTyping || state.coordinatorRunning) -> HeaderActionSlot.STOP
        onStartVoiceCall != null -> HeaderActionSlot.CALL
        else -> HeaderActionSlot.NONE
    }

    val activeActionSlot by rememberUpdatedState(actionSlot)
    val groupHeaderLabel = if (state.groupName.isNotBlank()) {
        "${state.groupName} · ${members.size + 1}"
    } else {
        stringResource(R.string.team_dot_group_title_count, members.size + 1)
    }

    DsWorkspaceTopBar(
        title = {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.topBarPullDownHud(
                        enabled = hudPull != null,
                        pull = hudPull,
                    ),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .dsReportButtonAnchor { bounds -> hudPull?.anchor = bounds }
                            .graphicsLayer {
                                translationX = displayOffsetPx * 0.42f
                                scaleX = dragScale
                                scaleY = dragScale
                            }
                            .pointerInput(Unit) {
                                try {
                                    detectHorizontalDragGestures(
                                        onDragStart = {
                                            isDragging = true
                                            rawDragPx = 0f
                                            crossedThreshold = false
                                        },
                                        onDragCancel = {
                                            isDragging = false
                                            rawDragPx = 0f
                                            crossedThreshold = false
                                        },
                                        onDragEnd = {
                                            val finalDrag = rawDragPx
                                            if (abs(finalDrag) >= switchThresholdPx) {
                                                lastSwipeDir = if (finalDrag < 0f) 1 else -1
                                                val nextMode = if (latestMode == TeamDotMode.GROUP_CHAT) {
                                                    TeamDotMode.COORDINATOR
                                                } else {
                                                    TeamDotMode.GROUP_CHAT
                                                }
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                latestSwitchMode(nextMode)
                                            }
                                            isDragging = false
                                            rawDragPx = 0f
                                            crossedThreshold = false
                                        },
                                        onHorizontalDrag = { change, dragAmount ->
                                            change.consume()
                                            val nextOffset = (rawDragPx + dragAmount * 0.68f)
                                                .coerceIn(-maxDragPx, maxDragPx)
                                            rawDragPx = nextOffset
                                            val nowCrossed = abs(nextOffset) >= switchThresholdPx
                                            if (nowCrossed && !crossedThreshold) {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                            crossedThreshold = nowCrossed
                                        },
                                    )
                                } finally {
                                    isDragging = false
                                    rawDragPx = 0f
                                    crossedThreshold = false
                                }
                            },
                    ) {
                        Row(
                            modifier = Modifier
                                .height(40.dp)
                                .clip(CircleShape)
                                .combinedClickable(
                                    interactionSource = pillInteraction,
                                    indication = LocalIndication.current,
                                    role = Role.Button,
                                    onClick = onOpenHub,
                                    onLongClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onLongPressCapsule()
                                    },
                                )
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AnimatedContent(
                                targetState = state.mode,
                                transitionSpec = {
                                    AppMotion.Transitions.tickerSlide(
                                        horizontal = true,
                                        direction = lastSwipeDir,
                                        reducedMotion = reducedMotion,
                                    )
                                },
                                label = "dot_capsule_mode_content",
                            ) { targetMode ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    TeamDotHeaderIdentity(
                                        isGroup = targetMode != TeamDotMode.COORDINATOR,
                                        coordinatorAgent = state.coordinatorAgent,
                                        groupAvatarEmoji = state.groupAvatarEmoji,
                                        members = members,
                                        groupLabel = groupHeaderLabel,
                                        direction = lastSwipeDir,
                                        wrapCoordinatorInCircle = true,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        navigationIcon = {
            DsCircleIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.team_dot_back_cd),
                onClick = onBackToChat,
                containerColor = controlBg,
                separatedSurface = true,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(start = AgclioDesign.spacing.md),
            )
        },
        expandedHeight = 64.dp,
        containerColor = Color.Transparent, // ui-native: transparent floating IM header
        actions = {
            DsMorphingContent(
                targetState = actionSlot,
                contentAlignment = Alignment.Center,
                modifier = Modifier.padding(end = AgclioDesign.spacing.md),
                label = "team_dot_header_action",
            ) { slot ->
                val actionSemantics = if (slot == activeActionSlot) Modifier
                    else Modifier.clearAndSetSemantics { hideFromAccessibility() }
                when (slot) {
                    HeaderActionSlot.STOP -> DsCircleIconButton(
                        icon = DsRoundedIcons.Stop,
                        contentDescription = stringResource(
                            if (state.mode == TeamDotMode.GROUP_CHAT) R.string.team_dot_group_pause_cd
                            else R.string.team_dot_stop_reply_cd,
                        ),
                        onClick = { if (slot == activeActionSlot) onStopReply() },
                        modifier = actionSemantics,
                        containerColor = controlBg,
                        separatedSurface = true,
                    )
                    HeaderActionSlot.CALL -> if (onStartVoiceCall != null) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Headset,
                            contentDescription = stringResource(R.string.team_dot_call_cd),
                            onClick = { if (slot == activeActionSlot) onStartVoiceCall() },
                            modifier = actionSemantics,
                            containerColor = controlBg,
                            separatedSurface = true,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    HeaderActionSlot.NONE -> Spacer(Modifier.size(40.dp))
                }
            }
        },
    )
}

@Composable
internal fun TeamDotHeaderIdentity(
    isGroup: Boolean,
    coordinatorAgent: AgentKind,
    groupAvatarEmoji: String,
    members: List<GroupMemberConfig>,
    groupLabel: String,
    direction: Int = 1,
    wrapCoordinatorInCircle: Boolean = false,
) {
    if (!isGroup) {
        if (wrapCoordinatorInCircle) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                AgentBrandLogo(
                    agent = coordinatorAgent,
                    size = 18.dp,
                )
            }
        } else {
            AgentBrandLogo(
                agent = coordinatorAgent,
                size = 18.dp,
            )
        }
    } else if (groupAvatarEmoji.isNotBlank()) {
        TeamDotAvatarBadge(
            avatarText = groupAvatarEmoji,
            agentKind = null,
            size = 22.dp,
        )
    } else if (members.isNotEmpty()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy((-6).dp),
        ) {
            members.take(3).forEach { member ->
                TeamDotAvatarBadge(
                    avatarText = member.avatarEmoji,
                    agentKind = member.agentKind,
                    size = 20.dp,
                )
            }
        }
    }
    DsRollingText(
        text = if (isGroup) groupLabel else "Dot",
        style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp),
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        direction = direction,
    )
}
