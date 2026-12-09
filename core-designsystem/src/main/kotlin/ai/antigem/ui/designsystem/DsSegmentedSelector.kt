package ai.antigem.ui.designsystem

import androidx.compose.animation.core.snap

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.CapsuleSelectorStyle
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationEndReason
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onPlaced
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

/** Visual size presets; minimums grow with text and custom item content. */
enum class DsSlidingSelectorSize(val indicatorMinHeight: Dp, val inset: Dp, val verticalPadding: Dp) {
    Compact(32.dp, 3.dp, 4.dp),
    Standard(38.dp, 3.dp, 5.dp)
}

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
        DsSlidingSelectorStyle.Surface,
        DsSlidingSelectorStyle.HighContrast -> when (ThemeManager.capsuleSelectorStyle) {
            CapsuleSelectorStyle.MONOCHROME -> MaterialTheme.colorScheme.onSurface.copy(
                alpha = if (isAppInDarkTheme()) 0.075f else 0.065f
            )
            CapsuleSelectorStyle.SOFT_MIST -> if (isAppInDarkTheme()) {
                Color.Black.copy(alpha = 0.36f)
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.065f)
            }
        }
        DsSlidingSelectorStyle.Soft -> Color.Transparent
    },
    indicatorColor: Color = when (style) {
        DsSlidingSelectorStyle.Surface,
        DsSlidingSelectorStyle.HighContrast -> when (ThemeManager.capsuleSelectorStyle) {
            CapsuleSelectorStyle.MONOCHROME -> if (isAppInDarkTheme()) Color(0xFFF3F4F6) else Color(0xFF14161A)
            CapsuleSelectorStyle.SOFT_MIST -> if (isAppInDarkTheme()) {
                Color.White.copy(alpha = 0.18f)
            } else {
                Color.White
            }
        }
        DsSlidingSelectorStyle.Soft -> dsSoftSelectedFill()
    },
    indicatorBorderColor: Color = Color.Transparent,
    selectedContentColor: Color = when (style) {
        DsSlidingSelectorStyle.Surface,
        DsSlidingSelectorStyle.HighContrast -> when (ThemeManager.capsuleSelectorStyle) {
            CapsuleSelectorStyle.MONOCHROME -> if (isAppInDarkTheme()) Color(0xFF111827) else Color.White
            CapsuleSelectorStyle.SOFT_MIST -> if (isAppInDarkTheme()) Color.White else MaterialTheme.colorScheme.onSurface
        }
        DsSlidingSelectorStyle.Soft -> MaterialTheme.colorScheme.onSurface
    },
    unselectedContentColor: Color = MaterialTheme.colorScheme.onSurface.copy(
        alpha = if (isAppInDarkTheme()) 0.78f else 0.72f
    ),
    border: BorderStroke? = when (style) {
        DsSlidingSelectorStyle.Surface,
        DsSlidingSelectorStyle.HighContrast -> when (ThemeManager.capsuleSelectorStyle) {
            CapsuleSelectorStyle.MONOCHROME -> null
            CapsuleSelectorStyle.SOFT_MIST -> if (isAppInDarkTheme()) {
                BorderStroke(
                    width = AntiGemDesign.borders.hairline,
                    color = Color.White.copy(alpha = 0.06f)
                )
            } else {
                null
            }
        }
        DsSlidingSelectorStyle.Soft -> null
    },
    size: DsSlidingSelectorSize = DsSlidingSelectorSize.Standard,
    contentPadding: PaddingValues = PaddingValues(size.inset),
    itemSpacing: Dp = AntiGemDesign.spacing.xxs,
    itemContentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = size.verticalPadding),
    minItemHeight: Dp = size.indicatorMinHeight,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
    onSelectionSettled: ((T) -> Unit)? = null,
    onPreviewChange: ((T?) -> Unit)? = null,
    // Pending backend confirmation may temporarily lock gestures without dimming the control.
    interactionEnabled: Boolean = enabled,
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

    var isPressed by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var dragX by remember { mutableFloatStateOf(Float.NaN) }
    var previewValue by remember { mutableStateOf<T?>(null) }
    val currentPreviewChange by rememberUpdatedState(onPreviewChange)
    if (onPreviewChange != null) LaunchedEffect(previewValue) { currentPreviewChange?.invoke(previewValue) }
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
            hasInitializedIndicator = false
            indicatorLeft.snapTo(0f)
            indicatorRight.snapTo(0f)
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
            val finished = coroutineScope {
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
    val topInset = contentPadding.calculateTopPadding()
    val bottomInset = contentPadding.calculateBottomPadding()
    val hairlineWidth = AntiGemDesign.borders.hairline
    val isDark = isAppInDarkTheme()
    val onSurfaceColor = MaterialTheme.colorScheme.onSurface
    val isSoftMistGlass = (style == DsSlidingSelectorStyle.Surface || style == DsSlidingSelectorStyle.HighContrast) &&
        ThemeManager.capsuleSelectorStyle == CapsuleSelectorStyle.SOFT_MIST &&
        indicatorColor == (if (isDark) Color.White.copy(alpha = 0.18f) else Color.White)
    val shadowPaint = remember { Paint().apply { isAntiAlias = true } }

    // Selection is a control, not a glass card: always draw its indicator.
    Row(
        modifier = modifier
            .then(if (equalWidth) Modifier.fillMaxWidth() else Modifier)
            .clip(shape)
            .background(containerColor)
            .then(if (border != null) Modifier.border(border, shape) else Modifier)
            .selectableGroup()
            .systemGestureExclusion()
            .pointerInput(enabled, interactionEnabled, startInset) {
                if (!enabled || !interactionEnabled) return@pointerInput
                val startInsetPx = startInset.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (currentOptions.isEmpty()) return@awaitEachGesture
                    val velocityTracker = VelocityTracker()
                    velocityTracker.addPosition(down.uptimeMillis, down.position)
                    isPressed = true
                    pendingSettleTarget = null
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
                                    releaseVelocityX = (velocityTracker.calculateVelocity().x * 0.65f)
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
                val rect = slidingIndicatorRect(
                    this@drawBehind.size.width, this@drawBehind.size.height, position, startInset.toPx(), endInset.toPx(),
                    topInset.toPx(), bottomInset.toPx(), 2.dp.toPx() * morphProgress,
                    1.dp.toPx() * morphProgress + jellyCompressPx
                )
                if (rect != null) {
                    val rawLeft = rect.left
                    val drawTop = rect.top
                    val drawWidth = rect.width
                    val drawHeight = rect.height
                    val radiusPx = indicatorCornerRadius.toPx().coerceAtMost(drawHeight / 2f)
                    val corner = CornerRadius(radiusPx, radiusPx)

                    if (isSoftMistGlass) {
                        val shadowColor = if (isDark) {
                            Color.Black.copy(alpha = 0.42f).toArgb()
                        } else {
                            Color.Black.copy(alpha = 0.12f).toArgb()
                        }
                        val fillArgb = if (isDark) {
                            Color(0xFF36363D).toArgb()
                        } else {
                            Color.White.toArgb()
                        }
                        drawIntoCanvas { canvas ->
                            val fw = shadowPaint.asFrameworkPaint()
                            fw.color = fillArgb
                            fw.setShadowLayer(
                                (if (isDark) 5.dp else 4.dp).toPx(),
                                0f,
                                (if (isDark) 2.dp else 1.5.dp).toPx(),
                                shadowColor
                            )
                            canvas.nativeCanvas.drawRoundRect(
                                rawLeft,
                                drawTop,
                                rawLeft + drawWidth,
                                drawTop + drawHeight,
                                radiusPx,
                                radiusPx,
                                fw
                            )
                            fw.clearShadowLayer()
                        }
                    } else {
                        drawRoundRect(
                            color = indicatorColor,
                            topLeft = Offset(rawLeft, drawTop),
                            size = Size(drawWidth, drawHeight),
                            cornerRadius = corner
                        )
                    }
                    if (indicatorBorderColor.alpha > 0f) {
                        drawRoundRect(
                            color = indicatorBorderColor,
                            topLeft = Offset(rawLeft, drawTop),
                            size = Size(drawWidth, drawHeight),
                            cornerRadius = corner,
                            style = Stroke(width = hairlineWidth.toPx())
                        )
                    } else if (isSoftMistGlass) {
                        if (isDark) {
                            val pillRimBrush = Brush.verticalGradient(
                                0f to Color.White.copy(alpha = 0.20f),
                                0.5f to Color.White.copy(alpha = 0.06f),
                                1f to Color.Transparent,
                                startY = drawTop,
                                endY = drawTop + drawHeight
                            )
                            drawRoundRect(
                                brush = pillRimBrush,
                                topLeft = Offset(rawLeft, drawTop),
                                size = Size(drawWidth, drawHeight),
                                cornerRadius = corner,
                                style = Stroke(width = hairlineWidth.toPx())
                            )
                        } else {
                            drawRoundRect(
                                color = onSurfaceColor.copy(alpha = 0.05f),
                                topLeft = Offset(rawLeft, drawTop),
                                size = Size(drawWidth, drawHeight),
                                cornerRadius = corner,
                                style = Stroke(width = hairlineWidth.toPx())
                            )
                        }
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
                    if (itemEnabled) preferred else preferred.copy(alpha = AntiGemDesign.alpha.disabled),
                    minimum = if (itemEnabled) 4.5f else 3f
                )

                Box(
                    modifier = (if (equalWidth) Modifier.weight(1f) else Modifier)
                        .onPlaced { bounds[option.value] = it.boundsInParent() }
                        .then(if (minItemHeight > 0.dp) Modifier.heightIn(min = minItemHeight) else Modifier)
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
                        .padding(itemContentPadding),
                    contentAlignment = Alignment.Center
                ) {
                    if (itemContent != null) {
                        itemContent(option, isHighlighted, resolvedColor)
                    } else {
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
    val spacing = AntiGemDesign.spacing
    val equalPadding = spacing.sm
    val naturalPadding = spacing.md
    val longest = options.maxOfOrNull { option ->
        measurer.measure(option.label, style = textStyle, maxLines = 1, softWrap = false).size.width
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
            textStyle = textStyle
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
        size = DsSlidingSelectorSize.Standard,
        itemContentPadding = PaddingValues(horizontal = spacing.sm, vertical = DsSlidingSelectorSize.Standard.verticalPadding)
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
