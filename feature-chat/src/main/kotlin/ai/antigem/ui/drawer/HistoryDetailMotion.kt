package ai.antigem.ui.drawer

import ai.antigem.navigation.AppPredictiveBackState
import ai.antigem.navigation.PageBackMotion
import ai.antigem.theme.AppMotion
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The non-edge drag remains available in "View all". Edge Back belongs to the page host. */
internal class HistoryDetailMotion {
    var value by mutableFloatStateOf(0f)
        private set
    private var settling: Job? = null

    fun reset() {
        settling?.cancel()
        settling = null
        value = 0f
    }

    fun backgroundScale(backTravel: Float) =
        1f - PageBackMotion.Recess * value * (1f - backTravel)

    private suspend fun move(to: Float, spec: AnimationSpec<Float>) {
        if (value == to) return
        animate(value, to, animationSpec = spec) { v, _ -> value = v.coerceIn(0f, 1f) }
        value = to
    }

    suspend fun show(reduced: Boolean) {
        settling?.cancel()
        settling = null
        if (reduced) value = 1f
        else move(1f, tween(AppMotion.Durations.EMPHASIZED, easing = AppMotion.Easings.PagePush))
    }

    suspend fun hide(reduced: Boolean) {
        settling?.cancel()
        settling = null
        if (reduced) value = 0f else move(0f, PageBackMotion.release(1f - value, 0f))
    }

    fun seek(covered: Float) {
        value = 1f - covered.coerceIn(0f, 1f)
    }

    fun settle(job: Job) {
        settling?.cancel()
        settling = job
    }

    suspend fun release(close: Boolean, speed: Float) {
        if (close) move(0f, PageBackMotion.release(1f - value, speed))
        else move(1f, AppMotion.Springs.predictiveBackCancel())
    }
}

@Composable
internal fun Modifier.historyDetailSlide(
    slide: HistoryDetailMotion,
    back: AppPredictiveBackState,
    reduced: Boolean,
    onDismiss: () -> Unit,
): Modifier {
    val scope = rememberCoroutineScope()
    val latestDismiss by rememberUpdatedState(onDismiss)
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val insets = WindowInsets.systemGestures
    val minGuard = with(density) { 24.dp.toPx() }
    val left = maxOf(insets.getLeft(density, direction).toFloat(), minGuard)
    val right = maxOf(insets.getRight(density, direction).toFloat(), minGuard)
    return graphicsLayer {
        translationX = if (reduced) 0f else (1f - slide.value) * size.width
    }.pointerInput(slide, reduced, left, right) {
        val tracker = VelocityTracker()
        val fling = 720.dp.toPx()
        var tracking = false
        var distance = 0f
        fun finish(cancel: Boolean) {
            if (!tracking) return
            tracking = false
            if (distance <= 0f) return
            val width = size.width.toFloat().coerceAtLeast(1f)
            val velocity = if (cancel) 0f else tracker.calculateVelocity().x
            val pop = !cancel && !back.isPreviewActive && (distance > width * 0.32f || velocity > fling)
            if (reduced) {
                if (pop) latestDismiss()
            } else {
                slide.settle(scope.launch {
                    slide.release(pop, velocity / width)
                    if (pop) {
                        if (back.isPreviewActive) slide.seek(0f) else latestDismiss()
                    }
                })
            }
        }
        try {
            detectHorizontalDragGestures(
                onDragStart = { at ->
                    tracking = !back.isPreviewActive && slide.value == 1f &&
                        at.x >= left && at.x < size.width - right
                    tracker.resetTracking()
                    distance = 0f
                },
                onHorizontalDrag = { change, dx ->
                    if (tracking && back.isPreviewActive) {
                        finish(true)
                        return@detectHorizontalDragGestures
                    }
                    if (tracking && (dx > 0f || distance > 0f)) {
                        change.consume()
                        distance = (distance + dx).coerceIn(0f, size.width.toFloat())
                        tracker.addPosition(change.uptimeMillis, Offset(distance, 0f))
                        if (!reduced) slide.seek(distance / size.width.coerceAtLeast(1))
                    }
                },
                onDragCancel = { finish(true) },
                onDragEnd = { finish(false) }
            )
        } finally {
            finish(true)
        }
    }
}

private const val DETAIL_ENTRY_ROWS = 6

/** Own the opening stagger at page level, so reordering or recycling rows never restarts it. */
@Composable
internal fun rememberDetailRowMotion(
    enterKey: String,
    rows: List<VisibleChatTreeItem>,
    reducedMotion: Boolean
): Map<String, Modifier> {
    val progressById = remember(enterKey) {
        rows.take(DETAIL_ENTRY_ROWS).associate { it.conv.id to Animatable(if (reducedMotion) 1f else 0f) }
    }
    LaunchedEffect(enterKey, reducedMotion) {
        progressById.values.forEachIndexed { index, progress ->
            if (reducedMotion) {
                progress.snapTo(1f)
            } else if (progress.value < 1f) {
                launch {
                    progress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(
                            durationMillis = AppMotion.Durations.FAST,
                            delayMillis = index * (AppMotion.Durations.MICRO / DETAIL_ENTRY_ROWS),
                            easing = AppMotion.Easings.PagePush
                        )
                    )
                }
            }
        }
    }
    return remember(progressById, reducedMotion) {
        if (reducedMotion) emptyMap() else progressById.mapValues { (_, progress) ->
            Modifier.graphicsLayer {
                alpha = progress.value
                translationY = (1f - progress.value) * 8.dp.toPx()
            }
        }
    }
}
