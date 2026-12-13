package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DsBottomSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") skipPartiallyExpanded: Boolean = true,
    @Suppress("UNUSED_PARAMETER") sheetState: SheetState? = null,
    sheetMaxWidth: Dp = 640.dp,
    containerColor: Color = MaterialTheme.colorScheme.background,
    contentColor: Color = contentColorFor(containerColor),
    shape: Shape = RoundedCornerShape(topStart = AgclioDesign.radii.sheet, topEnd = AgclioDesign.radii.sheet),
    contentWindowInsets: (@Composable () -> WindowInsets)? = null,
    imePadding: Boolean = true,
    dismissible: Boolean = true,
    content: @Composable ColumnScope.() -> Unit
) {
    val currentDismissible by rememberUpdatedState(dismissible)
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val reducedMotion = AgclioDesign.reducedMotion
    val isDark = isAppInDarkTheme()
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val resolvedInsets: @Composable () -> WindowInsets = remember(contentWindowInsets, imePadding) {
        contentWindowInsets ?: {
            if (imePadding) BottomSheetDefaults.windowInsets.union(WindowInsets.ime)
            else BottomSheetDefaults.windowInsets
        }
    }

    val offsetY = remember { Animatable(0f) }
    var sheetHeightPx by remember { mutableFloatStateOf(0f) }
    var initialized by remember { mutableStateOf(false) }
    var dismissing by remember { mutableStateOf(false) }
    var isDraggingSheet by remember { mutableStateOf(false) }
    var dragOffsetPx by remember { mutableFloatStateOf(0f) }
    var rawUpwardDragPx by remember { mutableFloatStateOf(0f) }

    val maxOverdragPx = with(density) { AppMotion.Sheet.UPWARD_OVERDRAG_MAX_DP.dp.toPx() }
    val dismissMinPx = with(density) { AppMotion.Sheet.DISMISS_MIN_DP.dp.toPx() }
    val dismissVelocityPx = with(density) { AppMotion.Sheet.DISMISS_VELOCITY_DP_PER_SEC.dp.toPx() }

    fun currentOffsetY(): Float = if (isDraggingSheet) dragOffsetPx else offsetY.value

    LaunchedEffect(sheetHeightPx > 0f) {
        if (sheetHeightPx > 0f && !initialized) {
            if (reducedMotion) {
                offsetY.snapTo(0f)
                initialized = true
            } else {
                offsetY.snapTo(sheetHeightPx)
                initialized = true
                offsetY.animateTo(0f, AppMotion.Sheet.enterSpec(false))
            }
        }
    }

    fun requestDismiss(startOffsetPx: Float = currentOffsetY()) {
        if (dismissing) return
        dismissing = true
        isDraggingSheet = false
        rawUpwardDragPx = 0f
        scope.launch {
            offsetY.snapTo(startOffsetPx)
            val target = sheetHeightPx.takeIf { it > 0f } ?: with(density) { 420.dp.toPx() }
            val remaining = ((target - startOffsetPx.coerceAtLeast(0f)) / target.coerceAtLeast(1f))
                .coerceIn(0f, 1f)
            if (reducedMotion) {
                offsetY.snapTo(target)
            } else {
                offsetY.animateTo(
                    targetValue = target,
                    animationSpec = AppMotion.Sheet.exitSpec(remainingFraction = remaining, reducedMotion = false)
                )
            }
            currentOnDismiss()
        }
    }

    fun beginDragIfNeeded() {
        if (!isDraggingSheet) {
            dragOffsetPx = offsetY.value
            isDraggingSheet = true
            scope.launch { offsetY.stop() }
        }
    }

    fun applyDragDelta(deltaY: Float): Float {
        if (dismissing || !initialized) return 0f
        beginDragIfNeeded()
        if (deltaY > 0f) {
            if (!currentDismissible && dragOffsetPx >= 0f) return 0f
            if (rawUpwardDragPx > 0f) {
                val reduce = minOf(rawUpwardDragPx, deltaY)
                rawUpwardDragPx -= reduce
                val remainingDown = deltaY - reduce
                dragOffsetPx = if (rawUpwardDragPx > 0f) {
                    -AppMotion.Sheet.upwardOverdrag(rawUpwardDragPx, maxOverdragPx)
                } else {
                    if (currentDismissible) remainingDown else 0f
                }
                return deltaY
            }
            dragOffsetPx = (dragOffsetPx + deltaY).coerceAtLeast(0f)
            return deltaY
        } else if (deltaY < 0f) {
            if (dragOffsetPx > 0f) {
                val consumedUp = minOf(dragOffsetPx, -deltaY)
                dragOffsetPx = (dragOffsetPx - consumedUp).coerceAtLeast(0f)
                return -consumedUp
            }
            rawUpwardDragPx += -deltaY
            dragOffsetPx = -AppMotion.Sheet.upwardOverdrag(rawUpwardDragPx, maxOverdragPx)
            return deltaY
        }
        return 0f
    }

    fun settleOrDismiss(velocityY: Float) {
        if (dismissing || !initialized) return
        val finalOffset = currentOffsetY()
        isDraggingSheet = false
        rawUpwardDragPx = 0f
        val h = sheetHeightPx.coerceAtLeast(1f)
        val dismissThreshold = minOf(h * AppMotion.Sheet.DISMISS_DISTANCE_FRACTION, dismissMinPx)
        val shouldDismiss = currentDismissible && (
            finalOffset > dismissThreshold ||
                (finalOffset > 0f && velocityY > dismissVelocityPx)
            )
        if (shouldDismiss) {
            requestDismiss(startOffsetPx = finalOffset)
        } else {
            scope.launch {
                offsetY.snapTo(finalOffset)
                offsetY.animateTo(0f, AppMotion.Sheet.settleSpec(reducedMotion))
            }
        }
    }

    val nestedScrollConnection = remember(maxOverdragPx, dismissMinPx, dismissVelocityPx, reducedMotion) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || dismissing || !initialized) return Offset.Zero
                // If the sheet is currently pulled partway down and the user drags back up,
                // move the sheet back toward 0 before inner scrollable content scrolls.
                if (available.y < 0f && currentOffsetY() > 0f) {
                    val consumed = applyDragDelta(available.y)
                    return Offset(0f, consumed)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                if (source != NestedScrollSource.UserInput || dismissing || !initialized) return Offset.Zero
                if (available.y > 0f && currentDismissible) {
                    val used = applyDragDelta(available.y)
                    return Offset(0f, used)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (currentOffsetY() != 0f) {
                    settleOrDismiss(available.y)
                    return available
                }
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (currentOffsetY() != 0f) {
                    settleOrDismiss(available.y)
                    return available
                }
                return Velocity.Zero
            }
        }
    }

    val draggableState = rememberDraggableState { delta ->
        applyDragDelta(delta)
    }

    Dialog(
        onDismissRequest = {
            if (currentDismissible) requestDismiss()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = dismissible,
            dismissOnClickOutside = false
        )
    ) {
        ConfigureBottomSheetWindow(
            containerColor = containerColor,
            isDark = isDark
        )
        val sheetSnackbarState = remember { SnackbarHostState() }
        val hostToken = remember { Any() }
        DsToastCollector(state = sheetSnackbarState, hostToken = hostToken)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val h = sheetHeightPx
                    val progress = if (!initialized || h <= 0f) 0f
                    else (1f - currentOffsetY().coerceAtLeast(0f) / h).coerceIn(0f, 1f)
                    val alpha = AppMotion.Sheet.scrimAlpha(progress, isDark)
                    if (alpha > 0.002f) {
                        drawRect(Color.Black.copy(alpha = alpha))
                    }
                }
        ) {
            // Outside scrim tap-to-dismiss target
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures {
                            if (currentDismissible && !dismissing) {
                                requestDismiss()
                            }
                        }
                    }
            )

            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .statusBarsPadding()
                    .padding(top = 12.dp)
                    .widthIn(max = sheetMaxWidth)
                    .fillMaxWidth()
                    .nestedScroll(nestedScrollConnection)
                    .draggable(
                        state = draggableState,
                        orientation = Orientation.Vertical,
                        enabled = !dismissing,
                        onDragStarted = { beginDragIfNeeded() },
                        onDragStopped = { velocity -> settleOrDismiss(velocity) }
                    )
                    .onSizeChanged { size ->
                        if (size.height > 0) {
                            sheetHeightPx = size.height.toFloat()
                        }
                    }
                    .graphicsLayer {
                        translationY = currentOffsetY()
                        alpha = if (initialized) 1f else 0f
                    }
                    .drawBehind {
                        // Extend container fill below the bottom edge so upward rubber-band never exposes a gap.
                        val extra = maxOverdragPx + 32.dp.toPx()
                        drawRect(
                            color = containerColor,
                            topLeft = Offset(0f, size.height - 1f),
                            size = Size(size.width, extra)
                        )
                    }
            ) {
                Surface(
                    modifier = modifier.fillMaxWidth(),
                    shape = shape,
                    color = containerColor,
                    contentColor = contentColor,
                    tonalElevation = AgclioDesign.elevation.flat,
                    shadowElevation = 0.dp
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(resolvedInsets())
                    ) {
                        if (dismissible) {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                BottomSheetDefaults.DragHandle()
                            }
                        }
                        // Disable BouncyOverscroll inside bottom sheets so inner verticalScroll/LazyColumn
                        // never swallow downward drags before the sheet's NestedScrollConnection.
                        CompositionLocalProvider(LocalOverscrollFactory provides null) {
                            content()
                        }
                    }
                }
            }

            DsWindowNotificationOverlay(
                state = sheetSnackbarState,
                topOffsetDp = 64.dp,
                useStatusBarsInset = true,
                backdrop = true
            )
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun ConfigureBottomSheetWindow(
    containerColor: Color,
    isDark: Boolean
) {
    val view = LocalView.current
    if (view.isInEditMode) return
    val lightNavBars = containerColor.luminance() > 0.179f
    DisposableEffect(view, isDark, lightNavBars) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setDimAmount(0f)
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !isDark
            controller.isAppearanceLightNavigationBars = lightNavBars
        }
        onDispose {}
    }
}

/** Unified header for [DsBottomSheet]: optional leading mark, title, single-line subtitle, and trailing actions. */
@Composable
fun DsSheetHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        if (leading != null) {
            leading()
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = AgclioDesign.typography.pageTitle.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (actions != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                content = actions
            )
        }
    }
}
