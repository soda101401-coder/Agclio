package com.agclio.core.video

import android.content.Context
import android.graphics.Matrix
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import java.io.File
import kotlin.math.abs

/**
 * Hardware-accelerated Android Media3 composition & export engine for Agclio [EditPlan].
 *
 * Key mobile invariants enforced:
 * - Single-pass GPU composition via `Media3 Transformer` (no intermediate `.mov`/PNG bloat).
 * - Source-quality exports keep HDR when the native encoder supports it; compatible presets
 *   use real SDR tone mapping. Never reinterpret HDR transfer metadata as SDR.
 * - Eye-line anchored punch-in zoom & `focusX` horizontal reframing clamped to frame bounds.
 * - Safe handling of silent/no-audio recordings (`removeAudio = !plan.probe.hasAudio`).
 * - Sample-accurate [DeclickAudioProcessor] at cut boundaries + tight-cropped [CaptionBitmapOverlay].
 */
@OptIn(UnstableApi::class)
object Media3VideoEngine {

    /** Shared sentinel returned by [nextPreviewJumpTargetMs] when playhead passes the final kept segment. */
    const val PREVIEW_END_SENTINEL: Long = -1L

    enum class ExportResolution(val shortSidePx: Int?) {
        P720(720),
        P1080(1080),
        SOURCE(null),
    }

    sealed interface ExportState {
        data object Preparing : ExportState
        data class Progress(val percent: Int) : ExportState {
            val fraction: Float get() = percent.coerceIn(0, 100) / 100f
        }
        data class Completed(
            val outputFile: File,
            val srtFile: File? = null,
            val durationMs: Long,
            val quality: VideoExportQuality? = null,
        ) : ExportState
        data class Failed(val message: String, val cause: Throwable? = null) : ExportState
    }

    /**
     * Computes target `(width, height)` aligned to even pixel dimensions for H.264/HEVC encoders.
     */
    fun resolveOutputDimensions(
        probe: MediaProbe,
        aspectRatio: AspectRatio,
        resolution: ExportResolution,
    ): Pair<Int, Int> {
        val srcW = probe.width.coerceAtLeast(2)
        val srcH = probe.height.coerceAtLeast(2)
        val targetShort = resolution.shortSidePx

        // Source means the largest in-source crop for the chosen aspect, never a hidden 1080p
        // ceiling or an upscale caused by changing orientation. Explicit resolution presets retain
        // their existing requested canvas dimensions.
        val (rawW, rawH) = when (aspectRatio) {
            AspectRatio.PORTRAIT_9X16 -> targetShort?.let { it to (it * 16 / 9) }
                ?: (minOf(srcW.toLong(), srcH.toLong() * 9 / 16).toInt() to
                    minOf(srcH.toLong(), srcW.toLong() * 16 / 9).toInt())
            AspectRatio.LANDSCAPE_16X9 -> targetShort?.let { (it * 16 / 9) to it }
                ?: (minOf(srcW.toLong(), srcH.toLong() * 16 / 9).toInt() to
                    minOf(srcH.toLong(), srcW.toLong() * 9 / 16).toInt())
            AspectRatio.SQUARE_1X1 -> (targetShort ?: minOf(srcW, srcH)).let { it to it }
            AspectRatio.ORIGINAL -> {
                val minDim = minOf(srcW, srcH)
                if (targetShort == null || minDim <= targetShort) {
                    srcW to srcH
                } else {
                    (srcW.toLong() * targetShort / minDim).toInt() to
                        (srcH.toLong() * targetShort / minDim).toInt()
                }
            }
        }
        val evenW = (rawW / 2) * 2
        val evenH = (rawH / 2) * 2
        return evenW.coerceAtLeast(2) to evenH.coerceAtLeast(2)
    }

    /**
     * Maps a source playback timestamp (`srcMs`) to the next valid kept segment.
     *
     * Returns `null` if `srcMs` is already inside a kept segment, the target `srcStartMs`
     * to jump to, or [PREVIEW_END_SENTINEL] (`-1L`) when past the final kept segment.
     */
    fun nextPreviewJumpTargetMs(plan: EditPlan, currentSrcMs: Long): Long? {
        val segs = plan.keptSegments
        if (segs.isEmpty()) return PREVIEW_END_SENTINEL
        for (seg in segs) {
            if (currentSrcMs < seg.srcStartMs) return seg.srcStartMs
            if (currentSrcMs in seg.srcStartMs..seg.srcEndMs) return null
        }
        return PREVIEW_END_SENTINEL
    }

