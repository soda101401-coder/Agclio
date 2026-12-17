package ai.antigem.ui.chat

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.ThemeManager
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import kotlin.math.pow
import kotlin.math.tanh

/**
 * Single-pass AGSL progressive blur + coordinated dark glass shadow scrim + specular hinge crease,
 * modeled after iPhone Duo fold continuity:
 * - Blur front leads the 3D hinge angle (reaches the crease around fold = 0.5).
 * - Falloff uses power 1.6 for a soft optical tail instead of a hard blur band.
 * - Dark glass shadow rides the same front so the receding half reads as glass catching shadow.
 */
private const val DUO_FOLD_AGSL = """
uniform shader composable;
uniform float2 uResolution;
uniform float uFold;
uniform float uFront;
uniform float uMaxBlurPx;
uniform float uShadowStrength;
uniform float uIsDark;

half4 main(float2 coord) {
    float2 res = max(uResolution, float2(1.0, 1.0));
    float uvY = clamp(coord.y / res.y, 0.0, 1.0);

    // Progressive blur front sweeps from bottom outer edge up toward top crease
    float dist = clamp((uvY - uFront) / 0.58, 0.0, 1.0);
    float falloff = pow(dist, 1.6);
    float radius = falloff * uFold * uMaxBlurPx;

    half4 col;
    if (radius < 0.35) {
        col = composable.eval(coord);
    } else {
        // 9-tap optical kernel (center + inner diamond + outer diagonal) for smooth 120fps blur
        float2 d1 = float2(radius * 0.62, radius * 0.72);
        float2 d2 = float2(radius * 1.05, radius * 1.20);
        col  = composable.eval(coord) * 0.24;
        col += composable.eval(clamp(coord + float2( d1.x,  0.0), float2(0.0), res)) * 0.11;
        col += composable.eval(clamp(coord + float2(-d1.x,  0.0), float2(0.0), res)) * 0.11;
        col += composable.eval(clamp(coord + float2( 0.0,  d1.y), float2(0.0), res)) * 0.11;
        col += composable.eval(clamp(coord + float2( 0.0, -d1.y), float2(0.0), res)) * 0.11;
        col += composable.eval(clamp(coord + float2( d2.x,  d2.y), float2(0.0), res)) * 0.08;
        col += composable.eval(clamp(coord + float2(-d2.x,  d2.y), float2(0.0), res)) * 0.08;
        col += composable.eval(clamp(coord + float2( d2.x, -d2.y), float2(0.0), res)) * 0.08;
        col += composable.eval(clamp(coord + float2(-d2.x, -d2.y), float2(0.0), res)) * 0.08;
    }

    // Coordinated glass shadow scrim riding the same progressive front
    float shadowAmt = clamp(falloff * uFold * uShadowStrength + uFold * 0.10, 0.0, 0.80);
    half3 shadowTint = (uIsDark > 0.5) ? half3(0.012, 0.020, 0.040) : half3(0.059, 0.090, 0.165);
    col.rgb = mix(col.rgb, shadowTint * col.a, half(shadowAmt));

    // Subtle specular crease highlight + groove right at the top hinge line
    float creasePeak = sin(clamp(uFold, 0.0, 1.0) * 3.14159265);
    float highlightMask = (1.0 - smoothstep(0.0, 3.0, coord.y)) * creasePeak * ((uIsDark > 0.5) ? 0.26 : 0.42);
    float grooveMask = smoothstep(1.5, 4.0, coord.y) * (1.0 - smoothstep(4.0, 14.0, coord.y)) * creasePeak * 0.18;
    col.rgb += half3(highlightMask) * col.a;
    col.rgb *= half(1.0 - grooveMask);

    return col;
}
"""

@Composable
internal fun rememberDuoFoldShader(): RuntimeShader = remember { RuntimeShader(DUO_FOLD_AGSL) }

