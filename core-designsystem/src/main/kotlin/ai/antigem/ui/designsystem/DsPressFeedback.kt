package ai.antigem.ui.designsystem

import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.drawRoundedPressHighlight
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.hypot

/**
 * Tier 1 (List / Settings Row) press feedback:
 * 0ms instant rounded surface highlight on touch-down (bypassing Compose's 100ms
 * scrollable tap-indication delay), smooth fade-out on release, zero scale or stretch.
 *
 * Apply after the row's clickable. Main visits children first, then this observer, then the
 * row's clickable. A nested action therefore wins without the row filtering out its own down.
 */
@Composable
fun Modifier.dsRowPressHighlight(
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.onSurface,
    pressedAlpha: Float = if (isAppInDarkTheme()) {
        AppMotion.Press.HIGHLIGHT_ALPHA_DARK
    } else {
        AppMotion.Press.HIGHLIGHT_ALPHA_LIGHT
    },
): Modifier {
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f, 0.001f) }
    var animJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(enabled) {
        if (!enabled) {
            animJob?.cancel()
            animJob = null
            progress.snapTo(0f)
        }
    }

    if (!enabled) return this

    return this
        .pointerInput(enabled, reducedMotion) {
            awaitEachGesture {
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Main,
                )
                if (down.isConsumed) return@awaitEachGesture

                animJob?.cancel()
                animJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    progress.snapTo(1f)
                }

                try {
                    awaitPressEnd(down)
                } finally {
                    animJob?.cancel()
                    animJob = scope.launch {
                        if (reducedMotion) {
                            progress.snapTo(0f)
                        } else {
                            progress.animateTo(
                                targetValue = 0f,
                                animationSpec = AppMotion.standardTween(
                                    durationMs = AppMotion.Durations.PRESS_HIGHLIGHT_OUT,
                                    reducedMotion = false,
                                ),
                            )
                        }
                    }
                }
            }
        }
        .drawWithContent {
            val current = progress.value
            if (current > 0.001f) {
                drawRoundedPressHighlight(color.copy(alpha = (pressedAlpha * current).coerceIn(0f, 1f)))
            }
            drawContent()
        }
}

/**
 * Tier 2 (Text-Only / Icon-Only Action) press feedback:
 * 0ms instant opacity dim on touch-down (iOS plain-button feel), smooth release back to 1f,
 * with zero background mask and zero scale distortion.
 */
@Composable
fun Modifier.dsOpacityPressFeedback(
    enabled: Boolean = true,
    pressedAlpha: Float = AppMotion.Press.TEXT_ICON_ALPHA,
): Modifier {
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val alphaAnim = remember { Animatable(1f, 0.001f) }
    var animJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(enabled) {
        if (!enabled) {
            animJob?.cancel()
            animJob = null
            alphaAnim.snapTo(1f)
        }
    }

    if (!enabled) return this

    return this
        .pointerInput(enabled, pressedAlpha, reducedMotion) {
            awaitEachGesture {
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    // Plain action feedback can wrap the clickable on a child layout.
                    pass = PointerEventPass.Initial,
                )
                if (down.isConsumed) return@awaitEachGesture

                val targetPressed = pressedAlpha.coerceIn(0.1f, 1f)
                animJob?.cancel()
                animJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    alphaAnim.snapTo(targetPressed)
                }

                try {
                    awaitPressEnd(down)
                } finally {
                    animJob?.cancel()
                    animJob = scope.launch {
                        if (reducedMotion) {
                            alphaAnim.snapTo(1f)
                        } else {
                            alphaAnim.animateTo(
                                targetValue = 1f,
                                animationSpec = AppMotion.standardTween(
                                    durationMs = AppMotion.Durations.PRESS_HIGHLIGHT_OUT,
                                    reducedMotion = false,
                                ),
                            )
                        }
                    }
                }
            }
        }
        .graphicsLayer {
            alpha = alphaAnim.value
        }
}

private suspend fun AwaitPointerEventScope.awaitPressEnd(down: PointerInputChange) {
    // The owner consumes this same down in Main. Only later events can cancel the press.
    awaitPointerEvent(PointerEventPass.Final)
    val slop = viewConfiguration.touchSlop
    val origin = down.position
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Final)
        val change = event.changes.firstOrNull { it.id == down.id }
        if (change == null || !change.pressed || change.isConsumed) break
        val dx = change.position.x - origin.x
        val dy = change.position.y - origin.y
        val outOfBounds = change.position.x < 0f ||
            change.position.y < 0f ||
            change.position.x > size.width.toFloat() ||
            change.position.y > size.height.toFloat()
        if (hypot(dx.toDouble(), dy.toDouble()).toFloat() > slop || outOfBounds) {
            break
        }
    }
}
