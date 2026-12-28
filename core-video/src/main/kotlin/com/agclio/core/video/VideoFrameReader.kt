package com.agclio.core.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.transformer.ExperimentalFrameExtractor
import com.google.common.util.concurrent.ListenableFuture
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Serializable
internal data class VisualSample(
    val index: Int,
    val requestedOutputMs: Long,
    val requestedSourceMs: Long,
    val sourceStartMs: Long,
    val sourceEndMs: Long,
    val outputStartMs: Long,
) {
    /** An actual sync/near frame may belong to the cut material; never invent an output time. */
    fun outputTime(actualSourceMs: Long): Long? =
        actualSourceMs.takeIf { it >= sourceStartMs && it < sourceEndMs }
            ?.let { outputStartMs + it - sourceStartMs }
}

@Serializable
internal data class ClaimedFrameJob(
    val jobId: String,
    val planId: String,
    val version: Int,
    val plan: EditPlan,
    val frameTimesMs: List<Long>,
    val samples: List<VisualSample>,
    val sampling: String = "nearest",
) {
    fun validate(): ClaimedFrameJob {
        require(jobId.isNotBlank() && planId == plan.planId && version == plan.version) {
            "视频取帧任务与剪辑版本不一致"
        }
        require(samples.isNotEmpty() && samples.size <= 12 && frameTimesMs.size == samples.size) {
            "Video contact sheet requires 1–12 timestamps"
        }
        require(sampling == "nearest" || sampling == "sync") { "Unknown video sampling mode" }
        samples.forEachIndexed { i, sample ->
            require(sample.index == i && frameTimesMs[i] == sample.requestedOutputMs &&
                sample.requestedOutputMs >= 0 && sample.requestedSourceMs >= sample.sourceStartMs &&
                sample.requestedSourceMs < sample.sourceEndMs &&
                sample.outputTime(sample.requestedSourceMs) == sample.requestedOutputMs &&
                plan.keptSegments.any {
                    it.srcStartMs == sample.sourceStartMs && it.srcEndMs == sample.sourceEndMs &&
                        it.outStartMs == sample.outputStartMs && sample.requestedOutputMs < it.outEndMs
                }) { "视频取帧时间与固定剪辑方案不一致" }
        }
        return this
    }
}

