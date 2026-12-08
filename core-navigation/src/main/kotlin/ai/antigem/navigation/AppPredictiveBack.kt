package ai.antigem.navigation

import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.rememberDevicePageShape
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.animate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
    // A disabled host or a newer gesture invalidates an older settling animation.
    private var gestureId = 0L
    internal var isCommitted: Boolean = false
        private set

    internal fun beginGesture(): Long {
        reset()
        return ++gestureId
    }

    internal fun ownsGesture(id: Long): Boolean = gestureId == id

    internal fun invalidateGesture(preserveCommitted: Boolean = false) {
        gestureId++
        if (!preserveCommitted || !isCommitted) reset()
    }

    internal fun markCommitted() {
        isCommitted = true
        releaseTravel.floatValue = 1f
        completion.floatValue = 1f
    }

    internal val direction = mutableFloatStateOf(1f)
    internal val verticalDelta = mutableFloatStateOf(0f)
    internal val completion = mutableFloatStateOf(0f)
    internal val releaseTravel = mutableFloatStateOf(-1f)
    override val value: Float get() = progress.floatValue

    // Keep the same preview even when the held gesture returns to the starting edge.
    val isPreviewActive: Boolean get() = previewActive.value

    internal fun seek(fraction: Float) {
        val next = fraction.coerceIn(0f, 1f)
        if (next > 0f) previewActive.value = true
        progress.floatValue = next
    }

    internal fun reset() {
        isCommitted = false
        progress.floatValue = 0f
        previewActive.value = false
        direction.floatValue = 1f
        verticalDelta.floatValue = 0f
        completion.floatValue = 0f
        releaseTravel.floatValue = -1f
    }
}

/** Preview is reversible. Only the platform's committed gesture changes navigation. */
@Composable
fun rememberAppPredictiveBackProgress(
    enabled: Boolean,
    holdOffscreenAfterCommit: Boolean = false,
    onBack: (Boolean) -> Unit
): AppPredictiveBackState {
    val state = remember { AppPredictiveBackState() }
    val scope = rememberCoroutineScope()
    val latestBack by rememberUpdatedState(onBack)
    val reducedMotion by rememberUpdatedState(LocalReducedMotion.current)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestHold by rememberUpdatedState(holdOffscreenAfterCommit)
    val cancellation = remember { arrayOfNulls<Job>(1) }
    LaunchedEffect(enabled, reducedMotion) {
        if (enabled && !reducedMotion) {
            if (state.isCommitted) state.reset()
        } else {
            if (!enabled) state.invalidateGesture(preserveCommitted = latestHold) else state.reset()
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
            if (!reducedMotion) {
                val startTravel = if (previewed) {
                    (AppMotion.predictiveBackProgress(state.value) * 0.42f).coerceIn(0f, 1f)
                } else 0f
                val startVelocity = recentVelocity().coerceAtLeast(0f)
                state.releaseTravel.floatValue = startTravel
                animate(
                    initialValue = startTravel,
                    targetValue = 1f,
                    initialVelocity = startVelocity,
                    animationSpec = AppMotion.Springs.predictiveBackSettle()
                ) { value, _ ->
                    if (!ownsGesture()) throw CancellationException("Back host changed")
                    if (!reducedMotion) {
                        val clamped = value.coerceIn(0f, 1f)
                        state.releaseTravel.floatValue = clamped
                        state.completion.floatValue = clamped
                    }
                }
            }
            if (ownsGesture()) {
                if (latestHold && !reducedMotion) state.markCommitted() else state.reset()
                latestBack(!reducedMotion)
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
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(context) { ai.antigem.theme.BackTransitionStylePrefs.ensureInit(context) }
    val backStyle by ai.antigem.theme.BackTransitionStylePrefs.style.collectAsState()
    val pageShape = rememberDevicePageShape()
    graphicsLayer {
        val fraction = progress.value
        val released = progress.releaseTravel.floatValue
        val travel = if (released >= 0f) {
            released.coerceIn(0f, 1f)
        } else {
            (AppMotion.predictiveBackProgress(fraction) * 0.42f).coerceIn(0f, 1f)
        }
        scaleX = 1f
        scaleY = 1f
        if (backStyle == ai.antigem.theme.BackTransitionStyle.VERTICAL_SHEET) {
            translationX = 0f
            translationY = size.height * travel
        } else {
            translationX = progress.direction.floatValue * size.width * travel
            translationY = 0f
        }
        shape = pageShape
        clip = travel > 0f
    }
}
