package com.agclio.core.video

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Target aspect ratios for short-form and long-form video covers.
 */
enum class CoverAspect(
    val label: String,
    val width: Int,
    val height: Int,
) {
    PORTRAIT_9X16("9:16 竖屏", 1080, 1920),
    VERTICAL_3X4("3:4 封面", 1080, 1440),
    LANDSCAPE_16X9("16:9 横屏", 1920, 1080),
    SQUARE_1X1("1:1 方形", 1080, 1080),
    ;

    val ratio: Float get() = width.toFloat() / height.toFloat()

    companion object {
        fun fromVideoAspect(aspectRatio: AspectRatio, videoWidth: Int = 0, videoHeight: Int = 0): CoverAspect {
            return when (aspectRatio) {
                AspectRatio.PORTRAIT_9X16 -> PORTRAIT_9X16
                AspectRatio.LANDSCAPE_16X9 -> LANDSCAPE_16X9
                AspectRatio.SQUARE_1X1 -> SQUARE_1X1
                AspectRatio.ORIGINAL -> when {
                    videoWidth > 0 && videoHeight > 0 && videoWidth > videoHeight * 1.15f -> LANDSCAPE_16X9
                    videoWidth > 0 && videoHeight > 0 && abs(videoWidth - videoHeight) <= videoWidth * 0.1f -> SQUARE_1X1
                    else -> PORTRAIT_9X16
                }
            }
        }
    }
}

/**
 * Built-in short-form cover typography & framing templates.
 */
enum class CoverTemplate(val label: String) {
    CLEAN_BOLD("爆款大字"),
    EDITORIAL_CARD("杂志卡片"),
    IMPACT_CENTER("居中冲击"),
    MINIMAL_FRAME("极简留白"),
    RAW_FRAME("无字纯图"),
}

/**
 * Accent color palette for cover badges, highlight strokes, and accent bars.
 */
enum class CoverAccent(
    val label: String,
    val argb: Int,
    val textOnAccent: Int,
) {
    AMBER("醒目黄", 0xFFFFD43B.toInt(), 0xFF121212.toInt()),
    CRIMSON("爆款红", 0xFFFF3B30.toInt(), 0xFFFFFFFF.toInt()),
    SNOW("纯净白", 0xFFFFFFFF.toInt(), 0xFF121212.toInt()),
    CYAN("科技青", 0xFF22D3EE.toInt(), 0xFF0A1216.toInt()),
}

/**
 * Declarative specification for compositing a video cover image.
 */
data class CoverSpec(
    val aspect: CoverAspect = CoverAspect.PORTRAIT_9X16,
    val template: CoverTemplate = CoverTemplate.CLEAN_BOLD,
    val accent: CoverAccent = CoverAccent.AMBER,
    val title: String = "",
    val subtitle: String = "",
    val badge: String = "",
    val verticalBias: Float = 0f,
    val scrimStrength: Float = 0.65f,
    val fontScale: Float = 1f,
    val customFontPath: String? = null,
)

/**
 * Candidate frame extracted from the source video and scored for cover suitability.
 */
data class CoverFrameCandidate(
    val timeMs: Long,
    val score: Float,
    val preview: Bitmap,
)

/**
 * Native Android cover-frame extractor, sharpness/exposure scorer, Canvas compositor,
 * and MediaStore gallery / app-private file exporter. Zero external dependencies.
 */
object VideoCoverRenderer {

    const val INTRO_COVER_ASSET_LABEL: String = "封面首帧"

