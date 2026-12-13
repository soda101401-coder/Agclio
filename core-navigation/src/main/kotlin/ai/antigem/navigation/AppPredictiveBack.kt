package ai.antigem.navigation

import ai.antigem.theme.AppMotion
import ai.antigem.theme.BackTransitionStyle
import ai.antigem.theme.LocalReducedMotion
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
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

/** Gesture samples are read only by the drawing layer, not the page composition. */
class AppPredictiveBackState internal constructor() : State<Float> {
    // Stored directly in visual-progress space (`AppMotion.predictiveBackProgress(raw)`),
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
    LaunchedEffect(enabled, reducedMotion) {
        if (enabled && !reducedMotion) {
            if (state.isCommitted) state.reset()
        } else {
            if (!enabled) state.invalidateGesture(preserveCommitted = latestHold) else state.reset()
            cancellation[0]?.cancelAndJoin()
        }
    }
    LaunchedEffect(routeKey) {
        state.invalidateGesture(preserveCommitted = false)
        cancellation[0]?.cancelAndJoin()
    }
    LaunchedEffect(state.isCommitted, latestHold) {
        if (!state.isCommitted || !latestHold) return@LaunchedEffect
        delay(300L)
        if (state.isCommitted) state.reset()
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
        var gestureStartNs = 0L
        var sampleTime = 0L
        var maxRawProgress = 0f
        var initialY: Float? = null
        var velocity = 0f
        var eventsCompleted = false
        fun recentVelocity(): Float = if (System.nanoTime() - sampleTime <= 80_000_000L) velocity else 0f
        try {
            events.collect { event ->
                if (ownsGesture() && !reducedMotion) {
                    val now = System.nanoTime()
                    if (gestureStartNs == 0L) gestureStartNs = now
                    val startY = initialY ?: event.touchY.also { initialY = it }
                    state.direction.floatValue = if (event.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
                    state.verticalDelta.floatValue = event.touchY - startY
                    val raw = event.progress.coerceIn(0f, 1f)
                    if (raw > maxRawProgress) maxRawProgress = raw
                    val nextVisual = AppMotion.predictiveBackProgress(raw)
                    val elapsed = now - sampleTime
                    if (sampleTime != 0L && elapsed > 0L) {
                        val sample = ((nextVisual - state.value) / (elapsed / 1_000_000_000f))
                            .coerceIn(-AppMotion.PredictiveBackMaxVelocity, AppMotion.PredictiveBackMaxVelocity)
                        velocity = 0.65f * velocity + 0.35f * sample
                    }
                    sampleTime = now
                    // On re-grab mid-cancel, avoid teleporting backward on the very first 0-progress frame.
                    if (state.value > 0.01f && nextVisual < state.value * 0.5f && raw < 0.02f) {
                        // Keep current visual progress until the finger advances past it.
                    } else {
                        state.seekVisual(nextVisual)
                    }
                }
            }
            if (!ownsGesture()) return@PredictiveBackHandler
            eventsCompleted = true
            if (!reducedMotion) {
                val elapsedMs = if (gestureStartNs != 0L) (System.nanoTime() - gestureStartNs) / 1_000_000L else 0L
                val isQuickFlick = elapsedMs <= 160L && maxRawProgress <= 0.35f
                val exitDurationMs = if (isQuickFlick) AppMotion.Durations.FAST else 190
                animate(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = exitDurationMs,
                        easing = AppMotion.Easings.PagePush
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
            }
        } catch (cancelled: CancellationException) {
            if (!ownsGesture()) throw cancelled
            if (eventsCompleted) {
                // Gesture already committed; a rapid second swipe interrupted only the exit tween.
                state.reset()
                latestBack(!reducedMotion)
                throw cancelled
            }
            cancellation[0] = scope.launch {
                if (!ownsGesture()) return@launch
                if (reducedMotion) {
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
                    if (ownsGesture()) state.reset()
                }
            }
            throw cancelled
        }
    }
    return state
}

/**
 * Plan C GPU-only foreground slide: no 0.90x shrink and no rounded-corner offscreen clip.
 */
fun Modifier.appPredictiveBackForeground(progress: AppPredictiveBackState): Modifier = graphicsLayer {
    val p = progress.value.coerceIn(0f, 1f)
    val c = progress.completion.floatValue.coerceIn(0f, 1f)
    val committed = progress.isCommitted
    val dir = progress.direction.floatValue

    transformOrigin = TransformOrigin.Center
    scaleX = 1f
    scaleY = 1f
    val previewTravel = p * 0.48f
    val travel = if (committed) 1f else (previewTravel + (1f - previewTravel) * c).coerceIn(0f, 1f)
    translationX = dir * size.width * travel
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
    val scale = 0.965f + 0.035f * total
    scaleX = scale
    scaleY = scale
    translationX = 0f
}
