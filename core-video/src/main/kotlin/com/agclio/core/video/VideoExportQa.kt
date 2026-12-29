package com.agclio.core.video

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/**
 * Deterministic post-export mechanical QA verifier.
 *
 * Inspects the rendered container (`MediaExtractor` + `MediaMetadataRetriever`) to catch
 * empty outputs, missing video/audio tracks, or severe timeline truncation before an export
 * receipt is committed to the bridge or presented to the user.
 */
data class VideoExportQaResult(
    val passed: Boolean,
    val fileSizeBytes: Long,
    val actualDurationMs: Long,
    val plannedDurationMs: Long,
    val durationDeltaMs: Long,
    val hasVideoTrack: Boolean,
    val hasAudioTrack: Boolean,
    val warnings: List<String> = emptyList(),
    val failureReason: String? = null,
) {
    fun receipt(): JSONObject = JSONObject()
        .put("passed", passed)
        .put("fileSizeBytes", fileSizeBytes)
        .put("actualDurationMs", actualDurationMs)
        .put("plannedDurationMs", plannedDurationMs)
        .put("durationDeltaMs", durationDeltaMs)
        .put("hasVideoTrack", hasVideoTrack)
        .put("hasAudioTrack", hasAudioTrack)
        .apply {
            if (warnings.isNotEmpty()) {
                put("warnings", JSONArray(warnings))
            }
        }
}

object VideoExportQa {
    /**
     * Evaluates observed container properties against [plan] without touching Android media APIs.
     * Exposed as a pure function for deterministic JVM unit testing.
     */
    fun evaluate(
        plan: EditPlan,
        fileSizeBytes: Long,
        actualDurationMs: Long,
        hasVideoTrack: Boolean,
        hasAudioTrack: Boolean,
    ): VideoExportQaResult {
        val plannedMs = plan.stats.outputDurationMs.coerceAtLeast(
            plan.keptSegments.maxOfOrNull { it.outEndMs } ?: 0L,
        )
        val deltaMs = actualDurationMs - plannedMs
        val warnings = mutableListOf<String>()

        if (fileSizeBytes <= 0L) {
            return VideoExportQaResult(
                passed = false,
                fileSizeBytes = fileSizeBytes,
                actualDurationMs = actualDurationMs,
                plannedDurationMs = plannedMs,
                durationDeltaMs = deltaMs,
                hasVideoTrack = hasVideoTrack,
                hasAudioTrack = hasAudioTrack,
                failureReason = "导出文件为空或不存在",
            )
        }
        if (actualDurationMs <= 0L) {
            return VideoExportQaResult(
                passed = false,
                fileSizeBytes = fileSizeBytes,
                actualDurationMs = actualDurationMs,
                plannedDurationMs = plannedMs,
                durationDeltaMs = deltaMs,
                hasVideoTrack = hasVideoTrack,
                hasAudioTrack = hasAudioTrack,
                failureReason = "导出文件没有可核验的有效时长",
            )
        }
        if (!hasVideoTrack) {
            return VideoExportQaResult(
                passed = false,
                fileSizeBytes = fileSizeBytes,
                actualDurationMs = actualDurationMs,
                plannedDurationMs = plannedMs,
                durationDeltaMs = deltaMs,
                hasVideoTrack = false,
                hasAudioTrack = hasAudioTrack,
                failureReason = "导出文件缺少视频轨",
            )
        }

        val expectsAudio = expectsAudioTrack(plan)
        if (expectsAudio && !hasAudioTrack) {
            return VideoExportQaResult(
                passed = false,
                fileSizeBytes = fileSizeBytes,
                actualDurationMs = actualDurationMs,
                plannedDurationMs = plannedMs,
                durationDeltaMs = deltaMs,
                hasVideoTrack = hasVideoTrack,
                hasAudioTrack = false,
                failureReason = "剪辑方案包含有效音轨，但导出文件缺少音频轨",
            )
        }

        if (plannedMs > 0L) {
            val hardToleranceMs = maxOf(1_500L, (plannedMs * 0.25).toLong())
            if (abs(deltaMs) > hardToleranceMs) {
                return VideoExportQaResult(
                    passed = false,
                    fileSizeBytes = fileSizeBytes,
                    actualDurationMs = actualDurationMs,
                    plannedDurationMs = plannedMs,
                    durationDeltaMs = deltaMs,
                    hasVideoTrack = hasVideoTrack,
                    hasAudioTrack = hasAudioTrack,
                    failureReason = "导出时长偏差过大（实测 ${actualDurationMs}ms vs 规划 ${plannedMs}ms）",
                )
            }
            if (abs(deltaMs) > 500L) {
                warnings += "导出时长与规划存在轻微偏差（${deltaMs}ms）"
            }
        }

        return VideoExportQaResult(
            passed = true,
            fileSizeBytes = fileSizeBytes,
            actualDurationMs = actualDurationMs,
            plannedDurationMs = plannedMs,
            durationDeltaMs = deltaMs,
            hasVideoTrack = hasVideoTrack,
            hasAudioTrack = hasAudioTrack,
            warnings = warnings,
        )
    }

