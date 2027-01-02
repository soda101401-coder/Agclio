package com.agclio.ui.designsystem

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/** Semantic layer slots for full-screen focus overlay entrance & asymmetric exit (Animation A). */
enum class DsFocusOverlayLayer {
    /** Full-screen dark/clean backdrop: fast in-place optical fade-in (~115 ms), subtle lift. */
    BACKDROP,
    /** Top floating controls: short upward float on [AppMotion.Springs.focusLayerFloat] + fast fade. */
    TOP_BAR,
    /** Primary focal content: short upward float + subtle 0.91f -> 1f scale parallax. */
    BODY,
    /** Bottom floating dock: staggered ~45 ms peek upward from viewport bottom. */
    BOTTOM_DOCK,
}

/**
 * Controller for Animation A (decoupled fast optical backdrop + critically damped layered float
 * + ~165 ms asymmetric snappy exit).
 *
 * All animated values are read strictly inside [Modifier.dsFocusOverlayLayer]'s [graphicsLayer]
 * block (zero recompositions, zero shader/blur/material changes).
 */
@Stable
class DsFocusOverlayState internal constructor(
    private val scope: CoroutineScope,
    initialReducedMotion: Boolean,
) {
    internal val backdropAlpha = Animatable(if (initialReducedMotion) 1f else 0f)
    internal val foregroundAlpha = Animatable(if (initialReducedMotion) 1f else 0f)
    internal val floatProgress = Animatable(if (initialReducedMotion) 1f else 0f)
    internal val dockProgress = Animatable(if (initialReducedMotion) 1f else 0f)
    private var reducedMotion = initialReducedMotion
    private var enterJob: Job? = null
    private var exitJob: Job? = null
    private val lifecycle = DsFocusOverlayLifecycle()
    private var pendingDismiss: (() -> Unit)? = null
    internal var dismissalInFlight by mutableStateOf(false)
        private set

    /** True once the BODY layer has settled open and is not dismissing; read inside derivedStateOf. */
    val isBodySettled: Boolean
        get() = !dismissalInFlight && floatProgress.value >= 0.985f

    internal suspend fun playEnter() {
        if (!lifecycle.beginEnter() || reducedMotion) return
        val fadeSpec = tween<Float>(
            durationMillis = AppMotion.Durations.FOCUS_OPTICAL_ENTER,
            easing = AppMotion.Easings.EmphasizedDecelerate,
        )
        val floatSpec = AppMotion.Springs.focusLayerFloat(reducedMotion = false)
        val job = scope.launch {
            listOf(
                launch { backdropAlpha.animateTo(1f, fadeSpec) },
                launch { foregroundAlpha.animateTo(1f, fadeSpec) },
                launch { floatProgress.animateTo(1f, floatSpec) },
                launch {
                    delay(45L)
                    dockProgress.animateTo(1f, floatSpec)
                },
            ).joinAll()
        }
        enterJob = job
        job.join()
    }

    /** The button exits with Animation A. Predictive back commits directly via
     * [dismissImmediately], so the two paths cannot animate or dismiss twice.
     */
    fun dismiss(onDismissed: () -> Unit) {
        if (!lifecycle.beginDismiss()) return
        dismissalInFlight = true
        pendingDismiss = onDismissed
        enterJob?.cancel()
        if (reducedMotion) {
            completeDismiss()
            return
        }
        exitJob = scope.launch {
            val exitSpec = tween<Float>(
                durationMillis = AppMotion.Durations.FOCUS_EXIT_DURATION,
                easing = AppMotion.Easings.EmphasizedAccelerate,
            )
            listOf(
                launch { backdropAlpha.animateTo(0f, exitSpec) },
                launch { foregroundAlpha.animateTo(0f, exitSpec) },
                launch { floatProgress.animateTo(0f, exitSpec) },
                launch { dockProgress.animateTo(0f, exitSpec) },
            ).joinAll()
            completeDismiss()
        }
    }

    fun dismissImmediately(onDismissed: () -> Unit) {
        if (lifecycle.beginDismiss()) {
            dismissalInFlight = true
            pendingDismiss = onDismissed
        }
        enterJob?.cancel()
        exitJob?.cancel()
        completeDismiss()
    }

    private fun completeDismiss() {
        if (!lifecycle.completeDismiss()) return
        val callback = pendingDismiss
        pendingDismiss = null
        callback?.invoke()
    }

    internal suspend fun updateReducedMotion(reduced: Boolean) {
        reducedMotion = reduced
        if (!reduced) return
        if (lifecycle.isDismissing) {
            exitJob?.cancel()
            completeDismiss()
        } else if (lifecycle.isOpen) {
            enterJob?.cancel()
            backdropAlpha.snapTo(1f)
            foregroundAlpha.snapTo(1f)
            floatProgress.snapTo(1f)
            dockProgress.snapTo(1f)
        }
    }

    internal fun dispose() {
        lifecycle.dispose()
        pendingDismiss = null
        enterJob?.cancel()
        exitJob?.cancel()
    }
}

