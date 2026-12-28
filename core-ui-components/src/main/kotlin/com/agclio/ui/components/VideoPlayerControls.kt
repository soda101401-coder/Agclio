package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.ui.designsystem.DsIconButton
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale

@Composable
internal fun ControlIcon(
    icon: ImageVector,
    description: String,
    size: Dp = 24.dp,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    DsIconButton(
        icon = icon,
        label = description,
        onClick = onClick,
        tint = Color.White,
        iconSize = size,
        modifier = modifier.size(size + 16.dp)
    )
}

/**
 * Drag anywhere on it (or tap) to jump. The time follows the finger, and the jump happens on release, to the exact
 * frame. The bar takes the touch from the start, so the chat list does not scroll instead.
 */
@Composable
internal fun SeekBar(c: VideoPlayerController, onScrub: (Float?) -> Unit, modifier: Modifier) {
    var drag by remember { mutableStateOf<Float?>(null) }
    val duration = c.durationMs
    val position = if (duration > 0) (c.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val played = drag ?: position
    val accent = MaterialTheme.colorScheme.primary
    val seekLabel = stringResource(R.string.video_player_ui_seek_position)
    Box(
        modifier
            .height(28.dp)
            .semantics {
                if (duration > 0 && c.phase == VideoPlayerController.Phase.READY) {
                    contentDescription = seekLabel
                    progressBarRangeInfo = ProgressBarRangeInfo(position, 0f..1f)
                    if (c.currentItemSeekable) {
                        setProgress { fraction ->
                            val currentDuration = c.durationMs
                            if (currentDuration <= 0 || !fraction.isFinite() ||
                                c.phase != VideoPlayerController.Phase.READY || !c.canSeekCurrentItem()
                            ) return@setProgress false
                            val target = (fraction.coerceIn(0f, 1f) * currentDuration).toInt()
                            if (target == c.positionMs) return@setProgress false
                            c.seekTo(target)
                            onScrub(null)
                            true
                        }
                    }
                }
            }
            .pointerInput(duration) {
                if (duration <= 0) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    fun fraction(x: Float) = (x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    try {
                        drag = fraction(down.position.x)
                        onScrub(drag)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: return@awaitEachGesture
                            if (!change.pressed) {
                                // Compose delivers system cancellation as a consumed release.
                                if (change.isConsumed) return@awaitEachGesture
                                change.consume()
                                break
                            }
                            drag = fraction(change.position.x)
                            onScrub(drag)
                            change.consume()
                        }
                        drag?.let { c.seekTo((it * duration).toInt()) }
                    } finally {
                        drag = null
                        onScrub(null)
                    }
                }
            }
    ) {
        val active = drag != null
        Canvas(Modifier.fillMaxSize()) {
            val trackH = (if (active) 5.dp else 3.dp).toPx()
            val y = size.height / 2f
            val r = CornerRadius(trackH / 2f)
            drawRoundRect(Color.White.copy(alpha = 0.28f), Offset(0f, y - trackH / 2f), Size(size.width, trackH), r)
            drawRoundRect(Color.White.copy(alpha = 0.45f), Offset(0f, y - trackH / 2f), Size(size.width * c.bufferedFraction, trackH), r)
            drawRoundRect(accent, Offset(0f, y - trackH / 2f), Size(size.width * played, trackH), r)
            drawCircle(accent, radius = (if (active) 8.dp else 6.dp).toPx(), center = Offset(size.width * played, y))
        }
    }
}

internal fun speedLabel(s: Float): String = if (s == s.toInt().toFloat()) "${s.toInt()}×" else "${s}×"

internal fun formatPlaybackClock(ms: Long): String {
    val total = (ms / 1000L).coerceAtLeast(0L)
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return if (h > 0L) "%d:%02d:%02d".format(Locale.US, h, m, s) else "%d:%02d".format(Locale.US, m, s)
}

internal fun formatTime(ms: Int): String = formatPlaybackClock(ms.toLong())
