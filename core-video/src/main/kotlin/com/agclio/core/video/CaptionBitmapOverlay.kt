package com.agclio.core.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.StaticOverlaySettings
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Single-pass GPU subtitle overlay for Media3 `OverlayEffect`.
 *
 * Draws tightly-cropped CJK/Latin caption bitmaps anchored into [EditPlan.safeZone] via
 * Media3 NDC [StaticOverlaySettings] (avoiding ~8.3 MB full-frame bitmaps per cue), supports
 * user-imported [Typeface], crisp outline + feathered gradient-fade / per-line / block backdrops,
 * optional soft fade-in/out alpha ramps, deferred bitmap retention so a bitmap is never
 * recycled while GL is still uploading, and lock-free [update] swaps so preview caption edits
 * re-render only the local cue bitmap without rebuilding the Media3 `Composition`.
 */
@OptIn(UnstableApi::class)
class CaptionBitmapOverlay(
    private val frameWidth: Int,
    private val frameHeight: Int,
    preset: CaptionPreset,
    safeZone: SafeZone,
    captions: List<CaptionEvent>,
    customTypeface: Typeface? = null,
    captionStyle: CaptionStyleConfig? = null,
) : BitmapOverlay() {

    private class RenderState(
        val generation: Long,
        val preset: CaptionPreset,
        val safeZone: SafeZone,
        val textSizePx: Float,
        val anchorX: Float,
        val edgeY: Float,
        val anchorY: Float,
        val baseOverlaySettings: OverlaySettings,
        val effectiveBg: CaptionBackground?,
        val useOutline: Boolean,
        val softFadeMs: Int,
        val useWordHighlight: Boolean,
        val useWordPop: Boolean,
        val highlightColorInt: Int,
        val fillPaint: TextPaint,
        val strokePaint: TextPaint,
        val secondaryFillPaint: TextPaint,
        val secondaryStrokePaint: TextPaint,
        val singleWidth: Int?,
        val captions: List<CaptionEvent>,
    )

    private val emptyBitmap: Bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
    private var currentGeneration: Long = -1L
    private var currentCueIndex: Int = -1
    private var currentWordIndex: Int = -1
    private var currentBitmap: Bitmap = emptyBitmap
    private var retiredBitmap: Bitmap? = null

    private val generationCounter = AtomicLong(0L)
    private val stateRef = AtomicReference(
        buildRenderState(0L, preset, safeZone, captions, customTypeface, captionStyle),
    )

    /**
     * Atomically swaps captions, preset, safe zone, font, and style for live preview hot-updates.
     * The next GL [getBitmap] call detects the incremented generation and re-renders only the
     * active cue bitmap without tearing down `CompositionPlayer`.
     */
    fun update(
        preset: CaptionPreset,
        safeZone: SafeZone,
        captions: List<CaptionEvent>,
        customTypeface: Typeface? = null,
        captionStyle: CaptionStyleConfig? = null,
    ) {
        val nextGen = generationCounter.incrementAndGet()
        stateRef.set(buildRenderState(nextGen, preset, safeZone, captions, customTypeface, captionStyle))
    }

    private fun buildRenderState(
        generation: Long,
        preset: CaptionPreset,
        safeZone: SafeZone,
        captions: List<CaptionEvent>,
        customTypeface: Typeface?,
        captionStyle: CaptionStyleConfig?,
    ): RenderState {
        val layout = captionStyle?.layout
        val placement = layout?.caption
        val textSizePx = placement?.pixels(frameWidth, frameHeight)
            ?: (minOf(frameWidth, frameHeight) * 0.052f).coerceIn(28f, 84f)
        val anchorX = placement?.let { 2f * it.x - 1f } ?: 0f
        val edgeY = if (layout != null && !layout.wide) 0f else -1f
        val anchorY = placement?.let { 1f - 2f * it.y }
            ?: (-1f + 2f * safeZone.bottom.coerceIn(0.02f, 0.85f)).coerceIn(-0.96f, 0.70f)

        val baseOverlaySettings = StaticOverlaySettings.Builder()
            .setOverlayFrameAnchor(0f, edgeY)
            .setBackgroundFrameAnchor(anchorX, anchorY)
            .build()

        val resolvedTypeface = Typeface.create(
            customTypeface ?: Typeface.DEFAULT,
            placement?.style?.nativeStyle ?: Typeface.BOLD,
        )

        val effectiveBg = when {
            captionStyle != null -> captionStyle.background?.takeIf { it.style != CaptionBackgroundStyle.NONE }
            preset == CaptionPreset.BOLD_CARD -> CaptionBackground(
                style = CaptionBackgroundStyle.BLOCK,
                color = "#14171F",
                alpha = 0.88f,
                roundRadius = 0.32f,
                padding = 0.40f,
            )
            preset == CaptionPreset.MINIMAL -> CaptionBackground(
                style = CaptionBackgroundStyle.PER_LINE,
                color = "#14171F",
                alpha = 0.54f,
                roundRadius = 0.25f,
                padding = 0.35f,
            )
            else -> null
        }

        val useOutline = captionStyle?.outline ?: (preset == CaptionPreset.CLEAN)
        val softFadeMs = (captionStyle?.softFadeMs ?: 0).coerceIn(0, 600)
        val useWordHighlight = captionStyle?.wordHighlight ?: (preset == CaptionPreset.BOLD_CARD)
        val useWordPop = useWordHighlight && (captionStyle?.wordPop == true)
        val highlightColorInt =
            parseHexColor(captionStyle?.highlightColor ?: "#FFD166", Color.rgb(0xFF, 0xD1, 0x66))

        val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = captionStyle?.let { parseHexColor(it.textColor, Color.WHITE) } ?: when (preset) {
                CaptionPreset.BOLD_CARD -> Color.rgb(0xFF, 0xD1, 0x66)
                else -> Color.WHITE
            }
            textSize = textSizePx
            typeface = resolvedTypeface
            if (effectiveBg == null) {
                setShadowLayer(textSizePx * 0.14f, 0f, textSizePx * 0.05f, Color.argb(190, 0, 0, 0))
            }
        }

        val strokePaint = TextPaint(fillPaint).apply {
            val widthNorm = (captionStyle?.outlineWidth ?: 0.35f).coerceIn(0f, 1f)
            val strokeRgb = parseHexColor(captionStyle?.outlineColor ?: "#0C0C0E", Color.rgb(12, 12, 14))
            style = Paint.Style.STROKE
            strokeWidth = (textSizePx * (0.06f + 0.16f * widthNorm)).coerceAtLeast(2.5f)
            strokeJoin = Paint.Join.ROUND
            color = Color.argb(242, Color.red(strokeRgb), Color.green(strokeRgb), Color.blue(strokeRgb))
            clearShadowLayer()
        }

        val secondaryTextSizePx = (textSizePx * 0.72f).coerceAtLeast(20f)
        val secondaryFillPaint = TextPaint(fillPaint).apply {
            textSize = secondaryTextSizePx
            alpha = 235
            if (effectiveBg == null) {
                setShadowLayer(secondaryTextSizePx * 0.14f, 0f, secondaryTextSizePx * 0.05f, Color.argb(180, 0, 0, 0))
            }
        }
        val secondaryStrokePaint = TextPaint(strokePaint).apply {
            textSize = secondaryTextSizePx
            strokeWidth = (strokePaint.strokeWidth * 0.72f).coerceAtLeast(2f)
        }

        val singleWidth = placement?.let {
            (frameWidth * it.widthFraction(frameWidth > frameHeight) - textSizePx * 0.45f).toInt().coerceAtLeast(1)
        }
        val resolvedCaptions = singleWidth?.let { singleLineCues(captions, fillPaint, it.toFloat()) } ?: captions

        return RenderState(
            generation = generation,
            preset = preset,
            safeZone = safeZone,
            textSizePx = textSizePx,
            anchorX = anchorX,
            edgeY = edgeY,
            anchorY = anchorY,
            baseOverlaySettings = baseOverlaySettings,
            effectiveBg = effectiveBg,
            useOutline = useOutline,
            softFadeMs = softFadeMs,
            useWordHighlight = useWordHighlight,
            useWordPop = useWordPop,
            highlightColorInt = highlightColorInt,
            fillPaint = fillPaint,
            strokePaint = strokePaint,
            secondaryFillPaint = secondaryFillPaint,
            secondaryStrokePaint = secondaryStrokePaint,
            singleWidth = singleWidth,
            captions = resolvedCaptions,
        )
    }

    /** Tight visible bounds of the caption bitmap (trimming transparent alpha padding). */
    internal fun boundsAt(timeMs: Long): CropRect? {
        val st = stateRef.get()
        val bitmap = getBitmap(timeMs * 1000L)
        if (bitmap === emptyBitmap || getOverlaySettings(timeMs * 1000L).alphaScale <= 0f) return null
        val bw = bitmap.width
        val bh = bitmap.height
        val w = bw.toFloat() / frameWidth
        val h = bh.toFloat() / frameHeight
        val texLeft = (1f + st.anchorX - w) / 2f
        val texTop = (1f - st.anchorY - (1f - st.edgeY) * h) / 2f
        val pixels = IntArray(bw * bh)
        bitmap.getPixels(pixels, 0, bw, 0, 0, bw, bh)
        var minX = bw
        var minY = bh
        var maxX = -1
        var maxY = -1
        val step = if (bw * bh > 120_000) 2 else 1
        var y = 0
        while (y < bh) {
            val row = y * bw
            var x = 0
            while (x < bw) {
                if (Color.alpha(pixels[row + x]) > 16) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
                x += step
            }
            y += step
        }
        if (maxX < minX || maxY < minY) {
            return CropRect(texLeft, texTop, texLeft + w, texTop + h)
        }
        val left = (texLeft + minX.toFloat() / frameWidth).coerceIn(0f, 1f)
        val top = (texTop + minY.toFloat() / frameHeight).coerceIn(0f, 1f)
        val right = (texLeft + (maxX + step).coerceAtMost(bw).toFloat() / frameWidth).coerceIn(left, 1f)
        val bottom = (texTop + (maxY + step).coerceAtMost(bh).toFloat() / frameHeight).coerceIn(top, 1f)
        return CropRect(left, top, right, bottom)
    }

    internal fun previewFrames(): List<Pair<CaptionEvent, Bitmap>> {
        val st = stateRef.get()
        return st.captions.map { it to renderCueBitmap(st, it) }
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
        val st = stateRef.get()
        if (st.softFadeMs <= 0 || st.preset == CaptionPreset.OFF || st.captions.isEmpty()) {
            return st.baseOverlaySettings
        }
        val timeMs = presentationTimeUs / 1000L
        val cue = findActiveCue(st.captions, timeMs) ?: return st.baseOverlaySettings
        val alpha = computeSoftFadeAlpha(timeMs, cue.outStartMs, cue.outEndMs, st.softFadeMs)
        if (alpha >= 0.995f) return st.baseOverlaySettings
        return StaticOverlaySettings.Builder()
            .setOverlayFrameAnchor(0f, st.edgeY)
            .setBackgroundFrameAnchor(st.anchorX, st.anchorY)
            .setAlphaScale(alpha)
            .build()
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val st = stateRef.get()
        if (st.preset == CaptionPreset.OFF || st.captions.isEmpty()) {
            if (currentGeneration != st.generation || currentBitmap !== emptyBitmap) {
                val previous = currentBitmap
                currentGeneration = st.generation
                currentCueIndex = -1
                currentWordIndex = -1
                currentBitmap = emptyBitmap
                retirePrevious(previous)
            }
            return emptyBitmap
        }

        val timeMs = presentationTimeUs / 1000L
        val cue = findActiveCue(st.captions, timeMs)
        val activeIdx = cue?.index ?: -1
        val activeWordIdx = if (cue != null && st.useWordHighlight && cue.words.isNotEmpty()) {
            findActiveWordIndex(cue.words, timeMs)
        } else {
            -1
        }
        if (st.generation == currentGeneration && activeIdx == currentCueIndex && activeWordIdx == currentWordIndex) {
            return currentBitmap
        }

        val previous = currentBitmap
        currentGeneration = st.generation
        currentCueIndex = activeIdx
        currentWordIndex = activeWordIdx
        currentBitmap = if (cue == null) {
            emptyBitmap
        } else {
            renderCueBitmap(st, cue, activeWordIdx)
        }
        retirePrevious(previous)
        return currentBitmap
    }

    private fun retirePrevious(previous: Bitmap) {
        val toRecycle = retiredBitmap
        retiredBitmap = if (previous !== emptyBitmap && previous !== currentBitmap) previous else null
        if (toRecycle != null && toRecycle !== emptyBitmap && !toRecycle.isRecycled) {
            toRecycle.recycle()
        }
    }

    private fun findActiveCue(captions: List<CaptionEvent>, timeMs: Long): CaptionEvent? {
        var lo = 0
        var hi = captions.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = captions[mid]
            when {
                timeMs < c.outStartMs -> hi = mid - 1
                timeMs >= c.outEndMs -> lo = mid + 1
                else -> return c
            }
        }
        return null
    }

    private fun renderCueBitmap(st: RenderState, cue: CaptionEvent, activeWordIdx: Int = -1): Bitmap {
        val text = if (cue.lines.isNotEmpty()) cue.lines.joinToString("\n") else cue.text
        if (text.isBlank()) return emptyBitmap

        val wordRange = if (st.useWordHighlight && activeWordIdx >= 0 && cue.words.isNotEmpty()) {
            findActiveWordRange(text, cue.words, activeWordIdx)
        } else {
            null
        }
        val fillSequence: CharSequence = if (wordRange != null) {
            SpannableStringBuilder(text).apply {
                setSpan(
                    ForegroundColorSpan(st.highlightColorInt),
                    wordRange.first,
                    wordRange.last + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                if (st.useWordPop) {
                    setSpan(
                        RelativeSizeSpan(WORD_POP_SCALE),
                        wordRange.first,
                        wordRange.last + 1,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
        } else {
            text
        }
        val strokeSequence: CharSequence = if (wordRange != null && st.useWordPop) {
            SpannableStringBuilder(text).apply {
                setSpan(
                    RelativeSizeSpan(WORD_POP_SCALE),
                    wordRange.first,
                    wordRange.last + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        } else {
            text
        }

        val sideMarginFrac = maxOf(st.safeZone.left, st.safeZone.right)
        val availWidth = st.singleWidth ?: (frameWidth * (1f - 2f * sideMarginFrac)).roundToInt().coerceAtLeast(160)
        val fillLayout = StaticLayout.Builder.obtain(fillSequence, 0, fillSequence.length, st.fillPaint, availWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(if (st.singleWidth == null) Int.MAX_VALUE else 1)
            .setLineSpacing(0f, 1.24f)
            .setIncludePad(false)
            .build()

        val secondaryText = cue.secondaryText?.trim()?.takeIf { it.isNotEmpty() }
        val secondaryFillLayout = secondaryText?.let { sec ->
            StaticLayout.Builder.obtain(sec, 0, sec.length, st.secondaryFillPaint, availWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(2)
                .setLineSpacing(0f, 1.18f)
                .setIncludePad(false)
                .build()
        }
        val secondaryGap = if (secondaryFillLayout != null) st.textSizePx * 0.16f else 0f

        var maxLineW = 0f
        for (i in 0 until fillLayout.lineCount) {
            maxLineW = maxOf(maxLineW, fillLayout.getLineWidth(i))
        }
        if (secondaryFillLayout != null) {
            for (i in 0 until secondaryFillLayout.lineCount) {
                maxLineW = maxOf(maxLineW, secondaryFillLayout.getLineWidth(i))
            }
        }

        val bg = st.effectiveBg
        val padFactor = bg?.padding?.coerceIn(0f, 1f) ?: 0.35f
        val extraFadeEdge = if (bg?.style == CaptionBackgroundStyle.GRADIENT_FADE) st.textSizePx * 0.65f else 0f
        val padX = if (bg != null) st.textSizePx * (0.28f + 0.44f * padFactor) + extraFadeEdge else st.textSizePx * 0.28f
        val popExtraY = if (st.useWordPop) st.textSizePx * 0.12f else 0f
        val padY = (if (bg != null) st.textSizePx * (0.14f + 0.28f * padFactor) else st.textSizePx * 0.22f) + popExtraY
        val strokePad = if (st.useOutline) st.strokePaint.strokeWidth else 0f
        val totalTextH = fillLayout.height + secondaryGap + (secondaryFillLayout?.height ?: 0)

        val bmpW = ceil(maxLineW + (padX + strokePad) * 2f).toInt().coerceIn(4, frameWidth.coerceAtLeast(4))
        val bmpH = ceil(totalTextH + (padY + strokePad) * 2f).toInt().coerceIn(4, frameHeight.coerceAtLeast(4))
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val translateX = (bmpW - availWidth) / 2f
        val translateY = padY + strokePad

        if (bg != null) {
            val baseRgb = parseHexColor(bg.color, Color.BLACK)
            val alphaInt = (bg.alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            val solidColor = Color.argb(alphaInt, Color.red(baseRgb), Color.green(baseRgb), Color.blue(baseRgb))
            val transparentColor = Color.argb(0, Color.red(baseRgb), Color.green(baseRgb), Color.blue(baseRgb))
            val radius = st.textSizePx * 0.50f * bg.roundRadius.coerceIn(0f, 1f)

            when (bg.style) {
                CaptionBackgroundStyle.BLOCK -> {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = solidColor
                        style = Paint.Style.FILL
                    }
                    canvas.drawRoundRect(RectF(0f, 0f, bmpW.toFloat(), bmpH.toFloat()), radius, radius, paint)
                }
                CaptionBackgroundStyle.PER_LINE -> {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = solidColor
                        style = Paint.Style.FILL
                    }
                    val linePadX = st.textSizePx * (0.24f + 0.36f * padFactor)
                    val linePadY = st.textSizePx * (0.08f + 0.16f * padFactor)
                    for (i in 0 until fillLayout.lineCount) {
                        val l = (translateX + fillLayout.getLineLeft(i) - linePadX).coerceAtLeast(0f)
                        val r = (translateX + fillLayout.getLineRight(i) + linePadX).coerceAtMost(bmpW.toFloat())
                        val t = (translateY + fillLayout.getLineTop(i) - linePadY).coerceAtLeast(0f)
                        val b = (translateY + fillLayout.getLineBottom(i) + linePadY).coerceAtMost(bmpH.toFloat())
                        if (r > l && b > t) {
                            canvas.drawRoundRect(RectF(l, t, r, b), radius, radius, paint)
                        }
                    }
                    if (secondaryFillLayout != null) {
                        val secTopY = translateY + fillLayout.height + secondaryGap
                        val secPadX = linePadX * 0.78f
                        val secPadY = linePadY * 0.72f
                        for (i in 0 until secondaryFillLayout.lineCount) {
                            val l = (translateX + secondaryFillLayout.getLineLeft(i) - secPadX).coerceAtLeast(0f)
                            val r = (translateX + secondaryFillLayout.getLineRight(i) + secPadX).coerceAtMost(bmpW.toFloat())
                            val t = (secTopY + secondaryFillLayout.getLineTop(i) - secPadY).coerceAtLeast(0f)
                            val b = (secTopY + secondaryFillLayout.getLineBottom(i) + secPadY).coerceAtMost(bmpH.toFloat())
                            if (r > l && b > t) {
                                canvas.drawRoundRect(RectF(l, t, r, b), radius * 0.85f, radius * 0.85f, paint)
                            }
                        }
                    }
                }
                CaptionBackgroundStyle.GRADIENT_FADE -> {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL
                        shader = LinearGradient(
                            0f,
                            0f,
                            bmpW.toFloat(),
                            0f,
                            intArrayOf(transparentColor, solidColor, solidColor, transparentColor),
                            floatArrayOf(0f, 0.18f, 0.82f, 1f),
                            Shader.TileMode.CLAMP,
                        )
                    }
                    canvas.drawRoundRect(RectF(0f, 0f, bmpW.toFloat(), bmpH.toFloat()), radius, radius, paint)
                }
                CaptionBackgroundStyle.NONE -> Unit
            }
        }

        canvas.save()
        canvas.translate(translateX, translateY)
        if (st.useOutline) {
            val strokeLayout = StaticLayout.Builder.obtain(strokeSequence, 0, strokeSequence.length, st.strokePaint, availWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(if (st.singleWidth == null) Int.MAX_VALUE else 1)
                .setLineSpacing(0f, 1.24f)
                .setIncludePad(false)
                .build()
            strokeLayout.draw(canvas)
        }
        fillLayout.draw(canvas)
        if (secondaryFillLayout != null && secondaryText != null) {
            canvas.translate(0f, fillLayout.height + secondaryGap)
            if (st.useOutline) {
                val secStrokeLayout = StaticLayout.Builder.obtain(secondaryText, 0, secondaryText.length, st.secondaryStrokePaint, availWidth)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setMaxLines(2)
                    .setLineSpacing(0f, 1.18f)
                    .setIncludePad(false)
                    .build()
                secStrokeLayout.draw(canvas)
            }
            secondaryFillLayout.draw(canvas)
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

    companion object {
        const val WORD_POP_SCALE: Float = 1.16f

        fun findActiveWordIndex(words: List<CaptionWordTiming>, timeMs: Long): Int {
            if (words.isEmpty()) return -1
            var lastStarted = -1
            for (i in words.indices) {
                val w = words[i]
                if (timeMs in w.outStartMs until w.outEndMs) return i
                if (w.outStartMs <= timeMs) lastStarted = i
            }
            return lastStarted
        }

        fun findActiveWordRange(text: String, words: List<CaptionWordTiming>, activeWordIdx: Int): IntRange? {
            if (activeWordIdx !in words.indices || text.isEmpty()) return null
            var cursor = 0
            for (i in 0..activeWordIdx) {
                val needle = words[i].text.trim()
                if (needle.isEmpty()) continue
                val found = text.indexOf(needle, startIndex = cursor)
                if (found < 0) return null
                val endExclusive = found + needle.length
                if (i == activeWordIdx) {
                    return found until endExclusive
                }
                cursor = endExclusive
            }
            return null
        }

        internal fun parseHexColor(hex: String, fallback: Int): Int =
            runCatching { Color.parseColor(hex.trim()) }.getOrDefault(fallback)

        fun computeSoftFadeAlpha(timeMs: Long, startMs: Long, endMs: Long, fadeMs: Int): Float {
            if (fadeMs <= 0 || endMs <= startMs) return 1f
            val duration = endMs - startMs
            val effectiveFade = minOf(fadeMs.toLong(), duration / 2L).coerceAtLeast(1L)
            val fromStart = (timeMs - startMs).coerceAtLeast(0L)
            val toEnd = (endMs - timeMs).coerceAtLeast(0L)
            val fadeIn = (fromStart.toFloat() / effectiveFade.toFloat()).coerceIn(0f, 1f)
            val fadeOut = (toEnd.toFloat() / effectiveFade.toFloat()).coerceIn(0f, 1f)
            return minOf(fadeIn, fadeOut)
        }
    }
}
