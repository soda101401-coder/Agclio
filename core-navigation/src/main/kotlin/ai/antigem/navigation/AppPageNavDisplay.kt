package ai.antigem.navigation

import ai.antigem.theme.AppMotion
import androidx.activity.BackEventCompat
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.rememberDevicePageShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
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
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.LaunchedEffect(context) { ai.antigem.theme.BackTransitionStylePrefs.ensureInit(context) }
    val backStyle by ai.antigem.theme.BackTransitionStylePrefs.style.collectAsState()
    val reducedMotion = LocalReducedMotion.current
    val latestContent by rememberUpdatedState(content)
    val pageShape = rememberDevicePageShape()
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
                // Clip each destination before NavDisplay applies its scale transition.
                Box(Modifier.fillMaxSize().clip(pageShape), propagateMinConstraints = true) { latestContent(route) }
            }
        }
    )
}
