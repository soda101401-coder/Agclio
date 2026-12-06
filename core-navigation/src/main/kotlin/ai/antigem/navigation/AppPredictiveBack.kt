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
import androidx.compose.runtime.mutableStateOf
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
    private val progress = mutableFloatStateOf(0f)
    private val previewActive = mutableStateOf(false)
    // A disabled host or a newer gesture invalidates an older settling animation.
    private var gestureId = 0L
    internal fun beginGesture(): Long {
        reset()
        return ++gestureId
    }

    internal fun ownsGesture(id: Long): Boolean = gestureId == id

    internal fun invalidateGesture() {
        gestureId++
        reset()
    }

    internal val direction = mutableFloatStateOf(1f)
    internal val verticalDelta = mutableFloatStateOf(0f)
    internal val completion = mutableFloatStateOf(0f)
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
        direction.floatValue = 1f
        verticalDelta.floatValue = 0f
        completion.floatValue = 0f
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
            if (!enabled) state.invalidateGesture() else state.reset()
            cancellation[0]?.cancelAndJoin()
        }
    }
    PredictiveBackHandler(enabled = enabled) { events ->
        cancellation[0]?.cancelAndJoin()
        // AndroidX may dispatch a gesture with the previous frame's enabled value.
        if (!latestEnabled) {
            events.collect { }
            return@PredictiveBackHandler
        }
        val gesture = state.beginGesture()
        fun ownsGesture(): Boolean = latestEnabled && state.ownsGesture(gesture)
        var sampleTime = 0L
        var initialY: Float? = null
        var velocity = 0f
        fun recentVelocity(): Float = if (System.nanoTime() - sampleTime <= 80_000_000L) velocity else 0f
        try {
            events.collect { event ->
                if (ownsGesture() && !reducedMotion) {
                    val startY = initialY ?: event.touchY.also { initialY = it }
                    state.direction.floatValue = if (event.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
                    state.verticalDelta.floatValue = event.touchY - startY
                    val next = event.progress.coerceIn(0f, 1f)
                    val now = System.nanoTime()
                    val elapsed = now - sampleTime
                    if (sampleTime != 0L && elapsed > 0L) {
                        val sample = ((next - state.value) / (elapsed / 1_000_000_000f))
                            .coerceIn(-AppMotion.PredictiveBackMaxVelocity, AppMotion.PredictiveBackMaxVelocity)
                        velocity = 0.65f * velocity + 0.35f * sample
                    }
                    sampleTime = now
                    // Seek in both directions; only completion of the system gesture commits navigation.
                    state.seek(next)
                }
            }
            if (!ownsGesture()) return@PredictiveBackHandler
            val previewed = state.isPreviewActive
            if (previewed && !reducedMotion) {
                val start = state.value
                val startVelocity = recentVelocity().coerceAtLeast(0f)
                animate(0f, 1f, initialVelocity = startVelocity,
                    animationSpec = AppMotion.Springs.predictiveBackSettle()) { value, _ ->
                    if (!ownsGesture()) throw CancellationException("Back host changed")
                    if (!reducedMotion) {
                        val completion = value.coerceIn(0f, 1f)
                        state.seek(start + (1f - start) * completion)
                        state.completion.floatValue = completion
                    }
                }
            }
            if (ownsGesture()) {
                latestBack(previewed && !reducedMotion && state.isPreviewActive)
                state.reset()
            }
        } catch (cancelled: CancellationException) {
            if (!ownsGesture()) throw cancelled
            cancellation[0] = scope.launch {
                if (!ownsGesture()) return@launch
                if (reducedMotion) state.reset()
                else {
                    // A cancelled preview never changes the navigation stack.
                    val start = state.value
                    val startCompletion = state.completion.floatValue
                    animate(start, 0f, initialVelocity = recentVelocity().coerceAtMost(0f),
                        animationSpec = AppMotion.Springs.predictiveBackSettle()) { value, _ ->
                        if (!ownsGesture() || reducedMotion) throw CancellationException("Back preview ended")
                        state.seek(value)
                        state.completion.floatValue = if (start > 0f) startCompletion * (value / start).coerceIn(0f, 1f) else 0f
                    }
                    if (ownsGesture()) state.reset()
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
        val fraction = progress.value
        val eased = AppMotion.predictiveBackProgress(fraction)
        val completion = progress.completion.floatValue.coerceIn(0f, 1f)
        val scale = AppMotion.predictiveBackScale(fraction)
        val edgeMarginPx = AppMotion.PredictiveBackEdgeMarginDp.dp.toPx()
        // Android Predictive Back spec: scale to 90% and shift horizontally by at most (width / 20 - 8dp).
        val maxPreviewX = (size.width * AppMotion.PredictiveBackTravel - edgeMarginPx).coerceAtLeast(0f)
        val previewX = maxPreviewX * eased
        val exitX = size.width * AppMotion.PredictiveBackExitTravel
        // Limit vertical follow so the scaled surface never crosses the 8dp top/bottom screen margin.
        val maxVerticalY = minOf(
            AppMotion.PredictiveBackVerticalLimitDp.dp.toPx(),
            (size.height * AppMotion.PredictiveBackTravel - edgeMarginPx).coerceAtLeast(0f)
        )
        scaleX = scale
        scaleY = scale
        translationX = progress.direction.floatValue * (previewX + (exitX - previewX) * completion)
        // No automatic sinking: vertical movement is driven solely by the touch delta.
        translationY = maxVerticalY * eased * (1f - completion) *
            tanh(progress.verticalDelta.floatValue / AppMotion.PredictiveBackVerticalResponseDp.dp.toPx().coerceAtLeast(1f))
        shape = pageShape
        clip = fraction > 0f
    }
}
