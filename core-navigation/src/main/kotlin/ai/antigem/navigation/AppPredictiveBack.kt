package ai.antigem.navigation

import ai.antigem.theme.AppMotion
import ai.antigem.theme.BackTransitionStyle
import ai.antigem.theme.BackTransitionStylePrefs
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.rememberDevicePageShape
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.animate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch

/** Gesture samples are read only by the drawing layer, not the page composition. */
class AppPredictiveBackState internal constructor() : State<Float> {
    // Stored directly in visual-progress space (`AppMotion.predictiveBackProgress(raw)`),
    // eliminating curve-slope cancel slam and commit velocity mismatch.
    private val visualProgress = mutableFloatStateOf(0f)
    private val previewActive = mutableStateOf(false)
    // A disabled host or a newer gesture invalidates an older settling animation.
    private var gestureId = 0L
    internal var isCommitted: Boolean = false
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
                    val nextVisual = AppMotion.predictiveBackProgress(event.progress.coerceIn(0f, 1f))
                    val now = System.nanoTime()
                    val elapsed = now - sampleTime
                    if (sampleTime != 0L && elapsed > 0L) {
                        val sample = ((nextVisual - state.value) / (elapsed / 1_000_000_000f))
                            .coerceIn(-AppMotion.PredictiveBackMaxVelocity, AppMotion.PredictiveBackMaxVelocity)
                        velocity = 0.65f * velocity + 0.35f * sample
                    }
                    sampleTime = now
                    // On re-grab mid-cancel, avoid teleporting backward on the very first 0-progress frame.
                    if (sampleTime == now && state.value > 0.01f && nextVisual < state.value * 0.5f && event.progress < 0.02f) {
                        // Keep current visual progress until the finger advances past it.
                    } else {
                        state.seekVisual(nextVisual)
                    }
                }
            }
            if (!ownsGesture()) return@PredictiveBackHandler
            if (!reducedMotion) {
                val startVelocity = recentVelocity().coerceIn(0f, AppMotion.PredictiveBackMaxVelocity) * 0.5f
                animate(
                    initialValue = 0f,
                    targetValue = 1f,
                    initialVelocity = startVelocity,
                    animationSpec = AppMotion.Springs.predictiveBackSettle()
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

fun Modifier.appPredictiveBackForeground(progress: AppPredictiveBackState): Modifier = composed {
    val context = LocalContext.current
    LaunchedEffect(context) { BackTransitionStylePrefs.ensureInit(context) }
    val backStyle by BackTransitionStylePrefs.style.collectAsState()
    val pageShape = rememberDevicePageShape()
    graphicsLayer {
        val p = progress.value.coerceIn(0f, 1f)
        val c = progress.completion.floatValue.coerceIn(0f, 1f)
        val committed = progress.isCommitted
        val dir = progress.direction.floatValue
        val active = p > 0.001f || c > 0.001f || committed

        when (backStyle) {
            BackTransitionStyle.VERTICAL_SHEET -> {
                transformOrigin = TransformOrigin(0.5f, 0.85f)
                val scale = 1f - 0.11f * p - 0.04f * c
                scaleX = scale
                scaleY = scale
                translationX = dir * 16.dp.toPx() * p
                translationY = if (committed) size.height else (28.dp.toPx() * p) + (size.height * 0.18f * c)
                alpha = if (committed) 0f else (1f - c).coerceIn(0f, 1f)
            }
            BackTransitionStyle.RECEDE_CARD -> {
                transformOrigin = TransformOrigin(0.5f, 0.5f)
                val scale = 1f - 0.10f * p - 0.05f * c
                scaleX = scale
                scaleY = scale
                val previewX = AppMotion.predictiveBackPreviewOffset(
                    size.width,
                    AppMotion.PredictiveBackEdgeMarginDp.dp.toPx()
                ) * p
                val verticalShift = (progress.verticalDelta.floatValue /
                    AppMotion.PredictiveBackVerticalResponseDp.dp.toPx()).coerceIn(-1f, 1f) *
                    AppMotion.PredictiveBackVerticalLimitDp.dp.toPx() * p
                translationX = dir * (previewX + size.width * 0.30f * c)
                translationY = verticalShift
                alpha = if (committed) 0f else (1f - c).coerceIn(0f, 1f)
            }
            BackTransitionStyle.IOS_PARALLAX -> {
                transformOrigin = TransformOrigin.Center
                scaleX = 1f
                scaleY = 1f
                val previewTravel = p * 0.42f
                val travel = if (committed) 1f else (previewTravel + (1f - previewTravel) * c).coerceIn(0f, 1f)
                translationX = dir * size.width * travel
                translationY = 0f
                alpha = if (committed) 0f else 1f
            }
        }
        shape = pageShape
        clip = active
    }
}

/**
 * Background destination preview underneath a predictive back foreground route.
 * Scales smoothly from `0.965f -> 1f` and lifts a real black scrim from `0.22f -> 0f`
 * (avoiding light-mode alpha washout).
 */
fun Modifier.appPredictiveBackBackground(
    state: AppPredictiveBackState,
    style: BackTransitionStyle? = null
): Modifier = composed {
    val context = LocalContext.current
    LaunchedEffect(context) { BackTransitionStylePrefs.ensureInit(context) }
    val observedStyle by BackTransitionStylePrefs.style.collectAsState()
    val effectiveStyle = style ?: observedStyle
    graphicsLayer {
        val p = state.value.coerceIn(0f, 1f)
        val c = state.completion.floatValue.coerceIn(0f, 1f)
        val total = if (state.isCommitted) 1f else (p + (1f - p) * c).coerceIn(0f, 1f)
        val scale = 0.965f + 0.035f * total
        scaleX = scale
        scaleY = scale
        translationX = if (effectiveStyle == BackTransitionStyle.IOS_PARALLAX) {
            -state.direction.floatValue * size.width * 0.14f * (1f - total)
        } else {
            0f
        }
    }.drawWithContent {
        drawContent()
        val p = state.value.coerceIn(0f, 1f)
        val c = state.completion.floatValue.coerceIn(0f, 1f)
        val total = if (state.isCommitted) 1f else (p + (1f - p) * c).coerceIn(0f, 1f)
        val scrimAlpha = (0.22f * (1f - total)).coerceIn(0f, 1f)
        if (scrimAlpha > 0.001f) {
            drawRect(Color.Black.copy(alpha = scrimAlpha))
        }
    }
}
