package com.agclio.core.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.inspector.frame.FrameExtractor
import com.google.common.util.concurrent.ListenableFuture
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Adaptive on-device footage indexer & 3x3 numbered contact-sheet generator.
 *
 * Designed for decoupled voiceover + footage-pool workflows:
 * 1. Scans each video asset at a duration-scaled interval controlled by [ShotSamplingMode].
 * 2. Segments hard cuts, merges sub-800ms flashes, splits long single takes, and picks the
 *    sharpest (Laplacian variance) frame per shot while computing local motion + subjectBox.
 * 3. Renders adaptive-aspect 3x3 JPEG contact sheets (960x1706 portrait / 1280x720 landscape)
 *    with crisp `S01 · 00:02.4 (3.1s)` badges so multimodal models read visuals in ~1 image per
 *    9 shots with zero hallucinated timestamps.
 */
object VideoShotIndexer {
    private const val GRID_COLS = 3
    private const val GRID_ROWS = 3
    private const val CELLS_PER_SHEET = GRID_COLS * GRID_ROWS
    private const val PORTRAIT_CELL_W = 320
    private const val PORTRAIT_CELL_H = 568
    private const val LANDSCAPE_CELL_W = 426
    private const val LANDSCAPE_CELL_H = 240
    private const val JPEG_QUALITY = 82
    private const val MAX_SCAN_SAMPLES_PER_ASSET = 96
    private const val MIN_SHOT_MS = 800L
    private const val SIG_W = 16
    private const val SIG_H = 9

    data class FrameSampleMetrics(
        val timeMs: Long,
        val signature: FloatArray,
        val sharpnessScore: Float,
    )

    data class SegmentedShot(
        val startMs: Long,
        val endMs: Long,
        val keyframeMs: Long,
        val sharpnessScore: Float,
        val motionScore: Float,
        val representativeIndex: Int,
    )

    data class AssetIndexResult(
        val shots: List<ShotCard>,
        val contactSheets: List<ContactSheetArtifact>,
        val nextLabelIndex: Int,
    )

    /**
     * Pure-Kotlin deterministic scan interval matching Rust `compute_scan_interval_ms`.
     */
    fun computeScanIntervalMs(durationMs: Long, mode: ShotSamplingMode): Long = when (mode) {
        ShotSamplingMode.ECO -> when {
            durationMs <= 30_000L -> 1_500L
            durationMs <= 180_000L -> 2_200L
            else -> 3_000L
        }
        ShotSamplingMode.AUTO -> when {
            durationMs <= 30_000L -> 1_000L
            durationMs <= 180_000L -> 1_500L
            else -> 2_500L
        }
        ShotSamplingMode.FINE -> when {
            durationMs <= 300_000L -> 500L
            else -> 1_000L
        }
    }

    /** Mean absolute difference between two normalized luma signatures in `0f..1f`. */
    fun signatureDelta(a: FloatArray, b: FloatArray): Float {
        val len = min(a.size, b.size)
        if (len == 0) return 0f
        var sum = 0f
        for (i in 0 until len) {
            sum += abs(a[i] - b[i])
        }
        return (sum / len.toFloat()).coerceIn(0f, 1f)
    }

