@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.dsCollapseRebound
import ai.antigem.ui.components.compactLabelResource
import ai.antigem.ui.components.toDsStatusTone
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTopBarCapsuleSurface
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsStatusContentColor
import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlinx.coroutines.delay

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatTopBarGestureSwipeCapsule(
    currentConv: Conversation?,
    isPaseoChat: Boolean,
    isDark: Boolean,
    orderedAgents: List<ai.antigem.domain.model.AgentKind>,
    activeAgent: ai.antigem.domain.model.AgentKind,
    activeAgentLabel: String,
    currentRunPhase: AgentRunPhase?,
    enabledCustomAcp: List<ai.antigem.data.agent.acp.AcpProvider>,
    activeCustomAcp: ai.antigem.data.agent.acp.AcpProvider?,
    showAgentDropdown: Boolean,
    onShowAgentDropdownChange: (Boolean) -> Unit,
    showStatusDot: Boolean,
    onOpenStatusMenu: () -> Unit,
    showTopContext: Boolean,
    longPressOpensModel: Boolean,
    contextState: ContextWindowState,
    topControlBase: Color,
    topControlFill: Color,
    topControlBorder: BorderStroke,
    topControlShadow: Dp,
    onPickAgent: (ai.antigem.domain.model.AgentKind) -> Unit,
    onPickCustomAcp: (ai.antigem.data.agent.acp.AcpProvider) -> Unit,
    onOpenAcpSettings: (() -> Unit)?,
    onOpenChatTelemetry: () -> Unit,
    onDismissSessionStats: () -> Unit,
    onOpenModelPicker: () -> Unit,
    onCapsuleDragOffsetChange: (Float) -> Unit,
    contextHudState: TopBarContextHudState? = null,
    onPullDownContextHudStart: () -> Unit = {},
) {
    // 方案三（C1）：纯净方向感知叠片胶囊 + 首次轻推引导 + 页面视差联动
    val context = LocalContext.current
    val reducedMotion = AgclioDesign.reducedMotion
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val canSwipe = orderedAgents.size > 1
    val activeIdx = remember(orderedAgents, activeAgent) {
        orderedAgents.indexOf(activeAgent).coerceAtLeast(0)
    }
    val hasLeftPeek = canSwipe && activeIdx > 0
    val hasRightPeek = canSwipe && activeIdx < orderedAgents.lastIndex
    val switchThresholdPx = with(density) { 36.dp.toPx() }
    val maxDragPx = with(density) { 78.dp.toPx() }
    val peekOffsetPx = with(density) { 6.5.dp.toPx() }

    var rawDragPx by remember { mutableFloatStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }
    var crossedThreshold by remember { mutableStateOf(false) }
    var lastSwipeDir by remember { mutableIntStateOf(1) }

    // 首次进入且存在多个可用 Agent 时，播放一次轻微横向回弹轻推以提示可左右滑动切换
    val nudgeOffsetPx = remember { Animatable(0f) }
    LaunchedEffect(canSwipe, reducedMotion, isDragging) {
        if (!canSwipe || reducedMotion || isDragging) {
            nudgeOffsetPx.snapTo(0f)
            return@LaunchedEffect
        }
        val prefs = context.getSharedPreferences("agclio_ui_hints", Context.MODE_PRIVATE)
        if (prefs.getBoolean("seen_topbar_swipe_nudge", false)) return@LaunchedEffect
        delay(AppMotion.Durations.CAPSULE_SWIPE_HINT_DELAY)
        if (isDragging) return@LaunchedEffect
        prefs.edit().putBoolean("seen_topbar_swipe_nudge", true).apply()
        val firstDir = if (hasRightPeek) -1f else 1f
        val nudgePx = with(density) { 10.dp.toPx() }
        AppMotion.nudgeTopBarCapsule(nudgeOffsetPx, firstDir * nudgePx)
    }

    DisposableEffect(Unit) {
        onDispose { onCapsuleDragOffsetChange(0f) }
    }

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
                1f to Color.White.copy(alpha = 0.04f)
            )
        } else {
            val topAlpha = when {
                crossedThreshold -> 0.22f
                isDragging -> 0.17f
                else -> 0.13f
            }
            Brush.verticalGradient(
                0f to Color.Black.copy(alpha = topAlpha),
                1f to Color.Black.copy(alpha = 0.05f)
            )
        }
    }
    val displayOffsetPx by animateFloatAsState(
        targetValue = if (isDragging) rawDragPx else 0f,
        animationSpec = AppMotion.Springs.snappy(isDragging || reducedMotion),
        label = "swipe_capsule_offset"
    )
    val leftPeekProgress = animateFloatAsState(
        targetValue = if (hasLeftPeek) 1f else 0f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "swipe_capsule_left_peek"
    )
    val rightPeekProgress = animateFloatAsState(
        targetValue = if (hasRightPeek) 1f else 0f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "swipe_capsule_right_peek"
    )
    val showLeftPeek by remember { computedStateOf { leftPeekProgress.value > 0.01f } }
    val showRightPeek by remember { computedStateOf { rightPeekProgress.value > 0.01f } }

    val peekFill = dsMaterialCardColor(topControlBase).copy(alpha = if (isDark) 0.52f else 0.62f)
    val peekBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.36f else 0.30f)
    )

    val latestOrderedAgents by rememberUpdatedState(orderedAgents)
    val latestActiveAgent by rememberUpdatedState(activeAgent)
    val latestPickAgent by rememberUpdatedState(onPickAgent)
    val latestDragCallback by rememberUpdatedState(onCapsuleDragOffsetChange)
    val interaction = remember { MutableInteractionSource() }

    Box(
        modifier = Modifier.topBarPullDownContextHud(
            enabled = !showAgentDropdown && contextHudState != null,
            hudState = contextHudState,
            onDragStarted = onPullDownContextHudStart,
        ),
        contentAlignment = Alignment.Center,
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (showLeftPeek) {
                DsTopBarCapsuleSurface(
                    color = peekFill,
                    border = peekBorder,
                    modifier = Modifier
                        .matchParentSize()
                        .graphicsLayer {
                            val progress = leftPeekProgress.value
                            translationX = -peekOffsetPx * progress + displayOffsetPx * 0.16f + nudgeOffsetPx.value * 0.18f
                            scaleY = 0.80f
                            alpha = progress
                        }
                ) {}
            }
            if (showRightPeek) {
                DsTopBarCapsuleSurface(
                    color = peekFill,
                    border = peekBorder,
                    modifier = Modifier
                        .matchParentSize()
                        .graphicsLayer {
                            val progress = rightPeekProgress.value
                            translationX = peekOffsetPx * progress + displayOffsetPx * 0.16f + nudgeOffsetPx.value * 0.18f
                            scaleY = 0.80f
                            alpha = progress
                        }
                ) {}
            }
            DsTopBarCapsuleSurface(
                color = topControlFill,
                border = if (isDragging) BorderStroke(AgclioDesign.borders.thin, capsuleSpecularBrush) else topControlBorder,
                shadowElevation = topControlShadow,
                backdropBase = topControlBase,
                modifier = Modifier
                    .dsReportButtonAnchor { bounds -> contextHudState?.pull?.anchor = bounds }
                    .dsCollapseRebound(expanded = showAgentDropdown)
                    .graphicsLayer {
                        translationX = displayOffsetPx * 0.42f + nudgeOffsetPx.value
                        val s = if (isDragging) 1.035f else 1f
                        scaleX = s
                        scaleY = s
                    }
                    .then(
                        if (canSwipe) {
                            Modifier.pointerInput(canSwipe) {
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
                                            latestDragCallback(0f)
                                        },
                                        onDragEnd = {
                                            val finalDrag = rawDragPx
                                            val agents = latestOrderedAgents
                                            if (agents.size > 1) {
                                                val idx = agents.indexOf(latestActiveAgent).coerceAtLeast(0)
                                                if (finalDrag <= -switchThresholdPx) {
                                                    lastSwipeDir = 1
                                                    val next = agents[(idx + 1) % agents.size]
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    latestPickAgent(next)
                                                } else if (finalDrag >= switchThresholdPx) {
                                                    lastSwipeDir = -1
                                                    val prev = agents[(idx - 1 + agents.size) % agents.size]
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    latestPickAgent(prev)
                                                }
                                            }
                                            isDragging = false
                                            rawDragPx = 0f
                                            crossedThreshold = false
                                            latestDragCallback(0f)
                                        },
                                        onHorizontalDrag = { change, dragAmount ->
                                            change.consume()
                                            val nextOffset = (rawDragPx + dragAmount * 0.68f)
                                                .coerceIn(-maxDragPx, maxDragPx)
                                            rawDragPx = nextOffset
                                            latestDragCallback(nextOffset)
                                            val nowCrossed = abs(nextOffset) >= switchThresholdPx
                                            if (nowCrossed && !crossedThreshold) {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                            crossedThreshold = nowCrossed
                                        }
                                    )
                                } finally {
                                    isDragging = false
                                    rawDragPx = 0f
                                    crossedThreshold = false
                                    latestDragCallback(0f)
                                }
                            }
                        } else {
                            Modifier
                        }
                    )
            ) {
                Row(
                    modifier = Modifier
                        .height(40.dp)
                        .then(if (showTopContext) Modifier.capsuleContextProgress(contextState) else Modifier)
                        .clip(CircleShape)
                        .combinedClickable(
                            interactionSource = interaction,
                            indication = LocalIndication.current,
                            role = Role.Button,
                            onLongClickLabel = stringResource(if (longPressOpensModel) R.string.agclio_capsule_action_model else R.string.agclio_context_long_press),
                            onLongClick = {
                                if (longPressOpensModel) {
                                    onDismissSessionStats()
                                    onOpenModelPicker()
                                } else {
                                    onOpenChatTelemetry()
                                }
                            },
                            onDoubleClick = if (longPressOpensModel) onOpenChatTelemetry else null,
                            onClick = {
                                if (orderedAgents.isNotEmpty()) {
                                    onShowAgentDropdownChange(true)
                                } else if (showStatusDot) {
                                    onOpenStatusMenu()
                                }
                            }
                        )
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    AnimatedContent(
                        targetState = activeAgent to activeAgentLabel,
                        modifier = if (currentRunPhase != null) Modifier.weight(1f, fill = false) else Modifier,
                        transitionSpec = {
                            AppMotion.Transitions.tickerSlide(
                                horizontal = true,
                                direction = lastSwipeDir,
                                reducedMotion = reducedMotion
                            )
                        },
                        label = "swipe_capsule_agent_label"
                    ) { (agent, label) ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            val customForLabel = activeCustomAcp?.takeIf { it.name == label }
                            if (customForLabel != null) {
                                ai.antigem.ui.components.AcpAgentIcon(
                                    registryId = customForLabel.registryId,
                                    name = customForLabel.name,
                                    iconUrl = customForLabel.iconUrl,
                                    containerSize = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                    iconSize = 13.dp
                                )
                            } else if (!isPaseoChat || ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) != null) {
                                ai.antigem.ui.components.AgentBrandLogo(
                                    agent = agent,
                                    size = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                    tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                                )
                            } else {
                                ai.antigem.ui.components.BrandLogo(
                                    spec = ai.antigem.ui.components.BrandMarks.PASEO,
                                    size = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                    tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                                )
                            }
                            DsRollingText(
                                text = label,
                                style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp),
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                direction = lastSwipeDir,
                            )
                        }
                    }
                    if (currentRunPhase != null) {
                        val tone = currentRunPhase.toDsStatusTone()
                        Text(
                            text = stringResource(currentRunPhase.compactLabelResource()),
                            modifier = Modifier.weight(1f, fill = false),
                            color = if (tone == DsStatusTone.NEUTRAL) MaterialTheme.colorScheme.onSurfaceVariant
                                else dsStatusContentColor(tone),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        TopBarAgentDropdownPopover(
            expanded = showAgentDropdown,
            agents = orderedAgents,
            selectedAgent = activeAgent,
            onSelect = onPickAgent,
            customAcpProviders = enabledCustomAcp,
            selectedCustomAcpId = activeCustomAcp?.id,
            onSelectCustomAcp = onPickCustomAcp,
            onOpenAcpSettings = onOpenAcpSettings,
            onDismiss = { onShowAgentDropdownChange(false) }
        )
    }
}
