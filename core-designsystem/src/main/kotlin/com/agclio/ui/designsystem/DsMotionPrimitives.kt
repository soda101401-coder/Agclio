package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.Ios27Motion
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text as semanticText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Diff-based vertical rolling text (Telegram ticker style).
 *
 * Compares the incoming [text] with the previous value, keeps the longest common prefix and suffix
 * stationary, and vertically rolls only the changed middle segment using [AppMotion.Transitions.tickerSlide].
 * For fixed two-state labels, [alternateText] reserves the same middle width from the first frame.
 */
@Composable
fun DsRollingText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    fontWeight: FontWeight? = null,
    maxLines: Int = 1,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    direction: Int = 1,
    alternateText: String? = null,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    if (reducedMotion) {
        Text(
            text = text,
            modifier = modifier,
            style = style,
            color = color,
            fontWeight = fontWeight,
            maxLines = maxLines,
            overflow = overflow,
        )
        return
    }

    val affixMemo = remember { RollingAffixMemo(text) }
    if (affixMemo.current != text) {
        val (pLen, sLen) = computeCommonAffixLengths(affixMemo.current, text)
        affixMemo.current = text
        affixMemo.prefixLen = pLen
        affixMemo.suffixLen = sLen
    }
    val stableAffixes = alternateText?.let { computeCommonAffixLengths(text, it) }
    val prefixLen = (stableAffixes?.first ?: affixMemo.prefixLen).coerceAtMost(text.length)
    val suffixLen = (stableAffixes?.second ?: affixMemo.suffixLen)
        .coerceAtMost((text.length - prefixLen).coerceAtLeast(0))
    fun middleOf(label: String): String {
        val start = prefixLen.coerceAtMost(label.length)
        val end = (label.length - suffixLen).coerceIn(start, label.length)
        return label.substring(start, end)
    }

    val prefix = text.substring(0, prefixLen)
    val suffix = if (suffixLen > 0) text.substring(text.length - suffixLen) else ""

    Row(
        modifier = modifier.clearAndSetSemantics { semanticText = AnnotatedString(text) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (prefix.isNotEmpty()) {
            Text(
                text = prefix,
                style = style,
                color = color,
                fontWeight = fontWeight,
                maxLines = 1,
                softWrap = false,
            )
        }
        val rollingMiddle: @Composable (Modifier) -> Unit = { middleModifier ->
            AnimatedContent(
                targetState = text,
                modifier = middleModifier.clipToBounds(),
                transitionSpec = {
                    AppMotion.Transitions.tickerSlide(
                        horizontal = false,
                        direction = direction,
                        reducedMotion = false,
                    ) using (if (alternateText == null) SizeTransform(clip = true) else null)
                },
                contentAlignment = if (alternateText == null) Alignment.TopStart else Alignment.CenterStart,
                label = "ds_rolling_text",
            ) { target ->
                val middle = middleOf(target)
                if (middle.isNotEmpty()) {
                    Text(
                        text = middle,
                        style = style,
                        color = color,
                        fontWeight = fontWeight,
                        maxLines = maxLines,
                        overflow = overflow,
                        softWrap = maxLines > 1,
                    )
                } else {
                    // Always emit a stable child node so exiting transitions never drop to 0 children mid-layout.
                    Spacer(Modifier.size(0.dp))
                }
            }
        }
        if (alternateText == null) {
            rollingMiddle(Modifier)
        } else {
            Box(contentAlignment = Alignment.CenterStart) {
                // Measure both terms without drawing or exposing extra accessibility nodes.
                listOf(text, alternateText).forEach { label ->
                    Text(
                        text = middleOf(label),
                        modifier = Modifier.graphicsLayer { alpha = 0f }.clearAndSetSemantics {},
                        style = style,
                        fontWeight = fontWeight,
                        maxLines = maxLines,
                        overflow = overflow,
                        softWrap = maxLines > 1,
                    )
                }
                rollingMiddle(Modifier.matchParentSize())
            }
        }
        if (suffix.isNotEmpty()) {
            Text(
                text = suffix,
                style = style,
                color = color,
                fontWeight = fontWeight,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

private class RollingAffixMemo(
    var current: String,
    var prefixLen: Int = 0,
    var suffixLen: Int = 0,
)

private fun computeCommonAffixLengths(oldText: String, newText: String): Pair<Int, Int> {
    if (oldText == newText) return newText.length to 0
    val minLen = minOf(oldText.length, newText.length)
    var prefix = 0
    while (prefix < minLen && oldText[prefix] == newText[prefix]) {
        prefix++
    }
    var suffix = 0
    while (
        suffix < (minLen - prefix) &&
        oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
    ) {
        suffix++
    }
    return prefix to suffix
}

/** Edge where [DsOverscrollActionContainer] listens for overscroll pull gestures. */
enum class DsOverscrollActionEdge {
    Top,
    Bottom,
}

/**
 * Reusable overscroll-to-trigger action container (Telegram channel-jump / pull-to-create pattern).
 *
 * When the child scroll container reaches [edge] and the user keeps dragging, a compact glass
 * indicator with a circular progress ring (`0% -> 100%`) and [DsRollingText] label emerges.
 * Crossing the threshold fires a tactile haptic pulse; releasing executes [onTrigger].
 */
@Composable
fun DsOverscrollActionContainer(
    edge: DsOverscrollActionEdge,
    enabled: Boolean,
    idleLabel: String,
    armedLabel: String,
    icon: ImageVector,
    onTrigger: () -> Unit,
    modifier: Modifier = Modifier,
    threshold: Dp = 76.dp,
    content: @Composable BoxScope.() -> Unit,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val reducedMotion = AgclioDesign.reducedMotion
    val thresholdPx = with(density) { threshold.toPx() }.coerceAtLeast(1f)
    val maxPullPx = thresholdPx * 1.45f

    val currentEnabled by rememberUpdatedState(enabled)
    val currentOnTrigger by rememberUpdatedState(onTrigger)

    val pullOffset = remember { Animatable(0f) }
    var armed by remember { mutableStateOf(false) }
    var rawPullPx by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(enabled) {
        if (!enabled && pullOffset.value != 0f) {
            armed = false
            rawPullPx = 0f
            pullOffset.snapTo(0f)
        }
    }

    val connection = remember(edge, thresholdPx, maxPullPx, reducedMotion) {
        object : NestedScrollConnection {
            private var snapJob: kotlinx.coroutines.Job? = null

            private fun snapPull(damped: Float) {
                snapJob?.cancel()
                snapJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    pullOffset.snapTo(damped)
                }
            }

            private fun signedPullDelta(deltaY: Float): Float = when (edge) {
                DsOverscrollActionEdge.Top -> deltaY
                DsOverscrollActionEdge.Bottom -> -deltaY
            }

            private fun dampedPull(raw: Float): Float =
                DsPullTriggerPhysics.rubberBandDrag(
                    rawPx = raw,
                    thresholdPx = thresholdPx,
                    overpullLimitPx = (maxPullPx - thresholdPx).coerceAtLeast(1f),
                )

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!currentEnabled || source != NestedScrollSource.UserInput) return Offset.Zero
                val delta = signedPullDelta(available.y)
                if (delta < 0f && rawPullPx > 0f) {
                    val consumed = (-delta).coerceAtMost(rawPullPx)
                    rawPullPx = (rawPullPx - consumed).coerceAtLeast(0f)
                    val damped = dampedPull(rawPullPx)
                    val nowArmed = damped >= thresholdPx
                    if (nowArmed != armed) armed = nowArmed
                    snapPull(damped)
                    val yConsumed = when (edge) {
                        DsOverscrollActionEdge.Top -> -consumed
                        DsOverscrollActionEdge.Bottom -> consumed
                    }
                    return Offset(0f, yConsumed)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (!currentEnabled || source != NestedScrollSource.UserInput) return Offset.Zero
                val delta = signedPullDelta(available.y)
                if (delta > 0f) {
                    rawPullPx = (rawPullPx + delta).coerceAtMost(maxPullPx * 3.2f)
                    val damped = dampedPull(rawPullPx)
                    val nowArmed = damped >= thresholdPx
                    if (nowArmed && !armed) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                    armed = nowArmed
                    snapPull(damped)
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                snapJob?.cancel()
                snapJob = null
                if (rawPullPx > 0f || pullOffset.value > 0f) {
                    val shouldTrigger = currentEnabled && armed
                    rawPullPx = 0f
                    armed = false
                    if (shouldTrigger) {
                        currentOnTrigger()
                    }
                    if (reducedMotion) {
                        pullOffset.snapTo(0f)
                    } else {
                        pullOffset.animateTo(0f, animationSpec = Ios27Motion.pullTriggerReturnSpring())
                    }
                }
                return Velocity.Zero
            }
        }
    }

    val currentOffset = pullOffset.value
    val progress = (currentOffset / thresholdPx).coerceIn(0f, 1f)
    val contentShift = when (edge) {
        DsOverscrollActionEdge.Top -> currentOffset * 0.5f
        DsOverscrollActionEdge.Bottom -> -currentOffset * 0.5f
    }

    Box(modifier = modifier.nestedScroll(connection)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    if (!reducedMotion && abs(contentShift) > 0.5f) {
                        translationY = contentShift
                    }
                },
            content = content,
        )

        if (enabled && progress > 0.04f) {
            val alignment = if (edge == DsOverscrollActionEdge.Top) {
                Alignment.TopCenter
            } else {
                Alignment.BottomCenter
            }
            val overpull = DsPullTriggerPhysics.overpullFraction(
                visualOffsetPx = currentOffset,
                thresholdPx = thresholdPx,
                overpullLimitPx = (maxPullPx - thresholdPx).coerceAtLeast(1f),
            )
            val armedPopState = animateFloatAsState(
                targetValue = if (armed) 1f else 0f,
                animationSpec = Ios27Motion.pullTriggerArmPopSpring(reducedMotion),
                label = "overscroll_badge_armed_pop",
            )
            val (stretchY, squashX) = if (reducedMotion) 1f to 1f else DsPullTriggerPhysics.elasticStretch(progress, overpull)
            DsOverscrollActionBadge(
                progress = progress,
                armed = armed,
                armedPop = armedPopState.value,
                icon = icon,
                label = if (armed) armedLabel else idleLabel,
                modifier = Modifier
                    .align(alignment)
                    .padding(vertical = AgclioDesign.spacing.md)
                    .dsShadowSafeGraphicsLayer {
                        val badgeScale = if (reducedMotion) 1f else {
                            (0.86f + 0.12f * progress + 0.08f * armedPopState.value).coerceIn(0.82f, 1.16f)
                        }
                        alpha = (progress * 1.5f).coerceIn(0f, 1f)
                        scaleX = badgeScale * squashX
                        scaleY = badgeScale * stretchY
                    },
            )
        }
    }
}

@Composable
private fun DsOverscrollActionBadge(
    progress: Float,
    armed: Boolean,
    armedPop: Float,
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
) {
    val ringColor = if (armed) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)

    val isDark = com.agclio.theme.isAppInDarkTheme()
    Surface(
        modifier = modifier
            .dsSoftPopoverShadow(
                elevation = if (isDark) 10.dp else 12.dp,
                cornerRadius = 24.dp,
                isDark = isDark,
                alphaScale = 0.94f,
            )
            .dsSurfaceInnerRim(
                shape = CircleShape,
                tier = DsSurfaceRimTier.FLOATING,
                enabled = true,
            )
            .dsLiquidPullSpecularRim(
                intensity = 0.85f * armedPop.coerceIn(0f, 1f),
                isDark = isDark,
                capsule = true,
            ),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
        shadowElevation = AgclioDesign.elevation.flat,
    ) {
        Row(
            modifier = Modifier.padding(
                start = AgclioDesign.spacing.sm,
                end = AgclioDesign.spacing.md,
                top = AgclioDesign.spacing.xs,
                bottom = AgclioDesign.spacing.xs,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            Box(
                modifier = Modifier.size(28.dp),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val stroke = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
                    drawArc(
                        color = trackColor,
                        startAngle = -90f,
                        sweepAngle = 360f,
                        useCenter = false,
                        style = stroke,
                    )
                    drawArc(
                        color = ringColor,
                        startAngle = -90f,
                        sweepAngle = 360f * progress,
                        useCenter = false,
                        style = stroke,
                    )
                }
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = ringColor,
                    modifier = Modifier.size(16.dp),
                )
            }
            DsRollingText(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (armed) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                fontWeight = if (armed) FontWeight.SemiBold else FontWeight.Medium,
                direction = if (armed) 1 else -1,
            )
        }
    }
}