    /**
     * Pure-Kotlin shot boundary segmentation, flash-cut merging, long-take splitting,
     * and sharpest-keyframe selection.
     */
    fun segmentShotsFromSamples(
        samples: List<FrameSampleMetrics>,
        durationMs: Long,
        mode: ShotSamplingMode,
    ): List<SegmentedShot> {
        if (samples.isEmpty() || durationMs <= 0L) return emptyList()
        val ordered = samples.sortedBy { it.timeMs }
        if (ordered.size == 1) {
            val s = ordered[0]
            return listOf(
                SegmentedShot(
                    startMs = 0L,
                    endMs = durationMs,
                    keyframeMs = s.timeMs.coerceIn(0L, durationMs),
                    sharpnessScore = s.sharpnessScore.coerceIn(0f, 1f),
                    motionScore = 0f,
                    representativeIndex = 0,
                ),
            )
        }

        val cutThreshold = when (mode) {
            ShotSamplingMode.ECO -> 0.26f
            ShotSamplingMode.AUTO -> 0.22f
            ShotSamplingMode.FINE -> 0.20f
        }
        val maxTakeMs = when (mode) {
            ShotSamplingMode.ECO -> 6_000L
            ShotSamplingMode.AUTO -> 4_000L
            ShotSamplingMode.FINE -> 2_500L
        }

        // 1. Find raw cut indices where consecutive frames jump sharply.
        val cutIndices = mutableListOf(0)
        for (i in 1 until ordered.size) {
            val diff = signatureDelta(ordered[i - 1].signature, ordered[i].signature)
            if (diff >= cutThreshold) {
                cutIndices.add(i)
            }
        }

        data class RawRange(val startIdx: Int, val endIdxExclusive: Int, val startMs: Long, val endMs: Long)

        val rawRanges = mutableListOf<RawRange>()
        for (c in cutIndices.indices) {
            val sIdx = cutIndices[c]
            val eIdx = if (c + 1 < cutIndices.size) cutIndices[c + 1] else ordered.size
            val sMs = if (c == 0) 0L else ordered[sIdx].timeMs
            val eMs = if (c + 1 < cutIndices.size) ordered[eIdx].timeMs else durationMs
            if (eMs > sMs) {
                rawRanges.add(RawRange(sIdx, eIdx, sMs, eMs))
            }
        }

        // 2. Merge sub-800ms flash cuts into adjacent shot.
        val merged = mutableListOf<RawRange>()
        for (range in rawRanges) {
            if (merged.isNotEmpty() && (range.endMs - range.startMs) < MIN_SHOT_MS) {
                val prev = merged.removeAt(merged.lastIndex)
                merged.add(
                    RawRange(
                        startIdx = prev.startIdx,
                        endIdxExclusive = range.endIdxExclusive,
                        startMs = prev.startMs,
                        endMs = range.endMs,
                    ),
                )
            } else {
                merged.add(range)
            }
        }

        // 3. Split long single takes (> maxTakeMs) into balanced sub-shots so visual beats stay visible.
        val finalRanges = mutableListOf<RawRange>()
        for (range in merged) {
            val span = range.endMs - range.startMs
            val count = max(1, ceil(span.toDouble() / maxTakeMs.toDouble()).toInt())
            if (count == 1) {
                finalRanges.add(range)
            } else {
                val stepMs = span / count
                for (k in 0 until count) {
                    val subStart = range.startMs + k * stepMs
                    val subEnd = if (k == count - 1) range.endMs else range.startMs + (k + 1) * stepMs
                    val subStartIdx = (range.startIdx until range.endIdxExclusive)
                        .firstOrNull { ordered[it].timeMs >= subStart }
                        ?: range.startIdx
                    val subEndIdx = (subStartIdx until range.endIdxExclusive)
                        .lastOrNull { ordered[it].timeMs < subEnd }
                        ?.plus(1)
                        ?: (subStartIdx + 1).coerceAtMost(range.endIdxExclusive)
                    finalRanges.add(RawRange(subStartIdx, subEndIdx.coerceAtLeast(subStartIdx + 1), subStart, subEnd))
                }
            }
        }

        // 4. For each shot, pick the sharpest sampled frame and compute normalized motion score.
        return finalRanges.map { r ->
            val lo = r.startIdx.coerceIn(0, ordered.lastIndex)
            val hi = r.endIdxExclusive.coerceIn(lo + 1, ordered.size)
            var bestIdx = lo
            var bestSharp = ordered[lo].sharpnessScore
            var motionSum = 0f
            var motionPairs = 0
            for (i in lo until hi) {
                if (ordered[i].sharpnessScore > bestSharp) {
                    bestSharp = ordered[i].sharpnessScore
                    bestIdx = i
                }
                if (i > lo) {
                    motionSum += signatureDelta(ordered[i - 1].signature, ordered[i].signature)
                    motionPairs += 1
                }
            }
            val motionScore = if (motionPairs > 0) {
                ((motionSum / motionPairs.toFloat()) * 3.2f).coerceIn(0f, 1f)
            } else {
                0f
            }
            SegmentedShot(
                startMs = r.startMs,
                endMs = r.endMs,
                keyframeMs = ordered[bestIdx].timeMs.coerceIn(r.startMs, r.endMs),
                sharpnessScore = bestSharp.coerceIn(0f, 1f),
                motionScore = motionScore,
                representativeIndex = bestIdx,
            )
        }
    }

