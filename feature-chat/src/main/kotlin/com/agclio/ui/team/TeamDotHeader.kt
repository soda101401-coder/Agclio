package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.ui.chat.HudPull
import com.agclio.ui.chat.topBarPullDownHud
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.designsystem.dsReportButtonAnchor
import androidx.compose.foundation.layout.height
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsTopBarCapsuleSurface
import com.agclio.ui.designsystem.DsRollingText
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsWorkspaceTopBar
import com.agclio.ui.designsystem.dsElevatedFloatingSurfaceColor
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TeamDotTopHeader(
    state: TeamDotUiState,
    members: List<GroupMemberConfig>,
    onBackToChat: () -> Unit,
    onOpenHub: () -> Unit,
    onOpenMore: () -> Unit = onOpenHub,
    onSwitchMode: (TeamDotMode) -> Unit = {},
    onLongPressCapsule: () -> Unit = onOpenHub,
    hudPull: HudPull? = null,
    roomSwitcherPopup: (@Composable () -> Unit)? = null,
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
    val groupHeaderLabel = state.groupName.ifBlank {
        stringResource(R.string.team_dot_group_default_name)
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
                        DsTopBarCapsuleSurface(
                            color = controlBg,
                            backdropBase = controlBg,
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
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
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
                                    Icon(
                                        imageVector = DsRoundedIcons.Down,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        }
                        }
                        roomSwitcherPopup?.invoke()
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
        expandedHeight = 60.dp,
        containerColor = Color.Transparent, // ui-native: transparent floating IM header
        actions = {
            DsCircleIconButton(
                icon = DsRoundedIcons.MoreHorizontal,
                contentDescription = stringResource(R.string.team_dot_profile_settings_cd),
                onClick = onOpenMore,
                containerColor = controlBg,
                separatedSurface = true,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(end = AgclioDesign.spacing.md),
            )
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
        style = MaterialTheme.typography.titleSmall.copy(
            fontSize = 14.5.sp,
            letterSpacing = (-0.15).sp,
        ),
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        direction = direction,
    )
}
