package ai.antigem.navigation

import ai.antigem.theme.AppMotion
import ai.antigem.theme.BackTransitionStylePrefs
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.ui.designsystem.DsKeyboardInsetHold
import androidx.activity.BackEventCompat
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay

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
    val backStyle by BackTransitionStylePrefs.style.collectAsState()
    val reducedMotion = LocalReducedMotion.current
    val latestContent by rememberUpdatedState(content)
    val latestTopRoute by rememberUpdatedState(backStack.lastOrNull())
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
                // Plan C: avoid per-frame rounded-corner offscreen clipping during horizontal slide transitions.
                // Hold bottom IME inset on background routes so pushing a keyboard route doesn't relayout underneath.
                DsKeyboardInsetHold(
                    isActive = latestTopRoute == route,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    latestContent(route)
                }
            }
        }
    )
}
