package com.agclio.ui.video

import android.graphics.Bitmap
import android.graphics.Typeface
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.agclio.core.video.CaptionBitmapOverlay
import com.agclio.core.video.CaptionEvent
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.CaptionStyleConfig
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.SafeZone
import com.agclio.core.video.TemplateRenderer
import com.agclio.core.video.TextPlacement
import com.agclio.core.video.VideoFontLibrary
import com.agclio.core.resources.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun TemplateLayers(
    style: CaptionStyleConfig,
    fontId: String?,
    applyFontToTitles: Boolean,
    preset: CaptionPreset,
    safe: SafeZone,
    cue: CaptionEvent?,
    timeMs: Long,
    title: OverlayItem?,
    editingTitle: Boolean? = null,
    onMove: (Boolean, Float, Float) -> Unit = { _, _, _ -> },
) {
    val layout = style.layout ?: return
    val context = LocalContext.current
    val font by produceState<Typeface?>(null, fontId) {
        value = withContext(Dispatchers.IO) { VideoFontLibrary.resolveTypeface(context, fontId) }
    }
    // Position changes only move the existing bitmap until available line width changes.
    fun TextPlacement.forDrawing() = copy(x = widthFraction(layout.wide) / 2f, y = 0.5f)
    val drawing = style.copy(layout = layout.copy(caption = layout.caption.forDrawing(), title = layout.title.forDrawing()))
    val renderer = remember(drawing, preset, font, applyFontToTitles, safe) {
        TemplateRenderer(drawing, preset, font, applyFontToTitles, safe)
    }
    val frames = remember(renderer, cue) {
        if (cue == null || preset == CaptionPreset.OFF) emptyList() else renderer.captions(cue)
    }
    val heading = remember(renderer, title) { title?.takeIf { layout.showTitle }?.let(renderer::title) }
    val move by rememberUpdatedState(onMove)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        @Composable
        fun layer(bitmap: Bitmap, point: TextPlacement, isTitle: Boolean, opacity: Float) {
            val width = maxWidth * (bitmap.width.toFloat() / renderer.width)
            val height = maxHeight * (bitmap.height.toFloat() / renderer.height)
            val bottom = !isTitle && layout.wide
            val origin by rememberUpdatedState(point)
            val gestures = if (editingTitle == null) Modifier else Modifier.pointerInput(isTitle, w, h) {
                var x = origin.x
                var y = origin.y
                detectDragGestures(onDragStart = { x = origin.x; y = origin.y }) { change, delta ->
                    change.consume()
                    x += delta.x / w
                    y += delta.y / h
                    move(isTitle, x, y)
                }
            }
            Image(
                bitmap.asImageBitmap(), stringResource(if (isTitle) R.string.video_tpl_layer_title else R.string.video_tpl_layer_caption),
                modifier = Modifier.offset {
                    IntOffset(
                        (point.x * w - width.toPx() / 2).roundToInt(),
                        (point.y * h - height.toPx() * if (bottom) 1f else 0.5f).roundToInt(),
                    )
                }.size(width, height).then(gestures)
                    .then(if (editingTitle == isTitle) Modifier.border(1.dp, MaterialTheme.colorScheme.primary) else Modifier)
                    .alpha(opacity),
            )
        }
        if (heading != null) layer(heading, layout.title, true, 1f)
        frames.firstOrNull { timeMs in it.first.outStartMs until it.first.outEndMs }?.let { (event, bitmap) ->
            val alpha = if (editingTitle != null) 1f else CaptionBitmapOverlay.computeSoftFadeAlpha(
                timeMs, event.outStartMs, event.outEndMs, style.softFadeMs,
            )
            layer(bitmap, layout.caption, false, alpha)
        }
    }
}
