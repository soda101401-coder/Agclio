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
    val latestEnabled by rememberUpdatedState(enabled)
    LaunchedEffect(enabled) {
        if (!enabled) {
            cancelJob?.cancelAndJoin()
            progress.floatValue = 0f
        }
    }
    PredictiveBackHandler(enabled = enabled) { events ->
        cancelJob?.cancelAndJoin()
        var sampleTime = 0L
        var velocity = 0f
        fun recentVelocity(): Float = if (System.nanoTime() - sampleTime <= 80_000_000L) velocity else 0f
        try {
            progress.floatValue = 0f
            events.collect { event ->
                // System already supplies the gesture samples; do not start an animation per sample.
                val next = if (reducedMotion) 0f else event.progress.coerceIn(0f, 1f)
                val now = System.nanoTime()
                val elapsed = now - sampleTime
                if (sampleTime != 0L && elapsed > 0L) {
                    velocity = ((next - progress.floatValue) / (elapsed / 1_000_000_000f)).coerceIn(-4f, 4f)
                }
                sampleTime = now
                progress.floatValue = next
            }
            val previewed = progress.floatValue > 0f
            if (previewed && !reducedMotion) {
                animate(progress.floatValue, 1f, initialVelocity = recentVelocity().coerceAtLeast(0f), animationSpec = AppMotion.Springs.predictiveBackCancel()) { value, _ ->
                    progress.floatValue = value.coerceIn(0f, 1f)
                }
            }
            latestBack(previewed)
            progress.floatValue = 0f
        } catch (cancelled: CancellationException) {
            cancelJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                if (reducedMotion || !latestEnabled) progress.floatValue = 0f
                else animate(progress.floatValue, 0f, initialVelocity = recentVelocity().coerceAtMost(0f), animationSpec = AppMotion.Springs.predictiveBackCancel()) { value, _ ->
                    progress.floatValue = value.coerceIn(0f, 1f)
                }
            }
            throw cancelled
        }
    }
    return progress
}

fun Modifier.appPredictiveBackForeground(progress: State<Float>, overlay: Boolean = false): Modifier = composed {
    val pageShape = rememberDevicePageShape()
    graphicsLayer {
        val fraction = progress.value.coerceIn(0f, 1f)
        val scale = 1f + (AppMotion.PredictiveBackTargetScale - 1f) * AppMotion.Easings.PredictiveBackScale.transform(fraction)
        scaleX = scale
        scaleY = scale
        alpha = 1f - (if (overlay) AppMotion.Easings.PredictiveBackOverlayFade else AppMotion.Easings.PredictiveBackExitFade).transform(fraction)
        shape = pageShape
        clip = fraction > 0f
    }
}

/** Incoming full-screen destination; the retained route owns placement and visibility. */
fun Modifier.appPredictiveBackDestination(progress: State<Float>): Modifier = composed {
    val pageShape = rememberDevicePageShape()
    graphicsLayer {
        val fraction = progress.value.coerceIn(0f, 1f)
        val scale = AppMotion.PredictiveBackEnterScale + (1f - AppMotion.PredictiveBackEnterScale) * AppMotion.Easings.PredictiveBackScale.transform(fraction)
        scaleX = scale
        scaleY = scale
        alpha = AppMotion.Easings.PredictiveBackEnterFade.transform(fraction)
        shape = pageShape
        clip = true
    }
}