    /**
     * Scans a single video asset on-device, extracts physical telemetry + sharpest keyframes,
     * and builds numbered 3x3 JPEG contact sheets.
     */
    @OptIn(UnstableApi::class)
    suspend fun indexAsset(
        context: Context,
        assetId: String,
        probe: MediaProbe,
        mode: ShotSamplingMode = ShotSamplingMode.AUTO,
        labelStartIndex: Int = 1,
    ): AssetIndexResult = withContext(Dispatchers.Default) {
        val uriStr = probe.contentUri
        if (uriStr.isNullOrBlank() || probe.durationMs <= 0L) {
            return@withContext AssetIndexResult(emptyList(), emptyList(), labelStartIndex)
        }
        val portrait = probe.height >= probe.width
        val cellW = if (portrait) PORTRAIT_CELL_W else LANDSCAPE_CELL_W
        val cellH = if (portrait) PORTRAIT_CELL_H else LANDSCAPE_CELL_H

        val baseStep = computeScanIntervalMs(probe.durationMs, mode)
        val effectiveStep = max(baseStep, probe.durationMs / MAX_SCAN_SAMPLES_PER_ASSET)
        val scanTimes = buildList {
            var t = 0L
            while (t < probe.durationMs && size < MAX_SCAN_SAMPLES_PER_ASSET) {
                add(t)
                t += effectiveStep.coerceAtLeast(250L)
            }
            if (isEmpty()) add(0L)
        }

        val bitmaps = mutableListOf<Bitmap>()
        val metrics = mutableListOf<FrameSampleMetrics>()
        var extractor: FrameExtractor? = null
        try {
            val opened = withContext(Dispatchers.Main.immediate) {
                FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(Uri.parse(uriStr)))
                    .setSeekParameters(SeekParameters.CLOSEST_SYNC)
                    .setEffects(
                        listOf(
                            Presentation.createForWidthAndHeight(
                                cellW,
                                cellH,
                                Presentation.LAYOUT_SCALE_TO_FIT,
                            ),
                        ),
                    )
                    .build()
                    .also { extractor = it }
            }

            for (t in scanTimes) {
                val frame = withContext(Dispatchers.Main.immediate) {
                    opened.getFrame(t).await()
                }
                val bmp = frame.bitmap
                val (sig, sharp) = computeLumaSignatureAndSharpness(bmp)
                bitmaps.add(bmp)
                metrics.add(FrameSampleMetrics(timeMs = t, signature = sig, sharpnessScore = sharp))
            }

            val segmented = segmentShotsFromSamples(metrics, probe.durationMs, mode)
            val shots = mutableListOf<ShotCard>()
            val repBitmaps = mutableListOf<Bitmap>()
            var nextLabel = labelStartIndex

            for (seg in segmented) {
                val label = String.format(Locale.US, "S%02d", nextLabel)
                val shotId = "${assetId}_s${String.format(Locale.US, "%02d", nextLabel)}"
                nextLabel += 1
                val repBmp = bitmaps[seg.representativeIndex.coerceIn(0, bitmaps.lastIndex)]
                val subjectBox = runCatching { VideoAutoReframer.detectPrimarySubject(repBmp) }.getOrNull()
                shots.add(
                    ShotCard(
                        shotId = shotId,
                        assetId = assetId,
                        startMs = seg.startMs,
                        endMs = seg.endMs,
                        keyframeMs = seg.keyframeMs,
                        width = probe.width,
                        height = probe.height,
                        hasAudio = probe.hasAudio,
                        subjectBox = subjectBox,
                        motionScore = seg.motionScore,
                        sharpnessScore = seg.sharpnessScore,
                        contactSheetLabel = label,
                    ),
                )
                repBitmaps.add(repBmp)
            }

            val sheets = renderContactSheets(
                assetId = assetId,
                mode = mode,
                shots = shots,
                keyframes = repBitmaps,
                cellW = cellW,
                cellH = cellH,
            )
            AssetIndexResult(shots = shots, contactSheets = sheets, nextLabelIndex = nextLabel)
        } finally {
            extractor?.let { ex ->
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    runCatching { ex.release() }
                }
            }
            for (bmp in bitmaps) {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    private fun computeLumaSignatureAndSharpness(bitmap: Bitmap): Pair<FloatArray, Float> {
        val w = bitmap.width
        val h = bitmap.height
        val sig = FloatArray(SIG_W * SIG_H)
        if (w <= 2 || h <= 2) return sig to 0.5f

        val stepX = max(1, w / SIG_W)
        val stepY = max(1, h / SIG_H)
        for (gy in 0 until SIG_H) {
            val py = min(h - 1, gy * stepY + stepY / 2)
            for (gx in 0 until SIG_W) {
                val px = min(w - 1, gx * stepX + stepX / 2)
                sig[gy * SIG_W + gx] = luma(bitmap.getPixel(px, py)) / 255f
            }
        }

        // Fast discrete Laplacian variance on a 48x48 grid to estimate focus sharpness.
        val grid = 48
        val dx = max(1, w / grid)
        val dy = max(1, h / grid)
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        var y = dy
        while (y < h - dy) {
            var x = dx
            while (x < w - dx) {
                val c = luma(bitmap.getPixel(x, y))
                val lap = (
                    luma(bitmap.getPixel(x - dx, y)) +
                        luma(bitmap.getPixel(x + dx, y)) +
                        luma(bitmap.getPixel(x, y - dy)) +
                        luma(bitmap.getPixel(x, y + dy)) -
                        4f * c
                    ).toDouble()
                sum += lap
                sumSq += lap * lap
                count += 1
                x += dx
            }
            y += dy
        }
        val variance = if (count > 1) {
            val mean = sum / count
            (sumSq / count) - mean * mean
        } else {
            0.0
        }
        val sharpness = (variance / 1800.0).toFloat().coerceIn(0f, 1f)
        return sig to sharpness
    }

    private fun luma(pixel: Int): Float {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    private fun renderContactSheets(
        assetId: String,
        mode: ShotSamplingMode,
        shots: List<ShotCard>,
        keyframes: List<Bitmap>,
        cellW: Int,
        cellH: Int,
    ): List<ContactSheetArtifact> {
        if (shots.isEmpty()) return emptyList()
        val sheetW = cellW * GRID_COLS
        val sheetH = cellH * GRID_ROWS
        val nowMs = System.currentTimeMillis()
        val out = mutableListOf<ContactSheetArtifact>()

        val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(196, 15, 17, 23)
            style = Paint.Style.FILL
        }
        val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = if (cellW >= 400) 20f else 18f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val dividerPaint = Paint().apply {
            color = Color.rgb(24, 27, 34)
            strokeWidth = 2f
        }
        val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)

        val totalSheets = ceil(shots.size.toDouble() / CELLS_PER_SHEET.toDouble()).toInt()
        for (sheetIdx in 0 until totalSheets) {
            val from = sheetIdx * CELLS_PER_SHEET
            val to = min(shots.size, from + CELLS_PER_SHEET)
            val canvasBmp = Bitmap.createBitmap(sheetW, sheetH, Bitmap.Config.ARGB_8888)
            val cells = mutableListOf<ContactSheetCell>()
            try {
                val canvas = Canvas(canvasBmp)
                canvas.drawColor(Color.rgb(12, 14, 18))

                for (i in from until to) {
                    val localIdx = i - from
                    val col = localIdx % GRID_COLS
                    val row = localIdx / GRID_COLS
                    val left = col * cellW
                    val top = row * cellH
                    val dest = Rect(left, top, left + cellW, top + cellH)
                    val shot = shots[i]
                    val frameBmp = keyframes[i]
                    if (!frameBmp.isRecycled) {
                        canvas.drawBitmap(frameBmp, null, dest, bmpPaint)
                    }

                    val label = shot.contactSheetLabel ?: String.format(Locale.US, "S%02d", i + 1)
                    val durSec = ((shot.endMs - shot.startMs).coerceAtLeast(0L)) / 1000.0
                    val caption = String.format(
                        Locale.US,
                        "%s · %s (%.1fs)",
                        label,
                        formatBadgeTime(shot.keyframeMs),
                        durSec,
                    )
                    val textW = badgeText.measureText(caption)
                    val padH = 10f
                    val padV = 6f
                    val pillRect = RectF(
                        left + 8f,
                        top + 8f,
                        left + 8f + textW + padH * 2f,
                        top + 8f + badgeText.textSize + padV * 2f,
                    )
                    canvas.drawRoundRect(pillRect, 8f, 8f, badgeBg)
                    canvas.drawText(
                        caption,
                        pillRect.left + padH,
                        pillRect.bottom - padV - 2f,
                        badgeText,
                    )

                    cells.add(
                        ContactSheetCell(
                            cellIndex = localIdx,
                            label = label,
                            shotId = shot.shotId,
                            assetId = shot.assetId,
                            startMs = shot.startMs,
                            endMs = shot.endMs,
                            keyframeMs = shot.keyframeMs,
                            sharpnessScore = shot.sharpnessScore,
                            motionScore = shot.motionScore,
                        ),
                    )
                }

                // Crisp grid dividers so multimodal models never bleed across adjacent cells.
                for (c in 1 until GRID_COLS) {
                    val x = (c * cellW).toFloat()
                    canvas.drawLine(x, 0f, x, sheetH.toFloat(), dividerPaint)
                }
                for (r in 1 until GRID_ROWS) {
                    val y = (r * cellH).toFloat()
                    canvas.drawLine(0f, y, sheetW.toFloat(), y, dividerPaint)
                }

                val baos = ByteArrayOutputStream()
                canvasBmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
                val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                out.add(
                    ContactSheetArtifact(
                        sheetId = "${assetId}_grid_${sheetIdx + 1}",
                        assetId = assetId,
                        samplingMode = mode,
                        cols = GRID_COLS,
                        rows = GRID_ROWS,
                        width = sheetW,
                        height = sheetH,
                        mimeType = "image/jpeg",
                        jpegBase64 = b64,
                        cells = cells,
                        createdAtMs = nowMs,
                    ),
                )
            } finally {
                if (!canvasBmp.isRecycled) canvasBmp.recycle()
            }
        }
        return out
    }

    private fun formatBadgeTime(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val totalSec = clamped / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        val tenths = (clamped % 1000L) / 100L
        return String.format(Locale.US, "%02d:%02d.%d", mins, secs, tenths)
    }

    private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
        addListener(
            {
                try {
                    cont.resume(get())
                } catch (e: ExecutionException) {
                    cont.resumeWithException(e.cause ?: e)
                } catch (e: Throwable) {
                    cont.resumeWithException(e)
                }
            },
            { runnable -> runnable.run() },
        )
        cont.invokeOnCancellation { cancel(true) }
    }
}
