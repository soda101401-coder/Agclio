package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.LocalReducedMotion
import com.agclio.theme.isAppInDarkTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Tactile iOS / prism_ui-inspired switch with mid-toggle stretch, horizontal drag tracking,
 * and an overhanging refractive liquid-glass lens thumb on press/drag/tap when Liquid Glass is active.
 */
@Composable
internal fun DsLiquidSwitchImpl(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val reducedMotion = LocalReducedMotion.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val scope = rememberCoroutineScope()

    val currentChecked by rememberUpdatedState(checked)
    val currentOnChange by rememberUpdatedState(onCheckedChange)
    val interactive = enabled && onCheckedChange != null
    val alphaScale = if (enabled) 1f else AgclioDesign.alpha.disabled

    val toggleAnim = remember { Animatable(if (checked) 1f else 0f) }
    val liftAnim = remember { Animatable(0f) }
    var dragging by remember { mutableStateOf(false) }
    var tapLiftJob by remember { mutableStateOf<Job?>(null) }

    fun triggerTapLift() {
        if (reducedMotion) return
        tapLiftJob?.cancel()
        tapLiftJob = scope.launch {
            launch {
                liftAnim.animateTo(1f, AppMotion.LiquidGlassControls.switchLift)
            }
            delay(200L)
            liftAnim.animateTo(0f, AppMotion.LiquidGlassControls.liftReturn)
        }
    }

    fun activate() {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        triggerTapLift()
        currentOnChange?.invoke(!currentChecked)
    }

    LaunchedEffect(checked, dragging, reducedMotion) {
        if (dragging) return@LaunchedEffect
        val target = if (checked) 1f else 0f
        if (toggleAnim.value == target) return@LaunchedEffect
        if (reducedMotion) {
            toggleAnim.snapTo(target)
        } else {
            if (interactive && kotlin.math.abs(toggleAnim.value - target) > 0.5f) {
                triggerTapLift()
            }
            toggleAnim.animateTo(
                targetValue = target,
                animationSpec = AppMotion.LiquidGlassControls.switchSettle
            )
        }
    }

    val useGlassLift = dsMaterialUsesGlassControlLift(reducedMotion)
    val useFrostedLift = dsMaterialUsesFrostedControlLift(reducedMotion)

    val thumbGeometry = remember(useGlassLift) { if (useGlassLift) SlidingPillGeometry() else null }
    val backdrop = if (useGlassLift) rememberLayerBackdrop() else null
    val isGlassLifted by remember(useGlassLift) {
        derivedStateOf { useGlassLift && liftAnim.value > 0.001f }
    }

    val checkedTrack = dsHighContrastFill()
    val uncheckedTrack = colors.onSurface.copy(alpha = AgclioDesign.alpha.emphasisBorder)
    val checkedThumb = dsOnHighContrastFill()
    val uncheckedThumb = if (isDark) colors.onSurface else colors.surface

    val trackW = 52.dp
    val trackH = 32.dp
    val touchW = 60.dp
    val touchH = 44.dp

    Box(
        modifier = modifier
            .size(width = touchW, height = touchH)
            .semantics(mergeDescendants = true) {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
                if (!interactive) {
                    disabled()
                } else {
                    onClick {
                        activate()
                        true
                    }
                }
            }
            .dsLiquidSwitchKeyboard(interactive, ::activate)
            .pointerInput(interactive, rtl, reducedMotion) {
                if (!interactive) return@pointerInput
                val travelPx = with(density) { (trackW - trackH).toPx() }.coerceAtLeast(1f)
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    tapLiftJob?.cancel()
                    if (!reducedMotion) {
                        scope.launch {
                            liftAnim.animateTo(1f, AppMotion.LiquidGlassControls.switchLift)
                        }
                    }
                    var isDrag = false
                    var scheduledTapLift = false
                    var dragValue = toggleAnim.value
                    var lastHalf = dragValue >= 0.5f
                    var lastX = down.position.x
                    try {
                        while (true) {
                            val change = awaitPointerEvent(PointerEventPass.Initial).changes
                                .firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                if (isDrag) {
                                    change.consume()
                                    val want = dragValue >= 0.5f
                                    dragging = false
                                    if (want != currentChecked) {
                                        currentOnChange?.invoke(want)
                                    }
                                    scope.launch {
                                        toggleAnim.animateTo(
                                            if (currentChecked) 1f else 0f,
                                            AppMotion.LiquidGlassControls.switchSettle
                                        )
                                    }
                                } else {
                                    val dist = (change.position - down.position).getDistance()
                                    if (dist <= touchSlop && !change.isConsumed) {
                                        change.consume()
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        scheduledTapLift = true
                                        triggerTapLift()
                                        currentOnChange?.invoke(!currentChecked)
                                    }
                                }
                                break
                            }
                            val delta = change.position - down.position
                            if (!isDrag) {
                                if (abs(delta.y) > touchSlop && abs(delta.y) > abs(delta.x)) {
                                    break
                                }
                                if (abs(delta.x) >= touchSlop * 0.5f) {
                                    isDrag = true
                                    dragging = true
                                    dragValue = toggleAnim.value
                                    lastX = change.position.x
                                }
                            }
                            if (isDrag) {
                                change.consume()
                                val stepDx = change.position.x - lastX
                                lastX = change.position.x
                                val signedDelta = if (rtl) -stepDx else stepDx
                                dragValue = (dragValue + signedDelta / travelPx).coerceIn(0f, 1f)
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    toggleAnim.snapTo(dragValue)
                                }
                                val nowHalf = dragValue >= 0.5f
                                if (nowHalf != lastHalf) {
                                    lastHalf = nowHalf
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                        }
                    } finally {
                        if (dragging) {
                            dragging = false
                            scope.launch {
                                toggleAnim.animateTo(
                                    if (currentChecked) 1f else 0f,
                                    AppMotion.LiquidGlassControls.switchSettle
                                )
                            }
                        }
                        if (!reducedMotion && !scheduledTapLift) {
                            scope.launch {
                                liftAnim.animateTo(0f, AppMotion.LiquidGlassControls.liftReturn)
                            }
                        }
                    }
                }
            },
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .then(if (isGlassLifted && backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
        ) {
            val on = toggleAnim.value.coerceIn(0f, 1f)
            val lift = liftAnim.value.coerceIn(0f, 1f)

            val tw = trackW.toPx()
            val th = trackH.toPx()
            val trackLeft = (size.width - tw) / 2f
            val trackTop = (size.height - th) / 2f
            val trackRadius = th / 2f

            val trackColor = lerp(uncheckedTrack, checkedTrack, on)
                .copy(alpha = lerp(uncheckedTrack, checkedTrack, on).alpha * alphaScale)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(trackLeft, trackTop),
                size = Size(tw, th),
                cornerRadius = CornerRadius(trackRadius, trackRadius),
            )

            // prism_ui thumb morphing: 24x24 resting -> 34x22 mid-toggle -> 40x40 + (10,-2)*stretch lifted
            val stretch = sin(PI * on).toFloat().coerceIn(0f, 1f)
            val restW = lerpFloat(24f, 34f, stretch)
            val restH = lerpFloat(24f, 22f, stretch)
            val heldW = 40f + 10f * stretch
            val heldH = 40f - 2f * stretch
            val thumbW = lerpFloat(restW, heldW, lift).dp.toPx()
            val thumbH = lerpFloat(restH, heldH, lift).dp.toPx()

            val along = th / 2f + (tw - th) * on
            val cx = if (rtl) (trackLeft + tw - along) else (trackLeft + along)
            val cy = trackTop + th / 2f
            val left = cx - thumbW / 2f
            val top = cy - thumbH / 2f
            val thumbRadius = thumbH / 2f

            thumbGeometry?.update(
                left = left,
                top = top,
                width = thumbW,
                height = thumbH,
                cornerRadiusPx = thumbRadius,
                liftProgress = lift,
            )

            val baseThumb = lerp(uncheckedThumb, checkedThumb, on)
            val nonGlassThumb = lerp(baseThumb, Color.White, if (useFrostedLift) lift * 0.72f else lift)
            val solidAlpha = glassControlSolidAlpha(
                lift = lift,
                useGlassLift = useGlassLift,
                useFrostedLift = useFrostedLift,
                frostedLiftAlpha = if (isDark) 0.74f else 0.80f,
            )
            if (solidAlpha > 0.01f) {
                val drawColor = if (useGlassLift) baseThumb else nonGlassThumb
                drawRoundRect(
                    color = drawColor.copy(alpha = drawColor.alpha * solidAlpha * alphaScale),
                    topLeft = Offset(left, top),
                    size = Size(thumbW, thumbH),
                    cornerRadius = CornerRadius(thumbRadius, thumbRadius),
                )
            }
            drawThumbSpecularRimIfNeeded(
                left = left,
                top = top,
                width = thumbW,
                height = thumbH,
                radiusPx = thumbRadius,
                lift = lift,
                useGlassLift = useGlassLift,
                useFrostedLift = useFrostedLift,
                isDark = isDark,
            )
        }

        if (isGlassLifted && backdrop != null && thumbGeometry != null) {
            DsSlidingPillGlassOverlay(
                backdrop = backdrop,
                geometry = thumbGeometry,
                isDark = isDark,
            )
        }
    }
}