/** One mounted owner has one entrance and at most one dismissal receipt. */
internal class DsFocusOverlayLifecycle {
    private enum class Phase { NEW, ENTERED, DISMISSING, CLOSED, DISPOSED }
    private var phase = Phase.NEW
    val isOpen: Boolean get() = phase == Phase.NEW || phase == Phase.ENTERED
    val isDismissing: Boolean get() = phase == Phase.DISMISSING

    fun beginEnter(): Boolean {
        if (phase != Phase.NEW) return false
        phase = Phase.ENTERED
        return true
    }
    fun beginDismiss(): Boolean {
        if (!isOpen) return false
        phase = Phase.DISMISSING
        return true
    }
    fun completeDismiss(): Boolean {
        if (!isDismissing) return false
        phase = Phase.CLOSED
        return true
    }
    fun dispose() { phase = Phase.DISPOSED }
}

@Composable
fun rememberDsFocusOverlayState(ownerKey: Any? = Unit): DsFocusOverlayState {
    val scope = rememberCoroutineScope()
    val reducedMotion = AgclioDesign.reducedMotion
    val state = remember(ownerKey) { DsFocusOverlayState(scope, reducedMotion) }
    DisposableEffect(state) { onDispose { state.dispose() } }
    LaunchedEffect(state, reducedMotion) { state.updateReducedMotion(reducedMotion) }
    return state
}

/**
 * Applies Animation A's per-layer transform strictly in the draw/layer phase (`graphicsLayer`).
 * Never attach to `AndroidView(WebView)` or hardware video surfaces that do not support alpha/scale.
 */
fun Modifier.dsFocusOverlayLayer(
    state: DsFocusOverlayState?,
    layer: DsFocusOverlayLayer,
): Modifier = if (state == null) this else this.graphicsLayer {
    val bgAlpha = state.backdropAlpha.value.coerceIn(0f, 1f)
    val fgAlpha = state.foregroundAlpha.value.coerceIn(0f, 1f)
    val p = state.floatProgress.value.coerceIn(0f, 1f)
    val dp = state.dockProgress.value.coerceIn(0f, 1f)
    when (layer) {
        DsFocusOverlayLayer.BACKDROP -> {
            alpha = bgAlpha
        }
        DsFocusOverlayLayer.TOP_BAR -> {
            alpha = fgAlpha
            translationY = (1f - p) * 64.dp.toPx()
        }
        DsFocusOverlayLayer.BODY -> {
            alpha = fgAlpha
            translationY = (1f - p) * 78.dp.toPx()
            val scale = 0.91f + 0.09f * p
            scaleX = scale
            scaleY = scale
            transformOrigin = TransformOrigin.Center
        }
        DsFocusOverlayLayer.BOTTOM_DOCK -> {
            alpha = (dp * 1.35f).coerceIn(0f, 1f) * fgAlpha
            translationY = (1f - dp) * 92.dp.toPx()
        }
    }
}