    /**
     * Extracts a single frame at [timeMs] from [sourceUri], scaled so neither dimension
     * exceeds [maxDimensionPx].
     */
    suspend fun extractFrameAt(
        context: Context,
        sourceUri: Uri,
        timeMs: Long,
        maxDimensionPx: Int = 1920,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            setDataSourceCompat(context, retriever, sourceUri)
            val timeUs = timeMs.coerceAtLeast(0L) * 1000L
            extractFrameInternal(retriever, timeUs, maxDimensionPx)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Samples up to 12 frames across the middle 5%–90% of [sourceUri], scores each frame
     * for exposure balance, edge sharpness, and color richness, and returns the top [count]
     * candidates sorted chronologically.
     */
    suspend fun extractBestCandidates(
        context: Context,
        sourceUri: Uri,
        durationMs: Long,
        count: Int = 6,
    ): List<CoverFrameCandidate> = withContext(Dispatchers.IO) {
        val safeDuration = durationMs.coerceAtLeast(1000L)
        val sampleCount = 12.coerceAtLeast(count)
        val startMs = (safeDuration * 0.05).toLong()
        val endMs = (safeDuration * 0.90).toLong().coerceAtLeast(startMs + 200L)
        val span = (endMs - startMs).coerceAtLeast(1L)

        val retriever = MediaMetadataRetriever()
        val scored = mutableListOf<CoverFrameCandidate>()
        try {
            setDataSourceCompat(context, retriever, sourceUri)
            for (i in 0 until sampleCount) {
                coroutineContext.ensureActive()
                val frac = if (sampleCount == 1) 0.5f else i.toFloat() / (sampleCount - 1)
                val tsMs = startMs + (span * frac).toLong()
                val frame = extractFrameInternal(retriever, tsMs * 1000L, maxDimensionPx = 360) ?: continue
                val score = scoreCoverFrame(frame)
                scored += CoverFrameCandidate(timeMs = tsMs, score = score, preview = frame)
            }
        } catch (_: Exception) {
            // Return whatever candidates were extracted before failure.
        } finally {
            runCatching { retriever.release() }
        }

        val kept = scored
            .sortedByDescending { it.score }
            .take(count)
            .sortedBy { it.timeMs }
        val keptSet = kept.toSet()
        scored.forEach { candidate ->
            if (candidate !in keptSet && !candidate.preview.isRecycled) {
                candidate.preview.recycle()
            }
        }
        kept
    }

    /**
     * Decodes a user-selected image URI with EXIF orientation respected and bounded size.
     */
    suspend fun decodeImageUri(
        context: Context,
        uri: Uri,
        maxDimensionPx: Int = 1920,
    ): Bitmap? = withContext(Dispatchers.IO) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val source = ImageDecoder.createSource(context.contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val srcW = info.size.width
                    val srcH = info.size.height
                    val longest = max(srcW, srcH)
                    if (longest > maxDimensionPx && longest > 0) {
                        val scale = maxDimensionPx.toFloat() / longest.toFloat()
                        decoder.setTargetSize(
                            (srcW * scale).roundToInt().coerceAtLeast(1),
                            (srcH * scale).roundToInt().coerceAtLeast(1),
                        )
                    }
                }
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
                var sample = 1
                val longest = max(bounds.outWidth, bounds.outHeight)
                while (longest / (sample * 2) >= maxDimensionPx) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Composites a cover bitmap matching [spec]. Pass [previewScale] < 1f (e.g. 0.4f) for
     * responsive live UI preview and 1f for full-resolution gallery/intro-frame output.
     */
    fun renderCoverBitmap(
        source: Bitmap,
        spec: CoverSpec,
        previewScale: Float = 1f,
    ): Bitmap {
        val scale = previewScale.coerceIn(0.2f, 1f)
        val outW = (spec.aspect.width * scale).roundToInt().coerceAtLeast(160)
        val outH = (spec.aspect.height * scale).roundToInt().coerceAtLeast(160)

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)

        drawCenterCrop(canvas, source, outW, outH)

        val typeface = resolveTypeface(spec.customFontPath)
        val scrim = spec.scrimStrength.coerceIn(0f, 1f)
        val title = spec.title.trim()
        val subtitle = spec.subtitle.trim()
        val badge = spec.badge.trim()

        when (spec.template) {
            CoverTemplate.RAW_FRAME -> {
                if (scrim > 0.05f) {
                    drawSubtleVignette(canvas, outW, outH, scrim * 0.35f)
                }
            }

            CoverTemplate.CLEAN_BOLD -> {
                drawBottomGradient(canvas, outW, outH, startFraction = 0.34f, alpha = (scrim * 225f).roundToInt())
                drawCleanBoldLayout(canvas, outW, outH, spec, typeface, title, subtitle, badge)
            }

            CoverTemplate.EDITORIAL_CARD -> {
                drawBottomGradient(canvas, outW, outH, startFraction = 0.45f, alpha = (scrim * 170f).roundToInt())
                drawEditorialCardLayout(canvas, outW, outH, spec, typeface, title, subtitle, badge)
            }

            CoverTemplate.IMPACT_CENTER -> {
                drawSubtleVignette(canvas, outW, outH, scrim * 0.72f)
                drawImpactCenterLayout(canvas, outW, outH, spec, typeface, title, subtitle, badge)
            }

            CoverTemplate.MINIMAL_FRAME -> {
                drawBottomGradient(canvas, outW, outH, startFraction = 0.50f, alpha = (scrim * 180f).roundToInt())
                drawMinimalFrameLayout(canvas, outW, outH, spec, typeface, title, subtitle, badge)
            }
        }

        return out
    }

