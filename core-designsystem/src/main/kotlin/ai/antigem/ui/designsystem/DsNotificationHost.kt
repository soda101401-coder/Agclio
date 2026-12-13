package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToast
import ai.antigem.ui.components.ChatToastType
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest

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
    val activeHost by AppToastHelper.activeHost.collectAsState()
    val isTopHost = activeHost === hostToken
    LaunchedEffect(state, hostToken, isTopHost) {
        if (isTopHost) {
            AppToastHelper.toastFlow.collectLatest { toast ->
                state.showAppToast(toast)
            }
        }
    }
}

@Composable
fun DsWindowNotificationOverlay(
    state: SnackbarHostState,
    topOffsetDp: Dp = 64.dp,
    useStatusBarsInset: Boolean = true,
    backdrop: Boolean = true
) {
    val active = state.currentSnackbarData
    var keepPopup by remember { mutableStateOf(false) }
    val reducedMotion = AgclioDesign.reducedMotion
    LaunchedEffect(active, reducedMotion) {
        if (active != null) keepPopup = true
        else {
            delay(AppMotion.Durations.resolve(AppMotion.Durations.NORMAL, reducedMotion).toLong())
            keepPopup = false
        }
    }
    if (active != null || keepPopup) {
        val density = LocalDensity.current
        val statusBarTop = if (useStatusBarsInset) WindowInsets.statusBars.getTop(density) else 0
        val top = statusBarTop + with(density) { topOffsetDp.roundToPx() }
        Popup(
            alignment = Alignment.TopCenter,
            offset = IntOffset(0, top),
            properties = PopupProperties(
                focusable = false,
                dismissOnBackPress = false,
                dismissOnClickOutside = false
            )
        ) {
            DsClearMaterialBackdrop {
                DsNotificationSnackbarRenderer(state = state, backdrop = backdrop)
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
    val reduced = AgclioDesign.reducedMotion
    val active = state.currentSnackbarData
    var retained by remember { mutableStateOf<SnackbarData?>(null) }
    SideEffect { if (active != null) retained = active }
    val transition = remember { MutableTransitionState(false) }
    transition.targetState = active != null
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val accessibilityManager = LocalAccessibilityManager.current
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val maxDetailHeight = (screenHeightDp * 0.30f).dp.coerceIn(120.dp, 220.dp)
    val dismissThresholdPx = with(density) { 28.dp.toPx() }
    val dragOffsetY = remember { Animatable(0f) }
    var expanded by remember(active) { mutableStateOf(false) }

    LaunchedEffect(active) {
        if (active != null && dragOffsetY.value != 0f) {
            dragOffsetY.snapTo(0f)
        }
    }

    // M08 timed auto-dismiss: pauses while user expands a log notification so it never vanishes mid-read.
    LaunchedEffect(active, expanded, accessibilityManager) {
        val current = active ?: return@LaunchedEffect
        if (expanded) return@LaunchedEffect
        val nv = current.visuals as? DsNoticeVisuals ?: return@LaunchedEffect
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
        if (state.currentSnackbarData === current) current.dismiss()
    }

    Box(modifier) {
        // Preserve Material's queue without stacking its visual transition on top of M08 motion.
        SnackbarHost(hostState = state) { }
        AnimatedVisibility(
            visibleState = transition,
            enter = AppMotion.Transitions.notificationEnter(reduced),
            exit = AppMotion.Transitions.notificationExit(reduced)
        ) {
            val data = active ?: retained
            if (data != null) {
                val visuals = data.visuals
                val noticeVisuals = visuals as? DsNoticeVisuals
                val type = noticeVisuals?.type ?: ChatToastType.INFO
                DsNotificationCard(
                    message = visuals.message,
                    subtitle = noticeVisuals?.subtitle,
                    detail = noticeVisuals?.detail,
                    type = type,
                    actionLabel = visuals.actionLabel,
                    onAction = { if (state.currentSnackbarData === data) data.performAction() },
                    onDismiss = { if (state.currentSnackbarData === data) data.dismiss() },
                    showDismiss = visuals.withDismissAction,
                    showAppLogo = noticeVisuals?.showAppLogo == true,
                    backdrop = backdrop,
                    expanded = expanded,
                    onExpandedChange = { expanded = it },
                    maxDetailHeight = maxDetailHeight,
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .graphicsLayer {
                            val offset = dragOffsetY.value
                            translationY = offset
                            if (offset < 0f) {
                                val fraction = (-offset / (dismissThresholdPx * 2.5f)).coerceIn(0f, 0.12f)
                                scaleX = 1f - fraction * 0.5f
                                scaleY = 1f - fraction * 0.5f
                            }
                        }
                        .then(
                            if (expanded) Modifier
                            else Modifier.pointerInput(data, reduced) {
                            detectVerticalDragGestures(
                                onVerticalDrag = { _, dragAmount ->
                                    val next = (dragOffsetY.value + dragAmount * 0.65f).coerceIn(-dismissThresholdPx * 2.4f, 12f)
                                    scope.launch { dragOffsetY.snapTo(next) }
                                },
                                onDragEnd = {
                                    if (dragOffsetY.value <= -dismissThresholdPx) {
                                        if (state.currentSnackbarData === data) data.dismiss()
                                    } else {
                                        scope.launch {
                                            if (reduced) dragOffsetY.snapTo(0f)
                                            else dragOffsetY.animateTo(0f, AppMotion.Springs.snappy())
                                        }
                                    }
                                },
                                onDragCancel = {
                                    scope.launch {
                                        if (reduced) dragOffsetY.snapTo(0f)
                                        else dragOffsetY.animateTo(0f, AppMotion.Springs.snappy())
                                    }
                                }
                            )
                        }
                        )
                )
            }
        }
    }
    LaunchedEffect(active, transition.currentState, transition.isIdle) {
        if (active == null && transition.isIdle && !transition.currentState) retained = null
    }
}
