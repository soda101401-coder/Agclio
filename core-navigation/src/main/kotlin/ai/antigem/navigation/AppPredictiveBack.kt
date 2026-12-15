package ai.antigem.navigation

import ai.antigem.theme.AppMotion
import ai.antigem.theme.BackTransitionStyle
import ai.antigem.theme.LocalReducedMotion
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Full pages only. Don't change sheet, dialog or card motion when tuning page release. */
object PageBackMotion {
    const val PreviewTravel = 0.48f
    const val Recess = 1f - AppMotion.PageBackMinScale

    fun visual(raw: Float): Float = AppMotion.PageBackCurve.transform(raw)

    /** Continue the sampled horizontal velocity; finish at zero. The slope bound keeps it monotone. */
    fun release(covered: Float, widthsPerSecond: Float): androidx.compose.animation.core.TweenSpec<Float> {
        val remaining = (1f - covered).coerceIn(0.001f, 1f)
        val speed = widthsPerSecond.coerceAtLeast(0f)
        val fast = AppMotion.Durations.FAST
        val short = AppMotion.Durations.MICRO
        val extra = (AppMotion.Durations.NORMAL - fast) / 2f
        val load = (speed * fast / (1000f * remaining)).coerceIn(0f, 1f)
        val ms = (fast + extra * remaining - (fast - short) * load).roundToInt()
        val slope = (speed * ms / (1000f * remaining)).coerceAtMost(2f)
        return tween(ms, easing = Easing { t ->
            val remainingTime = 1f - t
            t * t * (3f - 2f * t) + slope * t * remainingTime * remainingTime
        })
    }
}

/** Gesture samples are read only by the drawing layer, not the page composition. */
class AppPredictiveBackState internal constructor() : State<Float> {
    // Stored directly in visual-progress space (`PageBackMotion.visual(raw)`),
    // eliminating curve-slope cancel slam and commit velocity mismatch.
    private val visualProgress = mutableFloatStateOf(0f)
    private val previewActive = mutableStateOf(false)
    // A disabled host or a newer gesture invalidates an older settling animation.
    private var gestureId = 0L
    internal var isCommitted by mutableStateOf(false)
        private set

    internal fun beginGesture(): Long {
        val continuing = previewActive.value && !isCommitted && visualProgress.floatValue > 0.001f
        isCommitted = false
        completion.floatValue = 0f
        if (!continuing) {
            visualProgress.floatValue = 0f
            previewActive.value = false
            direction.floatValue = 1f
            verticalDelta.floatValue = 0f
        }
        return ++gestureId
    }

    internal fun ownsGesture(id: Long): Boolean = gestureId == id

    internal fun invalidateGesture(preserveCommitted: Boolean = false) {
        gestureId++
        if (!preserveCommitted || !isCommitted) reset()
    }

    internal fun startExit() {
        // Back buttons can commit without an onBackProgressed sample. Mount the destination first.
        previewActive.value = true
    }

    internal fun markCommitted() {
        isCommitted = true
        completion.floatValue = 1f
    }

    internal val direction = mutableFloatStateOf(1f)
    internal val verticalDelta = mutableFloatStateOf(0f)
    internal val completion = mutableFloatStateOf(0f)

    /** Visual-space progress in [0f, 1f]. */
    override val value: Float get() = visualProgress.floatValue

    // Keep the same preview even when the held gesture returns to the starting edge.
    val isPreviewActive: Boolean get() = previewActive.value

    /** Fraction of the foreground already outside the viewport. Read in graphics/draw layers. */
    val foregroundTravel: Float
        get() {
            if (isCommitted) return 1f
            val held = value * PageBackMotion.PreviewTravel
            return held + (1f - held) * completion.floatValue.coerceIn(0f, 1f)
        }

    /** The small retreat belongs to the preview, not a second dip on release. */
    val previewScale: Float get() = 1f - PageBackMotion.Recess * value

    internal fun seekVisual(fraction: Float) {
        val next = fraction.coerceIn(0f, 1f)
        if (next > 0f) previewActive.value = true
        visualProgress.floatValue = next
    }

    internal fun reset() {
        isCommitted = false
        visualProgress.floatValue = 0f
        previewActive.value = false
        direction.floatValue = 1f
        verticalDelta.floatValue = 0f
        completion.floatValue = 0f
    }
}

