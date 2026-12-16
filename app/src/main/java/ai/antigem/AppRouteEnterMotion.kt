package ai.antigem

import ai.antigem.theme.AppMotion
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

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
    val waitingForFirstFrame = route != settledRoute && !reducedMotion && !skipFade
    LaunchedEffect(route, reducedMotion, skipFade) {
        if (reducedMotion || skipFade) {
            settledRoute = route
            alpha.snapTo(1f)
            if (skipFade) onSkipConsumed()
        } else if (route != settledRoute) {
            alpha.snapTo(0f)
            settledRoute = route
            alpha.animateTo(1f, AppMotion.standardTween(AppMotion.Durations.FAST))
        }
    }
    return { if (reducedMotion || skipFade) 1f else if (waitingForFirstFrame) 0f else alpha.value }
}