/** One Media3 1.6.1 extractor and one contact sheet, independent of the user's player. */
@OptIn(UnstableApi::class)
internal object VideoFrameReader {
    suspend fun read(context: Context, spec: ClaimedFrameJob): JSONObject = withContext(Dispatchers.Default) {
        val source = withContext(Dispatchers.IO) { VideoSourceAccess.authorized(context, spec.plan.probe.contentUri) }
        val columns = spec.samples.size.coerceAtMost(if (spec.samples.size > 9) 4 else 3)
        val rows = (spec.samples.size + columns - 1) / columns
        val sheet = Bitmap.createBitmap(columns * CELL_WIDTH, rows * CELL_HEIGHT, Bitmap.Config.ARGB_8888)
        val frameBitmaps = Collections.newSetFromMap(IdentityHashMap<Bitmap, Boolean>())
        var extractor: ExperimentalFrameExtractor? = null
        try {
            val canvas = Canvas(sheet).apply { drawColor(Color.rgb(21, 21, 21)) }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val jsonFrames = JSONArray()
            // Upstream requires one application looper. This is the private runtime service,
            // and its ExoPlayer decoder/GL effects work on their own internal threads.
            val opened = withContext(Dispatchers.Main.immediate) {
                ExperimentalFrameExtractor(context.applicationContext,
                    ExperimentalFrameExtractor.Configuration.Builder()
                        .setSeekParameters(if (spec.sampling == "sync") SeekParameters.CLOSEST_SYNC else SeekParameters.DEFAULT)
                        .build()).also { owner ->
                    extractor = owner
                    owner.setMediaItem(MediaItem.fromUri(source), listOf(
                        Presentation.createForWidthAndHeight(CELL_WIDTH, IMAGE_HEIGHT, Presentation.LAYOUT_SCALE_TO_FIT),
                    ))
                }
            }
            for ((position, sample) in spec.samples.withIndex()) {
                val frame = withContext(Dispatchers.Main.immediate) {
                    opened.getFrame(sample.requestedSourceMs).awaitFrame()
                }
                check(frame.presentationTimeMs >= 0 && frame.bitmap.width > 0 && frame.bitmap.height > 0) {
                    "Media3 did not return an actual decoded frame"
                }
                // Media3 1.6.1 may return the same Frame when a seek resolves to the prior position.
                // Hold each returned Bitmap until the extractor is released, not per iteration.
                frameBitmaps.add(frame.bitmap)
                val x = (position % columns) * CELL_WIDTH
                val y = (position / columns) * CELL_HEIGHT
                canvas.drawBitmap(frame.bitmap, null, Rect(x, y, x + CELL_WIDTH, y + IMAGE_HEIGHT), paint)
                val actualSource = frame.presentationTimeMs
                val actualOutput = sample.outputTime(actualSource)
                paint.color = Color.WHITE
                paint.textSize = 13f
                canvas.drawText("#${position + 1}  cut req ${stamp(sample.requestedOutputMs)}",
                    x + 6f, y + IMAGE_HEIGHT + 15f, paint)
                canvas.drawText("src ${stamp(actualSource)}  cut ${actualOutput?.let(::stamp) ?: "outside"}",
                    x + 6f, y + IMAGE_HEIGHT + 31f, paint)
                jsonFrames.put(JSONObject().put("index", sample.index)
                    .put("requestedOutputMs", sample.requestedOutputMs)
                    .put("requestedSourceMs", sample.requestedSourceMs).put("actualSourceMs", actualSource)
                    .put("actualOutputMs", actualOutput ?: JSONObject.NULL)
                    .put("x", x).put("y", y).put("width", CELL_WIDTH).put("height", IMAGE_HEIGHT))
            }
            val bytes = jpegUnderBudget(sheet)
            JSONObject().put("planId", spec.planId).put("version", spec.version)
                .put("mimeType", "image/jpeg").put("imageData", Base64.encodeToString(bytes, Base64.NO_WRAP))
                .put("width", sheet.width).put("height", sheet.height).put("sampling", spec.sampling)
                .put("frames", jsonFrames)
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.Main.immediate) { extractor?.release() }
            } finally {
                frameBitmaps.forEach { it.recycle() }
                sheet.recycle()
            }
        }
    }

    private suspend fun ListenableFuture<ExperimentalFrameExtractor.Frame>.awaitFrame() =
        suspendCancellableCoroutine<ExperimentalFrameExtractor.Frame> { continuation ->
            continuation.invokeOnCancellation { cancel(false) }
            addListener({
                if (continuation.isActive) {
                    try { continuation.resume(get()) }
                    catch (failure: ExecutionException) { continuation.resumeWithException(failure.cause ?: failure) }
                    catch (failure: Exception) { continuation.resumeWithException(failure) }
                }
            }, java.util.concurrent.Executor { it.run() })
        }

    private fun jpegUnderBudget(sheet: Bitmap): ByteArray {
        for (quality in intArrayOf(78, 60)) {
            val image = ByteArrayOutputStream().also {
                check(sheet.compress(Bitmap.CompressFormat.JPEG, quality, it)) { "Contact sheet JPEG encode failed" }
            }.toByteArray()
            if (image.size <= MAX_JPEG_BYTES) return image
        }
        error("Contact sheet exceeds the existing video host receipt size budget")
    }

    private fun stamp(ms: Long): String = String.format(Locale.ROOT, "%02d:%02d:%02d.%03d",
        ms / 3_600_000, (ms / 60_000) % 60, (ms / 1000) % 60, ms % 1000)

    private const val CELL_WIDTH = 320
    private const val IMAGE_HEIGHT = 184
    private const val CELL_HEIGHT = IMAGE_HEIGHT + 40
    private const val MAX_JPEG_BYTES = 1_200_000 // base64 <= 1.6 MB, below the existing host receipt body cap
}