/** Preview is reversible. Only the platform's committed gesture changes navigation. */
@Composable
fun rememberAppPredictiveBackProgress(
    enabled: Boolean,
    holdOffscreenAfterCommit: Boolean = false,
    routeKey: Any = Unit,
    onBack: (Boolean) -> Unit
): AppPredictiveBackState {
    val state = remember { AppPredictiveBackState() }
    val scope = rememberCoroutineScope()
    val latestBack by rememberUpdatedState(onBack)
    val reducedMotion by rememberUpdatedState(LocalReducedMotion.current)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestHold by rememberUpdatedState(holdOffscreenAfterCommit)
    val cancellation = remember { arrayOfNulls<Job>(1) }
    val activeGestureId = remember { longArrayOf(-1L) }

    DisposableEffect(Unit) {
        onDispose {
            activeGestureId[0] = -1L
            cancellation[0]?.cancel()
            cancellation[0] = null
            state.invalidateGesture(preserveCommitted = false)
        }
    }
    LaunchedEffect(enabled, reducedMotion) {
        if (enabled && !reducedMotion) {
            if (state.isCommitted) {
                state.reset()
            } else if (
                activeGestureId[0] == -1L &&
                cancellation[0]?.isActive != true &&
                (state.isPreviewActive || state.value > 0f || state.completion.floatValue > 0f)
            ) {
                state.invalidateGesture(preserveCommitted = false)
            }
        } else {
            state.invalidateGesture(preserveCommitted = !enabled && latestHold)
            cancellation[0]?.cancelAndJoin()
            cancellation[0] = null
        }
    }
    LaunchedEffect(routeKey) {
        state.invalidateGesture(preserveCommitted = false)
        cancellation[0]?.cancelAndJoin()
        cancellation[0] = null
    }
    LaunchedEffect(state.isCommitted, latestHold) {
        if (!state.isCommitted || !latestHold) return@LaunchedEffect
        delay(300L)
        if (state.isCommitted) state.reset()
    }
    PredictiveBackHandler(enabled = enabled) { events ->
        // AndroidX may dispatch a gesture with the previous frame's enabled value.
        if (!latestEnabled) {
            cancellation[0]?.cancel()
            cancellation[0] = null
            state.invalidateGesture(preserveCommitted = latestHold)
            events.collect { }
            return@PredictiveBackHandler
        }
        // Increment gestureId synchronously BEFORE cancelling any prior cancel-spring job,
        // with zero suspension points before entering try/catch so a fast cancel can never
        // strand visualProgress halfway.
        val gesture = state.beginGesture()
        cancellation[0]?.cancel()
        cancellation[0] = null
        fun ownsGesture(): Boolean = latestEnabled && state.ownsGesture(gesture)
        var sampleTime = 0L
        val carried = state.value
        val oldDirection = state.direction.floatValue
        var initialY: Float? = null
        var velocity = 0f
        var eventsCompleted = false
        fun recentVelocity(): Float = if (System.nanoTime() - sampleTime <= 80_000_000L) velocity else 0f
        activeGestureId[0] = gesture
        try {
            events.collect { event ->
                if (ownsGesture() && !reducedMotion) {
                    val now = System.nanoTime()
                    val startY = initialY ?: event.touchY.also { initialY = it }
                    state.direction.floatValue = if (event.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
                    state.verticalDelta.floatValue = event.touchY - startY
                    val raw = event.progress.coerceIn(0f, 1f)
                    val finger = PageBackMotion.visual(raw)
                    val inherited = if (oldDirection == state.direction.floatValue) carried else 0f
                    val nextVisual = inherited + (1f - inherited) * finger
                    val elapsed = now - sampleTime
                    if (sampleTime != 0L && elapsed > 0L) {
                        val sample = ((nextVisual - state.value) / (elapsed / 1_000_000_000f))
                            .coerceIn(-12f, 12f) // Bound batched or same-frame spikes before filtering.
                        velocity = 0.65f * velocity + 0.35f * sample
                    }
                    sampleTime = now
                    state.seekVisual(nextVisual)
                }
            }
            if (!ownsGesture()) {
                if (state.ownsGesture(gesture) && !latestEnabled) {
                    state.invalidateGesture(preserveCommitted = latestHold)
                }
                return@PredictiveBackHandler
            }
            eventsCompleted = true
            if (!reducedMotion) {
                state.startExit()
                animate(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = PageBackMotion.release(
                        state.foregroundTravel,
                        recentVelocity() * PageBackMotion.PreviewTravel
                    )
                ) { value, _ ->
                    if (!ownsGesture()) throw CancellationException("Back host changed")
                    if (!reducedMotion) {
                        state.completion.floatValue = value.coerceIn(0f, 1f)
                    }
                }
            }
            if (ownsGesture()) {
                if (latestHold && !reducedMotion) state.markCommitted() else state.reset()
                latestBack(!reducedMotion)
            } else if (state.ownsGesture(gesture) && !latestEnabled) {
                state.invalidateGesture(preserveCommitted = latestHold)
            }
        } catch (cancelled: CancellationException) {
            if (!state.ownsGesture(gesture)) throw cancelled
            if (!latestEnabled) {
                // Host disabled mid-gesture (including same-frame true->false->true flicker):
                // reset synchronously so state can never remain stranded halfway.
                state.invalidateGesture(preserveCommitted = latestHold)
                throw cancelled
            }
            if (eventsCompleted) {
                // Gesture already committed; a rapid second swipe interrupted only the exit tween.
                if (latestHold && !reducedMotion) state.markCommitted() else state.reset()
                latestBack(!reducedMotion)
                throw cancelled
            }
            cancellation[0] = scope.launch {
                try {
                    if (!ownsGesture()) return@launch
                    if (reducedMotion || (state.value <= 0.0001f && state.completion.floatValue <= 0.0001f)) {
                        state.reset()
                    } else {
                        // Spring directly in visual-progress space: silky return with zero curve-slope slam.
                        val startVisual = state.value
                        val startCompletion = state.completion.floatValue
                        animate(
                            initialValue = startVisual,
                            targetValue = 0f,
                            initialVelocity = recentVelocity().coerceIn(-AppMotion.PredictiveBackMaxVelocity, 0f),
                            animationSpec = AppMotion.Springs.predictiveBackCancel()
                        ) { value, _ ->
                            if (!ownsGesture() || reducedMotion) throw CancellationException("Back preview ended")
                            state.seekVisual(value)
                            state.completion.floatValue =
                                if (startVisual > 0f) startCompletion * (value / startVisual).coerceIn(0f, 1f) else 0f
                        }
                    }
                } finally {
                    // Always converge to a clean resting state if no newer gesture took ownership.
                    if (state.ownsGesture(gesture)) state.reset()
                }
            }
            throw cancelled
        } finally {
            if (activeGestureId[0] == gesture) activeGestureId[0] = -1L
        }
    }
    return state
}

/** Full-screen pages share one flat, center-anchored scale. The history drawer exits toward start. */
fun Modifier.appPredictiveBackForeground(
    progress: AppPredictiveBackState,
    exitDirection: Float? = null,
): Modifier = graphicsLayer {
    val committed = progress.isCommitted
    val dir = exitDirection ?: progress.direction.floatValue

    transformOrigin = TransformOrigin.Center
    scaleX = progress.previewScale
    scaleY = scaleX
    translationX = dir * size.width * progress.foregroundTravel
    translationY = 0f
    alpha = if (committed) 0f else 1f
    clip = false
}

/**
 * Background destination preview underneath a predictive back foreground route.
 * Keeps RECEDE_CARD's subtle `0.965f -> 1f` scale-in with zero dark dimming scrim.
 */
fun Modifier.appPredictiveBackBackground(
    state: AppPredictiveBackState,
    @Suppress("UNUSED_PARAMETER") style: BackTransitionStyle? = null
): Modifier = graphicsLayer {
    val p = state.value.coerceIn(0f, 1f)
    val c = state.completion.floatValue.coerceIn(0f, 1f)
    val total = if (state.isCommitted) 1f else (p + (1f - p) * c).coerceIn(0f, 1f)
    val scale = 1f - PageBackMotion.Recess * (1f - total)
    scaleX = scale
    scaleY = scale
    translationX = 0f
}