    internal fun expectsAudioTrack(plan: EditPlan): Boolean {
        val assetAudioMap = plan.assets.associate { it.assetId to it.probe.hasAudio }
        val mainTrackHasAudio = plan.keptSegments.any { seg ->
            val assetHasAudio = if (seg.isPrimaryAsset) plan.probe.hasAudio else (assetAudioMap[seg.assetId] ?: false)
            assetHasAudio && !seg.muted && !seg.audioDetached && seg.volume > 0.01f
        }
        val extraAudioHasTrack = plan.audioTracks.any { it.volume > 0.01f }
        val pipAudio = plan.pipTracks.any { !it.muted && it.volume > 0.01f && assetAudioMap[it.assetId] == true }
        return mainTrackHasAudio || extraAudioHasTrack || pipAudio
    }

    /**
     * Inspects [outputFile] on disk via `MediaExtractor` + `MediaMetadataRetriever` and
     * returns a structured [VideoExportQaResult].
     */
    fun inspect(outputFile: File, plan: EditPlan, reportedDurationMs: Long): VideoExportQaResult {
        val sizeBytes = if (outputFile.isFile) outputFile.length() else 0L
        if (sizeBytes <= 0L) {
            return evaluate(plan, 0L, 0L, hasVideoTrack = false, hasAudioTrack = false)
        }

        var hasVideo = false
        var hasAudio = false
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(outputFile.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) hasVideo = true
                if (mime.startsWith("audio/")) hasAudio = true
            }
        } catch (_: Exception) {
            // Fall through with observed track flags; fail closed if video track is missing.
        } finally {
            runCatching { extractor.release() }
        }

        var containerDurationMs = 0L
        val observations = mutableListOf<String>()
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(outputFile.absolutePath)
            containerDurationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            if (containerDurationMs > 0L) {
                runCatching { sampleFrames(retriever, containerDurationMs, observations) }
                    .onFailure { observations += "无法完成画面抽检，请查看成片" }
            }
        } catch (_: Exception) {
            containerDurationMs = 0L
        } finally {
            runCatching { retriever.release() }
        }

        val actualDurationMs = if (containerDurationMs > 0L) containerDurationMs else reportedDurationMs
        val result = evaluate(
            plan = plan,
            fileSizeBytes = sizeBytes,
            actualDurationMs = actualDurationMs,
            hasVideoTrack = hasVideo,
            hasAudioTrack = hasAudio,
        )

        return result.copy(warnings = result.warnings + observations + plan.stats.warnings)
    }

    /** Sparse warnings are review hints. Fades, stills and static title cards can be intentional. */
    private fun sampleFrames(reader: MediaMetadataRetriever, duration: Long, notes: MutableList<String>) {
        var prior: IntArray? = null
        var repeat = 0
        val count = (duration / 500).coerceIn(1, 8).toInt()
        for (i in 0 until count) {
            val ms = duration * (2 * i + 1) / (2 * count)
            val image = reader.getScaledFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST, 96, 96)
            if (image == null) {
                notes += "${ms}ms 附近无法解码，请复查"
                continue
            }
            val pixels = try { VideoSceneAnalyzer.signature(image) } finally { image.recycle() }
            if (pixels.all { (it and 255) < 12 && (it shr 8 and 255) < 12 && (it shr 16 and 255) < 12 }) {
                notes += "${ms}ms 附近抽样接近黑屏，请复查"
            }
            repeat = if (prior?.contentEquals(pixels) == true) repeat + 1 else 0
            if (repeat == 2) notes += "${ms}ms 前连续三个抽样画面相同，请检查静帧"
            prior = pixels
        }
    }
}
