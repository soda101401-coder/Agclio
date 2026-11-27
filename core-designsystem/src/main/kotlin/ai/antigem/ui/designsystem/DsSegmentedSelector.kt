package ai.antigem.ui.designsystem

import androidx.compose.animation.core.snap

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationEndReason
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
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

enum class DsSlidingSelectorStyle {
    /** Standard subtle track with elevated card indicator pill. */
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
    indicatorCornerRadius: Dp = AntiGemDesign.radii.pill,
    containerColor: Color = when (style) {
        DsSlidingSelectorStyle.Surface -> if (isAppInDarkTheme()) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.onSurface.copy(alpha = AntiGemDesign.alpha.subtleBg)
        }
        DsSlidingSelectorStyle.HighContrast -> MaterialTheme.colorScheme.surfaceVariant
        DsSlidingSelectorStyle.Soft -> Color.Transparent
    },
    indicatorColor: Color = when (style) {
        DsSlidingSelectorStyle.Surface -> dsGroupedCardColor()
        DsSlidingSelectorStyle.HighContrast -> dsHighContrastFill()
        DsSlidingSelectorStyle.Soft -> dsSoftSelectedFill()
    },
    indicatorBorderColor: Color = when (style) {
        DsSlidingSelectorStyle.Surface -> if (isAppInDarkTheme()) {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.22f)
        }
        DsSlidingSelectorStyle.HighContrast,
        DsSlidingSelectorStyle.Soft -> Color.Transparent
    },
    selectedContentColor: Color = when (style) {
        DsSlidingSelectorStyle.HighContrast -> dsOnHighContrastFill()
        DsSlidingSelectorStyle.Surface,
        DsSlidingSelectorStyle.Soft -> MaterialTheme.colorScheme.onSurface
    },
    unselectedContentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    border: BorderStroke? = null,
    contentPadding: PaddingValues = PaddingValues(AntiGemDesign.spacing.xs),
    itemSpacing: Dp = AntiGemDesign.spacing.xs,
    itemContentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
    minItemHeight: Dp = 0.dp,
    textStyle: TextStyle = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
    onSelectionSettled: ((T) -> Unit)? = null,
    onPreviewChange: ((T?) -> Unit)? = null,
    itemContent: (@Composable (option: DsSegmentOption<T>, isHighlighted: Boolean, contentColor: Color) -> Unit)? = null
) {
    val optionKeys = remember(options) { options.map { it.value } }
    val bounds = remember { mutableStateMapOf<T, Rect>() }
    LaunchedEffect(optionKeys) {
        val activeKeys = optionKeys.toSet()
        bounds.keys.toList().forEach { key ->
            if (key !in activeKeys) bounds.remove(key)
        }
    }

    val currentOptions by rememberUpdatedState(options)
    val currentSelected by rememberUpdatedState(selected)
    val currentSelect by rememberUpdatedState(onSelect)
    val currentOnSettled by rememberUpdatedState(onSelectionSettled)
    val reducedMotion = LocalReducedMotion.current
    val haptic = LocalHapticFeedback.current
    val layoutDirection = LocalLayoutDirection.current

    val indicator = remember {
        Animatable(
            initialValue = Offset.Zero,
            typeConverter = Offset.VectorConverter,
            visibilityThreshold = Offset(1.5f, 1.5f)
        )
    }
    var isPressed by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var dragX by remember { mutableFloatStateOf(Float.NaN) }
    var previewValue by remember { mutableStateOf<T?>(null) }
    val currentPreviewChange by rememberUpdatedState(onPreviewChange)
    LaunchedEffect(previewValue) { currentPreviewChange?.invoke(previewValue) }
    var pendingSettleTarget by remember { mutableStateOf<T?>(null) }
    var commitNonce by remember { mutableIntStateOf(0) }

    val morphProgress by animateFloatAsState(
        targetValue = if ((isPressed || dragging) && enabled && !reducedMotion) 1f else 0f,
        animationSpec = if (reducedMotion) snap() else AppMotion.Springs.pressFeedback(),
        label = "sliding_selector_morph"
    )

    val targetBounds = bounds[selected]
    LaunchedEffect(selected, targetBounds, dragging, reducedMotion, commitNonce) {
        if (dragging) return@LaunchedEffect
        if (targetBounds == null) {
            dragX = Float.NaN
            indicator.snapTo(Offset.Zero)
            return@LaunchedEffect
        }
        if (!dragX.isNaN()) {
            val orderedBounds = currentOptions.mapNotNull { bounds[it.value] }
            val startPos = segmentIndicatorAt(dragX, orderedBounds)
            if (startPos.y > 0f) {
                indicator.snapTo(startPos)
            }
            dragX = Float.NaN
        }
        val targetPosition = Offset(targetBounds.left, targetBounds.width)
        val shouldNotifySettled = pendingSettleTarget == selected
        if (reducedMotion || indicator.value.y == 0f) {
            indicator.snapTo(targetPosition)
            if (shouldNotifySettled) {
                pendingSettleTarget = null
                currentOnSettled?.invoke(selected)
            }
        } else {
            val result = indicator.animateTo(
                targetValue = targetPosition,
                animationSpec = AppMotion.Springs.snappy(reducedMotion = false)
            )
            if (result.endReason == AnimationEndReason.Finished && pendingSettleTarget == selected) {
                pendingSettleTarget = null
                currentOnSettled?.invoke(selected)
            }
        }
    }

    val startInset = contentPadding.calculateStartPadding(layoutDirection)
    val endInset = contentPadding.calculateEndPadding(layoutDirection)
    val topInset = contentPadding.calculateTopPadding()
    val bottomInset = contentPadding.calculateBottomPadding()
    val hairlineWidth = AntiGemDesign.borders.hairline

    Row(
        modifier = modifier
            .then(if (equalWidth) Modifier.fillMaxWidth() else Modifier)
            .clip(shape)
            .background(containerColor)
            .then(if (border != null) Modifier.border(border, shape) else Modifier)
            .selectableGroup()
            .pointerInput(enabled, optionKeys, startInset) {
                if (!enabled || optionKeys.isEmpty()) return@pointerInput
                val startInsetPx = startInset.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    isPressed = true
                    pendingSettleTarget = null
                    var lastPreview: T? = currentSelected
                    try {
                        val dragStart = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
                            change.consume()
                        }
                        if (dragStart == null) {
                            val upChange = currentEvent.changes.firstOrNull { it.id == down.id }
                            val movedDistance = upChange?.let { (it.position - down.position).getDistance() } ?: Float.MAX_VALUE
                            val isCleanTap = upChange != null &&
                                !upChange.pressed &&
                                !upChange.isConsumed &&
                                movedDistance <= viewConfiguration.touchSlop
                            if (isCleanTap) {
                                val tapInnerX = upChange.position.x - startInsetPx
                                val tapped = segmentAtPoint(tapInnerX, currentOptions, bounds)
                                if (tapped != null) {
                                    upChange.consume()
                                    if (tapped != currentSelected) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                    pendingSettleTarget = tapped
                                    commitNonce++
                                    if (tapped != currentSelected) {
                                        currentSelect(tapped)
                                    }
                                }
                            }
                        } else {
                            dragging = true
                            dragX = dragStart.position.x - startInsetPx
                            val initialPreview = nearestEnabledSegment(dragX, currentOptions, bounds)
                            previewValue = initialPreview
                            if (initialPreview != null && initialPreview != lastPreview) {
                                lastPreview = initialPreview
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            val completed = horizontalDrag(down.id) { change ->
                                change.consume()
                                dragX = change.position.x - startInsetPx
                                val nextPreview = nearestEnabledSegment(dragX, currentOptions, bounds)
                                if (nextPreview != null && nextPreview != lastPreview) {
                                    lastPreview = nextPreview
                                    previewValue = nextPreview
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                            val finalTarget = if (completed) {
                                nearestEnabledSegment(dragX, currentOptions, bounds)
                            } else {
                                null
                            }
                            previewValue = null
                            dragging = false
                            if (finalTarget != null) {
                                pendingSettleTarget = finalTarget
                                commitNonce++
                                if (finalTarget != currentSelected) {
                                    currentSelect(finalTarget)
                                }
                            }
                        }
                    } finally {
                        isPressed = false
                        dragging = false
                        previewValue = null
                    }
                }
            }
            .drawBehind {
                val orderedBounds = currentOptions.mapNotNull { bounds[it.value] }
                val position = if (dragX.isNaN()) indicator.value else segmentIndicatorAt(dragX, orderedBounds)
                if (position.y > 0f) {
                    val minLeft = startInset.toPx()
                    val maxRight = (size.width - endInset.toPx()).coerceAtLeast(minLeft)
                    val topPx = topInset.toPx()
                    val bottomPx = bottomInset.toPx()
                    val baseHeight = (size.height - topPx - bottomPx).coerceAtLeast(0f)

                    val outerLeft = minLeft + position.x
                    val stretchX = 2.dp.toPx() * morphProgress
                    val compressY = 1.dp.toPx() * morphProgress
                    val rawLeft = (outerLeft - stretchX).coerceIn(minLeft, maxRight)
                    val rawRight = (outerLeft + position.y + stretchX).coerceIn(rawLeft, maxRight)
                    val drawWidth = (rawRight - rawLeft).coerceAtLeast(0f)
                    val drawHeight = (baseHeight - compressY * 2f).coerceAtLeast(0f)
                    val drawTop = topPx + compressY
                    val radiusPx = indicatorCornerRadius.toPx().coerceAtMost(drawHeight / 2f)
                    val corner = CornerRadius(radiusPx, radiusPx)

                    drawRoundRect(
                        color = indicatorColor,
                        topLeft = Offset(rawLeft, drawTop),
                        size = Size(drawWidth, drawHeight),
                        cornerRadius = corner
                    )
                    if (indicatorBorderColor.alpha > 0f) {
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
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(itemSpacing)
    ) {
        options.forEach { option ->
            key(option.value) {
                val itemEnabled = enabled && option.enabled
                val isSelected = option.value == selected
                val isHighlighted by remember(option.value, selected, previewValue, indicator, bounds) {
                    derivedStateOf {
                        val activePreview = previewValue
                        if (activePreview != null) {
                            activePreview == option.value
                        } else {
                            val center = bounds[option.value]?.center?.x
                            val pos = indicator.value
                            if (center != null && pos.y > 0f) {
                                center >= pos.x && center <= pos.x + pos.y
                            } else {
                                option.value == selected
                            }
                        }
                    }
                }
                val itemFill = if (!isHighlighted) containerColor
                    else if (containerColor.alpha == 1f) indicatorColor.compositeOver(containerColor)
                    else indicatorColor
                val preferred = if (isHighlighted) selectedContentColor else unselectedContentColor
                val resolvedColor = dsReadableForeground(
                    itemFill,
                    if (itemEnabled) preferred else preferred.copy(alpha = AntiGemDesign.alpha.disabled),
                    minimum = if (itemEnabled) 4.5f else 3f
                )

                Box(
                    modifier = (if (equalWidth) Modifier.weight(1f) else Modifier)
                        .onGloballyPositioned { bounds[option.value] = it.boundsInParent() }
                        .then(if (minItemHeight > 0.dp) Modifier.heightIn(min = minItemHeight) else Modifier)
                        .semantics(mergeDescendants = true) {
                            this.selected = isSelected
                            this.role = Role.Tab
                            option.contentDescription?.let { this.contentDescription = it }
                            if (!itemEnabled) {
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
                        .padding(itemContentPadding),
                    contentAlignment = Alignment.Center
                ) {
                    if (itemContent != null) {
                        itemContent(option, isHighlighted, resolvedColor)
                    } else {
                        Text(
                            text = option.label,
                            style = textStyle,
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

/**
 * Segmented selector preset backed by [DsSlidingSelector], preserving accent-colored pill contrast
 * and standard touch-target sizing for settings and form controls.
 */
@Composable
fun <T> DsSegmentedSelector(
    options: List<Pair<T, String>>,
    selected: T,
    accent: Color,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    equalWidth: Boolean = true,
    enabled: Boolean = true
) {
    val spacing = AntiGemDesign.spacing
    val radii = AntiGemDesign.radii
    val onAccent = if (accent.luminance() > 0.179f) Color.Black else Color.White
    val segmentOptions = remember(options) {
        options.map { (value, label) -> DsSegmentOption(value = value, label = label) }
    }
    DsSlidingSelector(
        options = segmentOptions,
        selected = selected,
        onSelect = onSelect,
        modifier = modifier,
        enabled = enabled,
        equalWidth = equalWidth,
        shape = RoundedCornerShape(radii.md),
        indicatorCornerRadius = radii.sm,
        containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = AntiGemDesign.alpha.subtleBg),
        indicatorColor = accent,
        indicatorBorderColor = Color.Transparent,
        selectedContentColor = onAccent,
        unselectedContentColor = MaterialTheme.colorScheme.onSurface,
        contentPadding = PaddingValues(spacing.xs),
        itemSpacing = spacing.xs,
        itemContentPadding = PaddingValues(horizontal = spacing.sm, vertical = spacing.sm),
        minItemHeight = AntiGemDesign.sizes.touchTarget,
        textStyle = MaterialTheme.typography.labelMedium
    )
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
