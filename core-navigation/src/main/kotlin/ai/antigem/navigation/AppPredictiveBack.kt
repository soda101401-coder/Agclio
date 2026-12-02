package ai.antigem.navigation

import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.rememberDevicePageShape
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.animate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlin.math.tanh

/** Gesture samples are read only by the drawing layer, not the page composition. */
class AppPredictiveBackState internal constructor() : State<Float> {
    internal val progress = mutableFloatStateOf(0f)
    internal val commit = mutableFloatStateOf(0f)
    internal val direction = mutableFloatStateOf(0f)
    internal val verticalOffset = mutableFloatStateOf(0f)
    override val value: Float get() = progress.floatValue

    internal fun reset() {
        progress.floatValue = 0f
        commit.floatValue = 0f
        direction.floatValue = 0f
        verticalOffset.floatValue = 0f
    }
}

/** The destination is revealed during the gesture; only a committed gesture fades out. */
@Composable
fun rememberAppPredictiveBackProgress(enabled: Boolean, onBack: (Boolean) -> Unit): AppPredictiveBackState {
    val state = remember { AppPredictiveBackState() }
    val scope = rememberCoroutineScope()
    val latestBack by rememberUpdatedState(onBack)
    val reducedMotion by rememberUpdatedState(LocalReducedMotion.current)
    val latestEnabled by rememberUpdatedState(enabled)
    val cancellation = remember { arrayOfNulls<Job>(1) }
    LaunchedEffect(enabled, reducedMotion) {
        if (!enabled || reducedMotion) {
            cancellation[0]?.cancelAndJoin()
            state.reset()
        }
    }
    PredictiveBackHandler(enabled = enabled) { events ->
        cancellation[0]?.cancelAndJoin()
        var initialY: Float? = null
        var sampleTime = 0L
        var velocity = 0f
        fun recentVelocity(): Float = if (System.nanoTime() - sampleTime <= 80_000_000L) velocity else 0f
        try {
            state.reset()
            events.collect { event ->
                if (!reducedMotion) {
                    val startY = initialY ?: event.touchY.also { initialY = it }
                    state.direction.floatValue = when (event.swipeEdge) {
                        BackEventCompat.EDGE_LEFT -> 1f
                        BackEventCompat.EDGE_RIGHT -> -1f
                        else -> 0f
                    }
                    state.verticalOffset.floatValue = event.touchY - startY
                    val next = event.progress.coerceIn(0f, 1f)
                    val now = System.nanoTime()
                    val elapsed = now - sampleTime
                    if (sampleTime != 0L && elapsed > 0L) {
                        velocity = ((next - state.value) / (elapsed / 1_000_000_000f)).coerceIn(-4f, 4f)
                    }
                    sampleTime = now
                    state.progress.floatValue = next
                }
            }
            val previewed = state.value > 0f
            if (previewed && !reducedMotion && latestEnabled) {
                val start = state.value
                val initialVelocity = (recentVelocity().coerceAtLeast(0f) / (1f - start).coerceAtLeast(0.1f)).coerceAtMost(4f)
                animate(0f, 1f, initialVelocity = initialVelocity, animationSpec = AppMotion.Springs.predictiveBackSettle()) { value, _ ->
                    val fraction = value.coerceIn(0f, 1f)
                    state.progress.floatValue = start + (1f - start) * fraction
                    state.commit.floatValue = fraction
                }
            }
            if (latestEnabled) latestBack(previewed)
            state.reset()
        } catch (cancelled: CancellationException) {
            cancellation[0] = scope.launch {
                if (!latestEnabled || reducedMotion) state.reset()
                else {
                    // A cancelled preview never changes the navigation stack.
                    val start = state.value
                    val startCommit = state.commit.floatValue
                    animate(start, 0f, initialVelocity = recentVelocity().coerceAtMost(0f), animationSpec = AppMotion.Springs.predictiveBackSettle()) { value, _ ->
                        val progress = value.coerceIn(0f, 1f)
                        state.progress.floatValue = progress
                        state.commit.floatValue = if (start > 0f) startCommit * (progress / start).coerceIn(0f, 1f) else 0f
                    }
                    state.reset()
                }
            }
            throw cancelled
        }
    }
    return state
}

fun Modifier.appPredictiveBackForeground(progress: AppPredictiveBackState): Modifier = composed {
    val pageShape = rememberDevicePageShape()
    graphicsLayer {
        val fraction = AppMotion.Easings.PredictiveBackScale.transform(progress.value.coerceIn(0f, 1f))
        val scale = 1f + (AppMotion.PredictiveBackTargetScale - 1f) * fraction
        val margin = AppMotion.PredictiveBackEdgeMarginDp.dp.toPx()
        val horizontalLimit = (size.width * (1f - AppMotion.PredictiveBackTargetScale) / 2f - margin).coerceAtLeast(0f)
        val verticalLimit = (size.height * (1f - scale) / 2f - margin).coerceAtLeast(0f)
        scaleX = scale
        scaleY = scale
        translationX = horizontalLimit * fraction * progress.direction.floatValue
        translationY = if (verticalLimit > 0f) {
            verticalLimit * tanh(progress.verticalOffset.floatValue / (size.height * 0.2f).coerceAtLeast(1f))
        } else 0f
        alpha = 1f - progress.commit.floatValue
        shape = pageShape
        clip = fraction > 0f
    }
}
