package ai.antigem.ui.chat

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One writer for both gesture surfaces. While held, the bottom edge travels in physical pixels. */
internal class HudPull {
    var anchor by mutableStateOf(IntRect.Zero)
    var panel by mutableStateOf(IntRect.Zero)
    var mounted by mutableStateOf(false)
        private set
    var interactive by mutableStateOf(false)
        private set
    var dragging by mutableStateOf(false)
        private set
    private var offset by mutableFloatStateOf(0f)
    private var settled by mutableFloatStateOf(0f)
    private var fallbackTravel = 1f
    private var settleJob: Job? = null

    private val travel: Float
        get() = (panel.bottom - anchor.bottom).takeIf { it > 0 }?.toFloat() ?: fallbackTravel

    private val rawProgress: Float get() = if (dragging) offset / travel else settled
    val progress: Float get() = rawProgress.coerceIn(0f, 1f)

    fun begin(fallback: Float): Boolean {
        if (dragging) return false
        settleJob?.cancel()
        fallbackTravel = fallback.coerceAtLeast(1f)
        offset = rawProgress * travel
        interactive = false
        mounted = true
        dragging = true
        return true
    }

    fun drag(delta: Float, overdragLimit: Float) {
        offset = (offset + delta).coerceIn(0f, travel + overdragLimit)
    }

    fun finish(scope: CoroutineScope, open: Boolean, reduced: Boolean) {
        val start = rawProgress
        settleJob?.cancel()
        settled = start
        dragging = false
        interactive = false
        val target = if (open) 1f else 0f
        settleJob = scope.launch {
            if (start != target) {
                val spec = if (open) AppMotion.Sheet.settleSpec<Float>(reduced)
                else AppMotion.Sheet.exitSpec<Float>(start, reduced)
                animate(start, target, animationSpec = spec) { value, _ -> settled = value }
            }
            settled = target
            interactive = open
            mounted = open
        }
    }

    fun dispose() {
        settleJob?.cancel()
        dragging = false
        interactive = false
        mounted = false
        settled = 0f
    }

    /** Only the clipping outline changes size. Text always sees its final width and bounded height. */
    fun applyReveal(layer: GraphicsLayerScope, endRadius: Float, reduced: Boolean) = with(layer) {
        val t = progress
        val remaining = 1f - t
        val hasAnchor = anchor.width > 0 && panel.width > 0
        val fromW = if (anchor.width > 0) anchor.width.toFloat() else size.width
        val fromH = if (anchor.height > 0) anchor.height.toFloat() else 40.dp.toPx()
        val inset = (size.width - fromW).coerceAtLeast(0f) * remaining / 2f
        val bottom = lerp(fromH.coerceAtMost(size.height), size.height, t)
        val radius = lerp(fromH / 2f, endRadius, t)
        shape = HudOutline(inset, bottom, radius)
        clip = true
        alpha = if (t > 0f) 1f else 0f
        translationX = if (hasAnchor) (anchor.center.x - panel.center.x) * remaining else 0f
        val slide = if (hasAnchor) (anchor.top - panel.top) * remaining else 0f
        translationY = slide + if (!reduced) {
            AppMotion.Sheet.upwardOverdrag((rawProgress - 1f) * travel, AppMotion.Sheet.UPWARD_OVERDRAG_MAX_DP.dp.toPx())
        } else 0f
    }
}

private class HudOutline(val inset: Float, val bottom: Float, val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(inset, 0f, size.width - inset, bottom, CornerRadius(radius, radius)))
}

@Composable
internal fun Modifier.topBarPullDownContextHud(
    enabled: Boolean,
    hudState: TopBarContextHudState?,
    onDragStarted: () -> Unit = {},
    fromPanel: Boolean = false,
): Modifier {
    if (!enabled || hudState == null) return this
    val pull = hudState.pull
    val haptic = LocalHapticFeedback.current
    val reduced = AgclioDesign.reducedMotion
    val scope = rememberCoroutineScope()
    val latestOnStart by rememberUpdatedState(onDragStarted)
    return pointerInput(pull, reduced, fromPanel) {
        val tracker = VelocityTracker()
        val fling = AppMotion.Sheet.DISMISS_VELOCITY_DP_PER_SEC.dp.toPx()
        val limit = if (reduced) 0f else AppMotion.Sheet.UPWARD_OVERDRAG_MAX_DP.dp.toPx()
        val threshold = if (fromPanel) 0.45f else 0.36f
        var ownsDrag = false
        var armed = false
        var distance = 0f
        fun finish(cancelled: Boolean) {
            if (!ownsDrag) return
            ownsDrag = false
            if (!pull.dragging) return
            val velocity = if (cancelled) 0f else tracker.calculateVelocity().y
            val open = when {
                cancelled -> fromPanel
                velocity > fling && pull.progress > 0.14f -> true
                velocity < -fling && pull.progress < 0.88f -> false
                else -> pull.progress >= threshold
            }
            pull.finish(scope, open, reduced)
        }
        try {
            detectVerticalDragGestures(
                onDragStart = {
                    ownsDrag = pull.begin(170.dp.toPx())
                    if (ownsDrag) {
                        tracker.resetTracking()
                        distance = 0f
                        armed = pull.progress >= threshold
                        latestOnStart()
                    }
                },
                onDragCancel = { finish(cancelled = true) },
                onDragEnd = { finish(cancelled = false) },
                onVerticalDrag = { change, delta ->
                    if (ownsDrag && pull.dragging) {
                        change.consume()
                        distance += delta
                        tracker.addPosition(change.uptimeMillis, Offset(0f, distance))
                        pull.drag(delta, limit)
                        if (!fromPanel && !armed && pull.progress >= threshold) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            armed = true
                        }
                    }
                }
            )
        } finally {
            finish(cancelled = true)
        }
    }
}