    /**
     * Writes [bitmap] as a lossless PNG into [targetFile].
     */
    suspend fun saveCoverToFile(bitmap: Bitmap, targetFile: File): File = withContext(Dispatchers.IO) {
        targetFile.parentFile?.mkdirs()
        FileOutputStream(targetFile).use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                "封面图片编码失败"
            }
        }
        targetFile
    }

    /**
     * Saves [bitmap] into the Android system gallery under `Pictures/AgclioCovers`.
     */
    suspend fun saveCoverToGallery(
        context: Context,
        bitmap: Bitmap,
        displayName: String,
    ): Uri = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AgclioCovers")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val targetUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("无法创建相册图片条目")
        try {
            val out = resolver.openOutputStream(targetUri) ?: error("无法写入相册图片")
            out.use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    "封面图片写入相册失败"
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(targetUri, done, null, null)
            }
            targetUri
        } catch (err: Exception) {
            runCatching { resolver.delete(targetUri, null, null) }
            throw err
        }
    }

    private fun setDataSourceCompat(
        context: Context,
        retriever: MediaMetadataRetriever,
        sourceUri: Uri,
    ) {
        if (sourceUri.scheme == "file" && !sourceUri.path.isNullOrBlank()) {
            retriever.setDataSource(sourceUri.path)
        } else {
            retriever.setDataSource(context, sourceUri)
        }
    }

    private fun extractFrameInternal(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        maxDimensionPx: Int,
    ): Bitmap? {
        val primary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST,
                maxDimensionPx,
                maxDimensionPx,
            )
        } else {
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
        }
        if (primary != null) return primary
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                maxDimensionPx,
                maxDimensionPx,
            )
        } else {
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }
    }

    private fun scoreCoverFrame(bitmap: Bitmap): Float {
        val gridW = 64
        val gridH = 64
        val tiny = Bitmap.createScaledBitmap(bitmap, gridW, gridH, true)
        val pixels = IntArray(gridW * gridH)
        tiny.getPixels(pixels, 0, gridW, 0, 0, gridW, gridH)
        if (tiny !== bitmap) tiny.recycle()

        val luma = FloatArray(pixels.size)
        var lumaSum = 0.0
        var satSum = 0.0
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            luma[i] = y
            lumaSum += y
            val mx = max(r, max(g, b))
            val mn = min(r, min(g, b))
            satSum += (mx - mn)
        }
        val meanLuma = (lumaSum / pixels.size).toFloat()
        // Penalize dark/black frames or blown-out frames heavily.
        if (meanLuma < 24f || meanLuma > 238f) return -100f

        val exposureScore = 1f - (abs(meanLuma - 128f) / 128f).coerceIn(0f, 1f)

        // Sobel/gradient sharpness score across interior pixels.
        var gradSum = 0.0
        var count = 0
        for (y in 1 until gridH - 1) {
            val row = y * gridW
            for (x in 1 until gridW - 1) {
                val gx = abs(luma[row + x + 1] - luma[row + x - 1])
                val gy = abs(luma[row + x + gridW] - luma[row + x - gridW])
                gradSum += (gx + gy)
                count++
            }
        }
        val sharpness = ((gradSum / count.coerceAtLeast(1)) / 40.0).toFloat().coerceIn(0f, 2f)
        val colorRichness = ((satSum / pixels.size) / 96.0).toFloat().coerceIn(0f, 1.2f)
        return sharpness * 0.60f + exposureScore * 0.25f + colorRichness * 0.15f
    }

    private fun drawCenterCrop(canvas: Canvas, source: Bitmap, outW: Int, outH: Int) {
        val srcW = source.width.toFloat().coerceAtLeast(1f)
        val srcH = source.height.toFloat().coerceAtLeast(1f)
        val srcRatio = srcW / srcH
        val dstRatio = outW.toFloat() / outH.toFloat()
        val srcRect = if (srcRatio > dstRatio) {
            val cropW = (srcH * dstRatio).roundToInt()
            val left = ((srcW - cropW) / 2f).roundToInt().coerceAtLeast(0)
            Rect(left, 0, (left + cropW).coerceAtMost(source.width), source.height)
        } else {
            val cropH = (srcW / dstRatio).roundToInt()
            val top = ((srcH - cropH) / 2f).roundToInt().coerceAtLeast(0)
            Rect(0, top, source.width, (top + cropH).coerceAtMost(source.height))
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, srcRect, Rect(0, 0, outW, outH), paint)
    }

    private fun drawBottomGradient(
        canvas: Canvas,
        outW: Int,
        outH: Int,
        startFraction: Float,
        alpha: Int,
    ) {
        val clampedAlpha = alpha.coerceIn(0, 245)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(
            0f,
            outH * startFraction,
            0f,
            outH.toFloat(),
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb((clampedAlpha * 0.55f).roundToInt(), 0, 0, 0),
                Color.argb(clampedAlpha, 0, 0, 0),
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, outH * startFraction, outW.toFloat(), outH.toFloat(), paint)
    }

    private fun drawSubtleVignette(canvas: Canvas, outW: Int, outH: Int, strength: Float) {
        val clamped = strength.coerceIn(0f, 0.85f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val cx = outW * 0.5f
        val cy = outH * 0.5f
        val radius = max(outW, outH) * 0.72f
        paint.shader = RadialGradient(
            cx,
            cy,
            radius,
            intArrayOf(
                Color.argb((clamped * 75f).roundToInt(), 0, 0, 0),
                Color.argb((clamped * 210f).roundToInt(), 0, 0, 0),
            ),
            floatArrayOf(0.25f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, outW.toFloat(), outH.toFloat(), paint)
    }

    private fun drawCleanBoldLayout(
        canvas: Canvas,
        outW: Int,
        outH: Int,
        spec: CoverSpec,
        typeface: Typeface,
        title: String,
        subtitle: String,
        badge: String,
    ) {
        val minDim = min(outW, outH).toFloat()
        val padX = outW * 0.075f
        val maxTextW = (outW - padX * 2f).roundToInt().coerceAtLeast(60)
        val scale = spec.fontScale.coerceIn(0.75f, 1.35f)

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = Typeface.create(typeface, Typeface.BOLD)
            color = Color.WHITE
            textSize = minDim * 0.095f * scale
            setShadowLayer(minDim * 0.014f, 0f, minDim * 0.006f, Color.argb(180, 0, 0, 0))
        }
        val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = Typeface.create(typeface, Typeface.NORMAL)
            color = Color.argb(232, 244, 244, 248)
            textSize = minDim * 0.042f * scale
            setShadowLayer(minDim * 0.008f, 0f, minDim * 0.004f, Color.argb(160, 0, 0, 0))
        }

        val titleLayout = if (title.isNotEmpty()) buildLayout(title, titlePaint, maxTextW, Layout.Alignment.ALIGN_NORMAL) else null
        val subLayout = if (subtitle.isNotEmpty()) buildLayout(subtitle, subPaint, maxTextW, Layout.Alignment.ALIGN_NORMAL) else null
        val badgeHeight = if (badge.isNotEmpty()) minDim * 0.068f * scale else 0f
        val gap = minDim * 0.022f

        var totalH = 0f
        if (badgeHeight > 0f) totalH += badgeHeight + gap
        if (titleLayout != null) totalH += titleLayout.height
        if (subLayout != null) totalH += (if (titleLayout != null) gap * 0.75f else 0f) + subLayout.height

        val baseBottom = outH * (0.88f + spec.verticalBias.coerceIn(-0.25f, 0.25f))
        var cursorY = (baseBottom - totalH).coerceIn(outH * 0.08f, outH - totalH - outH * 0.05f)

        if (badge.isNotEmpty()) {
            drawPillBadge(canvas, badge, padX, cursorY, minDim * 0.036f * scale, spec.accent, typeface, centered = false)
            cursorY += badgeHeight + gap
        }
        if (titleLayout != null) {
            canvas.save()
            canvas.translate(padX, cursorY)
            titleLayout.draw(canvas)
            canvas.restore()
            cursorY += titleLayout.height + gap * 0.75f
        }
        if (subLayout != null) {
            canvas.save()
            canvas.translate(padX, cursorY)
            subLayout.draw(canvas)
            canvas.restore()
        }
    }

    private fun drawEditorialCardLayout(
        canvas: Canvas,
        outW: Int,
        outH: Int,
        spec: CoverSpec,
        typeface: Typeface,
        title: String,
        subtitle: String,
        badge: String,
    ) {
        val minDim = min(outW, outH).toFloat()
        val marginX = outW * 0.065f
        val scale = spec.fontScale.coerceIn(0.75f, 1.35f)

        if (badge.isNotEmpty()) {
            drawPillBadge(
                canvas = canvas,
                text = badge,
                x = marginX,
                y = outH * 0.065f,
                textSize = minDim * 0.034f * scale,
                accent = spec.accent,
                typeface = typeface,
                centered = false,
            )
        }
        if (title.isEmpty() && subtitle.isEmpty()) return

        val cardPadX = minDim * 0.048f
        val cardPadY = minDim * 0.042f
        val barW = minDim * 0.014f
        val barGap = minDim * 0.030f
        val cardW = outW - marginX * 2f
        val innerTextW = (cardW - cardPadX * 2f - barW - barGap).roundToInt().coerceAtLeast(60)

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = Typeface.create(typeface, Typeface.BOLD)
            color = Color.WHITE
            textSize = minDim * 0.078f * scale
        }
        val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = Typeface.create(typeface, Typeface.NORMAL)
            color = Color.argb(215, 228, 232, 240)
            textSize = minDim * 0.038f * scale
        }

        val titleLayout = if (title.isNotEmpty()) buildLayout(title, titlePaint, innerTextW, Layout.Alignment.ALIGN_NORMAL) else null
        val subLayout = if (subtitle.isNotEmpty()) buildLayout(subtitle, subPaint, innerTextW, Layout.Alignment.ALIGN_NORMAL) else null
        val gap = minDim * 0.018f
        val contentH = (titleLayout?.height ?: 0) +
            (if (titleLayout != null && subLayout != null) gap.roundToInt() else 0) +
            (subLayout?.height ?: 0)
        val cardH = contentH + cardPadY * 2f

        val baseBottom = outH * (0.90f + spec.verticalBias.coerceIn(-0.25f, 0.25f))
        val cardTop = (baseBottom - cardH).coerceIn(outH * 0.14f, outH - cardH - outH * 0.04f)
        val cardRect = RectF(marginX, cardTop, marginX + cardW, cardTop + cardH)
        val radius = minDim * 0.036f

        val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb((175 + spec.scrimStrength * 55f).roundToInt().coerceIn(120, 235), 14, 16, 22)
        }
        val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (minDim * 0.0025f).coerceAtLeast(1.5f)
            color = Color.argb(72, 255, 255, 255)
        }
        canvas.drawRoundRect(cardRect, radius, radius, cardBgPaint)
        canvas.drawRoundRect(cardRect, radius, radius, cardBorderPaint)

        // Left accent indicator bar
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = spec.accent.argb }
        val barRect = RectF(
            cardRect.left + cardPadX,
            cardRect.top + cardPadY,
            cardRect.left + cardPadX + barW,
            cardRect.bottom - cardPadY,
        )
        canvas.drawRoundRect(barRect, barW * 0.5f, barW * 0.5f, barPaint)

        val textX = barRect.right + barGap
        var cursorY = cardRect.top + cardPadY
        if (titleLayout != null) {
            canvas.save()
            canvas.translate(textX, cursorY)
            titleLayout.draw(canvas)
            canvas.restore()
            cursorY += titleLayout.height + gap
        }
        if (subLayout != null) {
            canvas.save()
            canvas.translate(textX, cursorY)
            subLayout.draw(canvas)
            canvas.restore()
        }
    }

    private fun drawImpactCenterLayout(
        canvas: Canvas,
        outW: Int,
        outH: Int,
        spec: CoverSpec,
        typeface: Typeface,
        title: String,
        subtitle: String,
        badge: String,
    ) {
        val minDim = min(outW, outH).toFloat()
        val padX = outW * 0.08f
        val maxTextW = (outW - padX * 2f).roundToInt().coerceAtLeast(60)
        val scale = spec.fontScale.coerceIn(0.75f, 1.35f)

        val titleStrokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = Typeface.create(typeface, Typeface.BOLD)
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeWidth = minDim * 0.016f * scale
            color = Color.argb(235, 10, 10, 14)
            textSize = minDim * 0.112f * scale
        }
        val titleFillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = Typeface.create(typeface, Typeface.BOLD)
            color = spec.accent.argb
            textSize = minDim * 0.112f * scale
            setShadowLayer(minDim * 0.018f, 0f, minDim * 0.008f, Color.argb(190, 0, 0, 0))
        }
        val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = Typeface.create(typeface, Typeface.BOLD)
            color = Color.WHITE
            textSize = minDim * 0.044f * scale
            setShadowLayer(minDim * 0.010f, 0f, minDim * 0.005f, Color.argb(210, 0, 0, 0))
        }

        val strokeLayout = if (title.isNotEmpty()) buildLayout(title, titleStrokePaint, maxTextW, Layout.Alignment.ALIGN_CENTER) else null
        val fillLayout = if (title.isNotEmpty()) buildLayout(title, titleFillPaint, maxTextW, Layout.Alignment.ALIGN_CENTER) else null
        val subLayout = if (subtitle.isNotEmpty()) buildLayout(subtitle, subPaint, maxTextW, Layout.Alignment.ALIGN_CENTER) else null
        val badgeHeight = if (badge.isNotEmpty()) minDim * 0.068f * scale else 0f
        val gap = minDim * 0.026f

        var totalH = 0f
        if (badgeHeight > 0f) totalH += badgeHeight + gap
        if (fillLayout != null) totalH += fillLayout.height
        if (subLayout != null) totalH += (if (fillLayout != null) gap * 0.75f else 0f) + subLayout.height

        val centerY = outH * (0.50f + spec.verticalBias.coerceIn(-0.25f, 0.25f))
        var cursorY = (centerY - totalH * 0.5f).coerceIn(outH * 0.08f, outH - totalH - outH * 0.08f)

        if (badge.isNotEmpty()) {
            drawPillBadge(canvas, badge, outW * 0.5f, cursorY, minDim * 0.036f * scale, spec.accent, typeface, centered = true)
            cursorY += badgeHeight + gap
        }
        if (strokeLayout != null && fillLayout != null) {
            canvas.save()
            canvas.translate(padX, cursorY)
            strokeLayout.draw(canvas)
            fillLayout.draw(canvas)
            canvas.restore()
            cursorY += fillLayout.height + gap * 0.75f
        }
        if (subLayout != null) {
            canvas.save()
            canvas.translate(padX, cursorY)
            subLayout.draw(canvas)
            canvas.restore()
        }
    }

    private fun drawMinimalFrameLayout(
        canvas: Canvas,
        outW: Int,
        outH: Int,
        spec: CoverSpec,
        typeface: Typeface,
        title: String,
        subtitle: String,
        badge: String,
    ) {
        val minDim = min(outW, outH).toFloat()
        val inset = minDim * 0.045f
        val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (minDim * 0.0025f).coerceAtLeast(1.5f)
            color = Color.argb(140, 255, 255, 255)
        }
        canvas.drawRoundRect(
            RectF(inset, inset, outW - inset, outH - inset),
            minDim * 0.022f,
            minDim * 0.022f,
            framePaint,
        )

        val scale = spec.fontScale.coerceIn(0.75f, 1.35f)
        val padX = inset + minDim * 0.045f
        val maxTextW = (outW - padX * 2f).roundToInt().coerceAtLeast(60)

        if (badge.isNotEmpty()) {
            val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.typeface = Typeface.create(typeface, Typeface.BOLD)
                color = spec.accent.argb
                textSize = minDim * 0.034f * scale
                letterSpacing = 0.08f
                setShadowLayer(minDim * 0.006f, 0f, minDim * 0.003f, Color.argb(150, 0, 0, 0))
            }
            canvas.drawText(badge, padX, inset + minDim * 0.068f * scale, badgePaint)
        }

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = Typeface.create(typeface, Typeface.BOLD)
            color = Color.WHITE
            textSize = minDim * 0.076f * scale
            setShadowLayer(minDim * 0.010f, 0f, minDim * 0.004f, Color.argb(170, 0, 0, 0))
        }
        val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = Typeface.create(typeface, Typeface.NORMAL)
            color = Color.argb(220, 240, 242, 246)
            textSize = minDim * 0.036f * scale
            setShadowLayer(minDim * 0.006f, 0f, minDim * 0.003f, Color.argb(150, 0, 0, 0))
        }

        val titleLayout = if (title.isNotEmpty()) buildLayout(title, titlePaint, maxTextW, Layout.Alignment.ALIGN_NORMAL) else null
        val subLayout = if (subtitle.isNotEmpty()) buildLayout(subtitle, subPaint, maxTextW, Layout.Alignment.ALIGN_NORMAL) else null
        val gap = minDim * 0.018f
        val totalH = (titleLayout?.height ?: 0) +
            (if (titleLayout != null && subLayout != null) gap.roundToInt() else 0) +
            (subLayout?.height ?: 0)

        val baseBottom = (outH - inset - minDim * 0.045f) + outH * spec.verticalBias.coerceIn(-0.25f, 0.25f)
        var cursorY = (baseBottom - totalH).coerceIn(inset + minDim * 0.12f, outH - inset - totalH - minDim * 0.03f)

        if (titleLayout != null) {
            canvas.save()
            canvas.translate(padX, cursorY)
            titleLayout.draw(canvas)
            canvas.restore()
            cursorY += titleLayout.height + gap
        }
        if (subLayout != null) {
            canvas.save()
            canvas.translate(padX, cursorY)
            subLayout.draw(canvas)
            canvas.restore()
        }
    }

    private fun drawPillBadge(
        canvas: Canvas,
        text: String,
        x: Float,
        y: Float,
        textSize: Float,
        accent: CoverAccent,
        typeface: Typeface,
        centered: Boolean,
    ) {
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = Typeface.create(typeface, Typeface.BOLD)
            this.textSize = textSize
            color = accent.textOnAccent
        }
        val textW = textPaint.measureText(text)
        val padH = textSize * 0.65f
        val padV = textSize * 0.34f
        val pillW = textW + padH * 2f
        val pillH = textSize + padV * 2f
        val left = if (centered) x - pillW * 0.5f else x
        val rect = RectF(left, y, left + pillW, y + pillH)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent.argb }
        canvas.drawRoundRect(rect, pillH * 0.5f, pillH * 0.5f, bgPaint)
        val fm = textPaint.fontMetrics
        val baseline = rect.centerY() - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(text, left + padH, baseline, textPaint)
    }

    private fun buildLayout(
        text: String,
        paint: TextPaint,
        maxWidth: Int,
        alignment: Layout.Alignment,
    ): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, maxWidth)
            .setAlignment(alignment)
            .setLineSpacing(0f, 1.12f)
            .setIncludePad(false)
            .setMaxLines(3)
            .build()
    }

    private fun resolveTypeface(customFontPath: String?): Typeface {
        if (!customFontPath.isNullOrBlank()) {
            val file = File(customFontPath)
            if (file.isFile && file.length() > 0L) {
                runCatching { return Typeface.createFromFile(file) }
            }
        }
        return Typeface.DEFAULT_BOLD
    }
}
