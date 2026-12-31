package com.agclio.ui.team

import com.agclio.ui.designsystem.dsSurfaceInnerRim
import com.agclio.ui.designsystem.dsSoftPopoverShadow
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.Ios27Motion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.theme.rememberPopupMotionStyle
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.chat.gestureScreenBounds
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsFloatingAction
import com.agclio.ui.designsystem.DsFloatingActionPopup
import com.agclio.ui.designsystem.DsFloatingPopover
import com.agclio.ui.designsystem.dsFluidPopupTrigger
import com.agclio.ui.designsystem.rememberDsFluidPopupTrigger
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsMaterialPreset
import com.agclio.ui.designsystem.DsModalDialog
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSolidFloatingSurface
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsElevatedFloatingSurfaceColor
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal data class TeamDotMessageMenuTarget(
    val messageId: String,
    val senderName: String,
    val text: String,
    val isUser: Boolean,
    val groupMemberId: String? = null,
    val senderAgent: AgentKind? = null,
    val anchor: Offset? = null,
    val timestampMs: Long = 0L,
    val outputFile: TeamDotOutputFile? = null,
    val reactionEligible: Boolean = false,
)

internal fun buildReplySnippet(raw: String, maxChars: Int = 80): String {
    val normalized = raw.trim().replace(Regex("\\s+"), " ")
    return if (normalized.length <= maxChars) normalized else normalized.take(maxChars - 1) + "…"
}

