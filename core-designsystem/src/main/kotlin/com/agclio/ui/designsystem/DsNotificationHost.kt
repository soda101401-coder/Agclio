package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.Ios27Motion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToast
import com.agclio.ui.components.ChatToastType
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class DsNoticeVisuals(
    override val message: String,
    val subtitle: String? = null,
    val detail: String? = null,
    val type: ChatToastType,
    override val duration: SnackbarDuration,
    override val actionLabel: String? = null,
    override val withDismissAction: Boolean = false,
    val showAppLogo: Boolean = false,
    val dedupeKey: String? = null,
    val isLongDuration: Boolean = false
) : SnackbarVisuals

suspend fun SnackbarHostState.showAppToast(toast: ChatToast) {
    val activeVisuals = currentSnackbarData?.visuals as? DsNoticeVisuals
    if (!toast.dedupeKey.isNullOrBlank() &&
        activeVisuals?.dedupeKey == toast.dedupeKey &&
        activeVisuals.message == toast.message &&
        activeVisuals.detail == toast.detail
    ) {
        return
    }
    val longDuration = toast.longDuration || toast.type == ChatToastType.ERROR
    val visuals = DsNoticeVisuals(
        message = toast.message,
        subtitle = toast.subtitle,
        detail = toast.detail,
        type = toast.type,
        // Driven by DsNotificationSnackbarRenderer so expanding a log notice pauses auto-dismiss.
        duration = SnackbarDuration.Indefinite,
        actionLabel = toast.actionLabel,
        withDismissAction = toast.showDismiss,
        showAppLogo = toast.showAppLogo,
        dedupeKey = toast.dedupeKey,
        isLongDuration = longDuration
    )
    val result = showSnackbar(visuals)
    if (result == SnackbarResult.ActionPerformed) {
        toast.onAction?.invoke()
    }
}

@Composable
fun DsToastCollector(
    state: SnackbarHostState,
    hostToken: Any
) {
    DisposableEffect(hostToken) {
        AppToastHelper.registerHost(hostToken)
        onDispose { AppToastHelper.unregisterHost(hostToken) }
    }
    val activeHost by AppToastHelper.activeHost.collectAsStateWithLifecycle()
    val isTopHost = activeHost === hostToken
    LaunchedEffect(state, hostToken, isTopHost) {
        if (isTopHost) {
            state.collectAppToasts()
        }
    }
}

/**
 * Collects [AppToastHelper.toastFlow] without letting low-priority INFO/SUCCESS toasts
 * preempt an active ERROR or actionable notice.
 */
suspend fun SnackbarHostState.collectAppToasts() {
    coroutineScope {
        var activeJob: Job? = null
        var activeProtected = false
        AppToastHelper.toastFlow.collect { toast ->
            val activeVisuals = currentSnackbarData?.visuals as? DsNoticeVisuals
            if (!toast.dedupeKey.isNullOrBlank() &&
                activeVisuals?.dedupeKey == toast.dedupeKey &&
                activeVisuals.message == toast.message &&
                activeVisuals.detail == toast.detail
            ) {
                return@collect
            }
            val incomingProtected = toast.type == ChatToastType.ERROR ||
                (toast.actionLabel != null && toast.onAction != null)
            val currentRunning = activeJob?.isActive == true
            if (currentRunning && activeProtected && !incomingProtected) {
                return@collect
            }
            if (currentRunning) {
                activeJob?.cancel()
                currentSnackbarData?.dismiss()
            }
            activeProtected = incomingProtected
            activeJob = launch {
                try {
                    showAppToast(toast)
                } finally {
                    if (activeJob === coroutineContext[Job]) {
                        activeProtected = false
                    }
                }
            }
        }
    }
}

/** A visual slot outlives its Material queue entry. Never deliver a callback to its replacement. */
internal class DsNoticePresentation(val data: SnackbarData) {
    val visibility = MutableTransitionState(false)
    var dragPx by mutableFloatStateOf(0f)
    var mounted by mutableStateOf(false)
    private var handled by mutableStateOf(false)

    fun accepts(active: SnackbarData?): Boolean = !handled && active === data

    fun finish(active: SnackbarData?, action: Boolean = false): Boolean {
        if (!accepts(active)) return false
        handled = true
        // Keep the action/queue contract immediate; only visual disposal waits for M08.
        if (action) data.performAction() else data.dismiss()
        return true
    }

