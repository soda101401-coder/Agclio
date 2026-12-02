package ai.antigem.navigation

import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.rememberDevicePageShape
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.animate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Retained surfaces use the same M11 visual contract as AppPageNavDisplay.
 * Preview never commits navigation; cancellation returns to the initial visual state.
 */
@Composable
fun rememberAppPredictiveBackProgress(enabled: Boolean, onBack: (Boolean) -> Unit): State<Float> {
    val progress = remember { mutableFloatStateOf(0f) }
    var cancelJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val latestBack by rememberUpdatedState(onBack)
    val reducedMotion by rememberUpdatedState(LocalReducedMotion.current)
    LaunchedEffect(enabled) {
        if (!enabled) {
            cancelJob?.cancelAndJoin()
            progress.floatValue = 0f
        }
    }
    PredictiveBackHandler(enabled = enabled) { events ->
        cancelJob?.cancelAndJoin()
        try {
            progress.floatValue = 0f
            events.collect { event ->
                // System already supplies the gesture samples; do not start an animation per sample.
                progress.floatValue = if (reducedMotion) 0f else event.progress.coerceIn(0f, 1f)
            }
            val previewed = progress.floatValue > 0f
            if (previewed && !reducedMotion) {
                animate(progress.floatValue, 1f, animationSpec = AppMotion.standardTween(AppMotion.Durations.PREDICTIVE_BACK_COMMIT)) { value, _ ->
                    progress.floatValue = value
                }
            }
            latestBack(previewed)
            progress.floatValue = 0f
        } catch (cancelled: CancellationException) {
            cancelJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                if (reducedMotion) progress.floatValue = 0f
                else animate(progress.floatValue, 0f, animationSpec = AppMotion.Springs.predictiveBackCancel()) { value, _ ->
                    progress.floatValue = value.coerceIn(0f, 1f)
                }
            }
            throw cancelled
        }
    }
    return progress
}

fun Modifier.appPredictiveBackForeground(progress: State<Float>): Modifier = composed {
    val pageShape = rememberDevicePageShape()
    graphicsLayer {
        val fraction = progress.value.coerceIn(0f, 1f)
        val scale = 1f + (AppMotion.PredictiveBackTargetScale - 1f) * AppMotion.Easings.PredictiveBackScale.transform(fraction)
        scaleX = scale
        scaleY = scale
        alpha = 1f - AppMotion.Easings.PredictiveBackFade.transform(fraction)
        shape = pageShape
        clip = fraction > 0f
    }
}
