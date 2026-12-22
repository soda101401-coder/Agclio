package ai.antigem

import ai.antigem.theme.AppMotion
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

private const val ROUTE_ENTER_START_ALPHA = 0.86f

/** Visual-only first-frame treatment; predictive back keeps its existing interactive transform. */
@Composable
internal fun rememberAppRouteEnterAlpha(
    route: Any,
    reducedMotion: Boolean,
    skipFade: Boolean,
    onSkipConsumed: () -> Unit,
): () -> Float {
    var settledRoute by remember { mutableStateOf(route) }
    val alpha = remember { Animatable(1f) }
    val entering = route != settledRoute && !reducedMotion && !skipFade
    LaunchedEffect(route, reducedMotion, skipFade) {
        if (reducedMotion || skipFade) {
            settledRoute = route
            alpha.snapTo(1f)
            if (skipFade) onSkipConsumed()
        } else if (route != settledRoute) {
            alpha.snapTo(ROUTE_ENTER_START_ALPHA)
            settledRoute = route
            alpha.animateTo(1f, AppMotion.standardTween(AppMotion.Durations.FAST))
        }
    }
    return {
        when {
            reducedMotion || skipFade -> 1f
            entering -> ROUTE_ENTER_START_ALPHA
            else -> alpha.value
        }
    }
}
