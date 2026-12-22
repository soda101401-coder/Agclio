package ai.antigem.ui.chat

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.currentPopupMotionStyle
import ai.antigem.theme.rememberPopupMotionStyle
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.Shader
import android.os.Build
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
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asComposeRenderEffect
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
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * Shared physical pull-down state for top-bar capsule HUDs (main chat & Dot).
 * Tracks continuous pull progress, preserves fling velocity & spring overshoot,
 * and drives single-body fluid container morphing without split 3D seams.
 */
internal class HudPull {
    var anchor by mutableStateOf(IntRect.Zero)
    var panel by mutableStateOf(IntRect.Zero)
    var mounted by mutableStateOf(false)
        private set
    var interactive by mutableStateOf(false)
        private set
    var dragging by mutableStateOf(false)
        private set
    var closing by mutableStateOf(false)
        private set
    private var offset by mutableFloatStateOf(0f)
    private var settled by mutableFloatStateOf(0f)
    private var fallbackTravel = 1f
    private var settleJob: Job? = null
    private var cachedBlurKey: Long = Long.MIN_VALUE
    private var cachedBlurEffect: RenderEffect? = null

    private val travel: Float
        get() = (panel.bottom - anchor.bottom).takeIf { it > 0 }?.toFloat()
            ?.coerceIn(180f, 360f)
            ?: fallbackTravel

    /** Unclamped progress (> 1f during overdrag or JELLY spring overshoot). */
    val rawProgress: Float get() = if (dragging) offset / travel else settled

    /** Clamped [0, 1] progress for opacity, scrim, and hit-testing. */
    val progress: Float get() = rawProgress.coerceIn(0f, 1f)

    fun begin(fallback: Float): Boolean {
        if (dragging) return false
        settleJob?.cancel()
        fallbackTravel = fallback.coerceAtLeast(1f)
        offset = rawProgress * travel
        interactive = false
        closing = false
        mounted = true
        dragging = true
        return true
    }

    fun drag(delta: Float, overdragLimit: Float) {
        val next = offset + delta
        offset = if (next > travel && overdragLimit > 0f) {
            val extra = next - travel
            travel + tanh(extra / (overdragLimit * 1.4f)) * overdragLimit
        } else {
            next.coerceAtLeast(0f)
        }
    }

    fun finish(
        scope: CoroutineScope,
        open: Boolean,
        reduced: Boolean,
        motionStyle: PopupMotionStyle = currentPopupMotionStyle(),
        initialVelocityPxPerSec: Float = 0f,
        onSettledOpen: (() -> Unit)? = null,
    ) {
        val start = rawProgress
        val velocityUnits = (initialVelocityPxPerSec / travel).coerceIn(-12f, 12f)
        settleJob?.cancel()
        settled = start
        dragging = false
        interactive = false
        closing = !open
        val target = if (open) 1f else 0f
        settleJob = scope.launch {
            if (start != target) {
                val spec = AppMotion.Springs.topBarHudSettle(
                    style = motionStyle,
                    reduced = reduced,
                    open = open,
                )
                animate(
                    initialValue = start,
                    targetValue = target,
                    initialVelocity = if (reduced) 0f else velocityUnits,
                    animationSpec = spec,
                ) { value, _ ->
                    settled = if (reduced) value.coerceIn(0f, 1f) else value.coerceAtLeast(0f)
                }
            }
            settled = target
            closing = false
            interactive = open
            mounted = open
            if (open) onSettledOpen?.invoke()
        }
    }

    fun dispose() {
        settleJob?.cancel()
        dragging = false
        closing = false
        interactive = false
        mounted = false
        settled = 0f
        cachedBlurKey = Long.MIN_VALUE
        cachedBlurEffect = null
    }

    /**
     * Single-body fluid container morph: smoothly interpolates one continuous rounded surface
     * from the top-bar capsule bounds into the expanded HUD card, with elastic overdrag squeeze.
     */
    fun applyFluidContainerMorph(
        layer: GraphicsLayerScope,
        endRadius: Float,
        reduced: Boolean,
    ) = with(layer) {
        val t = progress
        val over = (rawProgress - 1f).coerceAtLeast(0f)
        val settledOpen = !dragging && over < 0.001f && t >= 0.998f
        if (settledOpen) {
            alpha = 1f
            scaleX = 1f
            scaleY = 1f
            translationX = 0f
            translationY = 0f
            shape = HudFluidOutline(0f, size.height, endRadius)
            clip = true
            return
        }

        val hasAnchor = anchor.width > 0 && panel.width > 0
        val fromW = if (anchor.width > 0) anchor.width.toFloat() else size.width
        val fromH = if (anchor.height > 0) anchor.height.toFloat() else 40.dp.toPx()
        val widthT = if (reduced) t else (t * 1.12f).coerceIn(0f, 1f)
        val insetX = ((size.width - fromW).coerceAtLeast(0f) * (1f - widthT)) / 2f
        val morphedHeight = lerp(fromH, size.height, t).coerceAtLeast(fromH.coerceAtMost(size.height))
        val radius = lerp(fromH / 2f, endRadius, t)

        transformOrigin = TransformOrigin(0.5f, 0f)
        shape = HudFluidOutline(insetX, morphedHeight, radius)
        clip = true
        alpha = (t * 6.5f).coerceIn(0f, 1f)

        val remaining = 1f - t
        translationX = if (hasAnchor) (anchor.center.x - panel.center.x) * remaining else 0f
        translationY = (if (hasAnchor) (anchor.top - panel.top) * remaining else 0f) +
            if (!reduced) over * 14.dp.toPx() else 0f

        if (!reduced && over > 0f) {
            scaleX = (1f - over * 0.045f).coerceAtLeast(0.965f)
            scaleY = (1f + over * 0.06f).coerceAtMost(1.05f)
        } else {
            scaleX = 1f
            scaleY = 1f
        }
    }

