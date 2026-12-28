package com.agclio.core.video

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
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Single-pass GPU subtitle overlay for Media3 `OverlayEffect`.
 *
 * Draws tightly-cropped CJK/Latin caption bitmaps anchored into [EditPlan.safeZone] via
 * Media3 NDC [StaticOverlaySettings] (avoiding ~8.3 MB full-frame bitmaps per cue), and
 * uses deferred bitmap retention so a bitmap is never recycled while GL is still uploading.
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
    // Keep the immediately previous bitmap alive until the *next* cue switch so GL texture
    // upload / identity caching can never hit a use-after-recycle error.
    private var retiredBitmap: Bitmap? = null

    private val textSizePx: Float = (minOf(frameWidth, frameHeight) * 0.052f).coerceIn(28f, 84f)

    // Bottom of the tight-cropped caption box sits at `safeZone.bottom` in Media3 NDC [-1, 1].
    private val overlaySettings: OverlaySettings = StaticOverlaySettings.Builder()
        .setOverlayFrameAnchor(0f, -1f)
        .setBackgroundFrameAnchor(
            0f,
            (-1f + 2f * safeZone.bottom.coerceIn(0.02f, 0.85f)).coerceIn(-0.96f, 0.70f),
        )
        .build()

    private val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = when (preset) {
            CaptionPreset.BOLD_CARD -> Color.rgb(0xFF, 0xD1, 0x66)
            else -> Color.WHITE
        }
        textSize = textSizePx
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        if (preset == CaptionPreset.CLEAN || preset == CaptionPreset.MINIMAL) {
            setShadowLayer(textSizePx * 0.14f, 0f, textSizePx * 0.05f, Color.argb(190, 0, 0, 0))
        }
    }

    private val strokePaint = TextPaint(fillPaint).apply {
        style = Paint.Style.STROKE
        strokeWidth = (textSizePx * 0.13f).coerceAtLeast(4f)
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(242, 12, 12, 14)
        clearShadowLayer()
    }

    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = when (preset) {
            CaptionPreset.BOLD_CARD -> Color.argb(224, 20, 23, 31)
            CaptionPreset.MINIMAL -> Color.argb(136, 20, 23, 31)
            else -> Color.TRANSPARENT
        }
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

        val toRecycle = retiredBitmap
        retiredBitmap = if (previous !== emptyBitmap && previous !== currentBitmap) previous else null
        if (toRecycle != null && toRecycle !== emptyBitmap && !toRecycle.isRecycled) {
            toRecycle.recycle()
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

        val sideMarginFrac = maxOf(safeZone.left, safeZone.right)
        val availWidth = (frameWidth * (1f - 2f * sideMarginFrac)).roundToInt().coerceAtLeast(160)
        val fillLayout = StaticLayout.Builder.obtain(text, 0, text.length, fillPaint, availWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.24f)
            .setIncludePad(false)
            .build()

        var maxLineW = 0f
        for (i in 0 until fillLayout.lineCount) {
            maxLineW = maxOf(maxLineW, fillLayout.getLineWidth(i))
        }

        val hasCard = preset == CaptionPreset.BOLD_CARD || preset == CaptionPreset.MINIMAL
        val padX = if (hasCard) textSizePx * 0.55f else textSizePx * 0.28f
        val padY = if (hasCard) textSizePx * 0.30f else textSizePx * 0.22f
        val strokePad = if (preset == CaptionPreset.CLEAN) strokePaint.strokeWidth else 0f

        val bmpW = ceil(maxLineW + (padX + strokePad) * 2f).toInt().coerceIn(4, frameWidth.coerceAtLeast(4))
        val bmpH = ceil(fillLayout.height + (padY + strokePad) * 2f).toInt().coerceIn(4, frameHeight.coerceAtLeast(4))
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        if (hasCard) {
            val rect = RectF(0f, 0f, bmpW.toFloat(), bmpH.toFloat())
            val radius = textSizePx * 0.32f
            canvas.drawRoundRect(rect, radius, radius, cardPaint)
        }

        val translateX = (bmpW - availWidth) / 2f
        val translateY = padY + strokePad
        canvas.save()
        canvas.translate(translateX, translateY)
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
        if (retiredBitmap != null && retiredBitmap !== emptyBitmap && retiredBitmap?.isRecycled == false) {
            retiredBitmap?.recycle()
        }
        retiredBitmap = null
        if (currentBitmap !== emptyBitmap && !currentBitmap.isRecycled) {
            currentBitmap.recycle()
        }
        if (!emptyBitmap.isRecycled) {
            emptyBitmap.recycle()
        }
    }
}
