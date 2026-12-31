package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.DsPopupTriggerState
import com.agclio.theme.dsCollapseRebound
import com.agclio.ui.chat.HudPull
import com.agclio.ui.chat.topBarPullDownHud
import com.agclio.ui.components.agentLabelShimmer
import com.agclio.ui.components.shortModelName
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsRollingText
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsTopBarCapsuleSurface
import com.agclio.ui.designsystem.dsElevatedFloatingSurfaceColor
import com.agclio.ui.designsystem.dsHighContrastFill
import com.agclio.ui.designsystem.dsOnHighContrastFill
import com.agclio.ui.designsystem.dsReportButtonAnchor
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlin.math.abs

private val DOT_HEADER_PILL_MAX_WIDTH = 148.dp
private val DOT_HEADER_PILL_CONTACT_OFFSET = (-2).dp
private val DOT_HEADER_SIDE_TOP_PADDING = 4.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TeamDotTopHeader(
    state: TeamDotUiState,
    members: List<GroupMemberConfig>,
    onBackToChat: () -> Unit,
    onOpenHub: () -> Unit,
    onOpenMore: () -> Unit = onOpenHub,
    onStartVoiceCall: (() -> Unit)? = null,
    onSwitchMode: (TeamDotMode) -> Unit = {},
    onLongPressCapsule: () -> Unit = onOpenHub,
    isScrolled: Boolean = false,
    badgeCount: Int = 0,
    hudPull: HudPull? = null,
    roomSwitcherTrigger: DsPopupTriggerState,
    roomSwitcherExpanded: Boolean,
    roomSwitcherPopup: (@Composable () -> Unit)? = null,
    liveStatusOverride: String? = null,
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
    val avatarScrollScale by animateFloatAsState(
        targetValue = if (isScrolled && !reducedMotion) 0.86f else 1f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "dot_avatar_scroll_scale",
    )

    val groupHeaderLabel = state.groupName.ifBlank {
        stringResource(R.string.team_dot_group_default_name)
    }
    val soloHeaderLabel = state.dotNickname.trim().ifBlank {
        state.coordinatorDisplayName.trim()
            .takeIf { it.isNotBlank() && !it.equals("Dot", ignoreCase = true) }
            ?.let(::shortModelName)
            ?: state.coordinatorModelId.trim().takeIf { it.isNotBlank() }?.let(::shortModelName)
            ?: "Dot"
    }

    // Floating 3-point IM header: side buttons align with the upper avatar edge while the
    // center avatar perches cleanly in front of the single-line identity/status capsule.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 4.dp),
    ) {
        // Left: circular back button or compact unread/active badge pill.
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = AgclioDesign.spacing.md, top = DOT_HEADER_SIDE_TOP_PADDING),
        ) {
            if (badgeCount > 0) {
                DsTopBarCapsuleSurface(
                    color = controlBg,
                    backdropBase = controlBg,
                ) {
                    Row(
                        modifier = Modifier
                            .height(42.dp)
                            .clip(CircleShape)
                            .clickable(
                                role = Role.Button,
                                onClickLabel = stringResource(R.string.team_dot_back_cd),
                                onClick = onBackToChat,
                            )
                            .padding(start = 9.dp, end = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Back,
                            contentDescription = stringResource(R.string.team_dot_back_cd),
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(18.dp),
                        )
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minWidth = 20.dp, minHeight = 20.dp)
                                .clip(CircleShape)
                                .background(dsHighContrastFill())
                                .padding(horizontal = 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = dsOnHighContrastFill(),
                                maxLines = 1,
                            )
                        }
                    }
                }
            } else {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Back,
                    contentDescription = stringResource(R.string.team_dot_back_cd),
                    onClick = onBackToChat,
                    containerColor = controlBg,
                    separatedSurface = true,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        // Center: avatar standing on top of the single-line capsule with swipe/long-press/HUD gestures.
        Box(
            contentAlignment = Alignment.TopCenter,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .topBarPullDownHud(
                    enabled = hudPull != null,
                    pull = hudPull,
                ),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .dsReportButtonAnchor { bounds -> hudPull?.anchor = bounds }
                    .dsCollapseRebound(expanded = roomSwitcherExpanded, trigger = roomSwitcherTrigger)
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
                    val isGroup = targetMode != TeamDotMode.COORDINATOR
                    val liveStatusLabel = liveStatusOverride?.trim()?.takeIf { it.isNotEmpty() }
                        ?: resolveDotHeaderLiveStatus(state = state, isGroup = isGroup)
                    val isWorking = liveStatusLabel != null
                    val capsuleLabel = liveStatusLabel ?: if (isGroup) groupHeaderLabel else soloHeaderLabel

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .clip(RoundedCornerShape(AgclioDesign.radii.lg))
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
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        // Higher zIndex + bottom-center scale anchor keeps the full avatar
                        // perched cleanly on the capsule rim without being occluded.
                        Box(
                            modifier = Modifier
                                .zIndex(2f)
                                .graphicsLayer {
                                    transformOrigin = TransformOrigin(0.5f, 1f)
                                    scaleX = avatarScrollScale
                                    scaleY = avatarScrollScale
                                },
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            TeamDotFloatingHeaderAvatar(
                                isGroup = isGroup,
                                coordinatorAgent = state.coordinatorAgent,
                                dotAvatarEmoji = state.dotAvatarEmoji,
                                groupAvatarEmoji = state.groupAvatarEmoji,
                                members = members,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .offset(y = DOT_HEADER_PILL_CONTACT_OFFSET)
                                .zIndex(1f),
                        ) {
                            DsTopBarCapsuleSurface(
                                color = controlBg,
                                backdropBase = controlBg,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .height(28.dp)
                                        .widthIn(max = DOT_HEADER_PILL_MAX_WIDTH)
                                        .animateContentSize(
                                            animationSpec = AppMotion.Springs.snappy(reducedMotion),
                                        )
                                        .padding(start = 12.dp, end = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    DsRollingText(
                                        text = capsuleLabel,
                                        modifier = Modifier
                                            .weight(1f, fill = false)
                                            .agentLabelShimmer(
                                                active = isWorking,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            ),
                                        style = MaterialTheme.typography.labelLarge.copy(
                                            fontSize = 13.sp,
                                            letterSpacing = (-0.1).sp,
                                        ),
                                        fontWeight = if (isWorking) FontWeight.Medium else FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        direction = lastSwipeDir,
                                    )
                                    Icon(
                                        imageVector = DsRoundedIcons.Right,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                roomSwitcherPopup?.invoke()
            }
        }

        // Right: single circular action (voice call in Solo when available, settings otherwise).
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(end = AgclioDesign.spacing.md, top = DOT_HEADER_SIDE_TOP_PADDING),
        ) {
            if (onStartVoiceCall != null) {
                DsCircleIconButton(
                    icon = DsRoundedIcons.AudioWave,
                    contentDescription = stringResource(R.string.team_dot_call_cd),
                    onClick = onStartVoiceCall,
                    containerColor = controlBg,
                    separatedSurface = true,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
            } else {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Settings,
                    contentDescription = stringResource(R.string.team_dot_profile_settings_cd),
                    onClick = onOpenMore,
                    containerColor = controlBg,
                    separatedSurface = true,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun resolveDotHeaderLiveStatus(
    state: TeamDotUiState,
    isGroup: Boolean,
): String? = when {
    state.waitingApprovalNodes.isNotEmpty() -> stringResource(R.string.team_dot_header_status_approval)
    isGroup && state.isSummarizingGroup -> stringResource(R.string.team_dot_header_status_summarizing)
    isGroup && state.groupRunning -> stringResource(R.string.team_dot_hud_status_discussing)
    isGroup && state.groupReadingMemberIds.isNotEmpty() -> stringResource(R.string.team_dot_header_status_reading)
    !isGroup && state.coordinatorTyping -> stringResource(R.string.team_dot_hud_status_replying)
    !isGroup && (state.coordinatorRunning || state.isSending) -> stringResource(R.string.team_dot_header_status_thinking)
    state.activeNodes.isNotEmpty() -> stringResource(R.string.team_dot_header_status_executing)
    else -> null
}

@Composable
private fun TeamDotFloatingHeaderAvatar(
    isGroup: Boolean,
    coordinatorAgent: AgentKind,
    dotAvatarEmoji: String,
    groupAvatarEmoji: String,
    members: List<GroupMemberConfig>,
) {
    when {
        !isGroup -> TeamDotAvatarBadge(
            avatarText = dotAvatarEmoji,
            agentKind = coordinatorAgent,
            size = 48.dp,
        )
        groupAvatarEmoji.isNotBlank() -> TeamDotAvatarBadge(
            avatarText = groupAvatarEmoji,
            agentKind = null,
            size = 48.dp,
        )
        members.isNotEmpty() -> Row(
            modifier = Modifier.height(48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy((-10).dp),
        ) {
            members.take(3).forEachIndexed { idx, member ->
                val yOffset = when (idx) {
                    1 -> 4.dp
                    2 -> (-3).dp
                    else -> 0.dp
                }
                TeamDotAvatarBadge(
                    avatarText = member.avatarEmoji,
                    agentKind = member.agentKind,
                    size = 34.dp,
                    modifier = Modifier
                        .offset(y = yOffset)
                        .zIndex(if (idx == 1) 2f else 1f),
                )
            }
        }
        else -> TeamDotAvatarBadge(
            avatarText = "",
            agentKind = coordinatorAgent,
            size = 48.dp,
        )
    }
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
        TeamDotAvatarBadge(
            avatarText = "",
            agentKind = coordinatorAgent,
            size = if (wrapCoordinatorInCircle) 22.dp else 20.dp,
        )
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