    /**
     * Builds a GPU matrix transformation that zooms by [scale] anchored around normalized
     * `(focusX, focusY)` (where `focusY = 0.38` keeps the speaker's eye line steady) and clamps
     * NDC translation to `±(scale - 1)` so black edges can never appear.
     */
    internal fun buildPunchInMatrix(scale: Float, focusX: Float, focusY: Float): Matrix {
        val s = scale.coerceIn(1.0f, 1.25f)
        val maxShift = (s - 1.0f).coerceAtLeast(0f)
        // Media3 NDC: x in [-1, 1] left->right, y in [-1, 1] bottom->top.
        val ndcFocusX = (focusX.coerceIn(0f, 1f) * 2f) - 1f
        val ndcFocusY = 1f - (focusY.coerceIn(0f, 1f) * 2f)
        val tx = (-(s - 1f) * ndcFocusX).coerceIn(-maxShift, maxShift)
        val ty = (-(s - 1f) * ndcFocusY).coerceIn(-maxShift, maxShift)
        return Matrix().apply {
            postScale(s, s)
            postTranslate(tx, ty)
        }
    }

    /**
     * Builds a Media3 [Composition] representing [plan] for single-pass hardware export.
     */
    fun buildComposition(
        sourceUri: Uri,
        plan: EditPlan,
        resolution: ExportResolution = ExportResolution.P1080,
        hdrModeOverride: Int? = null,
    ): Composition {
        require(plan.keptSegments.isNotEmpty()) { "EditPlan has no kept segments to export." }

        val (outW, outH) = resolveOutputDimensions(plan.probe, plan.aspectRatio, resolution)
        val hasAudio = plan.probe.hasAudio
        val srcRatio = plan.probe.width.coerceAtLeast(1).toFloat() / plan.probe.height.coerceAtLeast(1).toFloat()
        val dstRatio = outW.toFloat() / outH.toFloat()
        val horizontalCropSlack = if (srcRatio > dstRatio * 1.02f) {
            (srcRatio / dstRatio) - 1f
        } else {
            0f
        }

        val editedItems = plan.keptSegments.mapIndexed { idx, seg ->
            val clipping = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(seg.srcStartMs)
            // A kept natural tail must not become a finite end trim: reordered reference
            // frames at a finite end position can leak through the native transmux route.
            if (seg.srcEndMs < plan.probe.durationMs) clipping.setEndPositionMs(seg.srcEndMs)
            val mediaItem = MediaItem.Builder()
                .setUri(sourceUri)
                .setClippingConfiguration(clipping.build())
                .build()

            val videoEffects = mutableListOf<Effect>()
            // Apply horizontal reframing prior to crop when converting e.g. 16:9 -> 9:16 with off-center focusX.
            if (horizontalCropSlack > 0.01f && abs(seg.focusX - 0.5f) > 0.01f) {
                val ndcFocusX = (seg.focusX.coerceIn(0f, 1f) * 2f) - 1f
                val shiftX = (-ndcFocusX * horizontalCropSlack).coerceIn(-horizontalCropSlack, horizontalCropSlack)
                val reframeMatrix = Matrix().apply { postTranslate(shiftX, 0f) }
                videoEffects += MatrixTransformation { _ -> reframeMatrix }
            }
            if (outW != plan.probe.width || outH != plan.probe.height) {
                videoEffects += Presentation.createForWidthAndHeight(
                    outW, outH, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP,
                )
            }
            if (seg.scale > 1.005f) {
                val matrix = buildPunchInMatrix(seg.scale, seg.focusX, seg.focusY)
                videoEffects += MatrixTransformation { _ -> matrix }
            }

            val audioProcessors = mutableListOf<AudioProcessor>()
            if (hasAudio && seg.audioFadeMs > 0 && plan.keptSegments.size > 1) {
                audioProcessors += DeclickAudioProcessor(
                    segmentDurationMs = seg.durationMs,
                    fadeMs = seg.audioFadeMs,
                    fadeIn = idx > 0,
                    fadeOut = idx < plan.keptSegments.lastIndex,
                )
            }

            EditedMediaItem.Builder(mediaItem)
                .setRemoveAudio(!hasAudio)
                .setEffects(Effects(audioProcessors, videoEffects))
                .build()
        }

        val sequence = EditedMediaItemSequence.Builder(editedItems).build()
        val globalVideoEffects = mutableListOf<Effect>()
        if (plan.captionPreset != CaptionPreset.OFF && plan.captions.isNotEmpty()) {
            val captionOverlay = CaptionBitmapOverlay(
                frameWidth = outW,
                frameHeight = outH,
                preset = plan.captionPreset,
                safeZone = plan.safeZone,
                captions = plan.captions,
            )
            globalVideoEffects += OverlayEffect(listOf(captionOverlay))
        }

        val builder = Composition.Builder(listOf(sequence))
            .setEffects(Effects(emptyList(), globalVideoEffects))
        val hdrMode = hdrModeOverride ?: VideoExportPolicy.forPlan(plan, resolution).hdrMode
        builder.setHdrMode(hdrMode)
        return builder.build()
    }

