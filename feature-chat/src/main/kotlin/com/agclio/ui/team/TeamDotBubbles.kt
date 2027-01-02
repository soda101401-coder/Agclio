package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.components.LocalMarkdownInlinePillsEnabled
import com.agclio.ui.components.MarkdownContent
import com.agclio.ui.chat.gestureScreenBounds
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsBorder
import androidx.compose.foundation.layout.height
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsTypingDotsIndicator
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsLabeledDivider
import com.agclio.ui.designsystem.DsSheetCardGroup
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsAgentStatusEnter
import com.agclio.ui.designsystem.dsMessageSendEnter
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val MARKDOWN_SIGNAL_REGEX = Regex("""(?m)(^#{1,6}\s|^[-*+]\s|^\d+\.\s|```|`|(\*\*|__)[^\s])""")

/** A positive signal has no end-of-input condition: retain just its proven prefix, not the whole message. */
internal class MarkdownSignalCache {
    private var matchedPrefix: String? = null

    fun check(text: String): Boolean {
        val prefix = matchedPrefix
        if (prefix != null && text.startsWith(prefix)) return true
        val match = if (text.length >= 4) MARKDOWN_SIGNAL_REGEX.find(text) else null
        matchedPrefix = match?.let { text.substring(0, maxOf(4, it.range.last + 1)) }
        return match != null
    }
}

internal data class DotBubblePalette(
    val cornerRadiusDp: Int,
    val userBackground: Color,
    val userContent: Color,
    val userMetaContent: Color,
    val userBorder: Color?,
    val leftBackgroundOverride: Color?,
)

internal fun resolveDotBubblePalette(style: DotBubbleStyle, isDark: Boolean): DotBubblePalette = when (style) {
    DotBubbleStyle.APPLE_BLUE -> DotBubblePalette(
        cornerRadiusDp = 18,
        userBackground = if (isDark) Color(0xFF0A84FF) else Color(0xFF007AFF),
        userContent = Color.White,
        userMetaContent = Color.White.copy(alpha = 0.82f),
        userBorder = null,
        leftBackgroundOverride = null,
    )
    DotBubbleStyle.QQ_BLUE -> DotBubblePalette(
        cornerRadiusDp = 12,
        userBackground = if (isDark) Color(0xFF0077CC) else Color(0xFF0099FF),
        userContent = Color.White,
        userMetaContent = Color.White.copy(alpha = 0.84f),
        userBorder = null,
        leftBackgroundOverride = null,
    )
    DotBubbleStyle.WECHAT_GREEN -> DotBubblePalette(
        cornerRadiusDp = 6,
        userBackground = if (isDark) Color(0xFF3EB575) else Color(0xFF95EC69),
        userContent = if (isDark) Color(0xFF0E1912) else Color(0xFF111111),
        userMetaContent = if (isDark) Color(0xCC0E1912) else Color(0xB3111111),
        userBorder = null,
        leftBackgroundOverride = null,
    )
    DotBubbleStyle.MINIMAL_WHITE -> DotBubblePalette(
        cornerRadiusDp = 12,
        userBackground = if (isDark) Color(0xFF2F333C) else Color(0xFFFFFFFF),
        userContent = if (isDark) Color(0xFFF3F4F6) else Color(0xFF111111),
        userMetaContent = if (isDark) Color(0xB8F3F4F6) else Color(0x99111111),
        userBorder = if (isDark) Color(0x1FFFFFFF) else Color(0x1F0F172A),
        leftBackgroundOverride = if (isDark) Color(0xFF1E2025) else Color(0xFFE7E9EE),
    )
    DotBubbleStyle.COOL_GRAY -> DotBubblePalette(
        cornerRadiusDp = 12,
        userBackground = if (isDark) Color(0xFF2B303A) else Color(0xFFE3E7EF),
        userContent = if (isDark) Color(0xFFF3F4F6) else Color(0xFF111111),
        userMetaContent = if (isDark) Color(0xB8F3F4F6) else Color(0x99111111),
        userBorder = if (isDark) Color(0x1AFFFFFF) else null,
        leftBackgroundOverride = null,
    )
}

/**
 * Symmetric continuous squircle corners on all four sides (Apple standard),
 * preventing squared-off outer edges on adjacent bubbles in a cluster.
 */
