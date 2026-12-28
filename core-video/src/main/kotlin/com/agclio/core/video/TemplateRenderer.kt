package com.agclio.core.video

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import java.text.BreakIterator

/** Resolve exceptional long tokens and wide imported fonts once, before playback. */
internal fun singleLineCues(
    cues: List<CaptionEvent>, paint: Paint, width: Float,
): List<CaptionEvent> = buildList {
    for (cue in cues) {
        val text = cue.text.replace(Regex("[\\r\\n]+"), " ").trim()
        if (text.isEmpty()) continue
        val duration = cue.outEndMs - cue.outStartMs
        if (paint.measureText(text) <= width) {
            add(cue.copy(index = size + 1, text = text, lines = listOf(text)))
            continue
        }
        val breaks = BreakIterator.getLineInstance().apply { setText(text) }
        var start = 0
        while (start < text.length) {
            val count = paint.breakText(text, start, text.length, true, width, null)
            val fit = (start + count).coerceAtLeast(text.offsetByCodePoints(start, 1))
            val boundary = if (fit == text.length) fit else breaks.preceding(fit + 1)
            val end = if (boundary > start) boundary else fit
            val piece = text.substring(start, end).trim()
            if (piece.isNotEmpty()) {
                add(cue.copy(
                    index = size + 1, text = piece, lines = listOf(piece),
                    outStartMs = cue.outStartMs + duration * start / text.length,
                    outEndMs = cue.outStartMs + duration * end / text.length,
                ))
            }
            start = end
        }
    }
}

@OptIn(UnstableApi::class)
internal fun titleTracks(
    plan: EditPlan, width: Int, height: Int, font: Typeface?,
): List<TitleOverlay> {
    val layout = plan.captionStyle?.layout
    val items = plan.overlays.filter { it.kind != OverlayKind.STICKER && it.kind != OverlayKind.IMAGE }
    val face = font.takeIf { plan.applyFontToTitles }
    return buildList {
        val other = items.filterNot { layout != null && it.kind == OverlayKind.TITLE }
        if (other.isNotEmpty()) add(TitleOverlay(width, height, plan.safeZone, other, face))
        if (layout?.showTitle == true) {
            val titles = items.filter { it.kind == OverlayKind.TITLE }
            if (titles.isNotEmpty()) add(TitleOverlay(width, height, plan.safeZone, titles, face, layout.title))
        }
    }
}

/** Same pixel layout as the export overlays. A preview owns its bitmaps; never recycle one still on screen. */
@OptIn(UnstableApi::class)
class TemplateRenderer(
    val style: CaptionStyleConfig,
    val preset: CaptionPreset,
    val font: Typeface?,
    val applyFontToTitles: Boolean,
    val safe: SafeZone,
) {
    private val layout = requireNotNull(style.layout)
    val width = if (layout.wide) 1920 else 1080
    val height = if (layout.wide) 1080 else 1920

    fun captions(cue: CaptionEvent): List<Pair<CaptionEvent, Bitmap>> {
        val overlay = CaptionBitmapOverlay(width, height, preset, safe, listOf(cue), font, style)
        return overlay.previewFrames()
    }

    fun title(item: OverlayItem): Bitmap =
        TitleOverlay(width, height, safe, listOf(item), font.takeIf { applyFontToTitles }, layout.title)
            .getBitmap(item.outStartMs * 1000)
}
