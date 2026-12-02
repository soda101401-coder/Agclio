package ai.antigem.navigation

import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.rememberDevicePageShape
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Retained surfaces use the same M11 visual contract as AppPageNavDisplay.
 * Preview never commits navigation; cancellation returns to the initial visual state.
 */
@Composable
fun rememberAppPredictiveBackProgress(enabled: Boolean, onBack: (Boolean) -> Unit): State<Float> {
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val latestBack by rememberUpdatedState(onBack)
    val reducedMotion by rememberUpdatedState(LocalReducedMotion.current)
    LaunchedEffect(enabled) {
        if (!enabled) progress.snapTo(0f)
    }
    PredictiveBackHandler(enabled = enabled) { events ->
        try {
            progress.snapTo(0f)
            events.collect { event ->
                progress.snapTo(if (reducedMotion) 0f else event.progress.coerceIn(0f, 1f))
            }
            val previewed = progress.value > 0f
            if (previewed && !reducedMotion) {
                progress.animateTo(1f, AppMotion.standardTween(AppMotion.Durations.PREDICTIVE_BACK_COMMIT))
            }
            latestBack(previewed)
            progress.snapTo(0f)
        } catch (cancelled: CancellationException) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                if (reducedMotion) progress.snapTo(0f)
                else progress.animateTo(0f, AppMotion.Springs.predictiveBackCancel())
            }
            throw cancelled
        }
    }
    return progress.asState()
}

fun Modifier.appPredictiveBackForeground(progress: Float): Modifier = composed {
    val pageShape = rememberDevicePageShape()
    graphicsLayer {
        val fraction = progress.coerceIn(0f, 1f)
        val scale = 1f + (AppMotion.PredictiveBackTargetScale - 1f) * AppMotion.Easings.PredictiveBackScale.transform(fraction)
        scaleX = scale
        scaleY = scale
        alpha = 1f - AppMotion.Easings.PredictiveBackFade.transform(fraction)
        shape = pageShape
        clip = fraction > 0f
    }
}