internal fun clusteredBubbleShape(
    baseRadiusDp: Int,
    @Suppress("UNUSED_PARAMETER") isUser: Boolean,
    @Suppress("UNUSED_PARAMETER") isFirstInCluster: Boolean,
    @Suppress("UNUSED_PARAMETER") isLastInCluster: Boolean,
) = DsSquircleShape(baseRadiusDp.dp)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TeamDotUserBubble(
    item: TeamDotThreadItem.UserBubble,
    bubbleStyle: DotBubbleStyle = DotBubbleStyle.APPLE_BLUE,
    isFirstInCluster: Boolean = true,
    isLastInCluster: Boolean = true,
    animateEnter: Boolean,
    onEnterFinished: () -> Unit,
    onLongPress: (String, Rect, Boolean) -> Unit,
    onOpenAttachment: (TeamDotAttachment) -> Unit,
    inGroup: Boolean = false,
    reactionCoordinator: TeamDotReactionFlightCoordinator? = null,
    onToggleReaction: ((String) -> Unit)? = null,
    hideBubbleBody: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val haptic = LocalHapticFeedback.current
    var bubbleCoordinates by remember(item.id) { mutableStateOf<LayoutCoordinates?>(null) }
    val palette = resolveDotBubblePalette(bubbleStyle, isDark)
    val shape = clusteredBubbleShape(palette.cornerRadiusDp, isUser = true, isFirstInCluster, isLastInCluster)
    val borderMod = palette.userBorder?.let { borderColor ->
        Modifier.dsBorder(0.5.dp, borderColor, shape)
    } ?: Modifier
    Column(
        modifier = modifier
            .fillMaxWidth()
            .dsMessageSendEnter(
                animate = animateEnter,
                onFinished = onEnterFinished,
            ),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        item.replyTo?.let { reply ->
            TeamDotStackedQuoteBlock(
                replyTo = reply,
                isUserSide = true,
            )
        }
        if (item.attachments.isNotEmpty()) {
            TeamDotUserAttachmentStrip(
                attachments = item.attachments,
                onOpenAttachment = onOpenAttachment,
            )
        }
        if (item.text.isNotBlank() || item.fromVoice) {
            TeamDotReactionBadgeHost(
                messageId = item.id,
                isUser = true,
                reactions = item.reactions,
                inGroup = inGroup,
                coordinator = reactionCoordinator,
                onTapCornerRemoveSingle = onToggleReaction,
                onTapOpenReactions = {
                    if (item.text.isNotBlank()) {
                        bubbleCoordinates?.gestureScreenBounds()?.let { bounds ->
                            onLongPress(item.text, bounds, !item.fromVoice)
                        }
                    }
                },
            ) {
            Box(
                modifier = Modifier
                    .widthIn(max = 296.dp)
                    .graphicsLayer { alpha = if (hideBubbleBody && !item.fromVoice) 0f else 1f }
                    .onGloballyPositioned { bubbleCoordinates = it }
                    .clip(shape)
                    .background(palette.userBackground)
                    .then(borderMod)
                    .combinedClickable(
                        interactionSource = remember(item.id) { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                        onLongClick = {
                            if (item.text.isNotBlank()) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                bubbleCoordinates?.gestureScreenBounds()?.let { bounds ->
                                    onLongPress(item.text, bounds, !item.fromVoice)
                                }
                            }
                        },
                    )
                    .padding(horizontal = 13.dp, vertical = 9.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (item.fromVoice) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Headset,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = palette.userMetaContent,
                            )
                            Text(
                                text = stringResource(R.string.team_dot_voice_tag),
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.userMetaContent,
                            )
                        }
                    }
                    Text(
                        text = item.text,
                        style = teamDotMessageTextStyle(),
                        color = palette.userContent,
                    )
                }
            }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TeamDotLeftBubble(
    item: TeamDotThreadItem.DotBubble,
    bubbleStyle: DotBubbleStyle = DotBubbleStyle.APPLE_BLUE,
    memberConfig: GroupMemberConfig?,
    showSenderHeader: Boolean,
    isFirstInCluster: Boolean = true,
    isLastInCluster: Boolean = true,
    animateEnter: Boolean,
    onEnterFinished: () -> Unit,
    onNudgeMember: ((String) -> Unit)?,
    onMentionMember: ((TeamDotThreadItem.DotBubble) -> Unit)? = null,
    onLongPress: (String, Rect, Boolean) -> Unit,
    runtimeHomePath: String?,
    onOpenOutputFile: (TeamDotOutputFile) -> Unit,
    onSaveOutputFile: (TeamDotOutputFile) -> Unit,
    onShareOutputFile: (TeamDotOutputFile) -> Unit,
    onReplyOutputFile: ((TeamDotOutputFile) -> Unit)? = null,
    activeToolIcon: ImageVector? = null,
    activeToolNotoCodepoint: String? = null,
    inGroup: Boolean = false,
    reactionCoordinator: TeamDotReactionFlightCoordinator? = null,
    onToggleReaction: ((String) -> Unit)? = null,
    hideBubbleBody: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    val haptic = LocalHapticFeedback.current
    var bubbleCoordinates by remember(item.id) { mutableStateOf<LayoutCoordinates?>(null) }
    val palette = resolveDotBubblePalette(bubbleStyle, isDark)
    val shape = clusteredBubbleShape(palette.cornerRadiusDp, isUser = false, isFirstInCluster, isLastInCluster)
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
    val markdownCache = remember(item.stableKey) { MarkdownSignalCache() }
    val renderMarkdown = !isFailed && !isPlaceholder && remember(displayText, markdownCache) { markdownCache.check(displayText) }
    val bodyTextStyle = teamDotMessageTextStyle()
    val canLiftBody = !isLiveStreaming && !isFailed && !isPlaceholder && !item.isCallSummary && !renderMarkdown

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
        if (showSenderHeader) {
            TeamDotSenderLine(
                item = item,
                member = memberConfig,
                onNudgeMember = onNudgeMember,
                onMentionMember = onMentionMember,
                modifier = Modifier.padding(start = AgclioDesign.spacing.sm, bottom = AgclioDesign.spacing.xxs),
            )
        }
        item.replyTo?.let { reply ->
            TeamDotStackedQuoteBlock(
                replyTo = reply,
                isUserSide = false,
                modifier = Modifier.padding(bottom = 2.dp),
            )
        }
        TeamDotReactionBadgeHost(
            messageId = item.id,
            isUser = false,
            reactions = item.reactions,
            inGroup = inGroup,
            coordinator = reactionCoordinator,
            onTapCornerRemoveSingle = onToggleReaction,
            onTapOpenReactions = {
                if (!isTypingOnly && displayText.isNotBlank()) {
                    bubbleCoordinates?.gestureScreenBounds()?.let { bounds ->
                        onLongPress(displayText, bounds, canLiftBody)
                    }
                }
            },
        ) {
        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = 72.dp, minHeight = 41.dp)
                .widthIn(max = 296.dp)
                .graphicsLayer { alpha = if (hideBubbleBody && canLiftBody) 0f else 1f }
                .onGloballyPositioned { bubbleCoordinates = it }
                .clip(shape)
                .background(palette.leftBackgroundOverride ?: dsGroupedCardColor())
                .combinedClickable(
                    interactionSource = remember(item.stableKey) { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                    onLongClick = {
                        if (!isTypingOnly && displayText.isNotBlank()) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            bubbleCoordinates?.gestureScreenBounds()?.let { bounds ->
                                onLongPress(displayText, bounds, canLiftBody)
                            }
                        }
                    },
                )
                .then(
                    if (isLiveStreaming) Modifier
                    else Modifier.animateContentSize(animationSpec = AppMotion.Springs.gentle(reducedMotion))
                )
                .padding(horizontal = 13.dp, vertical = 9.dp),
            contentAlignment = if (isTypingOnly) {
                Alignment.Center
            } else {
                Alignment.CenterStart
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
                        val isPureIdleThinking = activeToolNotoCodepoint == null && activeToolIcon == null
                        var idleEmojiTapCount by remember(item.stableKey) { mutableStateOf(0) }
                        val resolvedTypingCodepoint = activeToolNotoCodepoint ?: if (isPureIdleThinking) {
                            remember(item.stableKey, idleEmojiTapCount) {
                                resolveDotIdleThinkingNotoCodepoint(item.stableKey, idleEmojiTapCount)
                            }
                        } else null
                        val typingRowModifier = if (isPureIdleThinking) {
                            Modifier
                                .defaultMinSize(minWidth = 40.dp)
                                .clickable(
                                    interactionSource = remember(item.stableKey) { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    idleEmojiTapCount += 1
                                }
                        } else {
                            Modifier.defaultMinSize(minWidth = 40.dp)
                        }
                        Row(
                            modifier = typingRowModifier,
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (resolvedTypingCodepoint != null) {
                                DsMorphingContent(
                                    targetState = resolvedTypingCodepoint,
                                    contentAlignment = Alignment.Center,
                                    label = "team_dot_typing_noto_icon",
                                ) { cp ->
                                    val emojiAnimMode = LocalDotEmojiAnimationMode.current
                                    TeamDotNotoAvatarImage(
                                        codepoint = cp,
                                        animated = !AgclioDesign.reducedMotion && emojiAnimMode != DotEmojiAnimationMode.OFF,
                                        size = 20.dp,
                                    )
                                }
                            } else if (activeToolIcon != null) {
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(RoundedCornerShape(AgclioDesign.radii.xs))
                                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = activeToolIcon,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                            }
                            DsTypingDotsIndicator(
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    } else if (renderMarkdown) {
                        CompositionLocalProvider(LocalMarkdownInlinePillsEnabled provides false) {
                            MarkdownContent(content = displayText)
                        }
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
        val canScanOutputs = !isLiveStreaming && !isFailed && !isTypingOnly && !item.isCallSummary && displayText.isNotBlank()
        var outputFiles by remember(item.stableKey, displayText, canScanOutputs) {
            mutableStateOf<List<TeamDotOutputFile>>(emptyList())
        }
        LaunchedEffect(item.stableKey, displayText, canScanOutputs, runtimeHomePath) {
            outputFiles = if (canScanOutputs) {
                resolveDotOutputFiles(displayText, runtimeHomePath)
            } else {
                emptyList()
            }
        }
        if (outputFiles.isNotEmpty()) {
            Spacer(modifier = Modifier.height(6.dp))
            TeamDotOutputFileStrip(
                files = outputFiles,
                onOpen = onOpenOutputFile,
                onSave = onSaveOutputFile,
                onShare = onShareOutputFile,
                bubbleBackground = palette.leftBackgroundOverride ?: dsGroupedCardColor(),
                onReplyFile = onReplyOutputFile,
            )
        }
    }
}

@Composable
internal fun TeamDotTopicDividerRow(modifier: Modifier = Modifier) {
    DsLabeledDivider(
        label = stringResource(R.string.team_dot_topic_divider_label),
        modifier = modifier,
    )
}


@Composable
internal fun TeamDotUserReadReceiptPill(
    members: List<GroupMemberConfig>,
    receipts: Map<String, GroupReadStatus>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (members.isEmpty()) return
    val reading = members.filter { receipts[it.memberId] == GroupReadStatus.READING }
    val readMembers = members.filter {
        val st = receipts[it.memberId]
        st == GroupReadStatus.READ || st == GroupReadStatus.SPEAKING || st == GroupReadStatus.SPOKE || st == GroupReadStatus.PASSED
    }
    val passedCount = members.count { receipts[it.memberId] == GroupReadStatus.PASSED }
    val unreadCount = (members.size - readMembers.size - reading.size).coerceAtLeast(0)

    val label = when {
        reading.isNotEmpty() -> {
            val baseNames = reading.take(2).joinToString("、") { it.displayName }
            val names = if (reading.size > 2) {
                stringResource(R.string.team_dot_reading_and_more, baseNames, reading.size)
            } else baseNames
            stringResource(R.string.team_dot_reading_message, names)
        }
        readMembers.isNotEmpty() -> {
            val readPart = stringResource(R.string.team_dot_receipt_read_count, readMembers.size)
            val unreadPart = if (unreadCount > 0) stringResource(R.string.team_dot_receipt_unread_suffix, unreadCount) else ""
            val passedPart = if (passedCount > 0) stringResource(R.string.team_dot_receipt_passed_suffix, passedCount) else ""
            readPart + unreadPart + passedPart
        }
        unreadCount > 1 -> stringResource(R.string.team_dot_receipt_all_unread_count, unreadCount)
        unreadCount == 1 -> stringResource(R.string.team_dot_receipt_status_unread)
        else -> return
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 3.dp, end = 4.dp),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .clip(RoundedCornerShape(AgclioDesign.radii.xs))
                .clickable(onClick = onClick)
                .padding(horizontal = 4.dp, vertical = 2.dp),
        )
    }
}

@Composable
internal fun TeamDotReadReceiptSheet(
    members: List<GroupMemberConfig>,
    receipts: Map<String, GroupReadStatus>,
    onNudgeMember: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    DsSnapBottomSheet(
        onDismiss = onDismiss,
    ) { dismissSheet ->
        DsSheetHeader(
            title = stringResource(R.string.team_dot_receipt_sheet_title),
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        )
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.md,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsSheetCardGroup(
                count = members.size,
                dividerStartIndent = 54.dp,
            ) { index ->
                val member = members[index]
                val status = receipts[member.memberId]
                val (statusLabel, canNudge) = when (status) {
                    GroupReadStatus.READING -> stringResource(R.string.team_dot_receipt_status_reading) to false
                    GroupReadStatus.READ -> stringResource(R.string.team_dot_receipt_status_read) to true
                    GroupReadStatus.SPEAKING -> stringResource(R.string.team_dot_receipt_status_speaking) to false
                    GroupReadStatus.SPOKE -> stringResource(R.string.team_dot_receipt_status_spoke) to false
                    GroupReadStatus.PASSED -> stringResource(R.string.team_dot_receipt_status_passed) to true
                    null -> stringResource(if (member.isLurker) R.string.team_dot_receipt_status_lurker else R.string.team_dot_receipt_status_unread) to true
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        TeamDotAvatarBadge(
                            avatarText = member.avatarEmoji,
                            agentKind = member.agentKind,
                            size = 26.dp,
                        )
                        Column {
                            Text(
                                text = member.displayName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = statusLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (canNudge) {
                        DsButton(
                            text = stringResource(R.string.team_dot_nudge_action),
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            onClick = {
                                dismissSheet()
                                onNudgeMember(member.memberId)
                            },
                        )
                    }
                }
            }
            DsSectionFooter(text = stringResource(R.string.team_dot_receipt_sheet_subtitle))
        }
    }
}