@Composable
internal fun TeamDotMentionCard(
    draft: String,
    query: String,
    members: List<GroupMemberConfig>,
    onSelectHandle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val filtered = remember(members, query) { filterMentionMembers(members, query) }
    val showAllRow = remember(query, members.size) {
        if (members.size < 2) false
        else {
            val q = query.trim().lowercase()
            q.isEmpty() || "all".contains(q) || "所有人".contains(q) || "全体".contains(q)
        }
    }
    val totalCount = filtered.size + if (showAllRow) 1 else 0
    if (totalCount == 0) return

    DsSolidFloatingSurface(
        modifier = modifier.fillMaxWidth(),
        shape = DsSquircleShape(AgclioDesign.radii.popover),
        frosted = false,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.team_dot_mention_header),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.team_dot_mention_count, totalCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                    maxLines = 1,
                )
            }
            DsHairlineDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp),
            ) {
                if (showAllRow) {
                    val allHandle = stringResource(R.string.team_dot_mention_all_handle)
                    TeamDotMentionRow(
                        title = stringResource(R.string.team_dot_mention_all),
                        subtitle = stringResource(R.string.team_dot_mention_all_subtitle, members.size),
                        selected = isMentionedInDraft(draft, allHandle) || isMentionedInDraft(draft, "all"),
                        leading = {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Model,
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        },
                        onClick = { onSelectHandle(allHandle) },
                    )
                }
                filtered.forEach { member ->
                    val roleTag = member.roleTitle.trim()
                    val sub = if (roleTag.isNotEmpty()) "@${member.mentionHandle} · $roleTag" else "@${member.mentionHandle}"
                    TeamDotMentionRow(
                        title = member.displayName,
                        subtitle = sub,
                        selected = isMentionedInDraft(draft, member.mentionHandle),
                        leading = {
                            TeamDotAvatarBadge(
                                avatarText = member.avatarEmoji,
                                agentKind = member.agentKind,
                                size = 32.dp,
                            )
                        },
                        onClick = { onSelectHandle(member.mentionHandle) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TeamDotMentionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    leading: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading()
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            ) {
                Text(
                    text = stringResource(R.string.team_dot_mentioned_badge),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
    }
}

@Composable
internal fun TeamDotReplyPreviewBar(
    replyTo: TeamDotReplyRef,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    com.agclio.ui.components.ChatReplyPreviewBar(replyTo.snippet.ifBlank { replyTo.senderName }, onClear, modifier)
}

@Composable
internal fun TeamDotSenderLine(
    item: TeamDotThreadItem.DotBubble,
    member: GroupMemberConfig?,
    onNudgeMember: ((String) -> Unit)?,
    onMentionMember: ((TeamDotThreadItem.DotBubble) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val name = item.senderName?.takeIf { it.isNotBlank() } ?: return
    val memberId = item.groupMemberId
    val haptic = LocalHapticFeedback.current
    val currentMention by androidx.compose.runtime.rememberUpdatedState(onMentionMember)
    val currentNudge by androidx.compose.runtime.rememberUpdatedState(onNudgeMember)
    val eligible = resolveDotBubbleMention(item, member) != null
    val nudge = if (memberId != null && eligible && (onNudgeMember != null || onMentionMember != null)) {
        val label = stringResource(R.string.team_dot_action_nudge_member, name)
        val mentionLabel = "@$name"
        val performNudge = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            currentNudge?.invoke(memberId)
        }
        val performMention = { currentMention?.invoke(item) }
        Modifier
            .semantics(mergeDescendants = true) {
                customActions = buildList {
                    if (onMentionMember != null) add(CustomAccessibilityAction(mentionLabel) { performMention(); true })
                    if (onNudgeMember != null) add(CustomAccessibilityAction(label) { performNudge(); true })
                }
            }
            .pointerInput(memberId, item.id, member?.membershipId) {
                detectTapGestures(
                    onTap = { performMention() },
                    onDoubleTap = { performNudge() },
                )
            }
    } else Modifier
    Row(
        modifier = modifier.widthIn(max = 310.dp).then(nudge),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        val symbol = member?.avatarEmoji.orEmpty()
        if (symbol.isNotBlank()) {
            TeamDotAvatarBadge(symbol, item.senderAgent, size = 14.dp)
        } else {
            item.senderAgent?.let { AgentBrandLogo(it, size = 14.dp) }
        }
        val role = member?.roleTitle.orEmpty()
        Text(
            text = if (role.isBlank()) name else "$name · $role",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun TeamDotMessageContextOverlay(
    target: TeamDotMessageMenuTarget?,
    onReply: (TeamDotMessageMenuTarget) -> Unit,
    onCopy: (TeamDotMessageMenuTarget) -> Unit,
    onSelectText: (TeamDotMessageMenuTarget) -> Unit,
    onDismiss: () -> Unit,
    isPinned: Boolean = false,
    onTogglePin: ((TeamDotMessageMenuTarget) -> Unit)? = null,
    onSelectReaction: ((TeamDotMessageMenuTarget, String, Offset, Float) -> Unit)? = null,
) {
    val expanded = target != null
    var activeTarget by remember { mutableStateOf<TeamDotMessageMenuTarget?>(null) }
    var activeIsPinned by remember { mutableStateOf(isPinned) }
    var mounted by remember { mutableStateOf(false) }
    var afterClose by remember { mutableStateOf<(() -> Unit)?>(null) }
    var reactionGridExpanded by remember { mutableStateOf(false) }
    fun close(action: () -> Unit) {
        if (expanded && afterClose == null) {
            afterClose = action
            onDismiss()
        }
    }
    val reduced = AgclioDesign.reducedMotion
    val motionStyle = rememberPopupMotionStyle()
    val progressX = remember { Animatable(0f) }
    val progressY = remember { Animatable(0f) }
    val scrimAlpha = remember { Animatable(0f) }

    LaunchedEffect(target, isPinned) {
        if (target != null) {
            activeTarget = target
            activeIsPinned = isPinned
            reactionGridExpanded = false
            if (!mounted) {
                progressX.snapTo(if (reduced) 1f else 0f)
                progressY.snapTo(if (reduced) 1f else 0f)
                scrimAlpha.snapTo(if (reduced) 1f else 0f)
                mounted = true
            }
        }
    }

    LaunchedEffect(expanded, mounted, reduced, motionStyle) {
        if (!mounted) return@LaunchedEffect
        if (expanded) {
            if (reduced) {
                progressX.snapTo(1f)
                progressY.snapTo(1f)
                scrimAlpha.snapTo(1f)
            } else {
                coroutineScope {
                    launch { progressX.animateTo(1f, Ios27Motion.popupDropletOpenXSpring(reducedMotion = false)) }
                    launch { progressY.animateTo(1f, Ios27Motion.popupDropletOpenYSpring(reducedMotion = false)) }
                    launch { scrimAlpha.animateTo(1f, AppMotion.Transitions.popoverAlpha(true, motionStyle)) }
                }
            }
        } else {
            if (reduced) {
                progressX.snapTo(0f)
                progressY.snapTo(0f)
                scrimAlpha.snapTo(0f)
            } else {
                coroutineScope {
                    launch { progressX.animateTo(0f, Ios27Motion.popupDropletCloseXSpring(reducedMotion = false)) }
                    launch { progressY.animateTo(0f, Ios27Motion.popupDropletCloseYSpring(reducedMotion = false)) }
                    launch { scrimAlpha.animateTo(0f, AppMotion.Transitions.popoverAlpha(false, motionStyle)) }
                }
            }
            mounted = false
            activeTarget = null
            reactionGridExpanded = false
            val action = afterClose
            afterClose = null
            action?.invoke()
        }
    }

    val shown = activeTarget ?: return
    val anchor = shown.anchor ?: return
    if (!mounted) return

    val dark = isAppInDarkTheme()
    val maxScrimAlpha = if (dark) 0.56f else 0.34f
    val scrimColor = Color.Black.copy(alpha = maxScrimAlpha * scrimAlpha.value.coerceIn(0f, 1f))
    val cardColor = dsElevatedFloatingSurfaceColor()
    val bubbleAlign = if (shown.isUser) Alignment.End else Alignment.Start
    val pivotX = if (shown.isUser) 0.85f else 0.15f
    val px = progressX.value.coerceAtLeast(0f)
    val py = progressY.value.coerceAtLeast(0f)
    val popoverElevation = DsMaterialPreset.popoverShadowElevation.resolve(dark)
    val shadowScale = minOf(progressX.value, progressY.value).coerceIn(0f, 1f)
    val cardAlpha = (maxOf(progressX.value, progressY.value) * 1.4f).coerceIn(0f, 1f)

    DsModalDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
        useModalWindowMotion = false,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(scrimColor)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = expanded,
                    onClick = onDismiss,
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = bubbleAlign,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (onSelectReaction != null && shown.reactionEligible) {
                    TeamDotAnchoredContextPart(
                        anchor, px, py, cardAlpha, reduced,
                        TransformOrigin(pivotX, 1f),
                        closedScaleX = 0.72f,
                        closedScaleY = 0.68f,
                    ) {
                        TeamDotReactionPickerBar(
                            isUser = shown.isUser,
                            expanded = reactionGridExpanded,
                            onExpandedChange = { reactionGridExpanded = it },
                            onSelectEmoji = { emoji, startWindowOffset, chargeLevel ->
                                if (expanded && afterClose == null) {
                                    onSelectReaction(shown, emoji, startWindowOffset, chargeLevel)
                                    onDismiss()
                                }
                            },
                        )
                    }
                }
                if (!shown.isUser && shown.groupMemberId != null && shown.senderName.isNotBlank()) {
                    TeamDotAnchoredContextPart(anchor, px, py, cardAlpha, reduced, TransformOrigin(pivotX, 0.5f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            shown.senderAgent?.let { agent ->
                                AgentBrandLogo(agent = agent, size = 14.dp)
                            }
                            Text(
                                text = shown.senderName,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                // Lifted crisp message preview bubble (shared elevation + continuous spring scale)
                val previewShape = RoundedCornerShape(22.dp)
                TeamDotAnchoredContextPart(anchor, px, py, cardAlpha, reduced,
                    TransformOrigin(pivotX, 0.5f), closedScaleX = 0.94f, closedScaleY = 0.94f) {
                    Surface(
                        modifier = Modifier
                            .widthIn(min = 120.dp, max = 316.dp)
                            .dsSoftPopoverShadow(
                                elevation = popoverElevation,
                                cornerRadius = 22.dp,
                                isDark = dark,
                                alphaScale = shadowScale,
                            )
                            .dsSurfaceInnerRim(shape = previewShape, tier = DsSurfaceRimTier.FLOATING)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                            ),
                        shape = previewShape,
                        color = cardColor,
                        border = null,
                        shadowElevation = 0.dp,
                    ) {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp, vertical = 13.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = shown.text,
                                style = teamDotMessageTextStyle(),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                // Floating rounded action menu card (shared DsFloatingPopover + dual-axis droplet spring)
                AnimatedVisibility(
                    visible = !reactionGridExpanded,
                    enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reduced)) +
                        expandVertically(AppMotion.Springs.snappy(reduced)),
                    exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reduced)) +
                        shrinkVertically(AppMotion.Springs.snappy(reduced)),
                ) {
                TeamDotAnchoredContextPart(anchor, px, py, cardAlpha, reduced,
                    TransformOrigin(pivotX, 0f), closedScaleX = 0.86f, closedScaleY = 0.84f) {
                    DsFloatingPopover(
                        modifier = Modifier.width(216.dp),
                        contentPadding = PaddingValues(vertical = 6.dp),
                        cornerRadius = 22.dp,
                        shadowElevation = popoverElevation * shadowScale,
                        opaque = true,
                        elasticPress = expanded,
                    ) {
                        TeamDotContextMenuRow(
                            icon = DsRoundedIcons.Reply,
                            label = stringResource(R.string.team_dot_action_reply),
                            onClick = { close { onReply(shown) } },
                        )
                        TeamDotContextMenuRow(
                            icon = DsRoundedIcons.Copy,
                            label = stringResource(R.string.team_dot_action_copy),
                            onClick = { close { onCopy(shown) } },
                        )
                        TeamDotContextMenuRow(
                            icon = DsRoundedIcons.SelectAll,
                            label = stringResource(R.string.team_dot_action_select_text),
                            onClick = { close { onSelectText(shown) } },
                        )
                        if (onTogglePin != null) {
                            TeamDotContextMenuRow(
                                icon = DsRoundedIcons.Pin,
                                label = stringResource(
                                    if (activeIsPinned) R.string.team_dot_action_unpin else R.string.team_dot_action_pin,
                                ),
                                onClick = { close { onTogglePin(shown) } },
                            )
                        }
                    }
                }
                }
            }
        }
    }
}

/** Travel in screen space so the Activity's bubble and the modal Dialog agree
 * even with different insets, IME or windows. The measured wrapper is not
 * transformed, so the draw-layer motion cannot feed back into its own anchor. */
@Composable
private fun TeamDotAnchoredContextPart(
    anchor: Offset,
    progressX: Float,
    progressY: Float,
    opacity: Float,
    reduced: Boolean,
    pivot: TransformOrigin,
    closedScaleX: Float = 1f,
    closedScaleY: Float = 1f,
    content: @Composable () -> Unit,
) {
    var bounds by remember { mutableStateOf<Rect?>(null) }
    Box(Modifier.onGloballyPositioned { bounds = it.gestureScreenBounds() }) {
        Box(Modifier.graphicsLayer {
            transformOrigin = pivot
            val rect = bounds
            val sx = closedScaleX + (1f - closedScaleX) * progressX
            val sy = closedScaleY + (1f - closedScaleY) * progressY
            if (!reduced && rect != null) {
                scaleX = sx
                scaleY = sy
                val translation = teamDotContextAnchorTranslation(anchor, rect, pivot, progressX, progressY, sx, sy)
                translationX = translation.x
                translationY = translation.y
            }
            alpha = if (reduced || rect != null) opacity else 0f
        }) { content() }
    }
}

@Composable
private fun TeamDotContextMenuRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    DsActionItem(
        text = { Text(label) },
        leadingIcon = { Icon(icon, contentDescription = null) },
        onClick = onClick,
    )
}


@Composable
internal fun TeamDotOutputFileMenu(
    file: TeamDotOutputFile,
    onOpen: (TeamDotOutputFile) -> Unit,
    onSave: (TeamDotOutputFile) -> Unit,
    onShare: (TeamDotOutputFile) -> Unit,
    onReply: ((TeamDotOutputFile) -> Unit)? = null,
    content: @Composable (onLongPress: () -> Unit) -> Unit,
) {
    var expanded by remember(file) { mutableStateOf(false) }
    var afterClose by remember(file) { mutableStateOf<(() -> Unit)?>(null) }
    val haptic = LocalHapticFeedback.current
    val trigger = rememberDsFluidPopupTrigger()
    val openLabel = stringResource(R.string.team_dot_file_open_label)
    val saveLabel = stringResource(R.string.team_dot_file_save_cd)
    val shareLabel = stringResource(R.string.team_dot_file_share_cd)
    val replyLabel = stringResource(R.string.team_dot_action_reply)

    Box(Modifier.dsFluidPopupTrigger(trigger)) {
        content {
            if (!expanded && !trigger.retainsPopup) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                expanded = true
            }
        }
        DsFloatingActionPopup(
            expanded = expanded,
            actions = buildList {
                add(
                    DsFloatingAction(
                        label = openLabel,
                        icon = DsRoundedIcons.File,
                        onClick = { afterClose = { onOpen(file) } },
                    ),
                )
                if (onReply != null) {
                    add(
                        DsFloatingAction(
                            label = replyLabel,
                            icon = DsRoundedIcons.Reply,
                            onClick = { afterClose = { onReply(file) } },
                        ),
                    )
                }
                add(
                    DsFloatingAction(
                        label = saveLabel,
                        icon = DsRoundedIcons.Download,
                        onClick = { afterClose = { onSave(file) } },
                    ),
                )
                add(
                    DsFloatingAction(
                        label = shareLabel,
                        icon = DsRoundedIcons.Share,
                        onClick = { afterClose = { onShare(file) } },
                    ),
                )
            },
            onDismissRequest = { expanded = false },
            alignment = Alignment.Start,
            maxPillActions = 0,
            fluidTrigger = trigger,
            onClosed = {
                val action = afterClose
                afterClose = null
                action?.invoke()
            },
        )
    }
}
