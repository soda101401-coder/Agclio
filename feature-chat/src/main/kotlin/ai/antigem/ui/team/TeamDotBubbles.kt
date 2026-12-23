package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalDarkWorkspaceUi
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.rememberPopupMotionStyle
import ai.antigem.ui.chat.HudPull
import ai.antigem.ui.chat.topBarPullDownHud
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.ui.designsystem.dsExpandedSurfaceColor
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import ai.antigem.ui.designsystem.dsReadableFloatingBackground
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.draw.drawBehind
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
import ai.antigem.ui.designsystem.DsBlockScanIndicator
import ai.antigem.ui.designsystem.DsTopBarCapsuleSurface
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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import androidx.lifecycle.compose.collectAsStateWithLifecycle


private enum class HeaderActionSlot { STOP, CALL, NONE }

private val MARKDOWN_SIGNAL_REGEX = Regex("""(?m)(^#{1,6}\s|^[-*+]\s|^\d+\.\s|```|`|(\*\*|__)[^\s])""")

private fun hasMarkdownFormatting(text: String): Boolean =
    text.length >= 4 && MARKDOWN_SIGNAL_REGEX.containsMatchIn(text)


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
    val isDark = isAppInDarkTheme()
    val reducedMotion = AgclioDesign.reducedMotion
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val controlBg = dsElevatedFloatingSurfaceColor()
    val controlBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.09f else 0.055f),
    )
    val peekFill = controlBg.copy(alpha = if (isDark) 0.52f else 0.62f)
    val peekBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.36f else 0.30f),
    )
    val pillInteraction = remember { MutableInteractionSource() }
    val switchThresholdPx = with(density) { 36.dp.toPx() }
    val maxDragPx = with(density) { 78.dp.toPx() }
    val peekOffsetPx = with(density) { 6.5.dp.toPx() }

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
    val capsuleSpecularBrush = remember(isDark, isDragging, crossedThreshold) {
        if (isDark) {
            val topAlpha = when {
                crossedThreshold -> 0.34f
                isDragging -> 0.26f
                else -> 0.20f
            }
            Brush.verticalGradient(
                0f to Color.White.copy(alpha = topAlpha),
                0.55f to Color.White.copy(alpha = 0.09f),
                1f to Color.White.copy(alpha = 0.04f),
            )
        } else {
            val topAlpha = when {
                crossedThreshold -> 0.22f
                isDragging -> 0.17f
                else -> 0.13f
            }
            Brush.verticalGradient(
                0f to Color.Black.copy(alpha = topAlpha),
                1f to Color.Black.copy(alpha = 0.05f),
            )
        }
    }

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
                    // Left & Right peek surfaces matching main chat swipe capsule
                    DsTopBarCapsuleSurface(
                        color = peekFill,
                        border = peekBorder,
                        modifier = Modifier
                            .matchParentSize()
                            .graphicsLayer {
                                translationX = -peekOffsetPx + displayOffsetPx * 0.16f
                                scaleY = 0.80f
                            },
                    ) {}
                    DsTopBarCapsuleSurface(
                        color = peekFill,
                        border = peekBorder,
                        modifier = Modifier
                            .matchParentSize()
                            .graphicsLayer {
                                translationX = peekOffsetPx + displayOffsetPx * 0.16f
                                scaleY = 0.80f
                            },
                    ) {}

                    DsTopBarCapsuleSurface(
                        color = controlBg,
                        border = if (isDragging) BorderStroke(AgclioDesign.borders.thin, capsuleSpecularBrush) else controlBorder,
                        backdropBase = controlBg,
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
                                    if (targetMode == TeamDotMode.COORDINATOR) {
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
                                    DsRollingText(
                                        text = if (targetMode == TeamDotMode.GROUP_CHAT) {
                                            groupHeaderLabel
                                        } else "Dot",
                                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp),
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        direction = lastSwipeDir,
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


@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TeamDotPullDownHudOverlay(
    pull: HudPull,
    state: TeamDotUiState,
    members: List<GroupMemberConfig>,
    onSwitchMode: (TeamDotMode) -> Unit,
    onOpenSettings: () -> Unit,
    onNudgeMember: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    DisposableEffect(pull) { onDispose { pull.dispose() } }
    if (!pull.mounted) return

    val scope = rememberCoroutineScope()
    val reduced = AgclioDesign.reducedMotion
    val dark = isAppInDarkTheme()
    val motionStyle = rememberPopupMotionStyle()
    val dismiss = remember(pull, reduced, scope, motionStyle) {
        { pull.finish(scope, open = false, reduced = reduced, motionStyle = motionStyle) }
    }
    BackHandler(onBack = dismiss)

    val spacing = AgclioDesign.spacing
    val corner = AgclioDesign.radii.popover
    val base = dsElevatedFloatingSurfaceColor()
    val fixedDark = LocalDarkWorkspaceUi.current
    val surfaceColor = if (fixedDark) {
        base.copy(alpha = 1f)
    } else {
        dsExpandedSurfaceColor(base = base, isDark = dark)
    }
    val inGroup = state.mode == TeamDotMode.GROUP_CHAT
    val groupHeaderLabel = if (state.groupName.isNotBlank()) {
        "${state.groupName} · ${members.size + 1}"
    } else {
        stringResource(R.string.team_dot_group_title_count, members.size + 1)
    }
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    val inputEnabled = pull.interactive

    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(
            Modifier.fillMaxSize()
                .drawBehind {
                    val a = AppMotion.Sheet.scrimAlpha(pull.progress, dark)
                    if (a > 0f) drawRect(Color.Black.copy(alpha = a))
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = inputEnabled,
                    onClick = dismiss,
                )
        )
        Box(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = spacing.screenHorizontal, vertical = spacing.listItemGap)
                .widthIn(max = 388.dp)
                .fillMaxWidth()
                .dsReportButtonAnchor { pull.panel = it }
        ) {
            val panelShape = RoundedCornerShape(corner)
            val scroll = rememberScrollState()
            val input = if (inputEnabled) Modifier else Modifier.clearAndSetSemantics {}
            val hudBase = if (ai.antigem.ui.designsystem.dsMaterialHasBackdrop()) {
                ai.antigem.ui.designsystem.dsGroupedCardColor()
            } else {
                surfaceColor
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .topBarPullDownHud(enabled = true, pull = pull, fromPanel = true)
                    .graphicsLayer {
                        pull.applyFluidContainerMorph(this, corner.toPx(), reduced)
                    }
                    .dsReadableFloatingBackground(shape = panelShape, base = hudBase, isDark = dark || fixedDark),
                shape = panelShape,
                color = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shadowElevation = 0.dp,
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = spacing.lg)) {
                    // Pinned header row gliding smoothly from center capsule -> start alignment
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = AgclioDesign.sizes.primaryPillHeight),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                    ) {
                        Box(Modifier.weight(1f)) {
                            Row(
                                Modifier.graphicsLayer {
                                    val headerProgress = (pull.progress * 2.15f).coerceIn(0f, 1f)
                                    val remaining = 1f - headerProgress
                                    val dx = ((pull.panel.width - size.width) / 2f - spacing.lg.toPx()).coerceAtLeast(0f)
                                    translationX = (if (rtl) -dx else dx) * remaining
                                },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (!inGroup) {
                                    AgentBrandLogo(
                                        agent = state.coordinatorAgent,
                                        size = 18.dp,
                                    )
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
                                DsRollingText(
                                    text = if (inGroup) groupHeaderLabel else "Dot",
                                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp),
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                )
                            }
                        }
                        val statusLabel = when {
                            inGroup && state.groupRunning -> "讨论中"
                            inGroup -> "${members.size} 位成员"
                            state.coordinatorRunning || state.coordinatorTyping -> "回复中"
                            else -> state.coordinatorModelId.ifBlank { state.coordinatorDisplayName }
                        }
                        val statusDot = when {
                            inGroup && state.groupRunning -> AppColors.success
                            !inGroup && (state.coordinatorRunning || state.coordinatorTyping) -> AppColors.success
                            else -> MaterialTheme.colorScheme.primary
                        }
                        Box(
                            Modifier.widthIn(max = 148.dp).graphicsLayer {
                                alpha = ((pull.progress - 0.16f) / 0.50f).coerceIn(0f, 1f)
                            },
                            contentAlignment = Alignment.CenterEnd,
                        ) {
                            DsStatusPill(label = statusLabel, dotColor = statusDot)
                        }
                    }

                    // Decoupled content body with parallax reveal and optical exit blur
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .graphicsLayer {
                                pull.applyFluidContentMotion(this, reduced)
                            }
                    ) {
                        DsHairlineDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.30f),
                        )
                        Column(
                            input.weight(1f, fill = false).fillMaxWidth()
                                .verticalScroll(scroll, enabled = scroll.maxValue > 0)
                                .padding(top = spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(spacing.md),
                        ) {
                            // Mode quick-switch row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                            ) {
                                DsPresetChip(
                                    label = "Dot · 单聊",
                                    selected = !inGroup,
                                    enabled = inputEnabled,
                                    onClick = {
                                        dismiss()
                                        if (inGroup) onSwitchMode(TeamDotMode.COORDINATOR)
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                DsPresetChip(
                                    label = "群聊 · ${members.size + 1}",
                                    selected = inGroup,
                                    enabled = inputEnabled,
                                    onClick = {
                                        dismiss()
                                        if (!inGroup) onSwitchMode(TeamDotMode.GROUP_CHAT)
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }

                            if (inGroup) {
                                val routingText = when (state.groupRoutingPolicy) {
                                    GroupRoutingPolicy.AUTONOMOUS -> "智能发言（自主已读/接话）"
                                    GroupRoutingPolicy.ROUND_ROBIN -> "轮流发言"
                                    GroupRoutingPolicy.AUTO_RELAY -> "自动接力"
                                    GroupRoutingPolicy.MENTION_ONLY -> "仅 @ 触发"
                                }
                                val readingCount = state.groupReadingMemberIds.size
                                val subtitle = if (readingCount > 0) {
                                    "$routingText · $readingCount 位正在看消息"
                                } else {
                                    routingText
                                }
                                Text(
                                    text = subtitle,
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (members.isNotEmpty()) {
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        val latestReceipts = state.groupReceipts.values.lastOrNull().orEmpty()
                                        members.forEach { member ->
                                            val isReading = member.memberId in state.groupReadingMemberIds
                                            val status = latestReceipts[member.memberId]
                                            val chipText = when {
                                                isReading || status == GroupReadStatus.READING -> "${member.displayName} · 正在看"
                                                status == GroupReadStatus.SPEAKING -> "${member.displayName} · 发言中"
                                                status == GroupReadStatus.PASSED -> "${member.displayName} · 已读"
                                                else -> member.displayName
                                            }
                                            DsPresetChip(
                                                label = chipText,
                                                selected = isReading || status == GroupReadStatus.SPEAKING,
                                                enabled = inputEnabled && onNudgeMember != null,
                                                onClick = {
                                                    dismiss()
                                                    onNudgeMember?.invoke(member.memberId)
                                                },
                                            )
                                        }
                                    }
                                }
                            } else {
                                val profileLabel = when (state.dotWorkProfile) {
                                    DotWorkProfile.PURE_CHAT -> "纯聊模式"
                                    DotWorkProfile.WORK -> "工作协同模式"
                                }
                                val activeCount = state.activeNodes.size
                                val modelLabel = state.coordinatorModelId.ifBlank { state.coordinatorDisplayName }
                                Text(
                                    text = if (activeCount > 0) {
                                        "$profileLabel · $modelLabel · $activeCount 个进行中任务"
                                    } else {
                                        "$profileLabel · $modelLabel"
                                    },
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            DsHairlineDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.24f),
                            )
                            DsButton(
                                text = if (inGroup) "群聊详情与成员管理" else "打开 Dot 控制台",
                                inputEnabled = inputEnabled,
                                size = DsButtonSize.COMPACT,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    dismiss()
                                    onOpenSettings()
                                },
                            )
                        }
                        Box(
                            Modifier.align(Alignment.CenterHorizontally)
                                .padding(vertical = spacing.sm)
                                .size(32.dp, 4.dp)
                                .background(
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled),
                                    CircleShape,
                                )
                        )
                    }
                }
            }
        }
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
    val renderMarkdown = !isFailed && !isPlaceholder && remember(displayText) { hasMarkdownFormatting(displayText) }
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


