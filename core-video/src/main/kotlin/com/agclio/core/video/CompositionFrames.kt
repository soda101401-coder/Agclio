package com.agclio.core.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.MultipleInputVideoGraph
import androidx.media3.transformer.Composition
import androidx.media3.transformer.CompositionPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** A paused player renders into an offscreen surface. Surface timestamps are not source PTS. */
@OptIn(UnstableApi::class)
internal object CompositionFrames {
    suspend fun read(context: Context, spec: ClaimedFrameJob): JSONObject {
        val plan = spec.plan
        val source = VideoSourceAccess.authorized(context, plan.probe.contentUri)
        val uris = VideoPlanSources.resolve(context, plan, source)
        val (w, h) = Media3VideoEngine.resolveOutputDimensions(
            plan.probe, plan.aspectRatio, Media3VideoEngine.ExportResolution.P720,
        )
        val (width, height) = sheetCell(w, h)
        val cols = minOf(spec.samples.size, if (spec.samples.size > 9) 4 else 3)
        val rows = (spec.samples.size + cols - 1) / cols
        val sheet = Bitmap.createBitmap(cols * width, rows * (height + 40), Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(sheet).apply { drawColor(Color.DKGRAY) }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14f; color = Color.WHITE }
            val frames = JSONArray()
            val multi = plan.pipTracks.any { p -> plan.assets.any { it.assetId == p.assetId && it.kind == AssetKind.VIDEO } }
            val grouped = spec.samples.groupBy { it.requestedOutputMs }.toSortedMap()
            val distinctTimes = grouped.keys.toList()
            val captionBoundsByTime = LinkedHashMap<Long, JSONObject?>(distinctTimes.size)
            suspend fun freshComposition(): Composition = withContext(Dispatchers.Default) {
                // Effect instances own GL/Bitmap resources. A released player cannot share its
                // CaptionBitmapOverlay/TitleOverlay instances with a new fallback player.
                Media3VideoEngine.buildPreviewComposition(source, plan, context, uris) { overlay ->
                    if (captionBoundsByTime.isEmpty()) for (time in distinctTimes) {
                        captionBoundsByTime[time] = overlay.boundsAt(time)?.let { box ->
                            JSONObject().put("left", box.left).put("top", box.top)
                                .put("right", box.right).put("bottom", box.bottom)
                        }
                    }
                }
            }

            // Reuse one ImageReader + CompositionPlayer across sorted timestamps to avoid
            // 12x player rebuild overhead; fall back to isolated single-frame capture if a seek stalls.
            var capturedFrames = linkedMapOf<Long, Bitmap>()
            try {
                // Transfer ownership on the Media3 looper, before withContext can discard
                // a successful result when the caller is cancelled on return.
                withContext(Dispatchers.Main.immediate) {
                    capturedFrames = captureBatch(context, ::freshComposition, distinctTimes, width, height, multi)
                }
                for ((time, samples) in grouped) {
                    val frame = capturedFrames[time] ?: error("合成预览在 ${time}ms 未取得图像")
                    val edges = borderRatios(frame)
                    val captionBounds = captionBoundsByTime[time]
                    for (sample in samples) {
                        val x = sample.index % cols * width
                        val y = sample.index / cols * (height + 40)
                        canvas.drawBitmap(frame, x.toFloat(), y.toFloat(), null)
                        canvas.drawText("#${sample.index + 1}   ${time}ms", x + 6f, y + height + 24f, paint)
                        if (spec.sampling == "guided") drawGuides(canvas, x, y, width, height, plan)
                        frames.put(sample.index, JSONObject().put("index", sample.index)
                            .put("requestedOutputMs", time).put("requestedSourceMs", sample.requestedSourceMs)
                            .put("actualSourceMs", JSONObject.NULL).put("actualOutputMs", JSONObject.NULL)
                            .put("captionBounds", captionBounds)
                            .put("borderBlackRatio", edges)
                            .put("x", x).put("y", y).put("width", width).put("height", height))
                    }
                }
            } finally {
                capturedFrames.values.forEach { it.recycle() }
            }
            return JSONObject().put("planId", spec.planId).put("version", spec.version)
                .put("mimeType", "image/jpeg").put("sampling", spec.sampling)
                .put("imageData", Base64.encodeToString(VideoFrameReader.jpegUnderBudget(sheet), Base64.NO_WRAP))
                .put("width", sheet.width).put("height", sheet.height).put("frames", frames)
        } finally { sheet.recycle() }
    }

    /** Lightweight single-frame composite preview for DOT live bubble when a plan updates without a frames job. */
    suspend fun capturePreviewFrame(
        context: Context,
        plan: EditPlan,
    ): Triple<ByteArray, Int, Int>? = withContext(Dispatchers.Default) {
        if (plan.stats.outputDurationMs <= 0L) return@withContext null
        val source = VideoSourceAccess.authorized(context, plan.probe.contentUri)
        val uris = VideoPlanSources.resolve(context, plan, source)
        val (w, h) = Media3VideoEngine.resolveOutputDimensions(
            plan.probe, plan.aspectRatio, Media3VideoEngine.ExportResolution.P720,
        )
        val (width, height) = sheetCell(w, h)
        val multi = plan.pipTracks.any { p -> plan.assets.any { it.assetId == p.assetId && it.kind == AssetKind.VIDEO } }
        val sampleMs = (plan.stats.outputDurationMs / 3L)
            .coerceIn(0L, (plan.stats.outputDurationMs - 1L).coerceAtLeast(0L))
        val composition = Media3VideoEngine.buildPreviewComposition(source, plan, context, uris)
        var bitmap: Bitmap? = null
        try {
            withContext(Dispatchers.Main.immediate) {
                bitmap = captureSingle(context, composition, sampleMs, width, height, multi)
            }
            val captured = requireNotNull(bitmap)
            Triple(VideoFrameReader.jpegUnderBudget(captured), captured.width, captured.height)
        } finally {
            bitmap?.recycle()
        }
    }

    private suspend fun captureBatch(
        context: Context,
        freshComposition: suspend () -> Composition,
        times: List<Long>,
        width: Int,
        height: Int,
        multi: Boolean,
    ): LinkedHashMap<Long, Bitmap> = collectFrameBatch(times, recycle = Bitmap::recycle,
        batch = { results -> captureBatchSession(context, freshComposition(), times, width, height, multi, results) },
        single = { time -> captureSingle(context, freshComposition(), time, width, height, multi) })

    private suspend fun captureBatchSession(
        context: Context, composition: Composition, times: List<Long>, width: Int, height: Int, multi: Boolean,
        results: LinkedHashMap<Long, Bitmap>,
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3).use { reader ->
            val player = CompositionPlayer.Builder(context).apply {
                if (multi) setVideoGraphFactory(MultipleInputVideoGraph.Factory())
            }.build()
            var captured: android.media.Image? = null
            var ready = CompletableDeferred<Unit>()
            var available = CompletableDeferred<Unit>()
            var seekDiscontinuitySeen = true
            var lastTimestampNs = Long.MIN_VALUE
            var awaitingSeekFrame = false
            try {
                player.volume = 0f
                player.playWhenReady = false
                player.addListener(object : Player.Listener {
                    override fun onPositionDiscontinuity(
                        oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo,
                        reason: Int,
                    ) {
                        if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                            seekDiscontinuitySeen = true
                            if (player.playbackState == Player.STATE_READY) {
                                ready.complete(Unit)
                            }
                        }
                    }
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY && seekDiscontinuitySeen) {
                            ready.complete(Unit)
                        }
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        ready.completeExceptionally(error)
                        available.completeExceptionally(error)
                    }
                })
                reader.setOnImageAvailableListener({ queue ->
                    val next = try {
                        queue.acquireLatestImage()
                    } catch (failure: IllegalStateException) {
                        ready.completeExceptionally(failure)
                        available.completeExceptionally(failure)
                        null
                    } ?: return@setOnImageAvailableListener
                    // Reject frames still in flight from the previous seek target before Media3
                    // commits the seek discontinuity or while repeating the previous timestamp.
                    if (!seekDiscontinuitySeen || (awaitingSeekFrame && next.timestamp == lastTimestampNs)) {
                        next.close()
                        return@setOnImageAvailableListener
                    }
                    captured?.close()
                    captured = next
                    available.complete(Unit)
                }, mainHandler)
                player.setVideoSurface(reader.surface, Size(width, height))
                player.setComposition(composition, times[0])
                player.prepare()

                val failed = tryFrameBatch {
                    for ((idx, time) in times.withIndex()) {
                        if (idx > 0) {
                            captured?.close()
                            captured = null
                            // Drain any lingering frame queued before seekTo and gate acceptance
                            // on the seek discontinuity + new surface timestamp.
                            while (true) {
                                val stale = try { reader.acquireLatestImage() } catch (_: IllegalStateException) { null }
                                    ?: break
                                stale.close()
                            }
                            seekDiscontinuitySeen = false
                            awaitingSeekFrame = true
                            ready = CompletableDeferred()
                            available = CompletableDeferred()
                            player.seekTo(time)
                        }
                        withTimeout(6_000L) {
                            ready.await()
                            available.await()
                        }
                        val current = captured ?: error("合成预览在 ${time}ms 未取得图像")
                        captured = null
                        lastTimestampNs = current.timestamp
                        awaitingSeekFrame = false
                        results[time] = copyImageToBitmap(current, width, height)
                    }
                }
                if (failed != null) android.util.Log.w("CompositionFrames", "Batch seek failed; retrying missing frames after release", failed)
            } finally {
                reader.setOnImageAvailableListener(null, null)
                captured?.close()
                player.release()
            }
        }
    }

    private suspend fun captureSingle(
        context: Context, composition: Composition, time: Long, width: Int, height: Int, multi: Boolean,
    ): Bitmap = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3).use { reader ->
        val player = CompositionPlayer.Builder(context).apply {
            if (multi) setVideoGraphFactory(MultipleInputVideoGraph.Factory())
        }.build()
        var captured: android.media.Image? = null
        val ready = CompletableDeferred<Unit>()
        val available = CompletableDeferred<Unit>()
        try {
            player.volume = 0f
            player.playWhenReady = false
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) ready.complete(Unit)
                }
                override fun onPlayerError(error: PlaybackException) {
                    ready.completeExceptionally(error)
                    available.completeExceptionally(error)
                }
            })
            reader.setOnImageAvailableListener({ queue ->
                val next = try {
                    queue.acquireLatestImage()
                } catch (failure: IllegalStateException) {
                    ready.completeExceptionally(failure)
                    available.completeExceptionally(failure)
                    null
                } ?: return@setOnImageAvailableListener
                captured?.close()
                captured = next
                available.complete(Unit)
            }, Handler(Looper.getMainLooper()))
            player.setVideoSurface(reader.surface, Size(width, height))
            player.setComposition(composition, time)
            player.prepare()
            withTimeout(10_000L) {
                ready.await()
                available.await()
            }
            val current = captured ?: error("合成预览在 ${time}ms 未取得图像")
            captured = null
            copyImageToBitmap(current, width, height)
        } finally {
            reader.setOnImageAvailableListener(null, null)
            captured?.close()
            player.release()
        }
    }

    private fun copyImageToBitmap(image: android.media.Image, width: Int, height: Int): Bitmap =
        image.use { img ->
            val plane = img.planes.single()
            check(plane.pixelStride == 4)
            val src = plane.buffer
            val packed = if (plane.rowStride == width * 4) src else {
                val bytes = java.nio.ByteBuffer.allocateDirect(width * height * 4)
                repeat(height) { row ->
                    val offset = row * plane.rowStride
                    src.limit(offset + width * 4)
                    src.position(offset)
                    bytes.put(src)
                }
                bytes.rewind()
                bytes
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                bitmap.copyPixelsFromBuffer(packed)
                bitmap
            } catch (failure: Throwable) {
                bitmap.recycle()
                throw failure
            }
        }

    private fun drawGuides(canvas: Canvas, x: Int, y: Int, w: Int, h: Int, plan: EditPlan) {
        val p = Paint().apply { color = 0x9980ffff.toInt(); style = Paint.Style.STROKE; strokeWidth = 1f }
        canvas.save()
        canvas.translate(x.toFloat(), y.toFloat())
        canvas.drawRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, p)
        val inset = w * if (w > h) 0.15f else 0.10f
        canvas.drawRect(inset, 0f, w - inset, if (w > h) h * 0.94f else h.toFloat(), p)
        val safe = plan.safeZone
        p.color = 0x99ffca60.toInt()
        canvas.drawRect(w * safe.left, h * safe.top, w * (1f - safe.right), h * (1f - safe.bottom), p)
        when (plan.canvasLayout) {
            CanvasLayout.CENTER_BAND -> for (fraction in listOf(0.25f, 0.75f)) {
                canvas.drawLine(0f, h * fraction, w.toFloat(), h * fraction, p)
            }
            CanvasLayout.REPEAT_VERTICAL -> canvas.drawLine(0f, h / 2f, w.toFloat(), h / 2f, p)
            CanvasLayout.REPEAT_HORIZONTAL -> canvas.drawLine(w / 2f, 0f, w / 2f, h.toFloat(), p)
            else -> Unit
        }
        canvas.restore()
    }
}

internal fun sheetCell(w: Int, h: Int): Pair<Int, Int> {
    if (w <= 0 || h <= 0) return 320 to 184
    // Exact even dimensions avoid introducing letterbox pixels on common aspect ratios.
    if (w.toLong() * 9 == h.toLong() * 16) return 384 to 216
    val scale = minOf(400f / w, 480f / h)
    fun even(n: Int) = ((n * scale + 1f).toInt() / 2 * 2).coerceAtLeast(2)
    return even(w) to even(h)
}

internal fun borderRatios(image: Bitmap): JSONObject {
    val w = image.width
    val h = image.height
    fun black(x: Int, y: Int): Boolean {
        val c = image.getPixel(x, y)
        return maxOf(Color.red(c), Color.green(c), Color.blue(c)) < 16
    }
    return JSONObject()
        .put("left", (0 until h).count { black(0, it) }.toDouble() / h)
        .put("right", (0 until h).count { black(w - 1, it) }.toDouble() / h)
        .put("top", (0 until w).count { black(it, 0) }.toDouble() / w)
        .put("bottom", (0 until w).count { black(it, h - 1) }.toDouble() / w)
}