/** One writer for both gesture surfaces. Tracks physical pull progress and preserves fling velocity & spring overshoot. */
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
        motionStyle: PopupMotionStyle = ThemeManager.popupMotionStyle,
        initialVelocityPxPerSec: Float = 0f,
        onSettledOpen: (() -> Unit)? = null,
    ) {
        val start = rawProgress
        val velocityUnits = (initialVelocityPxPerSec / travel).coerceIn(-12f, 12f)
        settleJob?.cancel()
        settled = start
        dragging = false
        interactive = false
        val target = if (open) 1f else 0f
        settleJob = scope.launch {
            if (start != target) {
                val spec = when {
                    reduced -> tween<Float>(durationMillis = 150)
                    open && motionStyle == PopupMotionStyle.JELLY -> spring(
                        dampingRatio = 0.72f,
                        stiffness = 310f,
                        visibilityThreshold = 0.001f,
                    )
                    open -> spring(
                        dampingRatio = 0.88f,
                        stiffness = 390f,
                        visibilityThreshold = 0.001f,
                    )
                    else -> spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = 430f,
                        visibilityThreshold = 0.001f,
                    )
                }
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
            interactive = open
            mounted = open
            if (open) onSettledOpen?.invoke()
        }
    }

    fun dispose() {
        settleJob?.cancel()
        dragging = false
        interactive = false
        mounted = false
        settled = 0f
    }

    /** Anchored top half: morphs seamlessly from the top-bar capsule width/radius into the HUD header. */
    fun applyHeaderMorph(layer: GraphicsLayerScope, endRadius: Float, reduced: Boolean) = with(layer) {
        val t = progress
        val headerProgress = (t * 2.15f).coerceIn(0f, 1f)
        val remaining = 1f - headerProgress
        val hasAnchor = anchor.width > 0 && panel.width > 0
        val fromW = if (anchor.width > 0) anchor.width.toFloat() else size.width
        val fromH = if (anchor.height > 0) anchor.height.toFloat() else 40.dp.toPx()
        val inset = (size.width - fromW).coerceAtLeast(0f) * remaining / 2f
        val topRadius = lerp(fromH / 2f, endRadius, headerProgress)
        val bottomRadius = lerp(fromH / 2f, 0f, ((t - 0.08f) / 0.24f).coerceIn(0f, 1f))
        shape = HudHeaderOutline(inset, topRadius, bottomRadius)
        clip = true
        alpha = (t * 6.5f).coerceIn(0f, 1f)
        translationX = if (hasAnchor) (anchor.center.x - panel.center.x) * remaining else 0f
        translationY = if (hasAnchor) (anchor.top - panel.top) * remaining else 0f
        if (!reduced && rawProgress > 1f) {
            translationY += (rawProgress - 1f) * 14.dp.toPx()
        }
    }

    /**
     * Lower hinged half: 3D hinge rotation around the top crease + native Android 15 AGSL
     * progressive blur & coordinated dark glass shadow scrim. Clears RenderEffect to null at rest.
     */
    fun applyDuoFoldLower(
        layer: GraphicsLayerScope,
        endRadius: Float,
        reduced: Boolean,
        isDark: Boolean,
        shader: RuntimeShader,
    ) = with(layer) {
        val t = progress
        val fold = 1f - t
        val over = (rawProgress - 1f).coerceAtLeast(0f)
        val hasAnchor = anchor.width > 0 && panel.width > 0

        transformOrigin = TransformOrigin(0.5f, 0f)
        shape = HudLowerOutline(endRadius)
        clip = true

        if (reduced) {
            alpha = ((t - 0.08f) / 0.65f).coerceIn(0f, 1f)
            rotationX = 0f
            scaleX = 1f
            scaleY = 1f
            translationX = 0f
            translationY = 0f
            renderEffect = null
            return
        }

        val settledFlat = !dragging && over < 0.001f && fold <= 0.002f
        if (settledFlat) {
            alpha = 1f
            rotationX = 0f
            scaleX = 1f
            scaleY = 1f
            translationX = 0f
            translationY = 0f
            renderEffect = null
            return
        }

        // 1) 3D hinge perspective calibrated to SwiftUI perspective ~0.55 (depth without far-edge ballooning)
        cameraDistance = 12f * density
        val hingeAngle = -82f * fold.pow(1.05f) + (over * 18f).coerceAtMost(5.5f)
        rotationX = hingeAngle

        // Subtle horizontal taper when deeply folded so lower sheet meets the capsule width cleanly
        val fromW = if (anchor.width > 0) anchor.width.toFloat() else size.width
        val minScaleX = if (size.width > 0f) (fromW / size.width).coerceIn(0.32f, 1f) else 1f
        val widthProgress = (t * 1.85f).coerceIn(0f, 1f)
        scaleX = lerp(minScaleX, 1f, widthProgress)
        scaleY = 1f + (over * 0.08f).coerceAtMost(0.06f)

        val headerRemaining = 1f - (t * 2.15f).coerceIn(0f, 1f)
        translationX = if (hasAnchor) (anchor.center.x - panel.center.x) * headerRemaining else 0f
        translationY = (if (hasAnchor) (anchor.top - panel.top) * headerRemaining else 0f) +
            over * 14.dp.toPx()

        alpha = ((t - 0.02f) * 3.8f).coerceIn(0f, 1f)

        // 2) Single-pass AGSL leading progressive blur + dark glass scrim + specular crease
        if (fold > 0.003f && size.width > 1f && size.height > 1f) {
            val front = (1f - fold * 1.85f).coerceIn(-0.18f, 1f)
            shader.setFloatUniform("uResolution", size.width, size.height)
            shader.setFloatUniform("uFold", fold)
            shader.setFloatUniform("uFront", front)
            shader.setFloatUniform("uMaxBlurPx", 22f * density)
            shader.setFloatUniform("uShadowStrength", if (isDark) 0.72f else 0.34f)
            shader.setFloatUniform("uIsDark", if (isDark) 1f else 0f)
            renderEffect = AndroidRenderEffect
                .createRuntimeShaderEffect(shader, "composable")
                .asComposeRenderEffect()
        } else {
            renderEffect = null
        }
    }
}

private class HudHeaderOutline(
    private val inset: Float,
    private val topRadius: Float,
    private val bottomRadius: Float,
) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(
            RoundRect(
                left = inset,
                top = 0f,
                right = (size.width - inset).coerceAtLeast(inset),
                bottom = size.height,
                topLeftCornerRadius = CornerRadius(topRadius, topRadius),
                topRightCornerRadius = CornerRadius(topRadius, topRadius),
                bottomRightCornerRadius = CornerRadius(bottomRadius, bottomRadius),
                bottomLeftCornerRadius = CornerRadius(bottomRadius, bottomRadius),
            )
        )
}

private class HudLowerOutline(private val bottomRadius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(
            RoundRect(
                left = 0f,
                top = 0f,
                right = size.width,
                bottom = size.height,
                topLeftCornerRadius = CornerRadius.Zero,
                topRightCornerRadius = CornerRadius.Zero,
                bottomRightCornerRadius = CornerRadius(bottomRadius, bottomRadius),
                bottomLeftCornerRadius = CornerRadius(bottomRadius, bottomRadius),
            )
        )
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
    val motionStyle = ThemeManager.popupMotionStyle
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
