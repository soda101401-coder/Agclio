package com.agclio.core.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.util.Base64
import java.util.Locale

internal object ShotContactSheets {
    private const val GRID_COLS = 3
    private const val GRID_ROWS = 3
    private const val CELLS_PER_SHEET = GRID_COLS * GRID_ROWS
    private data class PlannedCell(
        val slotIndex: Int,
        val bitmap: Bitmap,
        val caption: String,
        val cell: ContactSheetCell,
    )

    /**
     * Renders adaptive mixed 3x3 JPEG contact sheets:
     * - `ACTION` shots always occupy 1 full horizontal row of 3 cells (`起 / 峰 / 止`).
     * - `STATIC_HOLD` shots occupy 1 single cell (`S02 · 00:12.4 (静14.5s)`).
     * - `DISCARD` and duplicate takes (`keepForExport == false`) are excluded.
     */
    fun render(
        measured: Map<Int, Long>,
        assetId: String,
        mode: ShotSamplingMode,
        shots: List<ShotCard>,
        segments: List<VideoShotIndexer.SegmentedShot>,
        framesByIndex: Map<Int, Bitmap>,
        lastSampleIndex: Int,
        cellW: Int,
        cellH: Int,
    ): List<ContactSheetArtifact> {
        if (shots.isEmpty() || framesByIndex.isEmpty() || lastSampleIndex < 0) return emptyList()

        val pages = mutableListOf<MutableList<PlannedCell>>()
        var currentPage = mutableListOf<PlannedCell>()
        var cursor = 0

        fun flushPageIfNeeded() {
            if (currentPage.isNotEmpty()) {
                pages.add(currentPage)
                currentPage = mutableListOf()
            }
            cursor = 0
        }

        for (i in shots.indices) {
            val shot = shots[i]
            val seg = segments[i]
            if (shot.shotKind == ShotKind.DISCARD || shot.keepForExport == false) continue
            val label = shot.contactSheetLabel ?: continue

            if (shot.shotKind == ShotKind.ACTION) {
                // Ensure the 3-frame action strip sits side-by-side in one complete horizontal row.
                if (cursor % GRID_COLS != 0) {
                    cursor = ((cursor / GRID_COLS) + 1) * GRID_COLS
                }
                if (cursor + GRID_COLS > CELLS_PER_SHEET) {
                    flushPageIfNeeded()
                }
                val startBmp = framesByIndex[seg.startIndex.coerceIn(0, lastSampleIndex)] ?: continue
                val peakBmp = framesByIndex[seg.peakIndex.coerceIn(0, lastSampleIndex)] ?: continue
                val endBmp = framesByIndex[seg.endIndex.coerceIn(0, lastSampleIndex)] ?: continue
                val startMs = measured.getValue(seg.startIndex.coerceIn(0, lastSampleIndex))
                val peakMs = measured.getValue(seg.peakIndex.coerceIn(0, lastSampleIndex))
                val endMs = measured.getValue(seg.endIndex.coerceIn(0, lastSampleIndex))
                val triples = listOf(
                    Triple(startBmp, "$label-起 · ${formatBadgeTime(startMs)}", "start" to startMs),
                    Triple(peakBmp, "$label-峰 · ${formatBadgeTime(peakMs)}", "peak" to peakMs),
                    Triple(endBmp, "$label-止 · ${formatBadgeTime(endMs)}", "end" to endMs),
                )
                for ((bmp, cap, phasePair) in triples) {
                    currentPage.add(
                        PlannedCell(
                            slotIndex = cursor,
                            bitmap = bmp,
                            caption = cap,
                            cell = ContactSheetCell(
                                cellIndex = cursor,
                                label = label,
                                shotId = shot.shotId,
                                assetId = shot.assetId,
                                startMs = shot.startMs,
                                endMs = shot.endMs,
                                keyframeMs = phasePair.second,
                                sharpnessScore = shot.sharpnessScore,
                                motionScore = shot.motionScore,
                                phase = phasePair.first,
                            ),
                        ),
                    )
                    cursor += 1
                }
                if (cursor >= CELLS_PER_SHEET) {
                    flushPageIfNeeded()
                }
            } else {
                if (cursor >= CELLS_PER_SHEET) {
                    flushPageIfNeeded()
                }
                val repBmp = framesByIndex[seg.representativeIndex.coerceIn(0, lastSampleIndex)] ?: continue
                val repMs = measured.getValue(seg.representativeIndex.coerceIn(0, lastSampleIndex))
                val spanSec = ((shot.staticSpanMs ?: (shot.endMs - shot.startMs)).coerceAtLeast(0L)) / 1000.0
                val caption = String.format(
                    Locale.US,
                    "%s · %s (静%.1fs)",
                    label,
                    formatBadgeTime(repMs),
                    spanSec,
                )
                currentPage.add(
                    PlannedCell(
                        slotIndex = cursor,
                        bitmap = repBmp,
                        caption = caption,
                        cell = ContactSheetCell(
                            cellIndex = cursor,
                            label = label,
                            shotId = shot.shotId,
                            assetId = shot.assetId,
                            startMs = shot.startMs,
                            endMs = shot.endMs,
                            keyframeMs = repMs,
                            sharpnessScore = shot.sharpnessScore,
                            motionScore = shot.motionScore,
                            phase = "rep",
                        ),
                    ),
                )
                cursor += 1
                if (cursor >= CELLS_PER_SHEET) {
                    flushPageIfNeeded()
                }
            }
        }
        if (currentPage.isNotEmpty()) {
            pages.add(currentPage)
        }
        if (pages.isEmpty()) return emptyList()

        val gutter = 26
        val stride = cellW + 2 * gutter
        val sheetW = stride * GRID_COLS
        val rowHeight = cellH + 34
        val sheetH = rowHeight * GRID_ROWS
        val nowMs = System.currentTimeMillis()
        val out = mutableListOf<ContactSheetArtifact>()

        val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(196, 15, 17, 23)
            style = Paint.Style.FILL
        }
        val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = if (cellW >= 400) 19f else 17f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val dividerPaint = Paint().apply {
            color = Color.rgb(24, 27, 34)
            strokeWidth = 2f
        }
        val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)

        pages.forEachIndexed { pageIdx, plannedCells ->
            val canvasBmp = Bitmap.createBitmap(sheetW, sheetH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(canvasBmp)
                canvas.drawColor(Color.rgb(12, 14, 18))

                for (item in plannedCells) {
                    val col = item.slotIndex % GRID_COLS
                    val row = item.slotIndex / GRID_COLS
                    val left = col * stride + gutter
                    val top = row * rowHeight
                    val dest = Rect(left, top, left + cellW, top + cellH)
                    if (!item.bitmap.isRecycled) {
                        canvas.drawBitmap(item.bitmap, null, dest, bmpPaint)
                    }

                    canvas.drawRect(left.toFloat(), (top + cellH).toFloat(),
                        (left + cellW).toFloat(), (top + rowHeight).toFloat(), badgeBg)
                    badgeText.textSize = minOf(17f, cellW / (item.caption.length * 0.72f + 1f))
                    canvas.drawText(item.caption, left + 6f, top + cellH + 23f, badgeText)
                    for (tick in 1..4) {
                        val y = top + cellH * tick / 5f
                        badgeText.textSize = 11f
                        val label = "0.${tick * 2}"
                        canvas.drawText(label, left - 24f, y + 4f, badgeText)
                        canvas.drawText(label, left + cellW + 5f, y + 4f, badgeText)
                        canvas.drawLine(left - 4f, y, left.toFloat(), y, badgeText)
                        canvas.drawLine((left + cellW).toFloat(), y, left + cellW + 4f, y, badgeText)
                        val x = left + cellW * tick / 5f
                        canvas.drawLine(x, (top + cellH).toFloat(), x, top + cellH + 4f, badgeText)
                    }
                }

                for (c in 1 until GRID_COLS) {
                    val x = (c * stride).toFloat()
                    canvas.drawLine(x, 0f, x, sheetH.toFloat(), dividerPaint)
                }
                for (r in 1 until GRID_ROWS) {
                    val y = (r * rowHeight).toFloat()
                    canvas.drawLine(0f, y, sheetW.toFloat(), y, dividerPaint)
                }

                val b64 = Base64.encodeToString(VideoFrameReader.jpegUnderBudget(canvasBmp), Base64.NO_WRAP)
                out.add(
                    ContactSheetArtifact(
                        sheetId = "${assetId}_grid_${pageIdx + 1}",
                        assetId = assetId,
                        samplingMode = mode,
                        cols = GRID_COLS,
                        rows = GRID_ROWS,
                        width = sheetW,
                        height = sheetH,
                        mimeType = "image/jpeg",
                        jpegBase64 = b64,
                        cells = plannedCells.map { it.cell },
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

}
