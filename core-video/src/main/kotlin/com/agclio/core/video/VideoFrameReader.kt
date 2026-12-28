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
import androidx.media3.inspector.frame.FrameExtractor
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
import kotlin.math.abs
import kotlin.math.roundToLong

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
    fun outputTime(actualSourceMs: Long, speed: Float = 1f): Long? =
        actualSourceMs.takeIf { it >= sourceStartMs && it < sourceEndMs }
            ?.let { src ->
                val delta = src - sourceStartMs
                if (abs(speed - 1f) < 1e-4f) {
                    outputStartMs + delta
                } else {
                    outputStartMs + (delta.toDouble() / speed.coerceIn(0.25f, 4f).toDouble()).roundToLong()
                }
            }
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
    val rangeStartMs: Long? = null,
    val rangeEndMs: Long? = null,
    val assetId: String? = null,
) {
    internal val targetSecondaryAsset: MediaAsset?
        get() = assetId?.takeIf { it.isNotBlank() && it != PRIMARY_ASSET_ID }
            ?.let { id -> plan.assets.firstOrNull { it.assetId == id } }

    fun validate(): ClaimedFrameJob {
        require(jobId.isNotBlank() && planId == plan.planId && version == plan.version) {
            "视频取帧任务与剪辑版本不一致"
        }
        val sceneMode = sampling == "scene"
        val maxSamples = if (sceneMode) 48 else 12
        require(samples.isNotEmpty() && samples.size <= maxSamples && frameTimesMs.size == samples.size) {
            "Invalid video contact sheet sample count"
        }
        require(sampling == "nearest" || sampling == "sync" || sceneMode) { "Unknown video sampling mode" }

        val customAssetId = assetId?.takeIf { it.isNotBlank() && it != PRIMARY_ASSET_ID }
        if (customAssetId != null) {
            val asset = plan.assets.firstOrNull { it.assetId == customAssetId }
            require(asset != null && asset.kind != AssetKind.AUDIO && asset.probe.durationMs > 0L) {
                "视频取帧目标素材不存在或不支持抽帧：$customAssetId"
            }
            val dur = asset.probe.durationMs
            if (sceneMode) {
                require(rangeStartMs != null && rangeEndMs != null && rangeStartMs >= 0L &&
                    rangeEndMs > rangeStartMs && rangeEndMs <= dur &&
                    frameTimesMs.all { it >= rangeStartMs && it < rangeEndMs }) {
                    "Asset scene samples do not match the requested source range"
                }
            }
            samples.forEachIndexed { i, sample ->
                require(sample.index == i && frameTimesMs[i] == sample.requestedOutputMs &&
                    sample.requestedOutputMs == sample.requestedSourceMs &&
                    sample.sourceStartMs == 0L && sample.sourceEndMs == dur &&
                    sample.requestedSourceMs in 0L until dur) {
                    "素材取帧时间超出素材有效范围"
                }
            }
            return this
        }

        if (sceneMode) {
            require(rangeStartMs != null && rangeEndMs != null && rangeStartMs >= 0L &&
                rangeEndMs > rangeStartMs && rangeEndMs <= plan.stats.outputDurationMs &&
                frameTimesMs.all { it >= rangeStartMs && it < rangeEndMs }) {
                "Scene samples do not match the requested output range"
            }
        }
        samples.forEachIndexed { i, sample ->
            val seg = plan.keptSegments.firstOrNull {
                it.srcStartMs == sample.sourceStartMs && it.srcEndMs == sample.sourceEndMs &&
                    it.outStartMs == sample.outputStartMs && sample.requestedOutputMs < it.outEndMs
            }
            val sourceMatches = if (seg == null) {
                false
            } else if (abs(seg.speed - 1f) < 1e-4f) {
                sample.outputTime(sample.requestedSourceMs) == sample.requestedOutputMs
            } else {
                val offsetOut = sample.requestedOutputMs - seg.outStartMs
                val scaled = (offsetOut.toDouble() * seg.speed.coerceIn(0.25f, 4f).toDouble()).roundToLong()
                val expectedSource = (seg.srcStartMs + scaled).coerceAtMost((seg.srcEndMs - 1L).coerceAtLeast(seg.srcStartMs))
                sample.requestedSourceMs == expectedSource
            }
            require(sample.index == i && frameTimesMs[i] == sample.requestedOutputMs &&
                sample.requestedOutputMs >= 0 && sample.requestedSourceMs >= sample.sourceStartMs &&
                sample.requestedSourceMs < sample.sourceEndMs && sourceMatches) {
                "视频取帧时间与固定剪辑方案不一致"
            }
        }
        return this
    }
}

