package com.agclio.ui.team

import com.agclio.ui.designsystem.dsShadowSafeGraphicsLayer
import com.agclio.ui.designsystem.dsSoftPopoverShadow
import com.agclio.ui.designsystem.dsBorder
import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.chat.gestureScreenBounds
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsFloatingPopover
import com.agclio.ui.designsystem.DsMaterialPreset
import com.agclio.ui.designsystem.DsModalDialog
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import com.agclio.ui.designsystem.dsGroupedCardColor
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private val DOT_CONTEXT_SCRIM_LIGHT_COLOR = Color(0xFF0A111D)
private val DOT_CONTEXT_SCRIM_DARK_COLOR = Color.Black
private const val DOT_CONTEXT_SCRIM_MAX_ALPHA_LIGHT = 0.22f
private const val DOT_CONTEXT_SCRIM_MAX_ALPHA_DARK = 0.42f

@Composable
internal fun TeamDotMessageContextOverlay(
    target: TeamDotMessageMenuTarget?,
    onReply: (TeamDotMessageMenuTarget) -> Unit,
    onCopy: (TeamDotMessageMenuTarget) -> Unit,
    onSelectText: (TeamDotMessageMenuTarget) -> Unit,
    onDismiss: () -> Unit,
    isPinned: Boolean = false,
    selectedReactionEmojis: Set<String> = emptySet(),
    onTogglePin: ((TeamDotMessageMenuTarget) -> Unit)? = null,
    onDelete: ((TeamDotMessageMenuTarget) -> Unit)? = null,
    onSelectReaction: ((TeamDotMessageMenuTarget, String, Offset, Float) -> Unit)? = null,
    bubbleStyle: DotBubbleStyle = DotBubbleStyle.APPLE_BLUE,
    onLiftedMessageChanged: (TeamDotMessageMenuTarget?) -> Unit = {},
) {
    val expanded = target?.anchor != null
    var activeTarget by remember { mutableStateOf<TeamDotMessageMenuTarget?>(null) }
    var activeIsPinned by remember { mutableStateOf(isPinned) }
    var activeSelectedReactionEmojis by remember { mutableStateOf(selectedReactionEmojis) }
    var mounted by remember { mutableStateOf(false) }
    var liftedBoundsReady by remember { mutableStateOf(false) }
    var liftMatchesSource by remember { mutableStateOf(false) }
    var afterClose by remember { mutableStateOf<(() -> Unit)?>(null) }
    var reactionGridExpanded by remember { mutableStateOf(false) }
    var exitingViaReaction by remember { mutableStateOf(false) }
    fun close(action: () -> Unit) {
        if (expanded && target?.messageId == activeTarget?.messageId && afterClose == null) {
            exitingViaReaction = false
            afterClose = action
            onDismiss()
        }
    }
    val reduced = AgclioDesign.reducedMotion
    val density = LocalDensity.current
    val menuSlidePx = with(density) { 10.dp.toPx() }
    val bubbleProgress = remember { Animatable(0f) }
    val menuProgress = remember { Animatable(0f) }
    val scrimProgress = remember { Animatable(0f) }

    val currentOnLiftedChanged by rememberUpdatedState(onLiftedMessageChanged)
    DisposableEffect(Unit) {
        onDispose { currentOnLiftedChanged(null) }
    }

    LaunchedEffect(target?.messageId, target?.anchor) {
        if (target != null && target.anchor != null) {
            val switchedMessage = activeTarget?.messageId != target.messageId
            activeTarget = target
            activeIsPinned = isPinned
            activeSelectedReactionEmojis = selectedReactionEmojis
            reactionGridExpanded = false
            exitingViaReaction = false
            afterClose = null
            if (!mounted) {
                liftedBoundsReady = false
                liftMatchesSource = false
                bubbleProgress.snapTo(if (reduced) 1f else 0f)
                menuProgress.snapTo(if (reduced) 1f else 0f)
                scrimProgress.snapTo(if (reduced) 1f else 0f)
                mounted = true
            } else if (switchedMessage) {
                currentOnLiftedChanged(null)
                liftedBoundsReady = false
                liftMatchesSource = false
            }
        }
    }

    LaunchedEffect(isPinned) { if (expanded) activeIsPinned = isPinned }

    LaunchedEffect(mounted, liftedBoundsReady, liftMatchesSource, activeTarget?.messageId) {
        if (mounted && liftedBoundsReady) {
            currentOnLiftedChanged(activeTarget?.takeIf { liftMatchesSource })
        }
    }

    LaunchedEffect(expanded, mounted, liftedBoundsReady, reduced) {
        if (!mounted) return@LaunchedEffect
        if (expanded) {
            if (!liftedBoundsReady) return@LaunchedEffect
            if (reduced) {
                bubbleProgress.snapTo(1f)
                menuProgress.snapTo(1f)
                scrimProgress.snapTo(1f)
            } else {
                coroutineScope {
                    launch {
                        scrimProgress.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
                        )
                    }
                    launch {
                        bubbleProgress.animateTo(
                            targetValue = 1f,
                            animationSpec = AppMotion.Sheet.enterSpec(reducedMotion = false),
                        )
                    }
                    launch {
                        menuProgress.animateTo(
                            targetValue = 1f,
                            animationSpec = AppMotion.Springs.snappy(reducedMotion = false),
                        )
                    }
                }
            }
        } else {
            if (reduced) {
                scrimProgress.snapTo(0f)
                menuProgress.snapTo(0f)
                bubbleProgress.snapTo(0f)
            } else {
                val reactionExit = exitingViaReaction
                coroutineScope {
                    // Dedicated scrim exit curve (FastOutSlowIn) so dim lifts smoothly from frame 0
                    // instead of holding heavy until the tail; faster on emoji reaction so the flight reads clearly.
                    launch {
                        scrimProgress.animateTo(
                            targetValue = 0f,
                            animationSpec = tween(
                                durationMillis = if (reactionExit) 125 else 165,
                                easing = FastOutSlowInEasing,
                            ),
                        )
                    }
                    launch {
                        menuProgress.animateTo(
                            targetValue = 0f,
                            animationSpec = tween(
                                durationMillis = if (reactionExit) 95 else AppMotion.Durations.FOCUS_OPTICAL_ENTER,
                                easing = FastOutLinearInEasing,
                            ),
                        )
                    }
                    launch {
                        bubbleProgress.animateTo(
                            targetValue = 0f,
                            animationSpec = AppMotion.Sheet.exitSpec(reducedMotion = false),
                        )
                    }
                }
            }
            // Restore source bubble and let one frame paint before tearing down the modal window -> zero blink.
            currentOnLiftedChanged(null)
            withFrameNanos { }
            liftedBoundsReady = false
            liftMatchesSource = false
            mounted = false
            activeTarget = null
            reactionGridExpanded = false
            exitingViaReaction = false
            val action = afterClose
            afterClose = null
            action?.invoke()
        }
    }

    val shown = activeTarget ?: return
    val anchor = shown.anchor ?: return
    if (!mounted) return

    val dark = isAppInDarkTheme()
    val palette = resolveDotBubblePalette(bubbleStyle, dark)
    val previewShape = clusteredBubbleShape(
        baseRadiusDp = palette.cornerRadiusDp,
        isUser = shown.isUser,
        isFirstInCluster = shown.isFirstInCluster,
        isLastInCluster = shown.isLastInCluster,
    )
    val previewBackground = if (shown.isUser) {
        palette.userBackground
    } else {
        palette.leftBackgroundOverride ?: dsGroupedCardColor()
    }
    val previewTextColor = if (shown.isUser) {
        palette.userContent
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val previewBorderMod = if (shown.isUser) {
        palette.userBorder?.let { Modifier.dsBorder(0.5.dp, it, previewShape) } ?: Modifier
    } else {
        Modifier
    }

    val sourceBounds = shown.sourceBubbleBounds?.takeIf { with(density) { it.height.toDp() } <= 260.dp }
    val bubbleAlign = if (shown.isUser) Alignment.End else Alignment.Start
    val pivotX = if (shown.isUser) 0.85f else 0.15f
    val popoverElevation = DsMaterialPreset.popoverShadowElevation.resolve(dark)

    DsModalDialog(
        onDismissRequest = { if (expanded) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
        useModalWindowMotion = false,
    ) {
        // Clear Android Dialog's default 0.6 FLAG_DIM_BEHIND so Compose owns 100% of scrim opacity and exit fade.
        val dialogView = androidx.compose.ui.platform.LocalView.current
        DisposableEffect(dialogView) {
            (dialogView.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                setWindowAnimations(0)
                setDimAmount(0f)
                clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                decorView.elevation = 0f
            }
            onDispose {}
        }
        val scrimColor = if (dark) DOT_CONTEXT_SCRIM_DARK_COLOR else DOT_CONTEXT_SCRIM_LIGHT_COLOR
        val scrimMaxAlpha = if (dark) DOT_CONTEXT_SCRIM_MAX_ALPHA_DARK else DOT_CONTEXT_SCRIM_MAX_ALPHA_LIGHT
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val a = scrimMaxAlpha * scrimProgress.value.coerceIn(0f, 1f)
                    if (a > 0.001f) {
                        drawRect(scrimColor.copy(alpha = a))
                    }
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = expanded,
                    onClick = onDismiss,
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = bubbleAlign,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (onSelectReaction != null && shown.reactionEligible) {
                    TeamDotContextMenuLayer(
                        progressProvider = { menuProgress.value },
                        reduced = reduced,
                        pivot = TransformOrigin(pivotX, 1f),
                        closedTranslationY = menuSlidePx,
                    ) {
                        TeamDotReactionPickerBar(
                            isUser = shown.isUser,
                            expanded = reactionGridExpanded,
                            selectedEmojis = activeSelectedReactionEmojis,
                            shadowScale = menuProgress.value.coerceIn(0f, 1f),
                            onExpandedChange = { if (expanded) reactionGridExpanded = it },
                            onSelectEmoji = { emoji, startWindowOffset, chargeLevel ->
                                if (expanded && target?.messageId == shown.messageId && afterClose == null) {
                                    exitingViaReaction = true
                                    onSelectReaction(shown, emoji, startWindowOffset, chargeLevel)
                                    onDismiss()
                                }
                            },
                        )
                    }
                }
                if (!shown.isUser && shown.groupMemberId != null && shown.senderName.isNotBlank()) {
                    TeamDotContextMenuLayer(
                        progressProvider = { menuProgress.value },
                        reduced = reduced,
                        pivot = TransformOrigin(pivotX, 1f),
                        closedTranslationY = menuSlidePx * 0.6f,
                    ) {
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

                // Uniform lift of an equivalent plain bubble; complex text keeps its original visible.
                TeamDotLiftedBubblePart(
                    messageId = shown.messageId,
                    anchor = anchor,
                    progressProvider = { bubbleProgress.value },
                    reduced = reduced,
                    pivot = TransformOrigin(pivotX, 0.5f),
                    onBoundsReady = { measured ->
                        liftMatchesSource = canLiftDotBubble(sourceBounds, measured)
                        if (!liftedBoundsReady) liftedBoundsReady = true
                    },
                ) {
                    val shadowAlpha = bubbleProgress.value.coerceIn(0f, 1f)
                    Box(
                        modifier = Modifier
                            .then(
                                if (shown.isUser) Modifier
                                else Modifier.defaultMinSize(minWidth = 72.dp, minHeight = 41.dp),
                            )
                            .widthIn(max = 296.dp)
                            .then(sourceBounds?.let { Modifier.width(with(density) { it.width.toDp() }) } ?: Modifier)
                            .dsSoftPopoverShadow(
                                elevation = popoverElevation,
                                cornerRadius = palette.cornerRadiusDp.dp,
                                isDark = dark,
                                alphaScale = shadowAlpha,
                                shape = previewShape,
                            )
                            .clip(previewShape)
                            .background(previewBackground)
                            .then(previewBorderMod)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                enabled = expanded,
                                onClick = onDismiss,
                            ),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 13.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = shown.text,
                                style = teamDotMessageTextStyle(),
                                color = previewTextColor,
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
                // Floating action menu card (exits cleanly in 115ms before the bubble lands)
                TeamDotContextMenuLayer(
                    progressProvider = { menuProgress.value },
                    reduced = reduced,
                    pivot = TransformOrigin(pivotX, 0f),
                    closedTranslationY = -menuSlidePx,
                ) {
                    val menuShadowScale = menuProgress.value.coerceIn(0f, 1f)
                    DsFloatingPopover(
                        modifier = Modifier.width(216.dp),
                        contentPadding = PaddingValues(vertical = 6.dp),
                        cornerRadius = 22.dp,
                        shadowElevation = popoverElevation * menuShadowScale,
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
                        if (onDelete != null) {
                            TeamDotContextMenuRow(
                                icon = DsRoundedIcons.Delete,
                                label = stringResource(R.string.team_dot_action_delete),
                                destructive = true,
                                onClick = { close { onDelete(shown) } },
                            )
                        }
                    }
                }
                }
            }
        }
    }
}

/** Uniformly scales (1.0 -> 1.02) and glides the 1:1 real bubble between its exact screen anchor and lifted slot. */
@Composable
private fun TeamDotLiftedBubblePart(
    messageId: String,
    anchor: Offset,
    progressProvider: () -> Float,
    reduced: Boolean,
    pivot: TransformOrigin,
    onBoundsReady: (Rect) -> Unit,
    content: @Composable () -> Unit,
) {
    val boundsRef = remember(messageId) { androidx.compose.ui.node.Ref<Rect>() }
    Box(
        modifier = Modifier.onGloballyPositioned { coords ->
            coords.gestureScreenBounds()?.let { measured ->
                if (boundsRef.value != measured) {
                    boundsRef.value = measured
                    onBoundsReady(measured)
                }
            }
        },
    ) {
        Box(
            modifier = Modifier.graphicsLayer {
                transformOrigin = pivot
                val rect = boundsRef.value
                val p = progressProvider().coerceIn(0f, 1f)
                if (!reduced && rect != null) {
                    val uniformScale = 1f + 0.02f * p
                    scaleX = uniformScale
                    scaleY = uniformScale
                    val translation = teamDotContextAnchorTranslation(
                        anchor = anchor,
                        bounds = rect,
                        pivot = pivot,
                        progressX = p,
                        progressY = p,
                        scaleX = uniformScale,
                        scaleY = uniformScale,
                    )
                    translationX = translation.x
                    translationY = translation.y
                }
                alpha = if (reduced || rect != null) 1f else 0f
            },
        ) {
            content()
        }
    }
}

/** Layered chrome (action menu & sender header) that fades/scales cleanly without colliding with the returning bubble. */
@Composable
private fun TeamDotContextMenuLayer(
    progressProvider: () -> Float,
    reduced: Boolean,
    pivot: TransformOrigin,
    closedTranslationY: Float,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier.dsShadowSafeGraphicsLayer {
            transformOrigin = pivot
            val raw = progressProvider()
            val p = raw.coerceIn(0f, 1f)
            if (!reduced) {
                val scale = 0.90f + 0.10f * raw.coerceAtLeast(0f)
                scaleX = scale
                scaleY = scale
                translationY = closedTranslationY * (1f - p)
            }
            alpha = p
        },
    ) {
        content()
    }
}

@Composable
private fun TeamDotContextMenuRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    destructive: Boolean = false,
) {
    DsActionItem(
        text = { Text(label) },
        leadingIcon = { Icon(icon, contentDescription = null) },
        destructive = destructive,
        onClick = onClick,
    )
}