    /**
     * Exports [plan] to [outputFile] using Media3 hardware `Transformer`, emitting progress updates.
     */
    fun exportPlan(
        context: Context,
        sourceUri: Uri,
        plan: EditPlan,
        outputFile: File,
        resolution: ExportResolution = ExportResolution.P1080,
        srtContent: String? = null,
    ): Flow<ExportState> = callbackFlow<ExportState> {
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        var transformer: Transformer? = null
        val progressHolder = ProgressHolder()
        var pollRunnable: Runnable? = null
        val policy = VideoExportPolicy.forPlan(plan, resolution)
        var terminal = false
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)

        fun launchTransformer(hdrModeOverride: Int?) {
            if (cancelled.get()) return
            runCatching {
                if (outputFile.exists()) outputFile.delete()
                val composition = buildComposition(sourceUri, plan, resolution, hdrModeOverride)
                val listener = object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        pollRunnable?.let(mainHandler::removeCallbacks)
                        if (cancelled.get()) return
                        terminal = true
                        try {
                            check(outputFile.isFile && outputFile.length() > 0L) { "导出未生成有效文件" }
                            val srtFile = if (!srtContent.isNullOrBlank()) {
                                File(outputFile.parentFile, outputFile.nameWithoutExtension + ".srt").also {
                                    it.writeText(srtContent, Charsets.UTF_8)
                                }
                            } else null
                            trySend(ExportState.Progress(100))
                            trySend(ExportState.Completed(outputFile, srtFile, exportResult.durationMs,
                                VideoExportQuality.from(exportResult)))
                        } catch (failure: Exception) {
                            trySend(ExportState.Failed(failure.message ?: "保存导出失败", failure))
                        }
                        close()
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        pollRunnable?.let(mainHandler::removeCallbacks)
                        if (cancelled.get()) return
                        terminal = true
                        trySend(
                            ExportState.Failed(
                                message = exportException.message ?: "视频硬件导出失败",
                                cause = exportException,
                            )
                        )
                        close()
                    }
                }

                val builder = Transformer.Builder(appContext).addListener(listener)
                if (policy.forceVideoEncoding) {
                    // A single finite end trim needs the decoded frame-discard path, not
                    // sample copy; default multi-segment composition already re-encodes.
                    val encoder = DefaultEncoderFactory.Builder(appContext).build()
                    builder.setEncoderFactory(object : Codec.EncoderFactory by encoder {
                        override fun videoNeedsEncoding(): Boolean = true
                    })
                } else if (policy.optimizeStartTrim) {
                    // Native optimizer verifies single MP4 input and compatible formats itself.
                    builder.experimentalSetTrimOptimizationEnabled(true)
                }
                val built = builder.build()
                transformer = built
                built.start(composition, outputFile.absolutePath)

                val poller = object : Runnable {
                    override fun run() {
                        val active = transformer ?: return
                        val state = active.getProgress(progressHolder)
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            trySend(ExportState.Progress(progressHolder.progress.coerceIn(0, 99)))
                        }
                        mainHandler.postDelayed(this, 200L)
                    }
                }
                pollRunnable = poller
                mainHandler.postDelayed(poller, 200L)
            }.onFailure { err ->
                trySend(ExportState.Failed(err.message ?: "初始化导出管线失败", err))
                close()
            }
        }

        mainHandler.post { launchTransformer(hdrModeOverride = null) }

        try {
            awaitClose { cancelled.set(true) }
        } finally {
            // Media3 must be cancelled on its application looper before the owner can clean up output.
            cancelled.set(true)
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                pollRunnable?.let(mainHandler::removeCallbacks)
                if (!terminal) runCatching { transformer?.cancel() }
                transformer = null
            }
        }
    }.map { state ->
        if (state is ExportState.Completed && state.durationMs <= 0) {
            val duration = withContext(Dispatchers.IO) { readOutputDurationMs(state.outputFile) }
            if (duration > 0) state.copy(durationMs = duration)
            else ExportState.Failed("导出文件没有可核验的时长")
        } else state
    }

    private fun readOutputDurationMs(file: File): Long {
        val metadata = MediaMetadataRetriever()
        return try {
            metadata.setDataSource(file.absolutePath)
            metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally { metadata.release() }
    }
}
