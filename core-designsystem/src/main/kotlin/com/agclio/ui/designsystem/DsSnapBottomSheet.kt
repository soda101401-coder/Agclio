package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.RoundedCorner
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import kotlinx.coroutines.Job
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LookaheadScope
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Standard floating-to-edge snap sheet shared by [DsBottomSheet].
 * A content action closes through [content]'s dismiss callback so exit owns unmounting.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DsSnapBottomSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    sheetMaxWidth: Dp = 640.dp,
    containerColor: Color = dsSheetContainerColor(),
    contentColor: Color = contentColorFor(containerColor),
    imePadding: Boolean = true,
    dismissible: Boolean = true,
    animateContentSize: Boolean = false,
    heightPolicy: DsSheetHeightPolicy = DsSheetHeightPolicy.STANDARD,
    disableFloatScale: Boolean = false,
    onCloseStarted: (() -> Unit)? = null,
    content: @Composable ColumnScope.(dismissSheet: () -> Unit) -> Unit,
) {
    val currentDismissible by rememberUpdatedState(dismissible)
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val currentOnCloseStarted by rememberUpdatedState(onCloseStarted)
    val wantsContentFit = heightPolicy == DsSheetHeightPolicy.CONTENT_FIT
    var promotedContentFit by remember { mutableStateOf(false) }
    var currentCompactMode by remember { mutableStateOf(wantsContentFit) }
    val isDark = isAppInDarkTheme()
    val reducedMotion = AgclioDesign.reducedMotion
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val sheetStack = LocalDsSheetStack.current

    // Read physical display rounded corners once from the host Activity window (API 31+).
    val hostView = LocalView.current
    val displayCornersPx = remember(hostView) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val insets = hostView.rootWindowInsets
            floatArrayOf(
                insets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat() ?: 0f,
                insets?.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius?.toFloat() ?: 0f,
                insets?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius?.toFloat() ?: 0f,
                insets?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius?.toFloat() ?: 0f,
            )
        } else {
            floatArrayOf(0f, 0f, 0f, 0f)
        }
    }

    val presentation = remember { Animatable(0f) }
    val heightAnim = remember { Animatable(0f) }
    var livePresentation by remember { mutableFloatStateOf(0f) }
    var liveHeight by remember { mutableFloatStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }
    var fingerScale by remember { mutableFloatStateOf(1f) }
    var currentFloatScale by remember { mutableFloatStateOf(1f) }
    val settleJobHolder = remember { arrayOfNulls<Job>(1) }
    var initializedHeight by remember { mutableStateOf(false) }
    var isClosing by remember { mutableStateOf(false) }
    var measuredContentPx by remember { mutableFloatStateOf(0f) }
    var currentStopsPx by remember { mutableStateOf<List<Float>>(emptyList()) }
    var currentAvailablePx by remember { mutableFloatStateOf(0f) }
    var currentMediumPx by remember { mutableFloatStateOf(0f) }
    var currentTallestPx by remember { mutableFloatStateOf(0f) }
    var currentImePx by remember { mutableFloatStateOf(0f) }
    var lastImePx by remember { mutableFloatStateOf(0f) }
    var currentWidthPx by remember { mutableFloatStateOf(0f) }

    val floatInsetPx = with(density) { DsSnapSheetMath.FLOAT_INSET_DP.dp.toPx() }
    val maxCornerPx = with(density) { DsSnapSheetMath.MAX_CORNER_DP.dp.toPx() }
    val fallbackCorner = AgclioDesign.radii.sheet
    val fallbackCornerPx = with(density) { fallbackCorner.toPx() }
    val keyboardUnfloatPx = with(density) { DsSnapSheetMath.KEYBOARD_UNFLOAT_DP.dp.toPx() }
    val peakEasePx = with(density) { DsSnapSheetMath.PEAK_EASE_DP.dp.toPx() }
    val stackedPeekPx = with(density) { DsSnapSheetMath.STACKED_PEEK_DP.dp.toPx() }
    val rubberBandExtentPx = with(density) { DsSnapSheetMath.RUBBER_BAND_EXTENT_DP.dp.toPx() }

    val shownPresentation = { if (isDragging) livePresentation else presentation.value }
    val shownHeight = { if (isDragging) liveHeight else heightAnim.value }

    fun beginDrag() {
        if (!isDragging) {
            settleJobHolder[0]?.cancel()
            settleJobHolder[0] = null
            livePresentation = presentation.value
            liveHeight = heightAnim.value
            fingerScale = currentFloatScale.coerceAtLeast(0.8f)
            isDragging = true
        }
    }

    val stackEntry = remember {
        DsSheetStackEntry(
            presentation = shownPresentation,
            reach = {
                if (currentTallestPx <= 0f) 0f
                else DsSnapSheetMath.reach(shownHeight(), currentMediumPx, currentTallestPx)
            },
        )
    }
    DisposableEffect(sheetStack, stackEntry) {
        sheetStack.register(stackEntry)
        onDispose { sheetStack.unregister(stackEntry) }
    }

    // Wait for the actual first compact stop rather than flashing the standard half sheet.
    val readyToPresent = !wantsContentFit || initializedHeight
    LaunchedEffect(readyToPresent) {
        if (!readyToPresent || isClosing) return@LaunchedEffect
        presentation.animateTo(
            targetValue = 1f,
            animationSpec = AppMotion.Sheet.presentationSpec(reducedMotion),
        )
    }

    fun requestAnimatedDismiss(velocityNorm: Float = 0f) {
        if (isClosing || !currentDismissible) return
        isClosing = true
        currentOnCloseStarted?.invoke()
        scope.launch {
            val launch = DsSnapSheetMath.computeLaunch(
                distance = 0f - presentation.value,
                velocity = velocityNorm,
                overshoots = false,
            )
            presentation.animateTo(
                targetValue = 0f,
                animationSpec = AppMotion.Sheet.presentationSpec(reducedMotion),
                initialVelocity = launch.velocity,
            )
            currentOnDismiss()
        }
    }

    fun settleAfterDrag(velocityUpPxPerSec: Float) {
        val stops = currentStopsPx
        if (stops.isEmpty()) {
            isDragging = false
            return
        }
        val minH = stops.first()
        val p = shownPresentation()
        val h = shownHeight()
        val scaledVel = velocityUpPxPerSec * fingerScale
        settleJobHolder[0]?.cancel()

        if (p < 1f) {
            val sheetSpan = max(minH + currentImePx, 1f)
            val vNorm = scaledVel / sheetSpan
            val projectedP = p + vNorm * DsSnapSheetMath.PROJECTION_TIME_SEC
            if (currentDismissible && projectedP < 0.5f) {
                settleJobHolder[0] = scope.launch {
                    presentation.snapTo(p)
                    heightAnim.snapTo(h)
                    isDragging = false
                    requestAnimatedDismiss(velocityNorm = vNorm)
                }
            } else {
                settleJobHolder[0] = scope.launch {
                    presentation.snapTo(p)
                    heightAnim.snapTo(h)
                    isDragging = false
                    val launch = DsSnapSheetMath.computeLaunch(
                        distance = 1f - p,
                        velocity = vNorm,
                        overshoots = false,
                    )
                    presentation.animateTo(
                        targetValue = 1f,
                        animationSpec = AppMotion.Sheet.presentationSpec(reducedMotion),
                        initialVelocity = launch.velocity,
                    )
                }
            }
            return
        }

        val targetIdx = DsSnapSheetMath.projectedTargetIndex(
            currentHeightPx = h + currentImePx,
            velocityUpPxPerSec = scaledVel,
            stopsPx = stops,
            imePx = currentImePx,
            dismissible = currentDismissible,
        )
        if (targetIdx < 0) {
            val vNorm = scaledVel / max(minH + currentImePx, 1f)
            settleJobHolder[0] = scope.launch {
                presentation.snapTo(p)
                heightAnim.snapTo(h)
                isDragging = false
                requestAnimatedDismiss(velocityNorm = vNorm)
            }
        } else {
            val targetH = stops[targetIdx]
            settleJobHolder[0] = scope.launch {
                presentation.snapTo(p)
                heightAnim.snapTo(h)
                isDragging = false
                val launch = DsSnapSheetMath.computeLaunch(
                    distance = targetH - h,
                    velocity = scaledVel,
                    overshoots = true,
                )
                heightAnim.animateTo(
                    targetValue = targetH,
                    animationSpec = AppMotion.Sheet.detentSpec(launch.dampingRatio, reducedMotion),
                    initialVelocity = launch.velocity,
                )
            }
        }
    }

    fun applyDragDelta(rawGrowPx: Float, stretches: Boolean): Float {
        val stops = currentStopsPx
        if (stops.isEmpty() || isClosing) return 0f
        beginDrag()
        val scale = currentFloatScale.coerceAtLeast(0.8f)
        val growPx = rawGrowPx * fingerScale
        val minH = stops.first()
        val maxH = stops.last()
        val sheetSpan = max(minH + currentImePx, 1f)
        val p = livePresentation

        var presentationConsumed = 0f
        var heightDelta = growPx
        if (p < 1f) {
            val nextP = p + growPx / sheetSpan
            if (nextP >= 1f) {
                heightDelta = (nextP - 1f) * sheetSpan
                presentationConsumed = growPx - heightDelta
                livePresentation = 1f
            } else {
                livePresentation = if (currentDismissible) nextP.coerceIn(0f, 1f) else 1f
                return rawGrowPx
            }
        }

        val curH = liveHeight
        val nextRaw = curH + heightDelta
        if (nextRaw >= minH) {
            if (nextRaw <= maxH) {
                liveHeight = nextRaw
                return (presentationConsumed + heightDelta) / scale
            }
            if (!stretches || currentCompactMode) {
                val consumed = max(maxH - curH, 0f)
                if (consumed > 0f) liveHeight = maxH
                return (presentationConsumed + consumed) / scale
            }
            val extent = (currentAvailablePx - stackedPeekPx - currentImePx - maxH)
                .coerceIn(0f, rubberBandExtentPx)
            val prevOver = DsSnapSheetMath.overshootOf(max(curH - maxH, 0f), extent)
            val newStretch = DsSnapSheetMath.rubberBand(prevOver + heightDelta, extent)
            liveHeight = maxH + newStretch
            return (presentationConsumed + heightDelta) / scale
        } else {
            if (!currentDismissible) {
                val consumed = curH - minH
                if (curH > minH) liveHeight = minH
                return (presentationConsumed - consumed) / scale
            }
            val drop = minH - nextRaw
            liveHeight = minH
            livePresentation = (1f - drop / sheetSpan).coerceIn(0f, 1f)
            return (presentationConsumed + heightDelta) / scale
        }
    }

    val nestedScrollConnection = remember {
        object : NestedScrollConnection {
            private var sheetHeld = false
            private var startedAtEdge = true

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                val grow = -available.y
                val stops = currentStopsPx
                if (stops.isEmpty()) return Offset.Zero
                val maxH = stops.last()

                // Dragging UP: grow the floating card into full-width first before scrolling inner content.
                if (grow > 0f && (shownPresentation() < 1f || shownHeight() < maxH - 0.5f)) {
                    sheetHeld = true
                    val consumed = applyDragDelta(grow, stretches = false)
                    return Offset(0f, -consumed)
                }
                // Dragging DOWN while already pulling the sheet (e.g. mid-gesture reversal).
                if (grow < 0f && sheetHeld) {
                    val consumed = applyDragDelta(grow, stretches = false)
                    return Offset(0f, -consumed)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                // startedAtEdge gate: never pull the sheet down mid-gesture after scrolling a list to top.
                if (consumed.y > 0f && !sheetHeld) {
                    startedAtEdge = false
                }
                if (available.y > 0f && consumed.y == 0f && (sheetHeld || startedAtEdge)) {
                    sheetHeld = true
                    val c = applyDragDelta(-available.y, stretches = false)
                    return Offset(0f, -c)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                startedAtEdge = true
                if (sheetHeld) {
                    sheetHeld = false
                    settleAfterDrag(-available.y)
                    return available
                }
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                sheetHeld = false
                startedAtEdge = true
                return Velocity.Zero
            }
        }
    }

    val dragHandleColor = lerp(
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.44f),
        MaterialTheme.colorScheme.primary,
        if (isDark) 0.42f else 0.30f,
    )

    Dialog(
        onDismissRequest = { if (currentDismissible) requestAnimatedDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    ) {
        val dialogView = LocalView.current
        DisposableEffect(dialogView) {
            (dialogView.parent as? DialogWindowProvider)?.window?.apply {
                setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
                setDimAmount(0f)
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setWindowAnimations(0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    attributes = attributes.apply {
                        layoutInDisplayCutoutMode =
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                            } else {
                                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                            }
                    }
                }
                WindowCompat.setDecorFitsSystemWindows(this, false)
            }
            onDispose {}
        }

        BackHandler(enabled = true) {
            if (currentDismissible) requestAnimatedDismiss()
        }

        DsClearMaterialBackdrop {
            com.agclio.theme.ApplyDialogSystemBarContrast(containerColor)
            val sheetSnackbarState = remember { SnackbarHostState() }
            val hostToken = remember { Any() }
            DsToastCollector(state = sheetSnackbarState, hostToken = hostToken)

            val myIndex = sheetStack.entries.indexOf(stackEntry)
            val hasBelow = myIndex > 0
            val nextAbove = if (myIndex >= 0) sheetStack.entries.getOrNull(myIndex + 1) else null

            val sheetMoving = isDragging || presentation.isRunning || heightAnim.isRunning || isClosing
            DsRouteMotionToken(active = sheetMoving, kind = DsRouteMotionKind.Sheet)

            val statusTopPx = WindowInsets.statusBars.getTop(density).toFloat()
            val navBottomDp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val liveImePx = if (imePadding) WindowInsets.ime.getBottom(density) else 0
            var heldImePx by remember { mutableIntStateOf(liveImePx) }
            if (nextAbove == null || liveImePx <= heldImePx) {
                heldImePx = liveImePx
            }
            val imePx = heldImePx.toFloat()
            currentImePx = imePx

            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val viewportH = constraints.maxHeight.toFloat()
                val viewportW = constraints.maxWidth.toFloat()
                val sheetMaxWPx = with(density) { sheetMaxWidth.toPx() }
                val effectiveW = min(viewportW, sheetMaxWPx)
                val availablePx = max(viewportH - statusTopPx, 1f)
                currentAvailablePx = availablePx
                currentWidthPx = effectiveW

                val mediumPx = availablePx * DsSnapSheetMath.DETENT_MEDIUM
                val tallestPx = availablePx * DsSnapSheetMath.DETENT_LARGE
                currentMediumPx = mediumPx
                currentTallestPx = tallestPx

                val fitPlan = if (wantsContentFit && !promotedContentFit) {
                    DsSnapSheetMath.contentFitPlan(
                        measuredContentPx, availablePx, effectiveW, floatInsetPx,
                        stackedPeekPx, imePx, peakEasePx, keyboardUnfloatPx,
                    )
                } else null
                val compact = fitPlan != null && !fitPlan.promote
                currentCompactMode = compact
                // Once promoted, keep reading space instead of oscillating across measurements.
                if (fitPlan?.promote == true) SideEffect { promotedContentFit = true }
                val stopsPx = fitPlan?.stops ?: remember(measuredContentPx, availablePx, stackedPeekPx, imePx, peakEasePx) {
                    DsSnapSheetMath.computeStopsPx(
                        measuredContentPx = measuredContentPx,
                        availablePx = availablePx,
                        stackedPeekPx = stackedPeekPx,
                        imePx = imePx,
                        peakEasePx = peakEasePx,
                    )
                }
                currentStopsPx = stopsPx

                LaunchedEffect(stopsPx) {
                    if (stopsPx.isNotEmpty()) {
                        val prevImePx = lastImePx
                        val imeChanged = imePx != prevImePx
                        lastImePx = imePx
                        if (!initializedHeight) {
                            initializedHeight = true
                            heightAnim.snapTo(stopsPx.first())
                        } else if (!isClosing && !isDragging) {
                            val clamped = heightAnim.value.coerceIn(stopsPx.first(), stopsPx.last())
                            if (clamped != heightAnim.value) {
                                if (imeChanged && (imePx >= prevImePx || reducedMotion)) {
                                    heightAnim.snapTo(clamped)
                                } else {
                                    // Critically damped DepartureGlide (k = 1000/3) when IME recedes.
                                    heightAnim.animateTo(
                                        targetValue = clamped,
                                        animationSpec = AppMotion.Sheet.detentSpec(1f, reducedMotion),
                                    )
                                }
                            }
                        }
                    }
                }

                // 1. Progress-coupled scrim (zero recomposition per frame)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            val p = shownPresentation().coerceIn(0f, 1f)
                            if (p > 0f) {
                                val baseAlpha = AppMotion.Sheet.scrimAlpha(p, isDark)
                                val alpha = if (hasBelow) {
                                    baseAlpha * DsSnapSheetMath.STACKED_SCRIM_SHARE
                                } else {
                                    baseAlpha
                                }
                                drawRect(Color.Black.copy(alpha = alpha))
                            }
                        }
                        .pointerInput(currentDismissible) {
                            detectTapGestures {
                                if (currentDismissible) requestAnimatedDismiss()
                            }
                        },
                )

                // 2. Unified floating-card-to-full-width SnapSheet container
                val minH = stopsPx.firstOrNull() ?: mediumPx
                val currentDisplayCorners by rememberUpdatedState(displayCornersPx)
                val currentMaxCornerPx by rememberUpdatedState(maxCornerPx)
                val currentFallbackCornerPx by rememberUpdatedState(fallbackCornerPx)
                val currentImePxState by rememberUpdatedState(imePx)
                val currentKeyboardUnfloatPx by rememberUpdatedState(keyboardUnfloatPx)
                val currentMinH by rememberUpdatedState(minH)
                val currentMediumPxState by rememberUpdatedState(mediumPx)
                val currentTallestPxState by rememberUpdatedState(tallestPx)
                val sheetShape = remember {
                    object : Shape {
                        override fun createOutline(
                            size: androidx.compose.ui.geometry.Size,
                            layoutDirection: androidx.compose.ui.unit.LayoutDirection,
                            density: androidx.compose.ui.unit.Density,
                        ): androidx.compose.ui.graphics.Outline {
                            val h = if (initializedHeight) shownHeight() else currentMinH
                            val reach = DsSnapSheetMath.reach(h, currentMediumPxState, currentTallestPxState)
                            val floatFactor = DsSnapSheetMath.floatFactor(
                                reach = reach,
                                imePx = currentImePxState,
                                keyboardUnfloatPx = currentKeyboardUnfloatPx,
                            )
                            val dc = currentDisplayCorners
                            val corners = DsSnapSheetMath.adaptiveCornerRadiiPx(
                                displayTopStartPx = dc[0],
                                displayTopEndPx = dc[1],
                                displayBottomStartPx = dc[2],
                                displayBottomEndPx = dc[3],
                                maxCornerPx = currentMaxCornerPx,
                                fallbackCornerPx = currentFallbackCornerPx,
                                floatFactor = floatFactor,
                            )
                            // The floating card follows the same soft contour as grouped cards.
                            // As it seats against rounded hardware, the existing float factor
                            // blends back to the device’s circular outline without changing its radii.
                            val smoothing = DsSquircleShape.DEFAULT_CORNER_SMOOTHING *
                                if (dc.any { it > 0f }) floatFactor else 1f
                            return dsContinuousCornerOutline(
                                size = size,
                                layoutDirection = layoutDirection,
                                topStart = corners.topStart,
                                topEnd = corners.topEnd,
                                bottomEnd = corners.bottomEnd,
                                bottomStart = corners.bottomStart,
                                cornerSmoothing = smoothing,
                            )
                        }
                    }
                }

                val dragState = rememberDraggableState { delta ->
                    applyDragDelta(-delta, stretches = true)
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .widthIn(max = sheetMaxWidth)
                        .fillMaxWidth()
                        .graphicsLayer {
                            val currentH = if (initializedHeight) shownHeight() else minH
                            val reach = DsSnapSheetMath.reach(currentH, mediumPx, tallestPx)
                            val floatFactor = DsSnapSheetMath.floatFactor(reach, imePx, keyboardUnfloatPx)
                            val floatScale = if (disableFloatScale) 1f else DsSnapSheetMath.scaleAt(floatFactor, effectiveW, floatInsetPx)
                            currentFloatScale = floatScale
                            val coverPresentation = nextAbove?.presentation?.invoke()?.coerceIn(0f, 1f) ?: 0f
                            val coverReach = nextAbove?.reach?.invoke()?.coerceIn(0f, 1f) ?: 0f
                            val cover = if (disableFloatScale) 0f else coverPresentation * coverReach * reach
                            val totalScale =
                                (1f - (1f - DsSnapSheetMath.STACKED_SCALE) * cover) * floatScale
                            val sheetPx = max(currentH, minH) + imePx
                            val belowPx = max(minH - currentH, 0f)
                            val p = shownPresentation()
                            val topY = (viewportH - sheetPx) + belowPx +
                                (1f - p) * (sheetPx + floatInsetPx) - stackedPeekPx * cover
                            translationY = topY
                            scaleX = totalScale
                            scaleY = totalScale
                            transformOrigin = TransformOrigin(0.5f, 0f)
                            shape = sheetShape
                            clip = false
                        }
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                fingerScale = currentFloatScale.coerceAtLeast(0.8f)
                            }
                        }
                        .nestedScroll(nestedScrollConnection)
                        .draggable(
                            state = dragState,
                            orientation = Orientation.Vertical,
                            onDragStopped = { velocity -> settleAfterDrag(-velocity) },
                        ),
                ) {
                    LookaheadScope {
                        val sheetIsDark = com.agclio.theme.isAppInDarkTheme()
                        Surface(
                            modifier = modifier
                                .fillMaxWidth()
                                .dsSoftPopoverShadow(
                                    elevation = if (sheetIsDark) 14.dp else 16.dp,
                                    cornerRadius = AgclioDesign.radii.sheet,
                                    isDark = sheetIsDark,
                                    alphaScale = 1f,
                                )
                                .dsSurfaceInnerRim(
                                    shape = sheetShape,
                                    tier = DsSurfaceRimTier.TACTILE,
                                    enabled = true,
                                )
                                .semantics {
                                    if (dismissible) dismiss {
                                        requestAnimatedDismiss()
                                        true
                                    }
                                }
                                // Discover natural height in the lookahead pass so each pass measures once.
                                .layout { measurable, constraints ->
                                    val maxNaturalH = tallestPx.roundToInt().coerceAtLeast(1)
                                    var horizontalInsetPx = 0
                                    val targetH = when {
                                        isLookingAhead -> null
                                        initializedHeight -> {
                                            val currentH = shownHeight()
                                            val reach = DsSnapSheetMath.reach(currentH, mediumPx, tallestPx)
                                            val floatFactor = DsSnapSheetMath.floatFactor(reach, imePx, keyboardUnfloatPx)
                                            if (disableFloatScale) {
                                                horizontalInsetPx = (floatInsetPx * floatFactor).roundToInt().coerceAtLeast(0)
                                            }
                                            val floatScale = if (disableFloatScale) 1f else DsSnapSheetMath.scaleAt(floatFactor, effectiveW, floatInsetPx)
                                            val coverPresentation =
                                                nextAbove?.presentation?.invoke()?.coerceIn(0f, 1f) ?: 0f
                                            val coverReach =
                                                nextAbove?.reach?.invoke()?.coerceIn(0f, 1f) ?: 0f
                                            val cover = if (disableFloatScale) 0f else coverPresentation * coverReach * reach
                                            val totalScale =
                                                (1f - (1f - DsSnapSheetMath.STACKED_SCALE) * cover) * floatScale
                                            val sheetPx = max(currentH, minH) + imePx
                                            val belowPx = max(minH - currentH, 0f)
                                            val compensatedH = DsSnapSheetMath.compensatedHeight(
                                                sheetPx = sheetPx,
                                                belowPx = belowPx,
                                                stackedPeekPx = stackedPeekPx,
                                                cover = cover,
                                                floatInsetPx = floatInsetPx,
                                                floatFactor = floatFactor,
                                                totalScale = totalScale,
                                            )
                                            if (compensatedH > 1f) {
                                                compensatedH.roundToInt().coerceIn(1, viewportH.roundToInt())
                                            } else {
                                                null
                                            }
                                        }
                                        measuredContentPx > 0f -> measuredContentPx.roundToInt().coerceIn(1, maxNaturalH)
                                        else -> null
                                    }
                                    val childMaxW = (constraints.maxWidth - horizontalInsetPx * 2).coerceAtLeast(1)
                                    val childConstraints = if (horizontalInsetPx > 0) {
                                        if (targetH == null) constraints.copy(minWidth = childMaxW, maxWidth = childMaxW, minHeight = 0, maxHeight = maxNaturalH)
                                        else constraints.copy(minWidth = childMaxW, maxWidth = childMaxW, minHeight = targetH, maxHeight = targetH)
                                    } else {
                                        if (targetH == null) constraints.copy(minHeight = 0, maxHeight = maxNaturalH)
                                        else constraints.copy(minHeight = targetH, maxHeight = targetH)
                                    }
                                    val placeable = measurable.measure(childConstraints)
                                    if (isLookingAhead) {
                                        val nextH = placeable.height.toFloat()
                                        if (abs(nextH - measuredContentPx) > 0.5f) {
                                            measuredContentPx = nextH
                                        }
                                    }
                                    val layoutW = if (horizontalInsetPx > 0) constraints.maxWidth else placeable.width
                                    layout(layoutW, placeable.height) {
                                        placeable.placeRelative(horizontalInsetPx, 0)
                                    }
                                },
                            shape = sheetShape,
                            color = containerColor,
                            contentColor = contentColor,
                            tonalElevation = AgclioDesign.elevation.flat,
                        ) {
                            com.agclio.theme.DsElevatedSurfaceTheme {
                                CompositionLocalProvider(
                                    com.agclio.theme.LocalSurfaceLevel provides com.agclio.theme.DsSurfaceLevel.Page,
                                    LocalOverscrollFactory provides null,
                                    LocalDsSheetContainerColor provides containerColor,
                                    LocalDsSheetDismiss provides if (dismissible) ({ requestAnimatedDismiss() }) else null,
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(
                                                bottom = if (imePx > 0f) 0.dp else navBottomDp,
                                            )
                                            .consumeWindowInsets(WindowInsets.navigationBars),
                                    ) {
                                        if (dismissible && !compact) {
                                            DsSheetDragHandle(color = dragHandleColor)
                                        }
                                        if (animateContentSize) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .animateContentSize(
                                                        animationSpec = AppMotion.Springs.disclosureSize(
                                                            reducedMotion,
                                                        ),
                                                        alignment = Alignment.TopCenter,
                                                    ),
                                                content = { content { requestAnimatedDismiss() } },
                                            )
                                        } else {
                                            content { requestAnimatedDismiss() }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                DsWindowNotificationOverlay(
                    state = sheetSnackbarState,
                    backdrop = true,
                )
            }
        }
    }
}
