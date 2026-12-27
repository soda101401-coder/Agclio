package ai.antigem.core.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.StaticOverlaySettings
import kotlin.math.roundToInt

/**
 * Single-pass GPU subtitle overlay for Media3 `OverlayEffect`.
 *
 * Draws pre-wrapped CJK/Latin caption lines from [EditPlan.captions] using Android's native
 * [StaticLayout], strictly respecting [EditPlan.safeZone].
 *
 * Important Media3 texture-cache invariant:
 * Media3's `BitmapOverlay` compares `Bitmap` object identity to decide whether to re-upload the
 * GL texture. We therefore cache the current `Bitmap` across all frames of the same cue, and
 * allocate a fresh `Bitmap` only when the active cue changes (plus a shared 2x2 transparent
 * bitmap for silent gaps) so texture updates are guaranteed without per-frame allocation.
 */
@OptIn(UnstableApi::class)
class CaptionBitmapOverlay(
    private val frameWidth: Int,
    private val frameHeight: Int,
    private val preset: CaptionPreset,
    private val safeZone: SafeZone,
    private val captions: List<CaptionEvent>,
) : BitmapOverlay() {

    private val emptyBitmap: Bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
    private var currentCueIndex: Int = -1
    private var currentBitmap: Bitmap = emptyBitmap

    private val overlaySettings: OverlaySettings = StaticOverlaySettings.Builder()
        .setOverlayFrameAnchor(0f, 0f)
        .setBackgroundFrameAnchor(0f, 0f)
        .build()

    private val textSizePx: Float = (minOf(frameWidth, frameHeight) * 0.052f).coerceIn(28f, 84f)

    private val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = textSizePx
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        if (preset == CaptionPreset.CLEAN) {
            setShadowLayer(textSizePx * 0.14f, 0f, textSizePx * 0.05f, Color.argb(150, 0, 0, 0))
        }
    }

    private val strokePaint = TextPaint(fillPaint).apply {
        style = Paint.Style.STROKE
        strokeWidth = (textSizePx * 0.08f).coerceAtLeast(3f)
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(235, 12, 12, 14)
        clearShadowLayer()
    }

    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(204, 14, 15, 18)
        style = Paint.Style.FILL
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = overlaySettings

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        if (preset == CaptionPreset.OFF || captions.isEmpty()) {
            return emptyBitmap
        }

        val timeMs = presentationTimeUs / 1000L
        val cue = findActiveCue(timeMs)
        val activeIdx = cue?.index ?: -1
        if (activeIdx == currentCueIndex) {
            return currentBitmap
        }

        val previous = currentBitmap
        currentCueIndex = activeIdx
        currentBitmap = if (cue == null) {
            emptyBitmap
        } else {
            renderCueBitmap(cue)
        }
        if (previous !== emptyBitmap && previous !== currentBitmap && !previous.isRecycled) {
            previous.recycle()
        }
        return currentBitmap
    }

    private fun findActiveCue(timeMs: Long): CaptionEvent? {
        var lo = 0
        var hi = captions.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = captions[mid]
            when {
                timeMs < c.outStartMs -> hi = mid - 1
                timeMs > c.outEndMs -> lo = mid + 1
                else -> return c
            }
        }
        return null
    }

    private fun renderCueBitmap(cue: CaptionEvent): Bitmap {
        val text = if (cue.lines.isNotEmpty()) cue.lines.joinToString("\n") else cue.text
        if (text.isBlank()) return emptyBitmap

        val bmp = Bitmap.createBitmap(
            frameWidth.coerceAtLeast(2),
            frameHeight.coerceAtLeast(2),
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(bmp)

        val sideMarginFrac = maxOf(safeZone.left, safeZone.right)
        val availWidth = (frameWidth * (1f - 2f * sideMarginFrac)).roundToInt().coerceAtLeast(160)
        val fillLayout = StaticLayout.Builder.obtain(text, 0, text.length, fillPaint, availWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.24f)
            .setIncludePad(false)
            .build()

        val safeBottomY = frameHeight * (1f - safeZone.bottom)
        val blockTopY = (safeBottomY - fillLayout.height - textSizePx * 0.45f)
            .coerceAtLeast(frameHeight * safeZone.top)
        val leftX = (frameWidth - availWidth) / 2f

        if (preset == CaptionPreset.BOLD_CARD) {
            var maxLineW = 0f
            for (i in 0 until fillLayout.lineCount) {
                maxLineW = maxOf(maxLineW, fillLayout.getLineWidth(i))
            }
            val padX = textSizePx * 0.55f
            val padY = textSizePx * 0.30f
            val centerX = frameWidth / 2f
            val rect = RectF(
                (centerX - maxLineW / 2f - padX).coerceAtLeast(frameWidth * safeZone.left),
                (blockTopY - padY).coerceAtLeast(frameHeight * safeZone.top),
                (centerX + maxLineW / 2f + padX).coerceAtMost(frameWidth * (1f - safeZone.right)),
                (blockTopY + fillLayout.height + padY).coerceAtMost(safeBottomY),
            )
            val radius = textSizePx * 0.36f
            canvas.drawRoundRect(rect, radius, radius, cardPaint)
        }

        canvas.save()
        canvas.translate(leftX, blockTopY)
        if (preset == CaptionPreset.CLEAN) {
            val strokeLayout = StaticLayout.Builder.obtain(text, 0, text.length, strokePaint, availWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.24f)
                .setIncludePad(false)
                .build()
            strokeLayout.draw(canvas)
        }
        fillLayout.draw(canvas)
        canvas.restore()
        return bmp
    }

    override fun release() {
        super.release()
        if (currentBitmap !== emptyBitmap && !currentBitmap.isRecycled) {
            currentBitmap.recycle()
        }
        if (!emptyBitmap.isRecycled) {
            emptyBitmap.recycle()
        }
    }
}
