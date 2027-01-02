package com.agclio.navigation

import com.agclio.theme.AppMotion
import com.agclio.theme.BackTransitionStylePrefs
import com.agclio.theme.LocalReducedMotion
import com.agclio.ui.designsystem.DsKeyboardInsetHold
import com.agclio.ui.designsystem.DsRouteMotionHold
import com.agclio.ui.designsystem.LocalMaterialPageActive
import androidx.activity.BackEventCompat
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay
import kotlinx.coroutines.delay

/**
 * Shared full-page navigation motion. Navigation 3 owns the predictive gesture,
 * destination preview, commit and cancellation; AppMotion owns the appearance.
 * Keep the stack unchanged during preview. Only onBack commits a pop.
 */
@Composable
fun <T : Any> AppPageNavDisplay(
    backStack: List<T>,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit
) {
    val context = LocalContext.current
    LaunchedEffect(context) { BackTransitionStylePrefs.ensureInit(context) }
    val backStyle by BackTransitionStylePrefs.style.collectAsStateWithLifecycle()
    val reducedMotion = LocalReducedMotion.current
    val latestContent by rememberUpdatedState(content)
    val currentTopRoute = backStack.lastOrNull()
    val latestTopRoute by rememberUpdatedState(currentTopRoute)
    val latestReducedMotion by rememberUpdatedState(reducedMotion)
    var routeTransitionActive by remember { mutableStateOf(false) }
    var lastRouteSignature by remember { mutableStateOf<Pair<Int, T?>?>(null) }

    LaunchedEffect(backStack.size, currentTopRoute) {
        val nextSignature = backStack.size to currentTopRoute
        val previous = lastRouteSignature
        lastRouteSignature = nextSignature
        if (previous == null || previous == nextSignature || latestReducedMotion) {
            routeTransitionActive = false
            return@LaunchedEffect
        }
        routeTransitionActive = true
        delay(AppMotion.Durations.EMPHASIZED.toLong())
        routeTransitionActive = false
    }
    LaunchedEffect(latestReducedMotion) {
        if (latestReducedMotion) routeTransitionActive = false
    }

    NavDisplay(
        backStack = backStack,
        modifier = modifier,
        onBack = { onBack() },
        transitionSpec = { AppMotion.Transitions.pagePush(backStyle, forward = true, reducedMotion = reducedMotion) },
        popTransitionSpec = { AppMotion.Transitions.pagePush(backStyle, forward = false, reducedMotion = reducedMotion) },
        predictivePopTransitionSpec = { edge ->
            AppMotion.Transitions.predictivePopForStyle(
                style = backStyle,
                reducedMotion = reducedMotion,
                direction = if (edge == BackEventCompat.EDGE_RIGHT) -1 else 1
            )
        },
        entryProvider = { route ->
            NavEntry(route) {
                val isTopRoute = latestTopRoute == route
                // Plan C: avoid per-frame rounded-corner offscreen clipping during horizontal slide transitions.
                // Pause decorative loops during active transitions or while covered, and hold background IME insets.
                CompositionLocalProvider(LocalMaterialPageActive provides isTopRoute) {
                    DsRouteMotionHold(isMoving = routeTransitionActive || !isTopRoute) {
                        DsKeyboardInsetHold(
                            isActive = isTopRoute,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            latestContent(route)
                        }
                    }
                }
            }
        }
    )
}
