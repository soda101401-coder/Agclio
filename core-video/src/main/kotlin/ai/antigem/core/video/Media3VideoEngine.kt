package ai.antigem.core.video

import android.content.Context
import android.graphics.Matrix
import android.net.Uri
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
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.io.File
import kotlin.math.abs

/**
 * Hardware-accelerated Android Media3 composition & export engine for Agclio [EditPlan].
 *
 * Key mobile invariants enforced:
 * - Single-pass GPU composition via `Media3 Transformer` (no intermediate `.mov`/PNG bloat).
 * - Conditional OpenGL HDR-to-SDR tone-mapping (`HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL`)
 *   when source media is HDR, with automatic fallback retry to `FORCE_INTERPRET_HDR_AS_SDR`
 *   if a device GL driver fails.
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

        val (rawW, rawH) = when (aspectRatio) {
            AspectRatio.PORTRAIT_9X16 -> {
                val shortSide = targetShort ?: minOf(srcW, 1080)
                shortSide to (shortSide * 16 / 9)
            }
            AspectRatio.LANDSCAPE_16X9 -> {
                val shortSide = targetShort ?: minOf(srcH, 1080)
                (shortSide * 16 / 9) to shortSide
            }
            AspectRatio.SQUARE_1X1 -> {
                val side = targetShort ?: minOf(srcW, srcH, 1080)
                side to side
            }
            AspectRatio.ORIGINAL -> {
                if (targetShort == null) {
                    srcW to srcH
                } else {
                    val minDim = minOf(srcW, srcH)
                    if (minDim <= targetShort) {
                        srcW to srcH
                    } else {
                        val ratio = targetShort.toFloat() / minDim.toFloat()
                        (srcW * ratio).toInt() to (srcH * ratio).toInt()
                    }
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
            val mediaItem = MediaItem.Builder()
                .setUri(sourceUri)
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(seg.srcStartMs)
                        .setEndPositionMs(seg.srcEndMs)
                        .build()
                )
                .build()

            val videoEffects = mutableListOf<Effect>()
            // Apply horizontal reframing prior to crop when converting e.g. 16:9 -> 9:16 with off-center focusX.
            if (horizontalCropSlack > 0.01f && abs(seg.focusX - 0.5f) > 0.01f) {
                val ndcFocusX = (seg.focusX.coerceIn(0f, 1f) * 2f) - 1f
                val shiftX = (-ndcFocusX * horizontalCropSlack).coerceIn(-horizontalCropSlack, horizontalCropSlack)
                val reframeMatrix = Matrix().apply { postTranslate(shiftX, 0f) }
                videoEffects += MatrixTransformation { _ -> reframeMatrix }
            }
            videoEffects += Presentation.createForWidthAndHeight(
                outW,
                outH,
                Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP,
            )
            if (seg.scale > 1.005f) {
                val matrix = buildPunchInMatrix(seg.scale, seg.focusX, seg.focusY)
                videoEffects += MatrixTransformation { _ -> matrix }
            }

            val audioProcessors = mutableListOf<AudioProcessor>()
            if (hasAudio && seg.audioFadeMs > 0) {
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
        val hdrMode = hdrModeOverride ?: if (plan.probe.isHdr) {
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        } else {
            Composition.HDR_MODE_KEEP_HDR
        }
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
    ): Flow<ExportState> = callbackFlow {
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        var transformer: Transformer? = null
        val progressHolder = ProgressHolder()
        var pollRunnable: Runnable? = null
        var retriedHdrFallback = false
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)

        fun launchTransformer(hdrModeOverride: Int?) {
            if (cancelled.get()) return
            runCatching {
                if (outputFile.exists()) outputFile.delete()
                val composition = buildComposition(sourceUri, plan, resolution, hdrModeOverride)
                val listener = object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        pollRunnable?.let(mainHandler::removeCallbacks)
                        val srtFile = if (!srtContent.isNullOrBlank()) {
                            File(outputFile.parentFile, outputFile.nameWithoutExtension + ".srt").also {
                                it.writeText(srtContent, Charsets.UTF_8)
                            }
                        } else {
                            null
                        }
                        trySend(ExportState.Progress(100))
                        trySend(
                            ExportState.Completed(
                                outputFile = outputFile,
                                srtFile = srtFile,
                                durationMs = exportResult.durationMs.takeIf { it > 0 }
                                    ?: plan.stats.outputDurationMs,
                            )
                        )
                        close()
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        pollRunnable?.let(mainHandler::removeCallbacks)
                        if (cancelled.get()) return
                        if (plan.probe.isHdr && !retriedHdrFallback) {
                            retriedHdrFallback = true
                            mainHandler.post {
                                launchTransformer(Composition.HDR_MODE_EXPERIMENTAL_FORCE_INTERPRET_HDR_AS_SDR)
                            }
                            return
                        }
                        trySend(
                            ExportState.Failed(
                                message = exportException.message ?: "视频硬件导出失败",
                                cause = exportException,
                            )
                        )
                        close()
                    }
                }

                val built = Transformer.Builder(appContext)
                    .addListener(listener)
                    .build()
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

        awaitClose {
            cancelled.set(true)
            mainHandler.post {
                pollRunnable?.let(mainHandler::removeCallbacks)
                runCatching { transformer?.cancel() }
                transformer = null
            }
        }
    }
}
