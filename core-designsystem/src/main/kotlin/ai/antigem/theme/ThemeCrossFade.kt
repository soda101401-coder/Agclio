package ai.antigem.theme

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.abs
import kotlin.math.roundToInt

private class CrossFadeRecordingState(var hasRecorded: Boolean = false)

/**
 * GPU-snapshot cross-fade container for smooth theme switches.
 *
 * Records the live subtree into a Compose [androidx.compose.ui.graphics.layer.GraphicsLayer].
 * Whenever [themeKey] changes (and [enabled] && ![AgclioDesign.reducedMotion]), snapshots the
 * previous frame via [androidx.compose.ui.graphics.layer.GraphicsLayer.toImageBitmap] and
 * overlays it fading out over [AppMotion.Durations.NORMAL] using [AppMotion.standardTween].
 */
@Composable
fun DsThemeCrossFade(
    themeKey: Any?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val lifecycleOwner = LocalLifecycleOwner.current
    val active = enabled && !reducedMotion
    val graphicsLayer = rememberGraphicsLayer()
    val recordingState = remember { CrossFadeRecordingState() }

    var settledKey by remember { mutableStateOf(themeKey) }
    var snapshot by remember { mutableStateOf<ImageBitmap?>(null) }
    val overlayAlpha = remember { Animatable(0f) }

    val pendingCapture = active && recordingState.hasRecorded && settledKey != themeKey

    LaunchedEffect(themeKey, active) {
        if (!active) {
            settledKey = themeKey
            snapshot = null
            overlayAlpha.snapTo(0f)
            return@LaunchedEffect
        }
        if (settledKey == themeKey) return@LaunchedEffect

        val duration = AppMotion.Durations.NORMAL
        val captureStartedAt = SystemClock.uptimeMillis()
        val captured = if (
            recordingState.hasRecorded &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            graphicsLayer.size.width > 0 &&
            graphicsLayer.size.height > 0
        ) {
            captureThemeFrame { graphicsLayer.toImageBitmap() }
        } else {
            null
        }

        currentCoroutineContext().ensureActive()
        val remaining = (duration - (SystemClock.uptimeMillis() - captureStartedAt)).coerceAtLeast(0L).toInt()
        settledKey = themeKey
        if (captured == null || remaining == 0) {
            snapshot = null
            overlayAlpha.snapTo(0f)
            return@LaunchedEffect
        }

        snapshot = captured
        overlayAlpha.snapTo(remaining / duration.toFloat())
        try {
            overlayAlpha.animateTo(
                targetValue = 0f,
                animationSpec = AppMotion.standardTween(remaining)
            )
        } finally {
            snapshot = null
        }
    }

    Box(
        modifier = modifier.drawWithContent {
            if (!active || pendingCapture) {
                // Keep the recorded layer available for capture, but never use it in place of live
                // content: touch/scroll feedback must stay visible even if readback stalls.
                drawContent()
                return@drawWithContent
            }
            graphicsLayer.record {
                this@drawWithContent.drawContent()
            }
            recordingState.hasRecorded = true
            drawLayer(graphicsLayer)

            val snap = snapshot
            val alpha = overlayAlpha.value
            val dstWidth = size.width.roundToInt().coerceAtLeast(1)
            val dstHeight = size.height.roundToInt().coerceAtLeast(1)
            // Guard against mid-fade rotation/split-screen resize stretching a stale snapshot.
            val sizeMatches = snap != null &&
                abs(snap.width - dstWidth) <= 2 &&
                abs(snap.height - dstHeight) <= 2
            if (snap != null && sizeMatches && alpha > 0.001f) {
                drawImage(
                    image = snap,
                    dstSize = IntSize(width = dstWidth, height = dstHeight),
                    alpha = alpha
                )
            }
        }
    ) {
        content()
    }
}