/**
 * Telegram-style synchronized container-morphing content host.
 *
 * Animates container height/width and content swap in a single critically damped [SizeTransform]
 * pass (`clip = true`, zero bounce) without stacking a redundant outer [animateContentSize].
 */
@Composable
fun <T> DsMorphingContent(
    targetState: T,
    modifier: Modifier = Modifier,
    direction: (from: T, to: T) -> Int = { _, _ -> 0 },
    style: DsMorphSwapStyle = DsMorphSwapStyle.SLIDE_MORPH,
    contentKey: (T) -> Any? = { it },
    contentAlignment: Alignment = Alignment.TopStart,
    label: String = "ds_morphing_content",
    content: @Composable AnimatedContentScope.(T) -> Unit,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    AnimatedContent(
        targetState = targetState,
        modifier = modifier.graphicsLayer { clip = false },
        transitionSpec = {
            when (style) {
                DsMorphSwapStyle.SLIDE_MORPH -> AppMotion.Transitions.morphSwap(
                    direction = direction(initialState, targetState),
                    reducedMotion = reducedMotion,
                )
                DsMorphSwapStyle.SCALE_MORPH -> AppMotion.Transitions.scaleMorphSwap(
                    reducedMotion = reducedMotion,
                )
            }
        },
        contentAlignment = contentAlignment,
        label = label,
        contentKey = contentKey,
    ) { state ->
        if (style == DsMorphSwapStyle.SCALE_MORPH) {
            DsMorphContentInteraction(
                active = contentKey(state) == contentKey(targetState),
            ) { content(state) }
        } else {
            content(state)
        }
    }
}

