package ai.antigem.ui.components

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsNotificationCard
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

private data class NoticeVisuals(
    override val message: String,
    val type: ChatToastType,
    override val duration: SnackbarDuration,
    override val actionLabel: String? = null,
    override val withDismissAction: Boolean = false
) : SnackbarVisuals

/** One notification queue per foreground activity, shared by all routes and their action notices. */
@Composable
fun AppNotificationHost(content: @Composable () -> Unit) {
    val state = remember { SnackbarHostState() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(state, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            AppToastHelper.toastFlow.collectLatest { toast ->
                state.showSnackbar(NoticeVisuals(
                    toast.message, toast.type,
                    if (toast.longDuration || toast.type == ChatToastType.ERROR) SnackbarDuration.Long else SnackbarDuration.Short
                ))
            }
        }
    }
    CompositionLocalProvider(LocalSnackbarHostState provides state) {
        Box(Modifier.fillMaxSize()) {
            content()
            val active = state.currentSnackbarData
            var keepPopup by remember { mutableStateOf(false) }
            val reducedMotion = AntiGemDesign.reducedMotion
            LaunchedEffect(active, reducedMotion) {
                if (active != null) keepPopup = true
                else {
                    delay(AppMotion.Durations.resolve(AppMotion.Durations.NORMAL, reducedMotion).toLong())
                    keepPopup = false
                }
            }
            if (active != null || keepPopup) {
                val density = LocalDensity.current
                val top = WindowInsets.statusBars.getTop(density) + with(density) { 64.dp.roundToPx() }
                Popup(
                    alignment = Alignment.TopCenter,
                    offset = IntOffset(0, top),
                    properties = PopupProperties(
                        focusable = false,
                        dismissOnBackPress = false,
                        dismissOnClickOutside = false
                    )
                ) {
                    AppNotificationSnackbarHost(state, backdrop = true)
                }
            }
        }
    }
}


/** Shared renderer for a separate modal window's actionable notices. */
@Composable
fun AppNotificationSnackbarHost(state: SnackbarHostState, modifier: Modifier = Modifier, backdrop: Boolean = false) {
    val reduced = AntiGemDesign.reducedMotion
    val active = state.currentSnackbarData
    var retained by remember { mutableStateOf<SnackbarData?>(null) }
    SideEffect { if (active != null) retained = active }
    val transition = remember { MutableTransitionState(false) }
    transition.targetState = active != null

    Box(modifier) {
        // Preserve Material's queue, timeout and accessibility duration without stacking
        // its visual transition on top of the shared M08 notification motion.
        SnackbarHost(hostState = state) { }
        AnimatedVisibility(
            visibleState = transition,
            enter = AppMotion.Transitions.notificationEnter(reduced),
            exit = AppMotion.Transitions.notificationExit(reduced)
        ) {
            val data = active ?: retained
            if (data != null) {
                val visuals = data.visuals
                val type = (visuals as? NoticeVisuals)?.type ?: ChatToastType.INFO
                DsNotificationCard(
                    message = visuals.message,
                    type = type,
                    actionLabel = visuals.actionLabel,
                    onAction = { if (state.currentSnackbarData === data) data.performAction() },
                    onDismiss = { if (state.currentSnackbarData === data) data.dismiss() },
                    showDismiss = visuals.withDismissAction,
                    backdrop = backdrop,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
        }
    }
    LaunchedEffect(active, transition.currentState, transition.isIdle) {
        if (active == null && transition.isIdle && !transition.currentState) retained = null
    }
}
