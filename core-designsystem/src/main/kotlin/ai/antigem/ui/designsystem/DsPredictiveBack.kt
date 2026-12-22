package ai.antigem.ui.designsystem

import ai.antigem.theme.AppMotion
import ai.antigem.theme.Ios27Motion
import ai.antigem.theme.LocalReducedMotion
import android.view.View
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Predictive Back visual presets for full-screen overlays, sheets, and dialogs.
 */
enum class DsPredictiveBackPreset {
    BOTTOM_TUCK,
    M3_DETACH_CARD,
    IOS_PARALLAX
}

/**
 * Single Source of Truth (SSOT) for Predictive Back overlay motion across Agclio.
 *
 * Animates directly in visual-progress space (`AppMotion.predictiveBackProgress(raw)`) so
 * gesture cancellation springs smoothly without curve-slope slam, re-grabbing mid-cancel never
 * teleports, and committed dismissals hold offscreen until the host tears down the overlay.
 */
@Composable
fun DsPredictiveBackOverlay(
    enabled: Boolean = true,
    preset: DsPredictiveBackPreset = DsPredictiveBackPreset.BOTTOM_TUCK,
    scrimMaxAlpha: Float = 0f,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val reducedMotion by rememberUpdatedState(LocalReducedMotion.current)
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val latestEnabled by rememberUpdatedState(enabled)

    // Synchronous Compose float states (read only in draw/graphicsLayer) avoid Animatable
    // MutatorMutex races where a late onBackProgressed snapTo can cancel onBackCancelled's spring.
    var visualProgress by remember { mutableFloatStateOf(0f) }
    var commitProgress by remember { mutableFloatStateOf(0f) }
    var swipeDirection by remember { mutableFloatStateOf(1f) }
    var heldOffscreen by remember { mutableStateOf(false) }

    val animJob = remember { arrayOfNulls<Job>(1) }
    val gestureToken = remember { longArrayOf(0L) }
    val gestureActive = remember { booleanArrayOf(false) }
    val commitInFlight = remember { booleanArrayOf(false) }

    fun resetProgress(preserveHeldOffscreen: Boolean = false) {
        gestureActive[0] = false
        gestureToken[0]++
        commitInFlight[0] = false
        animJob[0]?.cancel()
        animJob[0] = null
        if (!preserveHeldOffscreen || !heldOffscreen) {
            heldOffscreen = false
            visualProgress = 0f
            commitProgress = 0f
        }
    }

    LaunchedEffect(enabled, reducedMotion) {
        if (enabled && !reducedMotion) {
            if (heldOffscreen) {
                heldOffscreen = false
                visualProgress = 0f
                commitProgress = 0f
            } else if (
                !gestureActive[0] &&
                animJob[0]?.isActive != true &&
                (visualProgress > 0f || commitProgress > 0f)
            ) {
                resetProgress(preserveHeldOffscreen = false)
            }
        } else {
            resetProgress(preserveHeldOffscreen = !enabled)
        }
    }

    // Safety net: if onDismiss() was ignored (e.g. page is busy/saving) and the overlay stays
    // mounted, recover from heldOffscreen so the transparent dialog cannot lock touch/back input.
    LaunchedEffect(heldOffscreen) {
        if (!heldOffscreen) return@LaunchedEffect
        delay(300L)
        if (heldOffscreen) {
            resetProgress(preserveHeldOffscreen = false)
        }
    }

    DisposableEffect(view, enabled) {
        if (!enabled) {
            onDispose { }
        } else {
            val callback = object : OnBackAnimationCallback {
                override fun onBackStarted(backEvent: BackEvent) {
                    if (!latestEnabled || heldOffscreen || commitInFlight[0]) return
                    gestureActive[0] = true
                    gestureToken[0]++
                    animJob[0]?.cancel()
                    animJob[0] = null
                    swipeDirection = if (backEvent.swipeEdge == BackEvent.EDGE_RIGHT) -1f else 1f
                    commitProgress = 0f
                    if (!reducedMotion) {
                        val eased = AppMotion.predictiveBackProgress(backEvent.progress.coerceIn(0f, 1f))
                        if (visualProgress <= 0.001f || eased > visualProgress) {
                            visualProgress = eased
                        }
                    }
                }

                override fun onBackProgressed(backEvent: BackEvent) {
                    if (!latestEnabled || heldOffscreen || reducedMotion || !gestureActive[0]) return
                    swipeDirection = if (backEvent.swipeEdge == BackEvent.EDGE_RIGHT) -1f else 1f
                    visualProgress = AppMotion.predictiveBackProgress(backEvent.progress.coerceIn(0f, 1f))
                }

                override fun onBackCancelled() {
                    gestureActive[0] = false
                    if (heldOffscreen || commitInFlight[0]) return
                    if (!latestEnabled) {
                        resetProgress(preserveHeldOffscreen = true)
                        return
                    }
                    val token = ++gestureToken[0]
                    animJob[0]?.cancel()
                    if (reducedMotion || (visualProgress <= 0.0001f && commitProgress <= 0.0001f)) {
                        animJob[0] = null
                        visualProgress = 0f
                        commitProgress = 0f
                        return
                    }
                    animJob[0] = scope.launch {
                        try {
                            val startVisual = visualProgress
                            // Spring directly in visual-progress space: zero curve-slope slam.
                            animate(
                                initialValue = startVisual,
                                targetValue = 0f,
                                animationSpec = if (preset == DsPredictiveBackPreset.IOS_PARALLAX) {
                                    Ios27Motion.dragBackReleaseSpring(reducedMotion)
                                } else {
                                    AppMotion.Springs.predictiveBackCancel()
                                }
                            ) { value, _ ->
                                if (gestureToken[0] != token || !latestEnabled || reducedMotion) {
                                    throw CancellationException("Back cancel ended")
                                }
                                visualProgress = value.coerceIn(0f, 1f)
                            }
                        } finally {
                            if (gestureToken[0] == token && !heldOffscreen) {
                                visualProgress = 0f
                                commitProgress = 0f
                            }
                        }
                    }
                }

                override fun onBackInvoked() {
                    gestureActive[0] = false
                    if (!latestEnabled || heldOffscreen || commitInFlight[0]) return
                    val token = ++gestureToken[0]
                    animJob[0]?.cancel()
                    if (reducedMotion) {
                        animJob[0] = null
                        heldOffscreen = true
                        latestOnDismiss()
                        return
                    }
                    // Later gestures may cancel their own preview, not this committed dismissal.
                    commitInFlight[0] = true
                    animJob[0] = scope.launch {
                        try {
                            val commitSpec = if (preset == DsPredictiveBackPreset.IOS_PARALLAX) {
                                Ios27Motion.dragBackReleaseSpring(reducedMotion)
                            } else {
                                tween(
                                    durationMillis = AppMotion.Durations.FAST,
                                    easing = AppMotion.Easings.EmphasizedAccelerate
                                )
                            }
                            animate(
                                initialValue = commitProgress,
                                targetValue = 1f,
                                animationSpec = commitSpec
                            ) { value, _ ->
                                if (gestureToken[0] != token || !latestEnabled) {
                                    throw CancellationException("Back commit ended")
                                }
                                commitProgress = value.coerceIn(0f, 1f)
                            }
                            if (gestureToken[0] == token) {
                                heldOffscreen = true
                                latestOnDismiss()
                            }
                        } catch (cancelled: CancellationException) {
                            if (gestureToken[0] == token && !heldOffscreen) {
                                visualProgress = 0f
                                commitProgress = 0f
                            }
                            throw cancelled
                        } finally {
                            if (gestureToken[0] == token) commitInFlight[0] = false
                        }
                    }
                }
            }

            var registeredDispatcher: OnBackInvokedDispatcher? = null
            fun registerIfPossible() {
                if (registeredDispatcher != null) return
                val dispatcher = view.findOnBackInvokedDispatcher() ?: return
                dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                registeredDispatcher = dispatcher
            }
            fun unregister() {
                registeredDispatcher?.unregisterOnBackInvokedCallback(callback)
                registeredDispatcher = null
                resetProgress(preserveHeldOffscreen = true)
            }

            val attachListener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    registerIfPossible()
                }

                override fun onViewDetachedFromWindow(v: View) {
                    unregister()
                }
            }

            if (view.isAttachedToWindow) {
                registerIfPossible()
            }
            view.addOnAttachStateChangeListener(attachListener)

            onDispose {
                view.removeOnAttachStateChangeListener(attachListener)
                unregister()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                if (scrimMaxAlpha > 0f && !heldOffscreen) {
                    val p = visualProgress.coerceIn(0f, 1f)
                    val c = commitProgress.coerceIn(0f, 1f)
                    val scrimAlpha = (scrimMaxAlpha * (1f - p) * (1f - c)).coerceIn(0f, 1f)
                    if (scrimAlpha > 0.001f) {
                        drawRect(Color.Black.copy(alpha = scrimAlpha))
                    }
                }
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val p = visualProgress.coerceIn(0f, 1f)
                    val c = commitProgress.coerceIn(0f, 1f)
                    val dir = swipeDirection

                    when (preset) {
                        DsPredictiveBackPreset.BOTTOM_TUCK -> {
                            transformOrigin = TransformOrigin(0.5f, 0.85f)
                            val scale = 1f - 0.11f * p - 0.04f * c
                            scaleX = scale
                            scaleY = scale
                            translationX = dir * 16.dp.toPx() * p
                            translationY = (28.dp.toPx() * p) + (48.dp.toPx() * c)
                            alpha = if (heldOffscreen) 0f else (1f - c).coerceIn(0f, 1f)
                        }
                        DsPredictiveBackPreset.M3_DETACH_CARD -> {
                            transformOrigin = TransformOrigin(0.5f, 0.5f)
                            val scale = 1f - 0.10f * p - 0.05f * c
                            scaleX = scale
                            scaleY = scale
                            val previewX = AppMotion.predictiveBackPreviewOffset(
                                size.width,
                                AppMotion.PredictiveBackEdgeMarginDp.dp.toPx()
                            ) * p
                            translationX = dir * (previewX + size.width * 0.28f * c)
                            translationY = 0f
                            alpha = if (heldOffscreen) 0f else (1f - c).coerceIn(0f, 1f)
                        }
                        DsPredictiveBackPreset.IOS_PARALLAX -> {
                            transformOrigin = TransformOrigin.Center
                            scaleX = 1f
                            scaleY = 1f
                            val previewTravel = p * 0.42f
                            val travel = if (heldOffscreen) 1f else (previewTravel + (1f - previewTravel) * c).coerceIn(0f, 1f)
                            translationX = dir * size.width * travel
                            translationY = 0f
                            alpha = if (heldOffscreen) 0f else 1f
                        }
                    }

                    clip = false
                }
                .drawWithContent {
                    if (preset == DsPredictiveBackPreset.IOS_PARALLAX && !heldOffscreen) {
                        val p = visualProgress.coerceIn(0f, 1f)
                        val c = commitProgress.coerceIn(0f, 1f)
                        if (p > 0f || c > 0f) {
                            val shadowW = 36.dp.toPx()
                            val edgeX = if (swipeDirection >= 0f) 0f else size.width
                            val endX = if (swipeDirection >= 0f) -shadowW else size.width + shadowW
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    0.000f to Color.Black.copy(alpha = 0.04f * 0.5000f),
                                    0.167f to Color.Black.copy(alpha = 0.04f * 0.3085f),
                                    0.333f to Color.Black.copy(alpha = 0.04f * 0.1587f),
                                    0.500f to Color.Black.copy(alpha = 0.04f * 0.0668f),
                                    0.667f to Color.Black.copy(alpha = 0.04f * 0.0228f),
                                    1.000f to Color.Transparent,
                                    startX = edgeX,
                                    endX = endX,
                                ),
                                topLeft = Offset(minOf(edgeX, endX), 0f),
                                size = Size(shadowW, size.height),
                            )
                        }
                    }
                    drawContent()
                }
        ) {
            content()
        }
    }
}