/**
 * Companion to [DsSlidingSelector] / [DsAdaptiveSlidingSelector]: automatically derives slide
 * direction from the selected tab order and morphs container bounds synchronously via
 * [DsMorphingContent].
 */
@Composable
fun <T> DsSegmentedContent(
    selected: T,
    indexOf: (T) -> Int,
    modifier: Modifier = Modifier,
    style: DsMorphSwapStyle = DsMorphSwapStyle.SLIDE_MORPH,
    contentKey: (T) -> Any? = { it },
    contentAlignment: Alignment = Alignment.TopStart,
    label: String = "ds_segmented_content",
    content: @Composable AnimatedContentScope.(T) -> Unit,
) {
    DsMorphingContent(
        targetState = selected,
        modifier = modifier,
        direction = { from, to -> indexOf(to).compareTo(indexOf(from)) },
        style = style,
        contentKey = contentKey,
        contentAlignment = contentAlignment,
        label = label,
        content = content,
    )
}

/**
 * In-place nested submenu host for [DsAnchoredPopup].
 *
 * Smoothly morphs the same glass popup container via [DsMorphingContent]'s single critically damped
 * [SizeTransform] and slides horizontally between menu levels without dismissing and re-opening a
 * second popup window.
 */
@Composable
fun <T> DsNestedPopupContent(
    targetState: T,
    isForward: (from: T, to: T) -> Boolean,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.(T) -> Unit,
) {
    DsMorphingContent(
        targetState = targetState,
        modifier = modifier,
        direction = { from, to -> if (isForward(from, to)) 1 else -1 },
        label = "ds_nested_popup_content",
    ) { state ->
        Column(modifier = Modifier.fillMaxWidth()) {
            content(state)
        }
    }
}

