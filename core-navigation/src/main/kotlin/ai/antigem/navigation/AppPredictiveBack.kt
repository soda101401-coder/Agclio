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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Gesture samples are read only by the drawing layer, not the page composition. */
class AppPredictiveBackState internal constructor() : State<Float> {
    private val progress = mutableFloatStateOf(0f)
    private val previewActive = mutableStateOf(false)
    override val value: Float get() = progress.floatValue

    // Keep the same preview even when the held gesture returns to the starting edge.
    val isPreviewActive: Boolean get() = previewActive.value

    internal fun seek(fraction: Float) {
        val next = fraction.coerceIn(0f, 1f)
        if (next > 0f) previewActive.value = true
        progress.floatValue = next
    }

    internal fun reset() {
        progress.floatValue = 0f
        previewActive.value = false
    }
}

/** Preview is reversible. Only the platform's committed gesture changes navigation. */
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
        var sampleTime = 0L
        var velocity = 0f
        fun recentVelocity(): Float = if (System.nanoTime() - sampleTime <= 80_000_000L) velocity else 0f
        try {
            state.reset()
            events.collect { event ->
                if (!reducedMotion) {
                    val next = event.progress.coerceIn(0f, 1f)
                    val now = System.nanoTime()
                    val elapsed = now - sampleTime
                    if (sampleTime != 0L && elapsed > 0L) {
                        val sample = ((next - state.value) / (elapsed / 1_000_000_000f))
                            .coerceIn(-AppMotion.PredictiveBackMaxVelocity, AppMotion.PredictiveBackMaxVelocity)
                        velocity = 0.65f * velocity + 0.35f * sample
                    }
                    sampleTime = now
                    // Seek in both directions; visual handoff never commits navigation.
                    state.seek(next)
                }
            }
            val previewed = state.isPreviewActive
            if (previewed && !reducedMotion && latestEnabled) {
                animate(state.value, 1f, initialVelocity = recentVelocity().coerceAtLeast(0f),
                    animationSpec = AppMotion.Springs.predictiveBackSettle()) { value, _ ->
                    state.seek(value)
                }
            }
            if (latestEnabled) latestBack(previewed)
            state.reset()
        } catch (cancelled: CancellationException) {
            cancellation[0] = scope.launch {
                if (!latestEnabled || reducedMotion) state.reset()
                else {
                    // A cancelled preview never changes the navigation stack.
                    animate(state.value, 0f, initialVelocity = recentVelocity().coerceAtMost(0f),
                        animationSpec = AppMotion.Springs.predictiveBackSettle()) { value, _ ->
                        state.seek(value)
                    }
                    state.reset()
                }
            }
            throw cancelled
        }
    }
    return state
}

fun Modifier.appPredictiveBackForeground(progress: AppPredictiveBackState, overlay: Boolean = false): Modifier = composed {
    val pageShape = rememberDevicePageShape()
    graphicsLayer {
        val fraction = progress.value.coerceIn(0f, 1f)
        val scale = 1f + (AppMotion.PredictiveBackTargetScale - 1f) *
            AppMotion.Easings.PredictiveBackScale.transform(fraction)
        scaleX = scale
        scaleY = scale
        alpha = 1f - (if (overlay) AppMotion.Easings.PredictiveBackOverlayFade
            else AppMotion.Easings.PredictiveBackExitFade).transform(fraction)
        shape = pageShape
        clip = fraction > 0f
    }
}

/** The retained destination uses the same visual progress as the departing page. */
fun Modifier.appPredictiveBackDestination(progress: AppPredictiveBackState): Modifier = composed {
    val pageShape = rememberDevicePageShape()
    graphicsLayer {
        val fraction = progress.value.coerceIn(0f, 1f)
        val scale = AppMotion.PredictiveBackEnterScale + (1f - AppMotion.PredictiveBackEnterScale) *
            AppMotion.Easings.PredictiveBackScale.transform(fraction)
        scaleX = scale
        scaleY = scale
        alpha = AppMotion.Easings.PredictiveBackEnterFade.transform(fraction)
        shape = pageShape
        clip = true
    }
}
