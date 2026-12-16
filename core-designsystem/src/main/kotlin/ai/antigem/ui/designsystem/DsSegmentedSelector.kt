package ai.antigem.ui.designsystem

import androidx.compose.animation.core.snap
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.CapsuleSelectorStyle
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationEndReason
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs

@Immutable
data class DsSegmentOption<T>(
    val value: T,
    val label: String,
    val enabled: Boolean = true,
    val contentDescription: String? = null
)

/** Visual size presets; minimums grow with text and custom item content. */
enum class DsSlidingSelectorSize(val indicatorMinHeight: Dp, val inset: Dp, val verticalPadding: Dp) {
    Compact(32.dp, 3.dp, 4.dp),
    Standard(38.dp, 3.dp, 5.dp)
}

enum class DsSlidingSelectorStyle {
    /** Standard subtle track with a solid tonal indicator pill. */
    Surface,
    /** High-contrast track with solid monochrome indicator pill. */
    HighContrast,
    /** Borderless transparent track with soft neutral selected pill. */
    Soft
}

/**
 * Unified native Compose sliding segmented/capsule selector with continuous drag tracking,
 * measured-width interpolation, subtle press/drag morphing, spring snap, and haptic feedback.
 */
@Composable
fun <T> DsSlidingSelector(
    options: List<DsSegmentOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    style: DsSlidingSelectorStyle = DsSlidingSelectorStyle.Surface,
    enabled: Boolean = true,
    equalWidth: Boolean = false,
    shape: Shape = CircleShape,
    indicatorCornerRadius: Dp = AgclioDesign.radii.pill,
    containerColor: Color = when (style) {
        DsSlidingSelectorStyle.Surface,
        DsSlidingSelectorStyle.HighContrast -> when (ThemeManager.capsuleSelectorStyle) {
            CapsuleSelectorStyle.MONOCHROME -> MaterialTheme.colorScheme.onSurface.copy(
                alpha = if (isAppInDarkTheme()) 0.075f else 0.065f
            )
            CapsuleSelectorStyle.SOFT_MIST -> if (isAppInDarkTheme()) {
                MaterialTheme.colorScheme.scrim.copy(alpha = 0.24f)
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.065f)
            }
        }
        DsSlidingSelectorStyle.Soft -> Color.Transparent
    },
    indicatorColor: Color = when (style) {
        DsSlidingSelectorStyle.Surface,
        DsSlidingSelectorStyle.HighContrast -> when (ThemeManager.capsuleSelectorStyle) {
            CapsuleSelectorStyle.MONOCHROME -> dsHighContrastFill()
            CapsuleSelectorStyle.SOFT_MIST -> with(MaterialTheme.colorScheme) {
                if (isAppInDarkTheme()) {
                    lerp(surfaceContainerHigh, onSurface, 0.11f)
                } else {
                    lerp(surfaceContainerLow, surfaceContainerLowest, 0.50f)
                }
            }
        }
        DsSlidingSelectorStyle.Soft -> dsSoftSelectedFill()
    },
    indicatorBorderColor: Color = Color.Transparent,
    selectedContentColor: Color = when (style) {
        DsSlidingSelectorStyle.Surface,
        DsSlidingSelectorStyle.HighContrast -> when (ThemeManager.capsuleSelectorStyle) {
            CapsuleSelectorStyle.MONOCHROME -> dsOnHighContrastFill()
            CapsuleSelectorStyle.SOFT_MIST -> MaterialTheme.colorScheme.onSurface
        }
        DsSlidingSelectorStyle.Soft -> MaterialTheme.colorScheme.onSurface
    },
    unselectedContentColor: Color = if (
        style != DsSlidingSelectorStyle.Soft && ThemeManager.capsuleSelectorStyle == CapsuleSelectorStyle.SOFT_MIST
    ) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface.copy(
        alpha = if (isAppInDarkTheme()) 0.78f else 0.72f
    ),
    border: BorderStroke? = null,
    size: DsSlidingSelectorSize = DsSlidingSelectorSize.Standard,
    contentPadding: PaddingValues = PaddingValues(size.inset),
    itemSpacing: Dp = AgclioDesign.spacing.xxs,
    itemContentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = size.verticalPadding),
    minItemHeight: Dp = size.indicatorMinHeight,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
    onSelectionSettled: ((T) -> Unit)? = null,
    onPreviewChange: ((T?) -> Unit)? = null,
    // Pending backend confirmation may temporarily lock gestures without dimming the control.
    interactionEnabled: Boolean = enabled,
    dragToSelect: Boolean = true,
    // Opt-in: extend the actual gesture row and each tab’s semantics, not the painted track.
    minTouchHeight: Dp = 0.dp,
    itemContent: (@Composable (option: DsSegmentOption<T>, isHighlighted: Boolean, contentColor: Color) -> Unit)? = null
) {
    // Readers filter by currentOptions/selected, so never prune bounds asynchronously in a LaunchedEffect
    // (which can race with layout and leave an option unmeasured until the selector is recreated).
    val bounds = remember { mutableStateMapOf<T, Rect>() }

    val currentOptions by rememberUpdatedState(options)
    val currentSelected by rememberUpdatedState(selected)
    val measuredBounds by remember { derivedStateOf { currentOptions.mapNotNull { bounds[it.value] } } }
    val currentSelect by rememberUpdatedState(onSelect)
    val currentOnSettled by rememberUpdatedState(onSelectionSettled)
    val reducedMotion = LocalReducedMotion.current
    val haptic = LocalHapticFeedback.current
    val layoutDirection = LocalLayoutDirection.current

    val indicatorLeft = remember { Animatable(initialValue = 0f, visibilityThreshold = 0.5f) }
    val indicatorRight = remember { Animatable(initialValue = 0f, visibilityThreshold = 0.5f) }
    var hasInitializedIndicator by remember { mutableStateOf(false) }
    var releaseVelocityX by remember { mutableFloatStateOf(0f) }

    val leadSpring = remember { AppMotion.Springs.jellyLead() }
    val trailSpring = remember { AppMotion.Springs.jellyTrail() }
    val jellyScope = rememberCoroutineScope()
    val scaleXSpring = remember { AppMotion.Springs.capsuleStretchX() }
    val scaleYSpring = remember { AppMotion.Springs.capsuleStretchY() }
    val velocitySpring = remember { AppMotion.Springs.capsuleVelocity() }
    val pillScaleX = remember { Animatable(1f, 0.001f) }
    val pillScaleY = remember { Animatable(1f, 0.001f) }
    val dragVelocityAnim = remember { Animatable(0f, 0.01f) }

    var isPressed by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var dragX by remember { mutableFloatStateOf(Float.NaN) }
    var previewValue by remember { mutableStateOf<T?>(null) }
    val currentPreviewChange by rememberUpdatedState(onPreviewChange)
    if (onPreviewChange != null) LaunchedEffect(previewValue) { currentPreviewChange?.invoke(previewValue) }
    var pendingSettleTarget by remember { mutableStateOf<T?>(null) }
    var commitNonce by remember { mutableIntStateOf(0) }

    val morphProgressState = animateFloatAsState(
        targetValue = if ((isPressed || dragging) && enabled && !reducedMotion) 1f else 0f,
        animationSpec = AppMotion.Springs.pressFeedback(reducedMotion),
        label = "sliding_selector_morph"
    )

    val targetBounds = bounds[selected]
    LaunchedEffect(selected, targetBounds, dragging, reducedMotion, commitNonce) {
        if (dragging) return@LaunchedEffect
        if (targetBounds == null) {
            dragX = Float.NaN
            hasInitializedIndicator = false
            indicatorLeft.snapTo(0f)
            indicatorRight.snapTo(0f)
            pillScaleX.snapTo(1f)
            pillScaleY.snapTo(1f)
            dragVelocityAnim.snapTo(0f)
            return@LaunchedEffect
        }
        if (!dragX.isNaN()) {
            val startPos = segmentIndicatorAt(dragX, measuredBounds)
            if (startPos.y > 0f) {
                indicatorLeft.snapTo(startPos.x)
                indicatorRight.snapTo(startPos.x + startPos.y)
                hasInitializedIndicator = true
            }
            // A new drag may have started while snapTo was suspended.
            if (dragging) return@LaunchedEffect
            dragX = Float.NaN
        }
        val targetLeft = targetBounds.left
        val targetRight = targetBounds.right
        val shouldNotifySettled = pendingSettleTarget == selected
        if (reducedMotion || !hasInitializedIndicator) {
            releaseVelocityX = 0f
            dragVelocityAnim.snapTo(0f)
            pillScaleX.snapTo(1f)
            pillScaleY.snapTo(1f)
            indicatorLeft.snapTo(targetLeft)
            indicatorRight.snapTo(targetRight)
            hasInitializedIndicator = true
            if (shouldNotifySettled) {
                pendingSettleTarget = null
                currentOnSettled?.invoke(selected)
            }
        } else {
            val movingRight = targetLeft >= indicatorLeft.value
            val leftSpec = if (movingRight) trailSpring else leadSpring
            val rightSpec = if (movingRight) leadSpring else trailSpring
            val initVel = releaseVelocityX
            releaseVelocityX = 0f
            val isMoving = abs(targetLeft - indicatorLeft.value) > 1f ||
                abs(targetRight - indicatorRight.value) > 1f
            val finished = coroutineScope {
                if (isMoving) {
                    launch { pillScaleX.animateTo(1.07f, scaleXSpring) }
                    launch { pillScaleY.animateTo(1.16f, scaleYSpring) }
                }
                if (dragVelocityAnim.value != 0f) {
                    launch { dragVelocityAnim.animateTo(0f, velocitySpring) }
                }
                val leftJob = async {
                    indicatorLeft.animateTo(
                        targetValue = targetLeft,
                        animationSpec = leftSpec,
                        initialVelocity = initVel
                    )
                }
                val rightJob = async {
                    indicatorRight.animateTo(
                        targetValue = targetRight,
                        animationSpec = rightSpec,
                        initialVelocity = initVel
                    )
                }
                val lRes = leftJob.await()
                val rRes = rightJob.await()
                if (!isPressed && !dragging) {
                    launch { pillScaleX.animateTo(1f, scaleXSpring) }
                    launch { pillScaleY.animateTo(1f, scaleYSpring) }
                }
                lRes.endReason == AnimationEndReason.Finished &&
                    rRes.endReason == AnimationEndReason.Finished
            }
            if (finished && pendingSettleTarget == selected) {
                pendingSettleTarget = null
                currentOnSettled?.invoke(selected)
            }
        }
    }

    val startInset = contentPadding.calculateStartPadding(layoutDirection)
    val endInset = contentPadding.calculateEndPadding(layoutDirection)
    val touchOutset = ((minTouchHeight - minItemHeight - contentPadding.calculateTopPadding() -
        contentPadding.calculateBottomPadding()) / 2).coerceAtLeast(0.dp)
    val topInset = contentPadding.calculateTopPadding() + touchOutset
    val bottomInset = contentPadding.calculateBottomPadding() + touchOutset
    val extendTargets = touchOutset > 0.dp
    val rowPadding = if (extendTargets) PaddingValues(start = startInset, end = endInset) else contentPadding
    val hairlineWidth = AgclioDesign.borders.hairline
    val isDark = isAppInDarkTheme()
    val outerInteraction = rememberDsGlassInteraction()
    // 3-layer SimpMusic-style Q-弹 capsule:
    // 1) clipped track with finger-following glow, 2) unclipped elastic blob that bulges on press,
    // 3) crisp icons/labels on top.
    Box(
        modifier = modifier
            .then(if (equalWidth) Modifier.fillMaxWidth() else Modifier)
            .then(
                if (!reducedMotion && enabled && interactionEnabled) {
                    Modifier
                        .graphicsLayer {
                            val s = 1f + 0.03f * outerInteraction.pressProgress
                            scaleX = s
                            scaleY = s
                        }
                        .pointerInput(outerInteraction) { outerInteraction.detectPress(this, ignoreConsumed = true) }
                } else {
                    Modifier
                }
            )
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .then(if (extendTargets) Modifier.padding(vertical = touchOutset) else Modifier)
                .clip(shape)
                .background(containerColor)
                .then(if (border != null) Modifier.border(border, shape) else Modifier)
        )
        Row(
            modifier = Modifier
                .then(if (equalWidth) Modifier.fillMaxWidth() else Modifier)
                .selectableGroup()
            .systemGestureExclusion()
            .pointerInput(enabled, interactionEnabled, startInset, dragToSelect, reducedMotion) {
                if (!enabled || !interactionEnabled) return@pointerInput
                val startInsetPx = startInset.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (currentOptions.isEmpty()) return@awaitEachGesture
                    val velocityTracker = VelocityTracker()
                    velocityTracker.addPosition(down.uptimeMillis, down.position)
                    isPressed = true
                    pendingSettleTarget = null
                    if (!reducedMotion) {
                        jellyScope.launch {
                            launch { pillScaleX.animateTo(1.07f, scaleXSpring) }
                            launch { pillScaleY.animateTo(1.18f, scaleYSpring) }
                        }
                    }
                    val selectedBounds = bounds[currentSelected]
                    val downX = down.position.x - startInsetPx
                    val visibleIndicator = if (dragX.isNaN()) {
                        val l = indicatorLeft.value
                        val r = indicatorRight.value
                        Offset(l, (r - l).coerceAtLeast(0f))
                    } else segmentIndicatorAt(dragX, measuredBounds)
                    val pressedIndicator = (visibleIndicator.y > 0f &&
                        downX in visibleIndicator.x..(visibleIndicator.x + visibleIndicator.y)) ||
                        (selectedBounds != null && downX in selectedBounds.left..selectedBounds.right)
                    val touchSlop = viewConfiguration.touchSlop
                    // Grabbing the pill should feel immediate; other areas keep normal tap slop.
                    val horizontalSlop = if (pressedIndicator) touchSlop * 0.5f else touchSlop
                    var tapAllowed = true
                    var lastPreview: T? = currentSelected
                    var committed = false
                    fun commitSelection(target: T?) {
                        if (target == null) return
                        committed = true
                        pendingSettleTarget = target
                        commitNonce++
                        if (target != currentSelected) currentSelect(target)
                    }
                    try {
                        while (true) {
                            // Resolve direction before ancestor scrollables consume the Main pass.
                            // Once horizontal ownership is acquired, keep it until release.
                            val change = awaitPointerEvent(PointerEventPass.Initial).changes
                                .firstOrNull { it.id == down.id }
                            if (change == null) {
                                if (dragging) {
                                    val fallback = previewValue ?: if (!dragX.isNaN()) {
                                        nearestEnabledSegment(dragX, currentOptions, bounds)
                                    } else null
                                    commitSelection(fallback)
                                }
                                break
                            }
                            if (change.isConsumed && (dragging || !pressedIndicator)) {
                                if (dragging) {
                                    val fallback = previewValue ?: if (!dragX.isNaN()) {
                                        nearestEnabledSegment(dragX, currentOptions, bounds)
                                    } else null
                                    commitSelection(fallback)
                                }
                                break
                            }
                            if (!change.pressed) {
                                val target = if (dragging) {
                                    change.consume()
                                    velocityTracker.addPosition(change.uptimeMillis, change.position)
                                    val rawVelX = velocityTracker.calculateVelocity().x.takeIf { it.isFinite() } ?: 0f
                                    releaseVelocityX = (rawVelX * 0.65f)
                                        .coerceIn(-1800f, 1800f)
                                    dragX = change.position.x - startInsetPx
                                    nearestEnabledSegment(dragX, currentOptions, bounds) ?: previewValue
                                } else {
                                    releaseVelocityX = 0f
                                    // A tap still respects child gesture consumption in Main.
                                    val up = awaitPointerEvent(PointerEventPass.Main).changes
                                        .firstOrNull { it.id == down.id } ?: change
                                    if (tapAllowed && !up.isConsumed &&
                                        (up.position - down.position).getDistance() <= touchSlop
                                    ) {
                                        segmentAtPoint(up.position.x - startInsetPx, currentOptions, bounds)
                                            ?.also {
                                                up.consume()
                                                if (it != currentSelected) {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                }
                                            }
                                    } else null
                                }
                                commitSelection(target)
                                break
                            }
                            if (!dragging) {
                                val delta = change.position - down.position
                                if (!dragToSelect) {
                                    if (delta.getDistance() > touchSlop) {
                                        tapAllowed = false
                                        break
                                    }
                                    val observed = awaitPointerEvent(PointerEventPass.Final).changes
                                        .firstOrNull { it.id == down.id } ?: break
                                    if (observed.isConsumed) {
                                        tapAllowed = false
                                        break
                                    }
                                    continue
                                }
                                val dx = abs(delta.x)
                                val dy = abs(delta.y)
                                val yieldToVertical = if (pressedIndicator) {
                                    dy >= touchSlop * 1.5f && dy > dx * 1.5f
                                } else {
                                    dy >= touchSlop && dy > dx
                                }
                                if (yieldToVertical) break
                                val claimHorizontal = if (pressedIndicator) {
                                    dx >= horizontalSlop && dx >= dy * 0.7f
                                } else {
                                    dx >= horizontalSlop && dx >= dy
                                }
                                if (claimHorizontal) {
                                    dragging = true
                                } else {
                                    if (delta.getDistance() > touchSlop) tapAllowed = false
                                    val observed = awaitPointerEvent(PointerEventPass.Final).changes
                                        .firstOrNull { it.id == down.id } ?: break
                                    if (observed.isConsumed) {
                                        tapAllowed = false
                                        // A parent stopping an in-progress scroll can consume
                                        // small movements before direction is clear. A pill grip
                                        // can still claim a subsequent clearly horizontal move.
                                        if (!pressedIndicator) break
                                    }
                                    continue
                                }
                            }
                            change.consume()
                            velocityTracker.addPosition(change.uptimeMillis, change.position)
                            if (!reducedMotion && this@pointerInput.size.width > 0) {
                                val rawVelX = velocityTracker.calculateVelocity().x.takeIf { it.isFinite() } ?: 0f
                                val normVelocity = (rawVelX / this@pointerInput.size.width.toFloat())
                                    .coerceIn(-4f, 4f)
                                jellyScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                    dragVelocityAnim.snapTo(normVelocity)
                                }
                            }
                            dragX = change.position.x - startInsetPx
                            val nextPreview = nearestEnabledSegment(dragX, currentOptions, bounds)
                            previewValue = nextPreview
                            if (nextPreview != null && nextPreview != lastPreview) {
                                lastPreview = nextPreview
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                    } finally {
                        isPressed = false
                        dragging = false
                        previewValue = null
                        if (!committed) dragX = Float.NaN
                        if (!reducedMotion) {
                            jellyScope.launch {
                                launch { dragVelocityAnim.animateTo(0f, velocitySpring) }
                                if (!committed) {
                                    launch { pillScaleX.animateTo(1f, scaleXSpring) }
                                    launch { pillScaleY.animateTo(1f, scaleYSpring) }
                                }
                            }
                        }
                    }
                }
            }
            .drawBehind {
                // Spring settling already holds the measured position. Only a live drag
                // needs neighboring bounds for continuous width interpolation.
                val x = dragX
                val position = if (x.isNaN()) {
                    val l = indicatorLeft.value
                    val r = indicatorRight.value
                    val clampedLeft = minOf(l, r)
                    val clampedWidth = (maxOf(l, r) - clampedLeft).coerceAtLeast(0f)
                    Offset(clampedLeft, clampedWidth)
                } else {
                    segmentIndicatorAt(x, measuredBounds)
                }
                val restWidth = targetBounds?.width?.takeIf { it > 0f } ?: position.y
                val stretchRatio = if (!reducedMotion && restWidth > 0f) {
                    ((position.y - restWidth) / restWidth).coerceIn(0f, 0.45f)
                } else 0f
                val jellyCompressPx = 2.2.dp.toPx() * stretchRatio
                val morphProgress = morphProgressState.value
                val rect = slidingIndicatorRect(
                    this@drawBehind.size.width, this@drawBehind.size.height, position, startInset.toPx(), endInset.toPx(),
                    topInset.toPx(), bottomInset.toPx(), 2.dp.toPx() * morphProgress,
                    1.dp.toPx() * morphProgress + jellyCompressPx
                )
                if (rect != null) {
                    val velFactor = if (reducedMotion) 0f else (dragVelocityAnim.value / 10f)
                    val dynScaleX = if (reducedMotion) 1f else {
                        pillScaleX.value / (1f - (velFactor * 0.75f).coerceIn(-0.20f, 0.20f))
                    }
                    val dynScaleY = if (reducedMotion) 1f else {
                        pillScaleY.value * (1f - (velFactor * 0.25f).coerceIn(-0.16f, 0.16f))
                    }
                    val liftProgress = if (reducedMotion) 0f else {
                        ((pillScaleY.value - 1f) / 0.18f).coerceIn(0f, 1f)
                    }
                    val maxTrackRight = (this@drawBehind.size.width - endInset.toPx()).coerceAtLeast(startInset.toPx())
                    val bulgeMarginX = 3.dp.toPx() * liftProgress
                    val scaledW = (rect.width * dynScaleX)
                        .coerceAtMost((maxTrackRight - startInset.toPx()) + bulgeMarginX * 2f)
                    // Unclipped vertical bulge so the active blob breathes out of the capsule row on press.
                    val scaledH = rect.height * dynScaleY
                    val minLeft = startInset.toPx() - bulgeMarginX
                    val maxLeft = (maxTrackRight + bulgeMarginX - scaledW).coerceAtLeast(minLeft)
                    val rawLeft = (rect.center.x - scaledW / 2f).coerceIn(minLeft, maxLeft)
                    val drawTop = rect.center.y - scaledH / 2f
                    val drawWidth = scaledW
                    val drawHeight = scaledH
                    val radiusPx = indicatorCornerRadius.toPx().coerceAtMost(drawHeight / 2f)
                    val corner = CornerRadius(radiusPx, radiusPx)

                    if (liftProgress > 0.01f) {
                        val haloPad = 2.dp.toPx() * liftProgress
                        drawRoundRect(
                            color = Color.Black.copy(alpha = (if (isDark) 0.24f else 0.10f) * liftProgress),
                            topLeft = Offset(rawLeft - haloPad * 0.5f, drawTop + 1.5.dp.toPx() * liftProgress),
                            size = Size(drawWidth + haloPad, drawHeight + haloPad),
                            cornerRadius = CornerRadius(radiusPx + haloPad * 0.5f, radiusPx + haloPad * 0.5f)
                        )
                    }
                    drawRoundRect(
                        color = indicatorColor,
                        topLeft = Offset(rawLeft, drawTop),
                        size = Size(drawWidth, drawHeight),
                        cornerRadius = corner
                    )
                    if (liftProgress > 0.01f) {
                        val primaryAlpha = (if (isDark) 0.72f else 0.90f) * liftProgress
                        val secondaryAlpha = (if (isDark) 0.44f else 0.60f) * liftProgress
                        val midAlpha = (if (isDark) 0.04f else 0.06f) * liftProgress
                        val rimBrush = Brush.linearGradient(
                            0.00f to Color.White.copy(alpha = primaryAlpha),
                            0.24f to Color.White.copy(alpha = primaryAlpha * 0.22f),
                            0.48f to Color.White.copy(alpha = midAlpha),
                            0.54f to Color.White.copy(alpha = midAlpha),
                            0.78f to Color.White.copy(alpha = secondaryAlpha * 0.26f),
                            1.00f to Color.White.copy(alpha = secondaryAlpha),
                            start = Offset(rawLeft, drawTop),
                            end = Offset(rawLeft + drawWidth, drawTop + drawHeight),
                        )
                        drawRoundRect(
                            brush = rimBrush,
                            topLeft = Offset(rawLeft, drawTop),
                            size = Size(drawWidth, drawHeight),
                            cornerRadius = corner,
                            style = Stroke(width = 1.15.dp.toPx())
                        )
                    } else if (indicatorBorderColor.alpha > 0f) {
                        drawRoundRect(
                            color = indicatorBorderColor,
                            topLeft = Offset(rawLeft, drawTop),
                            size = Size(drawWidth, drawHeight),
                            cornerRadius = corner,
                            style = Stroke(width = hairlineWidth.toPx())
                        )
                    }
                }
            }
            .padding(rowPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(itemSpacing)
    ) {
        options.forEach { option ->
            key(option.value) {
                val itemEnabled = enabled && option.enabled
                val isSelected = option.value == selected
                val isHighlighted by remember(option.value, selected, indicatorLeft, indicatorRight, bounds) {
                    derivedStateOf {
                        val activePreview = previewValue
                        if (activePreview != null) {
                            activePreview == option.value
                        } else {
                            val center = bounds[option.value]?.center?.x
                            val l = minOf(indicatorLeft.value, indicatorRight.value)
                            val r = maxOf(indicatorLeft.value, indicatorRight.value)
                            if (center != null && r > l) {
                                center >= l && center <= r
                            } else {
                                option.value == selected
                            }
                        }
                    }
                }
                val trackFill = if (containerColor.alpha < 1f) {
                    containerColor.compositeOver(MaterialTheme.colorScheme.surface)
                } else containerColor
                val itemFill = if (!isHighlighted) trackFill
                    else if (indicatorColor.alpha < 1f) indicatorColor.compositeOver(trackFill)
                    else indicatorColor
                val preferred = if (isHighlighted) selectedContentColor else unselectedContentColor
                val resolvedColor = dsReadableForeground(
                    itemFill,
                    if (itemEnabled) preferred else preferred.copy(alpha = AgclioDesign.alpha.disabled),
                    minimum = if (itemEnabled) 4.5f else 3f
                )

                Box(
                    modifier = (if (equalWidth) Modifier.weight(1f) else Modifier)
                        .onPlaced { bounds[option.value] = it.boundsInParent() }
                        .then(if (extendTargets) Modifier.heightIn(min = minTouchHeight)
                            else if (minItemHeight > 0.dp) Modifier.heightIn(min = minItemHeight) else Modifier)
                        .semantics(mergeDescendants = true) {
                            this.selected = isSelected
                            this.role = Role.Tab
                            option.contentDescription?.let { this.contentDescription = it }
                            if (!itemEnabled || !interactionEnabled) {
                                disabled()
                            } else {
                                onClick(label = option.label) {
                                    if (option.value != currentSelected) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                    pendingSettleTarget = option.value
                                    commitNonce++
                                    if (option.value != currentSelected) {
                                        currentSelect(option.value)
                                    }
                                    true
                                }
                            }
                        }
                        .then(if (extendTargets) Modifier.padding(top = topInset, bottom = bottomInset) else Modifier)
                        .padding(itemContentPadding),
                    contentAlignment = Alignment.Center
                ) {
                    if (itemContent != null) {
                        itemContent(option, isHighlighted, resolvedColor)
                    } else {
                        Box(contentAlignment = Alignment.Center) {
                            // Reserve SemiBold width so fontWeight transitions never shift bounds mid-spring.
                            Text(
                                text = option.label,
                                style = textStyle.copy(fontWeight = FontWeight.SemiBold),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.alpha(0f).clearAndSetSemantics { }
                            )
                            Text(
                                text = option.label,
                                style = textStyle.copy(
                                    fontWeight = if (isHighlighted) {
                                        FontWeight.SemiBold
                                    } else {
                                        FontWeight.Medium
                                    }
                                ),
                                color = resolvedColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
        }
    }
}

/** Fit the same text, padding and spacing that the selector actually renders.
 * Long labels retain their natural width and scroll instead of being truncated.
 */
@Composable
fun <T> DsAdaptiveSlidingSelector(
    options: List<DsSegmentOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    style: DsSlidingSelectorStyle = DsSlidingSelectorStyle.HighContrast,
    size: DsSlidingSelectorSize = DsSlidingSelectorSize.Standard,
    enabled: Boolean = true,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val spacing = AgclioDesign.spacing
    val equalPadding = spacing.sm
    val naturalPadding = spacing.md
    val measureStyle = textStyle.copy(fontWeight = FontWeight.SemiBold)
    val longest = options.maxOfOrNull { option ->
        measurer.measure(option.label, style = measureStyle, maxLines = 1, softWrap = false).size.width
    } ?: 0
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val equalWidth = dsEqualSegmentsWidth(
            count = options.size,
            longestLabel = with(density) { longest.toDp() },
            horizontalPadding = equalPadding,
            inset = size.inset,
            itemSpacing = spacing.xxs
        ) <= maxWidth
        DsSlidingSelector(
            options = options,
            selected = selected,
            onSelect = onSelect,
            modifier = if (equalWidth) Modifier.fillMaxWidth() else Modifier.horizontalScroll(rememberScrollState()),
            style = style,
            enabled = enabled,
            equalWidth = equalWidth,
            size = size,
            itemSpacing = spacing.xxs,
            itemContentPadding = PaddingValues(horizontal = if (equalWidth) equalPadding else naturalPadding, vertical = size.verticalPadding),
            textStyle = textStyle,
            dragToSelect = equalWidth
        )
    }
}

internal fun dsEqualSegmentsWidth(count: Int, longestLabel: Dp, horizontalPadding: Dp, inset: Dp, itemSpacing: Dp): Dp =
    (longestLabel + horizontalPadding * 2) * count + inset * 2 + itemSpacing * (count - 1).coerceAtLeast(0)

/** Geometry for the solid moving indicator. */
private fun slidingIndicatorRect(
    width: Float, height: Float, position: Offset,
    start: Float, end: Float, top: Float, bottom: Float,
    stretch: Float, compress: Float
): Rect? {
    if (position.y <= 0f) return null
    val maxRight = (width - end).coerceAtLeast(start)
    val left = (start + position.x - stretch).coerceIn(start, maxRight)
    val right = (start + position.x + position.y + stretch).coerceIn(left, maxRight)
    val drawTop = top + compress
    val drawHeight = (height - top - bottom - compress * 2f).coerceAtLeast(0f)
    if (right <= left || drawHeight <= 0f) return null
    return Rect(left, drawTop, right, drawTop + drawHeight)
}

/** The indicator interpolates between the measured edges of neighboring options. */
internal fun segmentIndicatorAt(x: Float, bounds: Collection<Rect>): Offset {
    var left: Rect? = null
    var right: Rect? = null
    for (rect in bounds) {
        val center = rect.center.x
        if (center <= x) {
            if (left == null || center > left.center.x) left = rect
        } else if (right == null || center < right.center.x) {
            right = rect
        }
    }
    if (left == null || right == null) {
        val edge = left ?: right ?: return Offset.Zero
        return Offset(edge.left, edge.width)
    }
    val span = right.center.x - left.center.x
    if (span <= 0f) return Offset(left.left, left.width)
    val fraction = ((x - left.center.x) / span).coerceIn(0f, 1f)
    return Offset(
        left.left + (right.left - left.left) * fraction,
        left.width + (right.width - left.width) * fraction
    )
}

/** Resolves the nearest enabled option center to [x], ignoring disabled or unmeasured options. */
internal fun <T> nearestEnabledSegment(
    x: Float,
    options: List<DsSegmentOption<T>>,
    bounds: Map<T, Rect>
): T? {
    var bestValue: T? = null
    var bestDistance = Float.POSITIVE_INFINITY
    for (option in options) {
        if (!option.enabled) continue
        val rect = bounds[option.value] ?: continue
        val distance = abs(rect.center.x - x)
        if (distance < bestDistance) {
            bestDistance = distance
            bestValue = option.value
        }
    }
    return bestValue
}

/** Resolves a tap at [x]: prefers an enabled option directly hit, falling back to nearest enabled. */
internal fun <T> segmentAtPoint(
    x: Float,
    options: List<DsSegmentOption<T>>,
    bounds: Map<T, Rect>
): T? {
    for (option in options) {
        val rect = bounds[option.value] ?: continue
        if (x >= rect.left && x <= rect.right) {
            return if (option.enabled) option.value else null
        }
    }
    return nearestEnabledSegment(x, options, bounds)
}