/** Compact back header row for second-level pages inside [DsNestedPopupContent]. */
@Composable
fun DsPopupBackHeader(
    title: String,
    onBack: () -> Unit,
) {
    DsActionItem(
        text = {
            Text(
                text = title,
                style = AgclioDesign.typography.rowTitle,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = {
            Icon(
                imageVector = DsRoundedIcons.Back,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        onClick = onBack,
    )
    DsHairlineDivider()
}

/**
 * Render-layer send-enter spring for user chat messages and in-turn supplement cards.
 *
 * Driven purely inside [graphicsLayer] so text never reflows mid-flight and list tail-anchoring
 * never fights layout height changes. Keeps [graphicsLayer] structurally present with identity
 * transforms when settled so flipping [animate] from true to false never detaches the render layer.
 */
@Composable
fun Modifier.dsMessageSendEnter(
    animate: Boolean,
    isSupplement: Boolean = false,
    onFinished: () -> Unit = {},
): Modifier {
    val reducedMotion = AgclioDesign.reducedMotion
    val latestOnFinished by rememberUpdatedState(onFinished)
    val shouldAnimate = animate && !reducedMotion

    val density = LocalDensity.current
    val spatialProgress = remember { Animatable(if (shouldAnimate) 0f else 1f) }
    val alphaProgress = remember { Animatable(if (shouldAnimate) 0f else 1f) }

    DisposableEffect(shouldAnimate) {
        onDispose {
            if (shouldAnimate) {
                latestOnFinished()
            }
        }
    }
    LaunchedEffect(shouldAnimate, animate, reducedMotion) {
        if (animate && reducedMotion) {
            spatialProgress.snapTo(1f)
            alphaProgress.snapTo(1f)
            latestOnFinished()
        } else if (shouldAnimate) {
            try {
                kotlinx.coroutines.coroutineScope {
                    launch {
                        spatialProgress.animateTo(
                            targetValue = 1f,
                            animationSpec = AppMotion.MessageEnter.springSpec(reducedMotion = false)
                        )
                    }
                    launch {
                        alphaProgress.animateTo(
                            targetValue = 1f,
                            animationSpec = AppMotion.MessageEnter.effectsAlphaSpec(reducedMotion = false)
                        )
                    }
                }
            } finally {
                latestOnFinished()
            }
        } else if (spatialProgress.value != 1f || alphaProgress.value != 1f) {
            spatialProgress.snapTo(1f)
            alphaProgress.snapTo(1f)
        }
    }

    val offsetXPx = with(density) { AppMotion.MessageEnter.BUBBLE_OFFSET_X_DP.dp.toPx() }
    val offsetYPx = with(density) {
        (if (isSupplement) AppMotion.MessageEnter.SUPPLEMENT_OFFSET_Y_DP else AppMotion.MessageEnter.BUBBLE_OFFSET_Y_DP).dp.toPx()
    }
    val offsetHeightFraction = if (isSupplement) AppMotion.MessageEnter.SUPPLEMENT_OFFSET_HEIGHT_FRACTION
        else AppMotion.MessageEnter.BUBBLE_OFFSET_HEIGHT_FRACTION
    val origin: TransformOrigin = if (isSupplement) {
        AppMotion.MessageEnter.SupplementOrigin
    } else {
        AppMotion.MessageEnter.BubbleOrigin
    }

    return this.graphicsLayer {
        val p = if (reducedMotion) 1f else spatialProgress.value
        val a = if (reducedMotion) 1f else alphaProgress.value.coerceIn(0f, 1f)
        val settled = !spatialProgress.isRunning && !alphaProgress.isRunning && p >= 0.999f && a >= 0.999f
        val bounds = size
        transformOrigin = origin
        if (settled || !bounds.isSpecified || bounds.width <= 0f || bounds.height <= 0f) {
            scaleX = 1f
            scaleY = 1f
            translationX = 0f
            translationY = 0f
            alpha = if (settled) 1f else a
        } else {
            val width = bounds.width
            val height = bounds.height
            val startScale = AppMotion.MessageEnter.startScale(width / density.density, height / density.density, isSupplement)
            val clamped = p.coerceIn(0f, 1.04f)
            val scale = startScale + (1f - startScale) * clamped
            scaleX = scale
            scaleY = scale
            translationX = if (isSupplement) 0f
                else minOf(offsetXPx, width * AppMotion.MessageEnter.BUBBLE_OFFSET_WIDTH_FRACTION) * (1f - p)
            translationY = minOf(offsetYPx, height * offsetHeightFraction) * (1f - p)
            alpha = a
        }
    }
}

/**
 * Render-layer choreographed entrance for Agent live status rows and streaming thinking blocks
 * that follow a newly sent user message.
 *
 * Keeps layout height reserved from frame 0 while awaiting [awaitPreviousBubble] for a crisp
 * two-beat cadence, then drives spatial motion and critically damped alpha on decoupled channels.
 */
@Composable
fun Modifier.dsAgentStatusEnter(
    animate: Boolean,
    enterKey: Any = Unit,
    awaitPreviousBubble: suspend () -> Unit = {},
    onFinished: () -> Unit = {},
): Modifier {
    val reducedMotion = AgclioDesign.reducedMotion
    val latestAwaitPreviousBubble by rememberUpdatedState(awaitPreviousBubble)
    val finishEntry = remember(enterKey) { onFinished }

    if (!animate || reducedMotion) {
        if (animate) {
            LaunchedEffect(enterKey) { finishEntry() }
        }
        return this
    }

    val density = LocalDensity.current
    val spatialProgress = remember(enterKey) { Animatable(0f) }
    val alphaProgress = remember(enterKey) { Animatable(0f) }

    DisposableEffect(enterKey) {
        onDispose { finishEntry() }
    }
    LaunchedEffect(enterKey) {
        try {
            kotlinx.coroutines.withTimeoutOrNull(AppMotion.MessageEnter.STATUS_RELAY_MAX_WAIT_MS) {
                latestAwaitPreviousBubble()
            }
            kotlinx.coroutines.coroutineScope {
                launch {
                    spatialProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = AppMotion.MessageEnter.statusSpringSpec(reducedMotion = false)
                    )
                }
                launch {
                    alphaProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = AppMotion.MessageEnter.effectsAlphaSpec(reducedMotion = false)
                    )
                }
            }
        } finally {
            finishEntry()
        }
    }

    val startScale = AppMotion.MessageEnter.STATUS_START_SCALE
    val offsetYPx = with(density) { AppMotion.MessageEnter.STATUS_OFFSET_Y_DP.dp.toPx() }

    return this.graphicsLayer {
        val p = spatialProgress.value
        val clamped = p.coerceAtLeast(0f)
        val scale = startScale + (1f - startScale) * clamped
        transformOrigin = AppMotion.MessageEnter.StatusOrigin
        scaleX = scale
        scaleY = scale
        translationY = offsetYPx * (1f - p)
        alpha = alphaProgress.value.coerceIn(0f, 1f)
    }
}