    /**
     * Decoupled inner content reveal: gentle parallax fade-in on expand and soft optical blur
     * convergence on dismiss (Android 12+), clearing RenderEffect at rest.
     */
    fun applyFluidContentMotion(
        layer: GraphicsLayerScope,
        reduced: Boolean,
    ) = with(layer) {
        val t = progress
        val bodyAlpha = ((t - 0.18f) / 0.50f).coerceIn(0f, 1f)
        alpha = bodyAlpha
        translationY = if (reduced) 0f else lerp(-10.dp.toPx(), 0f, bodyAlpha)

        if (!reduced && closing && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t in 0.02f..0.92f) {
            val blurBucket = ((1f - t) * 60f).roundToInt().coerceIn(0, 60).toLong()
            val dBucket = ((density * 10f).roundToInt() and 0xFF).toLong()
            val cacheKey = (blurBucket shl 9) or (dBucket shl 1)
            val effect = if (cacheKey == cachedBlurKey && cachedBlurEffect != null) {
                cachedBlurEffect
            } else {
                val blurPx = ((blurBucket / 60f) * 6.dp.toPx()).coerceAtLeast(0.5f)
                AndroidRenderEffect
                    .createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP)
                    .asComposeRenderEffect()
                    .also {
                        cachedBlurKey = cacheKey
                        cachedBlurEffect = it
                    }
            }
            renderEffect = effect
        } else {
            renderEffect = null
        }
    }
}

private class HudFluidOutline(
    private val insetX: Float,
    private val bottom: Float,
    private val radius: Float,
) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val safeInset = insetX.coerceIn(0f, size.width / 2f)
        val safeBottom = bottom.coerceIn(0f, size.height)
        val safeRadius = radius.coerceAtMost(minOf((size.width - safeInset * 2f) / 2f, safeBottom / 2f).coerceAtLeast(0f))
        return Outline.Rounded(
            RoundRect(
                left = safeInset,
                top = 0f,
                right = (size.width - safeInset).coerceAtLeast(safeInset),
                bottom = safeBottom,
                cornerRadius = CornerRadius(safeRadius, safeRadius),
            )
        )
    }
}

@Composable
internal fun Modifier.topBarPullDownContextHud(
    enabled: Boolean,
    hudState: TopBarContextHudState?,
    onDragStarted: () -> Unit = {},
    fromPanel: Boolean = false,
): Modifier = topBarPullDownHud(
    enabled = enabled,
    pull = hudState?.pull,
    onDragStarted = onDragStarted,
    fromPanel = fromPanel,
)

@Composable
internal fun Modifier.topBarPullDownHud(
    enabled: Boolean,
    pull: HudPull?,
    onDragStarted: () -> Unit = {},
    fromPanel: Boolean = false,
): Modifier {
    if (!enabled || pull == null) return this
    val haptic = LocalHapticFeedback.current
    val reduced = AgclioDesign.reducedMotion
    val motionStyle = rememberPopupMotionStyle()
    val scope = rememberCoroutineScope()
    val latestOnStart by rememberUpdatedState(onDragStarted)
    return pointerInput(pull, reduced, motionStyle, fromPanel) {
        val tracker = VelocityTracker()
        val fling = AppMotion.Sheet.DISMISS_VELOCITY_DP_PER_SEC.dp.toPx()
        val limit = if (reduced) 0f else AppMotion.Sheet.UPWARD_OVERDRAG_MAX_DP.dp.toPx()
        val threshold = if (fromPanel) 0.45f else 0.34f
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
                velocity > fling && pull.progress > 0.12f -> true
                velocity < -fling && pull.progress < 0.88f -> false
                else -> pull.progress >= threshold
            }
            pull.finish(
                scope = scope,
                open = open,
                reduced = reduced,
                motionStyle = motionStyle,
                initialVelocityPxPerSec = velocity,
            )
        }
        try {
            detectVerticalDragGestures(
                onDragStart = {
                    ownsDrag = pull.begin(210.dp.toPx())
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