    fun canRelease(active: SnackbarData?): Boolean =
        active !== data && !mounted && !visibility.targetState && !visibility.currentState && visibility.isIdle
}

@Composable
private fun DsNoticeFrame(
    state: SnackbarHostState,
    content: @Composable (DsNoticePresentation) -> Unit,
) {
    val active = state.currentSnackbarData
    val incoming = remember(state, active) { active?.let(::DsNoticePresentation) }
    var retained by remember(state) { mutableStateOf<DsNoticePresentation?>(null) }
    val frame = retained ?: incoming ?: return
    frame.visibility.targetState = frame.accepts(active)
    val finished = frame.canRelease(active)
    SideEffect { retained = if (finished) null else frame }
    // Keep the popup, card, expansion and drag together through the actual transition,
    // including interrupted enters and system animation scales other than 1x.
    content(frame)
}

/** One resting position for every window, preserving the existing Activity gap and shadow allowance. */
internal fun dsWindowNoticePopupTopPx(density: Density, safeTopPx: Int, useStatusBarsInset: Boolean): Int =
    with(density) {
        val inset = if (useStatusBarsInset) safeTopPx else 0
        val shadowCompensationPx = (DS_POPOVER_SHADOW_INSET - 4.dp).roundToPx()
        val minTopInsetPx = 8.dp.toPx().toInt()
        (inset + 64.dp.roundToPx() - shadowCompensationPx).coerceAtLeast(minTopInsetPx)
    }

@Composable
fun DsWindowNotificationOverlay(
    state: SnackbarHostState,
    // False only when the platform already fits this window inside the system bars.
    useStatusBarsInset: Boolean = true,
    backdrop: Boolean = true
) {
    DsNoticeFrame(state) { frame ->
        val density = LocalDensity.current
        val safeTopPx = WindowInsets.statusBars.union(WindowInsets.displayCutout).getTop(density)
        val top = dsWindowNoticePopupTopPx(density, safeTopPx, useStatusBarsInset)
        // Move the small window, not the card outside its own window's clipping bounds.
        Popup(
            alignment = Alignment.TopCenter,
            offset = IntOffset(0, top + frame.dragPx.roundToInt()),
            properties = PopupProperties(
                focusable = false,
                dismissOnBackPress = false,
                dismissOnClickOutside = false
            )
        ) {
            DsClearMaterialBackdrop {
                DsNotificationContent(state, frame, Modifier, backdrop, windowMoves = true)
            }
        }
    }
}

