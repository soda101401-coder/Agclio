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
 * Single-pass GPU timed text/card overlay (titles, callouts, lower thirds, watermarks)
 * rendered inside Media3 `OverlayEffect`.
 *
 * Uses tight-cropped bitmaps and deferred bitmap recycling identical to [CaptionBitmapOverlay]
 * so GL texture uploads never hit a use-after-recycle error.
 */
@OptIn(UnstableApi::class)
class TitleOverlay(
    private val frameWidth: Int,
    private val frameHeight: Int,
    private val safeZone: SafeZone,
    private val items: List<OverlayItem>,
    private val customTypeface: Typeface? = null,
    private val placement: TextPlacement? = null,
) : BitmapOverlay() {

    private val emptyBitmap: Bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
    private var activeId: String? = null
    private var currentBitmap: Bitmap = emptyBitmap
    private var currentSettings: OverlaySettings = defaultSettings(OverlayPosition.TOP)
    private var retiredBitmap: Bitmap? = null

    private val baseSizePx: Float = (minOf(frameWidth, frameHeight) * 0.056f).coerceIn(28f, 92f)

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
        val active = findActiveItem(presentationTimeUs / 1000L)
        return active?.let { settingsFor(it.position) } ?: currentSettings
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        if (items.isEmpty()) return emptyBitmap
        val timeMs = presentationTimeUs / 1000L
        val active = findActiveItem(timeMs)
        val nextId = active?.overlayId
        if (nextId == activeId) return currentBitmap

        val previous = currentBitmap
        activeId = nextId
        if (active == null) {
            currentBitmap = emptyBitmap
        } else {
            currentSettings = settingsFor(active.position)
            currentBitmap = renderOverlayBitmap(active)
        }

        val toRecycle = retiredBitmap
        retiredBitmap = if (previous !== emptyBitmap && previous !== currentBitmap) previous else null
        if (toRecycle != null && toRecycle !== emptyBitmap && !toRecycle.isRecycled) {
            toRecycle.recycle()
        }
        return currentBitmap
    }

    private fun findActiveItem(timeMs: Long): OverlayItem? {
        for (item in items) {
            if (timeMs in item.outStartMs until item.outEndMs) return item
        }
        return null
    }

    private fun defaultSettings(position: OverlayPosition): OverlaySettings = settingsFor(position)

    private fun settingsFor(position: OverlayPosition): OverlaySettings {
        placement?.let {
            return StaticOverlaySettings.Builder()
                .setOverlayFrameAnchor(0f, 0f)
                .setBackgroundFrameAnchor(2f * it.x - 1f, 1f - 2f * it.y)
                .build()
        }
        val leftX = (-1f + 2f * safeZone.left.coerceIn(0.04f, 0.35f)).coerceIn(-0.92f, 0f)
        val rightX = (1f - 2f * safeZone.right.coerceIn(0.04f, 0.35f)).coerceIn(0f, 0.92f)
        val topY = (1f - 2f * safeZone.top.coerceIn(0.05f, 0.35f)).coerceIn(0.10f, 0.92f)
        val bottomY = (-1f + 2f * (safeZone.bottom + 0.08f).coerceIn(0.10f, 0.60f)).coerceIn(-0.85f, 0.40f)

        val (overlayAnchorX, overlayAnchorY, bgAnchorX, bgAnchorY) = when (position) {
            OverlayPosition.TOP -> Quad(0f, 1f, 0f, topY)
            OverlayPosition.CENTER -> Quad(0f, 0f, 0f, 0f)
            OverlayPosition.BOTTOM -> Quad(0f, -1f, 0f, bottomY)
            OverlayPosition.TOP_LEFT -> Quad(-1f, 1f, leftX, topY)
            OverlayPosition.TOP_RIGHT -> Quad(1f, 1f, rightX, topY)
            OverlayPosition.BOTTOM_LEFT -> Quad(-1f, -1f, leftX, bottomY)
            OverlayPosition.BOTTOM_RIGHT -> Quad(1f, -1f, rightX, bottomY)
        }
        return StaticOverlaySettings.Builder()
            .setOverlayFrameAnchor(overlayAnchorX, overlayAnchorY)
            .setBackgroundFrameAnchor(bgAnchorX, bgAnchorY)
            .build()
    }

    private fun renderOverlayBitmap(item: OverlayItem): Bitmap {
        val titleText = item.text.trim()
        if (titleText.isEmpty()) return emptyBitmap
        val subtitleText = item.subtitle?.trim()?.takeIf { it.isNotEmpty() }

        val titleSize = placement?.pixels(frameWidth, frameHeight) ?: when (item.kind) {
            OverlayKind.TITLE -> baseSizePx * 1.12f
            OverlayKind.CALLOUT -> baseSizePx * 0.92f
            OverlayKind.LOWER_THIRD -> baseSizePx * 0.86f
            OverlayKind.WATERMARK -> baseSizePx * 0.54f
            OverlayKind.STICKER, OverlayKind.IMAGE -> return emptyBitmap
        }
        val subtitleSize = titleSize * 0.66f

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = when {
                placement != null -> Color.WHITE
                item.kind == OverlayKind.WATERMARK -> Color.argb(175, 255, 255, 255)
                item.stylePreset == "bold_card" -> Color.rgb(0xFF, 0xD1, 0x66)
                else -> Color.WHITE
            }
            textSize = titleSize
            typeface = Typeface.create(customTypeface ?: Typeface.DEFAULT, placement?.style?.nativeStyle ?: Typeface.BOLD)
            setShadowLayer(titleSize * 0.10f, 0f, titleSize * 0.04f, Color.argb(160, 0, 0, 0))
        }
        val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(230, 232, 236, 244)
            textSize = subtitleSize
            typeface = Typeface.create(customTypeface ?: Typeface.DEFAULT, Typeface.NORMAL)
        }

        val sideFrac = maxOf(safeZone.left, safeZone.right).coerceIn(0.05f, 0.25f)
        val availWidth = placement?.let { (frameWidth * it.widthFraction(frameWidth > frameHeight) - titleSize * 0.5f).roundToInt().coerceAtLeast(1) }
            ?: (frameWidth * (1f - 2f * sideFrac)).roundToInt().coerceAtLeast(180)
        val alignment = if (placement != null) Layout.Alignment.ALIGN_CENTER else when (item.position) {
            OverlayPosition.TOP_LEFT, OverlayPosition.BOTTOM_LEFT -> Layout.Alignment.ALIGN_NORMAL
            OverlayPosition.TOP_RIGHT, OverlayPosition.BOTTOM_RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_CENTER
        }

        val titleLayout = StaticLayout.Builder.obtain(titleText, 0, titleText.length, titlePaint, availWidth)
            .setAlignment(alignment)
            .setLineSpacing(0f, 1.18f)
            .setIncludePad(false)
            .build()
        val subtitleLayout = subtitleText?.let { sub ->
            StaticLayout.Builder.obtain(sub, 0, sub.length, subtitlePaint, availWidth)
                .setAlignment(alignment)
                .setLineSpacing(0f, 1.18f)
                .setIncludePad(false)
                .build()
        }

        var contentW = 0f
        for (i in 0 until titleLayout.lineCount) contentW = maxOf(contentW, titleLayout.getLineWidth(i))
        if (subtitleLayout != null) {
            for (i in 0 until subtitleLayout.lineCount) contentW = maxOf(contentW, subtitleLayout.getLineWidth(i))
        }

        val hasCard = placement == null && item.kind != OverlayKind.WATERMARK && item.stylePreset != "minimal"
        val padX = if (hasCard) titleSize * 0.56f else titleSize * 0.24f
        val padY = if (hasCard) titleSize * 0.34f else titleSize * 0.18f
        val accentW = if (item.kind == OverlayKind.LOWER_THIRD) (titleSize * 0.14f).coerceAtLeast(5f) else 0f
        val gapY = if (subtitleLayout != null) titleSize * 0.20f else 0f

        val contentH = titleLayout.height + (subtitleLayout?.height ?: 0) + gapY
        val bmpW = ceil(contentW + padX * 2f + accentW).toInt().coerceIn(4, frameWidth.coerceAtLeast(4))
        val bmpH = ceil(contentH + padY * 2f).toInt().coerceIn(4, frameHeight.coerceAtLeast(4))
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        if (hasCard) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = when (item.kind) {
                    OverlayKind.LOWER_THIRD -> Color.argb(215, 18, 22, 32)
                    OverlayKind.CALLOUT -> Color.argb(220, 26, 30, 44)
                    else -> Color.argb(196, 16, 18, 26)
                }
                style = Paint.Style.FILL
            }
            val radius = titleSize * 0.30f
            canvas.drawRoundRect(RectF(0f, 0f, bmpW.toFloat(), bmpH.toFloat()), radius, radius, bgPaint)
            if (accentW > 0f) {
                val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(0xFF, 0xD1, 0x66)
                    style = Paint.Style.FILL
                }
                canvas.drawRoundRect(RectF(0f, 0f, accentW, bmpH.toFloat()), accentW / 2f, accentW / 2f, barPaint)
            }
        }

        val textTranslateX = when (alignment) {
            Layout.Alignment.ALIGN_NORMAL -> padX + accentW
            Layout.Alignment.ALIGN_OPPOSITE -> bmpW - padX - availWidth
            else -> (bmpW - availWidth) / 2f + accentW * 0.5f
        }
        canvas.save()
        canvas.translate(textTranslateX, padY)
        titleLayout.draw(canvas)
        if (subtitleLayout != null) {
            canvas.translate(0f, titleLayout.height + gapY)
            subtitleLayout.draw(canvas)
        }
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

    private data class Quad(val a: Float, val b: Float, val c: Float, val d: Float)
}