/** One Media3 1.11.2 FrameExtractor and one contact sheet, independent of the user's player. */
@OptIn(UnstableApi::class)
internal object VideoFrameReader {
    // One decode for repeated source requests, in ascending source order even when the
    // edited playback order revisits source time. Output mapping remains per original index.
    internal fun decodeOrder(samples: List<VisualSample>): List<Long> =
        samples.map { it.requestedSourceMs }.distinct().sorted()

    suspend fun read(context: Context, spec: ClaimedFrameJob): JSONObject = withContext(Dispatchers.Default) {
        val targetUriRaw = spec.targetSecondaryAsset?.probe?.contentUri ?: spec.plan.probe.contentUri
        val source = withContext(Dispatchers.IO) { VideoSourceAccess.authorized(context, targetUriRaw) }
        val frameBitmaps = Collections.newSetFromMap(IdentityHashMap<Bitmap, Boolean>())
        var extractor: FrameExtractor? = null
        var sheet: Bitmap? = null
        try {
            // Media3 FrameExtractor must be built and accessed from a single application looper.
            // Decoding and GL scaling still execute on Media3's internal worker threads.
            val opened = withContext(Dispatchers.Main.immediate) {
                FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(source))
                    .setSeekParameters(if (spec.sampling == "sync") SeekParameters.CLOSEST_SYNC else SeekParameters.DEFAULT)
                    .setEffects(listOf(
                        Presentation.createForWidthAndHeight(CELL_WIDTH, IMAGE_HEIGHT, Presentation.LAYOUT_SCALE_TO_FIT),
                    ))
                    .build()
                    .also { extractor = it }
            }
            val decoded = mutableMapOf<Long, FrameExtractor.Frame>()
            for (requestedSourceMs in decodeOrder(spec.samples)) {
                val frame = withContext(Dispatchers.Main.immediate) {
                    opened.getFrame(requestedSourceMs).awaitFrame()
                }
                check(frame.presentationTimeMs >= 0 && frame.bitmap.width > 0 && frame.bitmap.height > 0) {
                    "Media3 did not return an actual decoded frame"
                }
                // Media3 may return the same Frame when a seek resolves to the prior position.
                // Hold each returned Bitmap until the extractor is closed, not per iteration.
                frameBitmaps.add(frame.bitmap)
                decoded[requestedSourceMs] = frame
            }
            val speedBySample = spec.samples.associate { s ->
                val seg = spec.plan.keptSegments.firstOrNull {
                    it.srcStartMs == s.sourceStartMs && it.srcEndMs == s.sourceEndMs && it.outStartMs == s.outputStartMs
                }
                s.index to (seg?.speed ?: 1f)
            }
            val scenes = if (spec.sampling == "scene") {
                val signatures = IdentityHashMap<Bitmap, IntArray>()
                val evidence = spec.samples.mapNotNull { sample ->
                    val frame = decoded.getValue(sample.requestedSourceMs)
                    val speed = speedBySample[sample.index] ?: 1f
                    val outputPts = sample.outputTime(frame.presentationTimeMs, speed) ?: return@mapNotNull null
                    VideoSceneAnalyzer.Sample(
                        index = sample.index, sourcePtsMs = frame.presentationTimeMs, outputPtsMs = outputPts,
                        segmentSourceStartMs = sample.sourceStartMs, segmentSourceEndMs = sample.sourceEndMs,
                        segmentOutputStartMs = sample.outputStartMs,
                        signature = signatures.getOrPut(frame.bitmap) { VideoSceneAnalyzer.signature(frame.bitmap) },
                    )
                }
                VideoSceneAnalyzer.analyze(evidence, requireNotNull(spec.rangeStartMs),
                    requireNotNull(spec.rangeEndMs), 12).also {
                    check(it.isNotEmpty()) { "No actual decoded frame in the requested scene ranges" }
                }
            } else null
            val selected = scenes?.let { result ->
                val indices = result.map { it.representativeIndex }.toSet()
                spec.samples.filter { it.index in indices }
            } ?: spec.samples
            val columns = selected.size.coerceAtMost(if (selected.size > 9) 4 else 3)
            val rows = (selected.size + columns - 1) / columns
            val image = Bitmap.createBitmap(columns * CELL_WIDTH, rows * CELL_HEIGHT, Bitmap.Config.ARGB_8888)
            sheet = image
            val canvas = Canvas(image).apply { drawColor(Color.rgb(21, 21, 21)) }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val jsonFrames = JSONArray()
            for ((position, sample) in selected.withIndex()) {
                val frame = decoded.getValue(sample.requestedSourceMs)
                val x = (position % columns) * CELL_WIDTH
                val y = (position / columns) * CELL_HEIGHT
                canvas.drawBitmap(frame.bitmap, null, Rect(x, y, x + CELL_WIDTH, y + IMAGE_HEIGHT), paint)
                val actualSource = frame.presentationTimeMs
                val speed = speedBySample[sample.index] ?: 1f
                val actualOutput = sample.outputTime(actualSource, speed)
                paint.color = Color.WHITE
                paint.textSize = 13f
                canvas.drawText("#${sample.index + 1}  cut req ${stamp(sample.requestedOutputMs)}",
                    x + 6f, y + IMAGE_HEIGHT + 15f, paint)
                canvas.drawText("src ${stamp(actualSource)}  cut ${actualOutput?.let(::stamp) ?: "outside"}",
                    x + 6f, y + IMAGE_HEIGHT + 31f, paint)
                jsonFrames.put(JSONObject().put("index", sample.index)
                    .put("requestedOutputMs", sample.requestedOutputMs)
                    .put("requestedSourceMs", sample.requestedSourceMs).put("actualSourceMs", actualSource)
                    .put("actualOutputMs", actualOutput ?: JSONObject.NULL)
                    .put("x", x).put("y", y).put("width", CELL_WIDTH).put("height", IMAGE_HEIGHT))
            }
            val bytes = jpegUnderBudget(image)
            JSONObject().put("planId", spec.planId).put("version", spec.version)
                .put("mimeType", "image/jpeg").put("imageData", Base64.encodeToString(bytes, Base64.NO_WRAP))
                .put("width", image.width).put("height", image.height).put("sampling", spec.sampling)
                .put("frames", jsonFrames).apply {
                    spec.assetId?.takeIf { it.isNotBlank() && it != PRIMARY_ASSET_ID }?.let { put("assetId", it) }
                    scenes?.let { detected ->
                        put("scenes", JSONArray().apply {
                            for (scene in detected) put(JSONObject().put("startMs", scene.startMs)
                                .put("endMs", scene.endMs).put("representativeIndex", scene.representativeIndex)
                                .put("approximate", scene.approximate))
                        })
                    }
                }
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.Main.immediate) { extractor?.close() }
            } finally {
                frameBitmaps.forEach { it.recycle() }
                sheet?.recycle()
            }
        }
    }

    private suspend fun ListenableFuture<FrameExtractor.Frame>.awaitFrame() =
        suspendCancellableCoroutine<FrameExtractor.Frame> { continuation ->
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
