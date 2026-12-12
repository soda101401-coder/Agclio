package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsClearMaterialBackdrop
import ai.antigem.ui.designsystem.DsMaterialHost
import ai.antigem.ui.designsystem.DsNotificationSnackbarRenderer
import ai.antigem.ui.designsystem.DsWindowNotificationOverlay
import ai.antigem.ui.designsystem.dsMaterialSource
import ai.antigem.ui.designsystem.showAppToast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest

/** One notification queue per foreground activity, shared by all routes and their action notices. */
@Composable
fun AppNotificationHost(content: @Composable () -> Unit) {
    val state = remember { SnackbarHostState() }
    val hostToken = remember { Any() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    DisposableEffect(hostToken) {
        AppToastHelper.registerHost(hostToken)
        onDispose { AppToastHelper.unregisterHost(hostToken) }
    }

    val activeHost by AppToastHelper.activeHost.collectAsState()
    val isTopHost = activeHost === hostToken

    LaunchedEffect(state, lifecycle, isTopHost) {
        if (!isTopHost) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            AppToastHelper.toastFlow.collectLatest { toast ->
                state.showAppToast(toast)
            }
        }
    }

    val hasActiveToast = state.currentSnackbarData != null
    CompositionLocalProvider(LocalSnackbarHostState provides state) {
        DsMaterialHost(enabled = hasActiveToast) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().dsMaterialSource(visible = hasActiveToast)) {
                    DsClearMaterialBackdrop {
                        content()
                    }
                }
                DsWindowNotificationOverlay(state = state, backdrop = hasActiveToast)
            }
        }
    }
}

/** Shared renderer for a separate modal window's actionable notices. */
@Composable
fun AppNotificationSnackbarHost(state: SnackbarHostState, modifier: Modifier = Modifier, backdrop: Boolean = false) {
    DsNotificationSnackbarRenderer(state = state, modifier = modifier, backdrop = backdrop)
}