/** Non-focusable top-center floating status card anchored below the status bar. */
@Composable
fun DsTopStatusPopup(
    topOffsetDp: Dp = 12.dp,
    shape: Shape = DsSquircleShape(AgclioDesign.radii.lg),
    containerColor: Color = dsElevatedFloatingSurfaceColor(),
    border: BorderStroke? = null,
    shadowElevation: Dp = AgclioDesign.elevation.floating,
    tonalElevation: Dp = 0.dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val isDark = isAppInDarkTheme()
    val density = LocalDensity.current
    val statusBarTop = WindowInsets.statusBars.getTop(density)
    val shadowInsetPx = with(density) { DS_POPOVER_SHADOW_INSET.roundToPx() }
    val topOffsetPx = (statusBarTop + with(density) { topOffsetDp.roundToPx() } - shadowInsetPx).coerceAtLeast(0)
    val shadowAlphaScale = containerColor.alpha.coerceIn(0f, 1f)
    val shadowMod = if (shadowElevation > 0.dp && shadowAlphaScale > 0.001f) {
        Modifier.dsSoftPopoverShadow(
            elevation = shadowElevation.coerceAtLeast(if (isDark) 14.dp else 16.dp),
            cornerRadius = AgclioDesign.radii.lg,
            isDark = isDark,
            alphaScale = shadowAlphaScale,
        )
    } else Modifier
    Popup(
        alignment = Alignment.TopCenter,
        offset = IntOffset(0, topOffsetPx),
        properties = PopupProperties(
            focusable = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    ) {
        DsClearMaterialBackdrop {
            Box(Modifier.padding(DS_POPOVER_SHADOW_INSET)) {
                Surface(
                    modifier = modifier
                        .then(shadowMod)
                        .dsSurfaceInnerRim(
                            shape = shape,
                            tier = DsSurfaceRimTier.TACTILE,
                            enabled = border == null && containerColor.alpha > 0.01f,
                        ).dsBorder(border, shape),
                    shape = shape,
                    color = containerColor,
                    contentColor = androidx.compose.material3.contentColorFor(containerColor),
                    border = null,
                    shadowElevation = 0.dp,
                    tonalElevation = tonalElevation,
                    content = content,
                )
            }
        }
    }
}

/** Shared renderer for floating top notifications using M08 enter/exit motion. */
@Composable
fun DsNotificationSnackbarRenderer(
    state: SnackbarHostState,
    modifier: Modifier = Modifier,
    backdrop: Boolean = false
) {
    DsNoticeFrame(state) { frame ->
        DsNotificationContent(state, frame, modifier, backdrop, windowMoves = false)
    }
}

@Composable
private fun DsNotificationContent(
    state: SnackbarHostState,
    frame: DsNoticePresentation,
    modifier: Modifier,
    backdrop: Boolean,
    windowMoves: Boolean,
) {
    val reduced = AgclioDesign.reducedMotion
    val density = LocalDensity.current
    val accessibilityManager = LocalAccessibilityManager.current
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val maxDetailHeight = (screenHeightDp * 0.30f).dp.coerceIn(120.dp, 220.dp)
    val minDismissThresholdPx = with(density) { 28.dp.toPx() }
    val defaultCardHeightPx = with(density) { 52.dp.toPx() }
    val cardHeightPxRef = remember(frame) { androidx.compose.ui.node.Ref<Float>().apply { value = defaultCardHeightPx } }
    fun currentDismissThresholdPx(): Float =
        ((cardHeightPxRef.value ?: defaultCardHeightPx) * Ios27Motion.BannerDismissFraction).coerceAtLeast(minDismissThresholdPx)
    val maxPullPx = with(density) { Ios27Motion.BannerPullExtent.toPx() }
    val dismissVelocityPx = with(density) { Ios27Motion.BannerDismissVelocityDpPerSec.dp.toPx() }
    val data = frame.data
    val interactive = frame.accepts(state.currentSnackbarData)
    var expanded by remember(frame) { mutableStateOf(false) }
    var dragging by remember(frame) { mutableStateOf(false) }
    var release by remember(frame) { mutableIntStateOf(0) }
    var releaseVelocityPx by remember(frame) { mutableFloatStateOf(0f) }

    if (!interactive && dragging) {
        dragging = false
        releaseVelocityPx = 0f
    }

    // M08 timed auto-dismiss: never remove an expanded log or interrupt a drag.
    LaunchedEffect(frame, interactive, expanded, dragging, accessibilityManager) {
        if (!interactive || expanded || dragging) return@LaunchedEffect
        val nv = data.visuals as? DsNoticeVisuals ?: return@LaunchedEffect
        val baseMs = if (nv.isLongDuration) 8000L else 4000L
        val hasControls = nv.actionLabel != null || nv.withDismissAction ||
            dsNotificationHasExpandableDetail(nv.message, nv.detail)
        val timeoutMs = accessibilityManager?.calculateRecommendedTimeoutMillis(
            originalTimeoutMillis = baseMs,
            containsIcons = true,
            containsText = true,
            containsControls = hasControls
        ) ?: baseMs
        delay(timeoutMs)
        frame.finish(state.currentSnackbarData)
    }
    // A new drag or exit cancels this rebound in place; no per-delta jobs can reset an exit.
    LaunchedEffect(frame, interactive, dragging, release, reduced) {
        if (!interactive || dragging || frame.dragPx == 0f) return@LaunchedEffect
        val initialVelocity = releaseVelocityPx
        releaseVelocityPx = 0f
        if (reduced) {
            frame.dragPx = 0f
        } else {
            animate(
                initialValue = frame.dragPx,
                targetValue = 0f,
                initialVelocity = initialVelocity,
                animationSpec = AppMotion.Springs.bannerRebound(reduced)
            ) { value, _ ->
                if (!dragging && frame.accepts(state.currentSnackbarData)) frame.dragPx = value
            }
            if (!dragging && frame.accepts(state.currentSnackbarData)) {
                frame.dragPx = 0f
            }
        }
    }
    Box(modifier) {
        // Material retains responsibility for the queue and non-Agclio snackbar durations.
        SnackbarHost(hostState = state) { }
        key(frame) {
            AnimatedVisibility(
                visibleState = frame.visibility,
                enter = AppMotion.Transitions.notificationEnter(reduced),
                exit = AppMotion.Transitions.notificationExit(reduced)
            ) {
                DisposableEffect(frame) {
                    frame.mounted = true
                    onDispose {
                        frame.mounted = false
                        dragging = false
                        releaseVelocityPx = 0f
                    }
                }
                val visuals = data.visuals
                val noticeVisuals = visuals as? DsNoticeVisuals
                val type = noticeVisuals?.type ?: ChatToastType.INFO
                DsNotificationCard(
                    message = visuals.message,
                    subtitle = noticeVisuals?.subtitle,
                    detail = noticeVisuals?.detail,
                    type = type,
                    actionLabel = visuals.actionLabel,
                    onAction = { frame.finish(state.currentSnackbarData, action = true) },
                    onDismiss = { frame.finish(state.currentSnackbarData) },
                    showDismiss = visuals.withDismissAction,
                    showAppLogo = noticeVisuals?.showAppLogo == true,
                    backdrop = backdrop,
                    expanded = expanded,
                    onExpandedChange = { if (frame.accepts(state.currentSnackbarData)) expanded = it },
                    maxDetailHeight = maxDetailHeight,
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = if (windowMoves) DS_POPOVER_SHADOW_INSET else 4.dp)
                        .onSizeChanged { if (it.height > 0) cardHeightPxRef.value = it.height.toFloat() }
                        .graphicsLayer {
                            val offset = frame.dragPx
                            if (!windowMoves) translationY = offset
                            scaleX = 1f
                            scaleY = 1f
                        }
                        .then(
                            when {
                                !interactive -> Modifier.clearAndSetSemantics {}
                                expanded -> Modifier
                                else -> Modifier.pointerInput(frame, minDismissThresholdPx, defaultCardHeightPx, maxPullPx, dismissVelocityPx) {
                                    val velocityTracker = VelocityTracker()
                                    var rawDragPx = 0f
                                    detectVerticalDragGestures(
                                        onDragStart = {
                                            dragging = true
                                            releaseVelocityPx = 0f
                                            val maxUpDragPx = -currentDismissThresholdPx() * 2.4f
                                            rawDragPx = if (frame.dragPx > 0f) {
                                                Ios27Motion.inverseRubberBand(frame.dragPx, maxPullPx)
                                            } else {
                                                frame.dragPx.coerceAtLeast(maxUpDragPx)
                                            }
                                            velocityTracker.resetTracking()
                                        },
                                        onVerticalDrag = { change, amount ->
                                            if (frame.accepts(state.currentSnackbarData)) {
                                                val maxUpDragPx = -currentDismissThresholdPx() * 2.4f
                                                rawDragPx = (rawDragPx + amount).coerceAtLeast(maxUpDragPx)
                                                velocityTracker.addPosition(change.uptimeMillis, Offset(0f, rawDragPx))
                                                frame.dragPx = if (rawDragPx > 0f) {
                                                    Ios27Motion.rubberBand(rawDragPx, maxPullPx)
                                                } else {
                                                    rawDragPx
                                                }
                                            }
                                        },
                                        onDragEnd = {
                                            val vy = velocityTracker.calculateVelocity().y
                                            if (frame.dragPx <= -currentDismissThresholdPx() || vy <= -dismissVelocityPx) {
                                                releaseVelocityPx = 0f
                                                frame.finish(state.currentSnackbarData)
                                            } else {
                                                releaseVelocityPx = vy.coerceIn(-dismissVelocityPx * 1.5f, dismissVelocityPx * 1.5f)
                                            }
                                            dragging = false
                                            release++
                                        },
                                        onDragCancel = {
                                            releaseVelocityPx = 0f
                                            dragging = false
                                            release++
                                        }
                                    )
                                }.semantics { dismiss { frame.finish(state.currentSnackbarData) } }
                            }
                        )
                )
            }
        }
    }
}