/**
 * Tactile iOS / prism_ui-inspired slider with overhanging refractive liquid-glass thumb lens
 * on press and drag when Liquid Glass is enabled.
 */
@Composable
internal fun DsLiquidSliderImpl(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    accessibilityLabel: String? = null,
    trackBrush: Brush? = null,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val reducedMotion = LocalReducedMotion.current
    val haptic = LocalHapticFeedback.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val scope = rememberCoroutineScope()

    val currentValue by rememberUpdatedState(value)
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnFinished by rememberUpdatedState(onValueChangeFinished)
    val alphaScale = if (enabled) 1f else AgclioDesign.alpha.disabled

    val rangeSpan = (valueRange.endInclusive - valueRange.start).takeIf { it > 0f } ?: 1f
    val normalized = ((value - valueRange.start) / rangeSpan).coerceIn(0f, 1f)

    fun snapToRange(fraction: Float): Float {
        val clamped = fraction.coerceIn(0f, 1f)
        val stepped = if (steps > 0) {
            val segments = steps + 1
            (clamped * segments).roundToInt().toFloat() / segments.toFloat()
        } else clamped
        return valueRange.start + stepped * rangeSpan
    }

    val liftAnim = remember { Animatable(0f) }
    val useGlassLift = dsMaterialUsesGlassControlLift(reducedMotion)
    val useFrostedLift = dsMaterialUsesFrostedControlLift(reducedMotion)

    val thumbGeometry = remember(useGlassLift) { if (useGlassLift) SlidingPillGeometry() else null }
    val backdrop = if (useGlassLift) rememberLayerBackdrop() else null
    val isGlassLifted by remember(useGlassLift) {
        derivedStateOf { useGlassLift && liftAnim.value > 0.001f }
    }

    val activeTrackColor = colors.primary.copy(alpha = if (isDark) 0.58f else 0.46f)
    val inactiveTrackColor = colors.onSurface.copy(alpha = AgclioDesign.alpha.emphasisBorder)
    val restingThumbColor = colors.surface.copy(alpha = if (isDark) 0.56f else 0.70f)
    val thumbBorderColor = colors.outlineVariant.copy(alpha = if (isDark) 0.45f else 0.65f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(36.dp)
            .semantics(mergeDescendants = true) {
                accessibilityLabel?.let { contentDescription = it }
                stateDescription = "${(normalized * 100).roundToInt()}%"
                progressBarRangeInfo = ProgressBarRangeInfo(value.coerceIn(valueRange), valueRange, steps)
                if (!enabled) {
                    disabled()
                } else {
                    setProgress { target ->
                        val next = snapToRange(((target - valueRange.start) / rangeSpan).coerceIn(0f, 1f))
                        if (next == currentValue) false else {
                            currentOnValueChange(next)
                            currentOnFinished?.invoke()
                            true
                        }
                    }
                }
            }
            .dsLiquidSliderKeyboard(
                enabled, rtl, valueRange, steps,
                value = { currentValue },
                change = { currentOnValueChange(it) },
                finish = { currentOnFinished?.invoke() },
            )
            .pointerInput(enabled, valueRange, steps, rtl, reducedMotion) {
                if (!enabled) return@pointerInput
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val insetPx = 14.dp.toPx()
                    val usableW = (size.width - insetPx * 2f).coerceAtLeast(1f)
                    fun fractionAt(x: Float): Float {
                        val raw = ((x - insetPx) / usableW).coerceIn(0f, 1f)
                        return if (rtl) 1f - raw else raw
                    }
                    if (!reducedMotion) {
                        scope.launch {
                            liftAnim.animateTo(1f, AppMotion.LiquidGlassControls.sliderLift)
                        }
                    }
                    var lastEmitted = currentValue
                    var isDrag = false
                    var interacted = false
                    var yieldedToScroll = false
                    try {
                        while (true) {
                            val change = awaitPointerEvent(PointerEventPass.Initial).changes
                                .firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                if (!isDrag && !change.isConsumed && (change.position - down.position).getDistance() <= touchSlop) {
                                    change.consume()
                                    val tapped = snapToRange(fractionAt(change.position.x))
                                    interacted = true
                                    if (tapped != lastEmitted) {
                                        lastEmitted = tapped
                                        currentOnValueChange(tapped)
                                    }
                                } else if (isDrag) {
                                    change.consume()
                                }
                                break
                            }
                            val delta = change.position - down.position
                            if (!isDrag) {
                                if (abs(delta.y) > touchSlop * 1.5f && abs(delta.y) > abs(delta.x) * 1.5f) {
                                    yieldedToScroll = true
                                    break
                                }
                                if (abs(delta.x) >= touchSlop * 0.35f) {
                                    isDrag = true
                                    interacted = true
                                }
                            }
                            if (isDrag) {
                                change.consume()
                                val next = snapToRange(fractionAt(change.position.x))
                                if (next != lastEmitted) {
                                    if (steps > 0) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                    lastEmitted = next
                                    currentOnValueChange(next)
                                }
                            }
                        }
                    } finally {
                        if (interacted && !yieldedToScroll) {
                            currentOnFinished?.invoke()
                        }
                        if (!reducedMotion) {
                            scope.launch {
                                liftAnim.animateTo(0f, AppMotion.LiquidGlassControls.liftReturn)
                            }
                        }
                    }
                }
            },
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .then(if (isGlassLifted && backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
        ) {
            val lift = liftAnim.value.coerceIn(0f, 1f)
            val insetPx = 14.dp.toPx()
            val trackH = lerpFloat(6f, 8f, lift).dp.toPx()
            val trackTop = (size.height - trackH) / 2f
            val trackLeft = insetPx
            val trackWidth = (size.width - insetPx * 2f).coerceAtLeast(1f)
            val trackRadius = trackH / 2f

            if (trackBrush != null) {
                inset(left = trackLeft, top = trackTop, right = trackLeft, bottom = trackTop) {
                    scale(scaleX = if (rtl) -1f else 1f, scaleY = 1f, pivot = Offset(trackWidth / 2f, 0f)) {
                        drawRoundRect(
                            brush = trackBrush,
                            size = Size(trackWidth, trackH),
                            cornerRadius = CornerRadius(trackRadius),
                            alpha = alphaScale,
                        )
                    }
                }
            } else {
                drawRoundRect(
                    color = inactiveTrackColor.copy(alpha = inactiveTrackColor.alpha * alphaScale),
                    topLeft = Offset(trackLeft, trackTop),
                    size = Size(trackWidth, trackH),
                    cornerRadius = CornerRadius(trackRadius),
                )
                val activeW = trackWidth * normalized
                val activeLeft = if (rtl) trackLeft + trackWidth - activeW else trackLeft
                if (activeW > 0.5f) {
                    drawRoundRect(
                        color = activeTrackColor.copy(alpha = activeTrackColor.alpha * alphaScale),
                        topLeft = Offset(activeLeft, trackTop),
                        size = Size(activeW, trackH),
                        cornerRadius = CornerRadius(trackRadius),
                    )
                }
            }

            // Optional discrete step ticks
            if (steps > 0) {
                val segments = steps + 1
                val dotRadius = 1.5.dp.toPx()
                for (i in 1 until segments) {
                    val f = i.toFloat() / segments.toFloat()
                    val tx = trackLeft + trackWidth * (if (rtl) 1f - f else f)
                    val isActiveDot = f <= normalized
                    drawCircle(
                        color = (if (isActiveDot) colors.surface else colors.onSurfaceVariant)
                            .copy(alpha = 0.45f * alphaScale),
                        radius = dotRadius,
                        center = Offset(tx, size.height / 2f),
                    )
                }
            }

            // Resting 24x16dp pill thumb -> 38x24dp overhanging glass lens on press/drag
            val thumbW = lerpFloat(24f, 38f, lift).dp.toPx()
            val thumbH = lerpFloat(16f, 24f, lift).dp.toPx()
            val cx = trackLeft + trackWidth * (if (rtl) 1f - normalized else normalized)
            val cy = size.height / 2f
            val left = cx - thumbW / 2f
            val top = cy - thumbH / 2f
            val thumbRadius = thumbH / 2f

            thumbGeometry?.update(
                left = left,
                top = top,
                width = thumbW,
                height = thumbH,
                cornerRadiusPx = thumbRadius,
                liftProgress = lift,
            )

            val solidAlpha = glassControlSolidAlpha(
                lift = lift,
                useGlassLift = useGlassLift,
                useFrostedLift = useFrostedLift,
                frostedLiftAlpha = if (isDark) 0.72f else 0.78f,
            )
            if (solidAlpha > 0.01f) {
                drawRoundRect(
                    color = restingThumbColor.copy(alpha = restingThumbColor.alpha * solidAlpha * alphaScale),
                    topLeft = Offset(left, top),
                    size = Size(thumbW, thumbH),
                    cornerRadius = CornerRadius(thumbRadius, thumbRadius),
                )
                drawRoundRect(
                    color = thumbBorderColor.copy(alpha = thumbBorderColor.alpha * solidAlpha * alphaScale),
                    topLeft = Offset(left, top),
                    size = Size(thumbW, thumbH),
                    cornerRadius = CornerRadius(thumbRadius, thumbRadius),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = DS_PRISM_HAIRLINE_WIDTH.toPx()),
                )
            }
            drawThumbSpecularRimIfNeeded(
                left = left,
                top = top,
                width = thumbW,
                height = thumbH,
                radiusPx = thumbRadius,
                lift = lift,
                useGlassLift = useGlassLift,
                useFrostedLift = useFrostedLift,
                isDark = isDark,
            )
        }

        if (isGlassLifted && backdrop != null && thumbGeometry != null) {
            DsSlidingPillGlassOverlay(
                backdrop = backdrop,
                geometry = thumbGeometry,
                isDark = isDark,
            )
        }
    }
}

private fun glassControlSolidAlpha(
    lift: Float,
    useGlassLift: Boolean,
    useFrostedLift: Boolean,
    frostedLiftAlpha: Float,
): Float = when {
    useGlassLift -> (1f - lift * 1.15f).coerceIn(0f, 1f)
    useFrostedLift -> lerpFloat(1f, frostedLiftAlpha, lift)
    else -> 1f
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawThumbSpecularRimIfNeeded(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    radiusPx: Float,
    lift: Float,
    useGlassLift: Boolean,
    useFrostedLift: Boolean,
    isDark: Boolean,
) {
    if (!useGlassLift && lift > 0.01f) {
        drawGlassSpecularRim(
            left = left,
            top = top,
            width = width,
            height = height,
            radiusPx = radiusPx,
            liftProgress = lift * (if (useFrostedLift) 0.88f else 0.65f),
            isDark = isDark,
            highlightGain = if (useFrostedLift) 0.90f else 0.70f,
            strokeWidthPx = DS_PRISM_HAIRLINE_WIDTH.toPx(),
        )
    }
}

private fun lerpFloat(start: Float, stop: Float, fraction: Float): Float =
    start + (stop - start) * fraction