@Composable
internal fun TeamDotGroupReadingStrip(
    readingMembers: List<GroupMemberConfig>,
    modifier: Modifier = Modifier,
) {
    if (readingMembers.isEmpty()) return
    val isDark = isAppInDarkTheme()
    val names = readingMembers.take(2).joinToString("、") { it.displayName } +
        if (readingMembers.size > 2) " 等 ${readingMembers.size} 人" else ""
    Row(
        modifier = modifier
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 4.dp)
            .clip(RoundedCornerShape(AgclioDesign.radii.pill))
            .background(dsElevatedFloatingSurfaceColor())
            .border(
                BorderStroke(
                    AgclioDesign.borders.hairline,
                    MaterialTheme.colorScheme.primary.copy(alpha = if (isDark) 0.28f else 0.18f),
                ),
                RoundedCornerShape(AgclioDesign.radii.pill),
            )
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        DsBlockScanIndicator(
            color = MaterialTheme.colorScheme.primary,
            blockCount = 4,
            blockWidth = 4.dp,
            blockHeight = 5.dp,
            blockSpacing = 2.dp,
            lift = 1.5.dp,
            cornerRadius = 1.5.dp,
            cycleMillis = 1050,
        )
        Text(
            text = "$names 正在看消息…",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun TeamDotUserReadReceiptPill(
    members: List<GroupMemberConfig>,
    receipts: Map<String, GroupReadStatus>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (members.isEmpty() || receipts.isEmpty()) return
    val isDark = isAppInDarkTheme()
    val reading = members.filter { receipts[it.memberId] == GroupReadStatus.READING }
    val readMembers = members.filter {
        val st = receipts[it.memberId]
        st == GroupReadStatus.SPEAKING || st == GroupReadStatus.SPOKE || st == GroupReadStatus.PASSED
    }
    val passedCount = members.count { receipts[it.memberId] == GroupReadStatus.PASSED }
    val unreadCount = (members.size - readMembers.size - reading.size).coerceAtLeast(0)

    val label = when {
        reading.isNotEmpty() -> {
            val names = reading.take(2).joinToString("、") { it.displayName } +
                if (reading.size > 2) " 等 ${reading.size} 人" else ""
            "$names 正在看消息…"
        }
        readMembers.isNotEmpty() -> buildString {
            append("已读 ${readMembers.size}")
            if (unreadCount > 0) append(" · $unreadCount 未读")
            if (passedCount > 0) append("（$passedCount 人暂不发言）")
        }
        else -> return
    }

    Box(
        modifier = modifier.fillMaxWidth().padding(top = 4.dp),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                .background(dsElevatedFloatingSurfaceColor().copy(alpha = if (isDark) 0.84f else 0.92f))
                .border(
                    BorderStroke(
                        AgclioDesign.borders.hairline,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.32f else 0.45f),
                    ),
                    RoundedCornerShape(AgclioDesign.radii.pill),
                )
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (reading.isNotEmpty()) {
                DsBlockScanIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    blockCount = 3,
                    blockWidth = 3.5.dp,
                    blockHeight = 4.5.dp,
                    blockSpacing = 2.dp,
                    lift = 1.dp,
                    cornerRadius = 1.dp,
                    cycleMillis = 950,
                )
            } else if (readMembers.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy((-5).dp),
                ) {
                    readMembers.take(4).forEach { m ->
                        TeamDotAvatarBadge(
                            avatarText = m.avatarEmoji,
                            agentKind = m.agentKind,
                            size = 15.dp,
                        )
                    }
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun TeamDotReadReceiptSheet(
    members: List<GroupMemberConfig>,
    receipts: Map<String, GroupReadStatus>,
    onNudgeMember: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
    ) {
        DsSheetHeader(
            title = "消息阅读与发言状态",
            subtitle = "点击未发言或潜水成员右侧按钮可戳一下唤醒补发",
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = AgclioDesign.spacing.screenHorizontal,
                    vertical = AgclioDesign.spacing.sm,
                ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            members.forEach { member ->
                val status = receipts[member.memberId]
                val (statusLabel, canNudge) = when (status) {
                    GroupReadStatus.READING -> "正在看消息…" to false
                    GroupReadStatus.SPEAKING -> "正在输入…" to false
                    GroupReadStatus.SPOKE -> "已读 · 已发言" to false
                    GroupReadStatus.PASSED -> "已读 · 暂不发言" to true
                    null -> (if (member.isLurker) "未读 · 潜水" else "未读") to true
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(AgclioDesign.radii.cardGroup))
                        .background(dsGroupedCardColor())
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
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
                            )
                        }
                    }
                    if (canNudge) {
                        DsPresetChip(
                            label = "戳一下",
                            selected = false,
                            onClick = {
                                onDismiss()
                                onNudgeMember(member.memberId)
                            },
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.md))
        }
    }
}
