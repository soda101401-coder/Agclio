package ai.antigem.navigation

import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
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
    val reducedMotion = LocalReducedMotion.current
    val latestContent by rememberUpdatedState(content)
    NavDisplay(
        backStack = backStack,
        modifier = modifier,
        onBack = { onBack() },
        transitionSpec = { AppMotion.Transitions.horizontalPush(forward = true, reducedMotion = reducedMotion) },
        popTransitionSpec = { AppMotion.Transitions.horizontalPush(forward = false, reducedMotion = reducedMotion) },
        predictivePopTransitionSpec = { _ -> AppMotion.Transitions.predictivePop(reducedMotion) },
        entryProvider = { route -> NavEntry(route) { latestContent(route) } }
    )
}
