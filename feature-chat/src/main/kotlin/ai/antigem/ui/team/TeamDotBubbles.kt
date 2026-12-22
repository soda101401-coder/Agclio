package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.components.SelectTextSheet
import ai.antigem.data.files.FileOpener
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.ui.components.FullScreenImageDialog
import ai.antigem.theme.dsJellyPopupRebound
import ai.antigem.ui.components.AttachmentSelectorBottomSheet
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import androidx.compose.ui.unit.IntRect
import ai.antigem.ui.components.buildAgclioImageRequest
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.dsGroupedCardColor
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ai.antigem.ui.components.copyPlainTextToClipboard
import android.os.Build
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
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle


private enum class HeaderActionSlot { STOP, CALL, NONE }

private val MARKDOWN_SIGNAL_REGEX = Regex("""(?m)(^#{1,6}\s|^[-*+]\s|^\d+\.\s|```|`|(\*\*|__)[^\s])""")

private fun hasMarkdownFormatting(text: String): Boolean =
    text.length >= 4 && MARKDOWN_SIGNAL_REGEX.containsMatchIn(text)


@Composable
internal fun TeamDotTopHeader(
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

    val activeActionSlot by rememberUpdatedState(actionSlot)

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
                    } else if (state.groupAvatarEmoji.isNotBlank()) {
                        TeamDotAvatarBadge(
                            avatarText = state.groupAvatarEmoji,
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
                    val groupHeaderLabel = if (state.groupName.isNotBlank()) {
                        "${state.groupName} · ${members.size + 1}"
                    } else {
                        stringResource(R.string.team_dot_group_title_count, members.size + 1)
                    }
                    DsRollingText(
                        text = if (state.mode == TeamDotMode.GROUP_CHAT) {
                            groupHeaderLabel
                        } else "Dot",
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
                            border = controlBorder,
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TeamDotUserBubble(
    item: TeamDotThreadItem.UserBubble,
    bubbleStyle: DotBubbleStyle = DotBubbleStyle.APPLE_BLUE,
    animateEnter: Boolean,
    onEnterFinished: () -> Unit,
    onLongPress: (String) -> Unit,
    onOpenAttachment: (TeamDotAttachment) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val haptic = LocalHapticFeedback.current
    val palette = resolveDotBubblePalette(bubbleStyle, isDark)
    val shape = RoundedCornerShape(palette.cornerRadiusDp.dp)
    val borderMod = palette.userBorder?.let { borderColor ->
        Modifier.border(0.5.dp, borderColor, shape)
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
        if (item.attachments.isNotEmpty()) {
            TeamDotUserAttachmentStrip(
                attachments = item.attachments,
                onOpenAttachment = onOpenAttachment,
            )
        }
        if (item.text.isNotBlank() || item.fromVoice) {
            Box(
                modifier = Modifier
                    .widthIn(max = 296.dp)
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
                                onLongPress(item.text)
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
        item.replyTo?.let { reply ->
            TeamDotReplyLine(reply, Modifier.padding(end = AgclioDesign.spacing.sm))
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
    animateEnter: Boolean,
    onEnterFinished: () -> Unit,
    onNudgeMember: ((String) -> Unit)?,
    onLongPress: (String) -> Unit,
    runtimeHomePath: String?,
    onOpenOutputFile: (TeamDotOutputFile) -> Unit,
    onSaveOutputFile: (TeamDotOutputFile) -> Unit,
    onShareOutputFile: (TeamDotOutputFile) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    val haptic = LocalHapticFeedback.current
    val palette = resolveDotBubblePalette(bubbleStyle, isDark)
    val shape = RoundedCornerShape(palette.cornerRadiusDp.dp)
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
    val bodyTextStyle = teamDotMessageTextStyle()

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
                modifier = Modifier.padding(start = AgclioDesign.spacing.sm, bottom = AgclioDesign.spacing.xxs),
            )
        }
        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = 72.dp, minHeight = 41.dp)
                .widthIn(max = 296.dp)
                .clip(shape)
                .background(palette.leftBackgroundOverride ?: dsGroupedCardColor())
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
        item.replyTo?.let { reply ->
            TeamDotReplyLine(reply, Modifier.padding(start = AgclioDesign.spacing.sm, top = AgclioDesign.spacing.xxs))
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
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
            TeamDotOutputFileStrip(
                files = outputFiles,
                onOpen = onOpenOutputFile,
                onSave = onSaveOutputFile,
                onShare = onShareOutputFile,
            )
        }
    }
}

@Composable
internal fun TeamDotTopicDividerRow(modifier: Modifier = Modifier) {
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
