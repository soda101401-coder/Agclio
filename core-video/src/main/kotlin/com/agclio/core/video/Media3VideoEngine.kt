package com.agclio.core.video

import android.content.Context
import android.graphics.Matrix
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.effect.Crop
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbMatrix
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Hardware-accelerated Android Media3 `1.11.2` multi-track composition & export engine
 * for Agclio [EditPlan].
 *
 * Key mobile invariants enforced:
 * - Single-pass GPU composition via `Media3 Transformer` (no intermediate `.mov`/PNG bloat).
 * - Multi-asset & audio-decoupled B-roll: Track 0 stays a single video sequence (preventing
 *   concurrent hardware decoder exhaustion), while `DetachedVoice`, looping `BGM`, `Voiceover`,
 *   and `SFX` run on independent audio-only `EditedMediaItemSequence`s.
 * - Source-quality exports keep HDR when the native encoder supports it; compatible presets
 *   use real SDR tone mapping. Never reinterpret HDR transfer metadata as SDR.
 * - Per-clip speed (`SpeedProvider`), color grading (`Brightness`/`Contrast`/`HslAdjustment`),
 *   dip-to-black transitions (`RgbMatrix`), eye-line punch-in, and rotation.
 * - Sample-accurate [DeclickAudioProcessor] at cut boundaries, [GainAndDuckingAudioProcessor]
 *   for clip gain & BGM speech-window sidechain ducking, plus tight-cropped [TitleOverlay]
 *   and [CaptionBitmapOverlay] inside a single `OverlayEffect`.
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
            val qa: VideoExportQaResult? = null,
            val interpolatedFrames: Int? = null,
        ) : ExportState
        data class Failed(val message: String, val cause: Throwable? = null) : ExportState
    }

    /** GPU dip-to-black fade-in / fade-out matrix along a clip's presentation timeline. */
    private class FadeBlackRgbMatrix(
        private val clipDurationUs: Long,
        private val fadeInUs: Long,
        private val fadeOutUs: Long,
    ) : RgbMatrix {
        override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
            var factor = 1f
            if (fadeInUs > 0L && presentationTimeUs < fadeInUs) {
                factor = minOf(factor, (presentationTimeUs.toFloat() / fadeInUs.toFloat()).coerceIn(0f, 1f))
            }
            if (fadeOutUs > 0L && clipDurationUs > 0L) {
                val remaining = clipDurationUs - presentationTimeUs
                if (remaining < fadeOutUs) {
                    factor = minOf(factor, (remaining.toFloat() / fadeOutUs.toFloat()).coerceIn(0f, 1f))
                }
            }
            return floatArrayOf(
                factor, 0f, 0f, 0f,
                0f, factor, 0f, 0f,
                0f, 0f, factor, 0f,
                0f, 0f, 0f, 1f,
            )
        }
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
        val s = scale.coerceIn(0.5f, 3.0f)
        if (s <= 1.0f) {
            // Zoom-out: keep frame centered inside the target canvas without off-center drift.
            return Matrix().apply { postScale(s, s) }
        }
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
     * Builds a fast 720p WYSIWYG [Composition] for live `CompositionPlayer` preview
     * (disables heavy RIFE frame interpolation while keeping all GPU looks, transitions,
     * masks, PiP, stickers, bilingual captions, and audio mixes identical to export).
     */
    fun buildPreviewComposition(
        sourceUri: Uri,
        plan: EditPlan,
        context: Context,
        assetUris: Map<String, Uri> = emptyMap(),
        onCaptionOverlay: ((CaptionBitmapOverlay) -> Unit)? = null,
    ): Composition = buildComposition(
        onCaptionOverlay = onCaptionOverlay,
        sourceUri = sourceUri,
        plan = plan,
        resolution = ExportResolution.P720,
        assetUris = assetUris,
        context = context,
        interpolationModel = null,
        previewDurations = true,
    )

    /**
     * Builds a live-updatable 720p WYSIWYG [LivePreviewComposition] for `CompositionPlayer`,
     * attaching per-segment [BeautyAndColorGlEffect] and global [CaptionBitmapOverlay] handles
     * so pro-color/beauty sliders and caption edits hot-update without calling `prepare()`.
     */
    fun buildLivePreviewComposition(
        sourceUri: Uri,
        plan: EditPlan,
        context: Context,
        assetUris: Map<String, Uri> = emptyMap(),
    ): LivePreviewComposition {
        val collector = LivePreviewCollector()
        val composition = buildCompositionInternal(
            sourceUri = sourceUri,
            plan = plan,
            resolution = ExportResolution.P720,
            assetUris = assetUris,
            context = context,
            interpolationModel = null,
            previewDurations = true,
            livePreviewCollector = collector,
        )
        return LivePreviewComposition(
            composition = composition,
            liveHandle = collector.buildHandle(plan),
        )
    }

    /**
     * Builds a Media3 `1.11.2` [Composition] representing [plan] for single-pass hardware export
     * (and WYSIWYG `CompositionPlayer` preview).
     */
    fun buildComposition(
        sourceUri: Uri,
        plan: EditPlan,
        resolution: ExportResolution = ExportResolution.P1080,
        hdrModeOverride: Int? = null,
        assetUris: Map<String, Uri> = emptyMap(),
        context: Context? = null,
        interpolationModel: File? = null,
        interpolatedFrames: AtomicInteger = AtomicInteger(),
        previewDurations: Boolean = false,
        onCaptionOverlay: ((CaptionBitmapOverlay) -> Unit)? = null,
    ): Composition = buildCompositionInternal(
        sourceUri = sourceUri,
        plan = plan,
        resolution = resolution,
        hdrModeOverride = hdrModeOverride,
        assetUris = assetUris,
        context = context,
        interpolationModel = interpolationModel,
        interpolatedFrames = interpolatedFrames,
        previewDurations = previewDurations,
        onCaptionOverlay = onCaptionOverlay,
        livePreviewCollector = null,
    )

    private fun buildCompositionInternal(
        sourceUri: Uri,
        plan: EditPlan,
        resolution: ExportResolution = ExportResolution.P1080,
        hdrModeOverride: Int? = null,
        assetUris: Map<String, Uri> = emptyMap(),
        context: Context? = null,
        interpolationModel: File? = null,
        interpolatedFrames: AtomicInteger = AtomicInteger(),
        previewDurations: Boolean = false,
        onCaptionOverlay: ((CaptionBitmapOverlay) -> Unit)? = null,
        livePreviewCollector: LivePreviewCollector? = null,
    ): Composition {
        require(plan.keptSegments.isNotEmpty()) { "EditPlan has no kept segments to export." }

        val (outW, outH) = resolveOutputDimensions(plan.probe, plan.aspectRatio, resolution)
        val cellW = if (plan.canvasLayout == CanvasLayout.REPEAT_HORIZONTAL) (outW / 4 * 2).coerceAtLeast(2) else outW
        val cellH = when (plan.canvasLayout) {
            CanvasLayout.REPEAT_VERTICAL, CanvasLayout.CENTER_BAND -> (outH / 4 * 2).coerceAtLeast(2)
            else -> outH
        }
        val assetsById = plan.assets.associateBy { it.assetId }
        val resolvedUris = buildMap<String, Uri> {
            put(PRIMARY_ASSET_ID, sourceUri)
            for (asset in plan.assets) {
                asset.probe.contentUri?.takeIf { it.isNotBlank() }?.let { raw ->
                    putIfAbsent(asset.assetId, Uri.parse(raw))
                }
            }
            putAll(assetUris)
        }

        val targetFps = plan.probe.fps.coerceIn(15f, 60f).roundToInt()
        var mainSequenceHasAudio = false

        val editedItems = plan.keptSegments.mapIndexed { idx, seg ->
            val asset = assetsById[seg.assetId]
            val assetProbe = if (seg.isPrimaryAsset) plan.probe else (asset?.probe ?: plan.probe)
            val assetKind = if (seg.isPrimaryAsset) AssetKind.VIDEO else (asset?.kind ?: AssetKind.VIDEO)
            val segUri = if (seg.isPrimaryAsset) {
                sourceUri
            } else {
                resolvedUris[seg.assetId]
                    ?: throw IllegalStateException("找不到素材 ${seg.assetId} 的本地文件地址")
            }

            val mediaItem = if (assetKind == AssetKind.IMAGE) {
                MediaItem.Builder().setUri(segUri).setImageDurationMs(seg.outputDurationMs).build()
            } else {
                val clipping = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(seg.srcStartMs)
                // A kept natural tail must not become a finite end trim: reordered reference
                // frames at a finite end position can leak through the native transmux route.
                if (seg.srcEndMs < assetProbe.durationMs) clipping.setEndPositionMs(seg.srcEndMs)
                MediaItem.Builder()
                    .setUri(segUri)
                    .setClippingConfiguration(clipping.build())
                    .build()
            }

            val videoEffects = mutableListOf<Effect>()
            val srcRatio = assetProbe.width.coerceAtLeast(1).toFloat() / assetProbe.height.coerceAtLeast(1).toFloat()
            val dstRatio = cellW.toFloat() / cellH.toFloat()
            val horizontalCropSlack = if (srcRatio > dstRatio * 1.02f) (srcRatio / dstRatio) - 1f else 0f

            if (seg.rotationDegrees % 360 != 0 || seg.flipHorizontal || seg.flipVertical) {
                videoEffects += ScaleAndRotateTransformation.Builder()
                    .setScale(
                        if (seg.flipHorizontal) -1f else 1f,
                        if (seg.flipVertical) -1f else 1f,
                    )
                    .setRotationDegrees(seg.rotationDegrees.toFloat())
                    .build()
            }
            // Free-region crop (normalized [left, top, right, bottom] -> Media3 NDC [left, right, bottom, top])
            val cropRect = seg.cropRect
            val panConsumedPreCrop = cropRect != null &&
                seg.cropFitMode == CropFitMode.FILL &&
                seg.keyframes.any { abs(it.translateX) > 1e-4f || abs(it.translateY) > 1e-4f }
            if (panConsumedPreCrop && cropRect != null) {
                videoEffects += PreCropPanMatrixTransformation(cropRect, seg.keyframes)
            }
            if (cropRect != null) {
                val ndcLeft = (cropRect.left.coerceIn(0f, 0.95f) * 2f) - 1f
                val ndcRight = (cropRect.right.coerceIn(cropRect.left + 0.05f, 1f) * 2f) - 1f
                val ndcTop = 1f - (cropRect.top.coerceIn(0f, 0.95f) * 2f)
                val ndcBottom = 1f - (cropRect.bottom.coerceIn(cropRect.top + 0.05f, 1f) * 2f)
                videoEffects += Crop(ndcLeft, ndcRight, ndcBottom, ndcTop)
            }
            // Apply horizontal reframing prior to crop when converting e.g. 16:9 -> 9:16 with off-center focusX.
            if (cropRect == null && horizontalCropSlack > 0.01f && abs(seg.focusX - 0.5f) > 0.01f) {
                val ndcFocusX = (seg.focusX.coerceIn(0f, 1f) * 2f) - 1f
                val shiftX = (-ndcFocusX * horizontalCropSlack).coerceIn(-horizontalCropSlack, horizontalCropSlack)
                val reframeMatrix = Matrix().apply { postTranslate(shiftX, 0f) }
                videoEffects += MatrixTransformation { _ -> reframeMatrix }
            }
            val useFitLetterbox = seg.cropFitMode == CropFitMode.PAD_BLACK ||
                seg.cropFitMode == CropFitMode.BLUR_BG
            val presentationLayout = if (useFitLetterbox) {
                Presentation.LAYOUT_SCALE_TO_FIT
            } else {
                Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
            }
            videoEffects += Presentation.createForWidthAndHeight(cellW, cellH, presentationLayout)
            if (abs(seg.scale - 1f) > 0.005f) {
                val matrix = buildPunchInMatrix(seg.scale, seg.focusX, seg.focusY)
                videoEffects += MatrixTransformation { _ -> matrix }
            }

            // Unified transform keyframes + short-form motion effects
            val hasMotionEffects = seg.effects.any {
                it.kind == VisualEffectKind.ZOOM_PUNCH ||
                    it.kind == VisualEffectKind.SHAKE ||
                    it.kind == VisualEffectKind.HEARTBEAT ||
                    it.kind == VisualEffectKind.MICRO_SHAKE
            }
            if (seg.keyframes.isNotEmpty() || hasMotionEffects) {
                videoEffects += ClipMotionMatrixTransformation(
                    keyframes = seg.keyframes,
                    effects = seg.effects,
                    outputAspect = dstRatio,
                    applyKeyframeTranslation = !panConsumedPreCrop,
                )
            }

            val sharpWindowForBlurBg = if (seg.cropFitMode == CropFitMode.BLUR_BG) {
                val croppedW = (cropRect?.let { (it.right - it.left).coerceIn(0.05f, 1f) } ?: 1f) *
                    assetProbe.width.coerceAtLeast(1).toFloat()
                val croppedH = (cropRect?.let { (it.bottom - it.top).coerceIn(0.05f, 1f) } ?: 1f) *
                    assetProbe.height.coerceAtLeast(1).toFloat()
                val contentRatio = (croppedW / croppedH).coerceIn(0.1f, 10f)
                if (contentRatio > dstRatio + 1e-3f) {
                    val hFrac = (dstRatio / contentRatio).coerceIn(0.1f, 1f)
                    val top = (1f - hFrac) * 0.5f
                    CropRect(0f, top, 1f, 1f - top)
                } else if (dstRatio > contentRatio + 1e-3f) {
                    val wFrac = (contentRatio / dstRatio).coerceIn(0.1f, 1f)
                    val left = (1f - wFrac) * 0.5f
                    CropRect(left, 0f, 1f - left, 1f)
                } else {
                    CropRect(0f, 0f, 1f, 1f)
                }
            } else {
                null
            }
            appendClipVisualLookEffects(
                seg = seg,
                videoEffects = videoEffects,
                sharpWindowForBlurBg = sharpWindowForBlurBg,
                liveBeautyCollector = livePreviewCollector?.segmentBeautyEffects,
            )

            // Per-clip dip-to-black & flash-white transitions
            val clipDurUs = seg.outputDurationMs.coerceAtLeast(1L) * 1000L
            val fadeInUs = if (seg.transitionIn?.kind == TransitionKind.FADE_BLACK) {
                seg.transitionIn.durationMs.coerceIn(50, 2000).toLong() * 1000L
            } else 0L
            val fadeOutUs = if (seg.transitionOut?.kind == TransitionKind.FADE_BLACK) {
                seg.transitionOut.durationMs.coerceIn(50, 2000).toLong() * 1000L
            } else 0L
            if (fadeInUs > 0L || fadeOutUs > 0L) {
                videoEffects += FadeBlackRgbMatrix(clipDurUs, fadeInUs, fadeOutUs)
            }
            val flashInUs = if (seg.transitionIn?.kind == TransitionKind.FLASH_WHITE) {
                seg.transitionIn.durationMs.coerceIn(50, 2000).toLong() * 1000L
            } else 0L
            val flashOutUs = if (seg.transitionOut?.kind == TransitionKind.FLASH_WHITE) {
                seg.transitionOut.durationMs.coerceIn(50, 2000).toLong() * 1000L
            } else 0L
            if (flashInUs > 0L || flashOutUs > 0L) {
                videoEffects += FlashWhiteRgbMatrix(clipDurUs, flashInUs, flashOutUs)
            }
            fun isShaderTransition(k: TransitionKind?): Boolean =
                k != null && k != TransitionKind.NONE && k != TransitionKind.FADE_BLACK && k != TransitionKind.FLASH_WHITE
            val shaderInKind = seg.transitionIn?.kind?.takeIf(::isShaderTransition) ?: TransitionKind.NONE
            val shaderInUs = if (shaderInKind != TransitionKind.NONE) {
                seg.transitionIn!!.durationMs.coerceIn(80, 2000).toLong() * 1000L
            } else 0L
            val shaderOutKind = seg.transitionOut?.kind?.takeIf(::isShaderTransition) ?: TransitionKind.NONE
            val shaderOutUs = if (shaderOutKind != TransitionKind.NONE) {
                seg.transitionOut!!.durationMs.coerceIn(80, 2000).toLong() * 1000L
            } else 0L
            if (shaderInUs > 0L || shaderOutUs > 0L) {
                videoEffects += ClipTransitionGlEffect(
                    clipDurationUs = clipDurUs,
                    inKind = shaderInKind,
                    inDurationUs = shaderInUs,
                    outKind = shaderOutKind,
                    outDurationUs = shaderOutUs,
                )
            }

            val segHasAudio = assetKind == AssetKind.VIDEO &&
                assetProbe.hasAudio && !seg.muted && !seg.audioDetached && seg.volume > 0.01f
            if (segHasAudio) mainSequenceHasAudio = true

            val audioProcessors = mutableListOf<AudioProcessor>()
            if (segHasAudio) {
                if (context != null && plan.voiceDenoise && plan.voiceDenoiseStrength > 0.01f) {
                    audioProcessors += VoiceDenoiseAudioProcessor(context, plan.voiceDenoiseStrength)
                }
                if (abs(seg.volume - 1f) > 1e-3f) {
                    audioProcessors += GainAndDuckingAudioProcessor(
                        baseGain = seg.volume,
                        clipDurationMs = seg.outputDurationMs,
                    )
                }
                if (seg.audioFadeMs > 0 && plan.keptSegments.size > 1) {
                    audioProcessors += DeclickAudioProcessor(
                        segmentDurationMs = seg.outputDurationMs,
                        fadeMs = seg.audioFadeMs,
                        fadeIn = idx > 0,
                        fadeOut = idx < plan.keptSegments.lastIndex,
                    )
                }
            }

            if (interpolationModel != null &&
                SlowMotion.eligible(seg.minimumSpeed, assetProbe.fps, targetFps, assetKind == AssetKind.IMAGE)
            ) {
                videoEffects += RifeInterpolation(interpolationModel, targetFps, interpolatedFrames)
            }
            val itemBuilder = EditedMediaItem.Builder(mediaItem)
                .setRemoveAudio(!segHasAudio)
                .setEffects(Effects(audioProcessors, videoEffects))

            if (assetKind == AssetKind.IMAGE) {
                itemBuilder
                    .setDurationUs(seg.outputDurationMs.coerceAtLeast(1L) * 1000L)
                    .setFrameRate(targetFps)
            } else {
                // Media3 durationUs is the original media duration, before clipping or speed.
                if (previewDurations || seg.speedChanges.isNotEmpty() || seg.speed != 1f) {
                    itemBuilder.setDurationUs(assetProbe.durationMs * 1000L)
                }
                if (seg.speedChanges.isNotEmpty() || seg.speed != 1f) {
                    itemBuilder.setFrameRate(targetFps).setSpeed(SegmentSpeedProvider(seg))
                }
            }

            itemBuilder.build()
        }

        val mainTrackTypes = if (mainSequenceHasAudio) {
            setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
        } else {
            setOf(C.TRACK_TYPE_VIDEO)
        }
        val mainSequence = EditedMediaItemSequence.Builder(mainTrackTypes)
            .addItems(editedItems)
            .build()

        val sequences = mutableListOf(mainSequence)
        appendAudioSequences(plan, context, resolvedUris, assetsById, sequences, previewDurations)

        // 2.5) 2-Stream Picture-in-Picture (max 1 concurrent hardware video PiP sequence; static image PiPs route to BitmapOverlay).
        val videoPips = mutableListOf<PipTrackItem>()
        val imagePips = mutableListOf<PipTrackItem>()
        for (pip in plan.pipTracks.sortedBy { it.outStartMs }) {
            val asset = assetsById.getValue(pip.assetId)
            if (asset.kind == AssetKind.IMAGE) {
                imagePips += pip
            } else if (asset.kind == AssetKind.VIDEO) {
                val prevEnd = videoPips.lastOrNull()?.outEndMs ?: 0L
                require(pip.outStartMs >= prevEnd) { "视频画中画 ${pip.pipId} 与前一轨重叠，请调整时间" }
                videoPips += pip
            }
        }
        var compositorSettings: VideoCompositorSettings? = null
        if (videoPips.isNotEmpty()) {
            // The first video input is both foreground and clock. Cover the complete timeline.
            val pipInputIndex = 0
            var pipSequenceHasAudio = false
            val pipSeqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO))
            var pipCursorMs = 0L
            for (pip in videoPips) {
                val pipUri = resolvedUris[pip.assetId]
                    ?: throw IllegalStateException("找不到画中画素材 ${pip.assetId} 的本地文件地址")
                val pipAsset = assetsById[pip.assetId]
                val pipProbe = pipAsset?.probe ?: plan.probe
                if (pip.outStartMs > pipCursorMs) {
                    pipSeqBuilder.addGap((pip.outStartMs - pipCursorMs) * 1000L)
                }
                val clipping = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(pip.srcStartMs)
                val endMs = pip.srcEndMs ?: (pip.srcStartMs + (pip.outEndMs - pip.outStartMs))
                if (endMs < pipProbe.durationMs) {
                    clipping.setEndPositionMs(endMs)
                }
                val pipMediaItem = MediaItem.Builder()
                    .setUri(pipUri)
                    .setClippingConfiguration(clipping.build())
                    .build()
                val pipEffects = mutableListOf<Effect>()
                pip.cropRect?.let { c ->
                    val ndcLeft = (c.left.coerceIn(0f, 0.95f) * 2f) - 1f
                    val ndcRight = (c.right.coerceIn(c.left + 0.05f, 1f) * 2f) - 1f
                    val ndcTop = 1f - (c.top.coerceIn(0f, 0.95f) * 2f)
                    val ndcBottom = 1f - (c.bottom.coerceIn(c.top + 0.05f, 1f) * 2f)
                    pipEffects += Crop(ndcLeft, ndcRight, ndcBottom, ndcTop)
                }
                val crop = pip.cropRect ?: CropRect()
                val ratio = pipProbe.height.toFloat() * (crop.bottom - crop.top) /
                    (pipProbe.width.coerceAtLeast(1) * (crop.right - crop.left).coerceAtLeast(0.05f))
                val pipHeight = (cellW * ratio).toInt().coerceAtLeast(2)
                pipEffects += Presentation.createForWidthAndHeight(cellW, pipHeight, Presentation.LAYOUT_SCALE_TO_FIT)
                pip.mask?.takeIf { it.kind != MaskKind.NONE }?.let { activeMask ->
                    pipEffects += MaskGlEffect(activeMask)
                }
                val hasAudio = pipProbe.hasAudio && !pip.muted && pip.volume > 0.01f
                if (hasAudio) pipSequenceHasAudio = true
                val audioProcessors = if (hasAudio && abs(pip.volume - 1f) > 1e-3f) {
                    listOf<AudioProcessor>(
                        GainAndDuckingAudioProcessor(
                            baseGain = pip.volume,
                            clipDurationMs = (pip.outEndMs - pip.outStartMs).coerceAtLeast(1L),
                        ),
                    )
                } else emptyList()
                pipSeqBuilder.addItem(
                    EditedMediaItem.Builder(pipMediaItem)
                        .setRemoveAudio(!hasAudio)
                        .apply { if (previewDurations) setDurationUs(pipProbe.durationMs * 1000L) }
                        .setEffects(Effects(audioProcessors, pipEffects))
                        .build(),
                )
                pipCursorMs = maxOf(pipCursorMs, pip.outEndMs)
            }
            val tail = plan.stats.outputDurationMs - pipCursorMs
            if (tail > 0) pipSeqBuilder.addGap(tail * 1000L)
            if (pipSequenceHasAudio) {
                sequences.add(0, pipSeqBuilder.build())
            } else {
                val videoOnlyBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                val built = pipSeqBuilder.build()
                videoOnlyBuilder.addItems(built.editedMediaItems)
                sequences.add(0, videoOnlyBuilder.build())
            }
            compositorSettings = object : VideoCompositorSettings {
                override fun getOutputSize(inputSizes: List<Size>): Size = Size(cellW, cellH)
                override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
                    if (inputId != pipInputIndex) {
                        return StaticOverlaySettings.Builder().build()
                    }
                    val timeMs = presentationTimeUs / 1000L
                    val active = videoPips.firstOrNull { timeMs in it.outStartMs until it.outEndMs }
                        ?: return StaticOverlaySettings.Builder().setAlphaScale(0f).build()
                    val elapsedMs = (timeMs - active.outStartMs).coerceAtLeast(0L)
                    val state = KeyframeInterpolator.evaluate(
                        keyframes = active.keyframes,
                        timeMs = elapsedMs,
                        fallback = KeyframeInterpolator.TransformState(
                            scale = active.scale,
                            translateX = 0f,
                            translateY = 0f,
                            rotationDegrees = active.rotationDegrees,
                            opacity = active.opacity,
                        ),
                    )
                    val bgX = ((active.x.coerceIn(0f, 1f) * 2f) - 1f + state.translateX).coerceIn(-1f, 1f)
                    val bgY = (1f - (active.y.coerceIn(0f, 1f) * 2f) + state.translateY).coerceIn(-1f, 1f)
                    val s = state.scale.coerceIn(0.05f, 1.5f)
                    return StaticOverlaySettings.Builder()
                        .setOverlayFrameAnchor(0f, 0f)
                        .setBackgroundFrameAnchor(bgX, bgY)
                        .setScale(s, s)
                        .setRotationDegrees(state.rotationDegrees)
                        .setAlphaScale(state.opacity.coerceIn(0f, 1f))
                        .build()
                }
            }
        }

        // 3) Global single-pass GPU overlays (Text titles/callouts + animated stickers/images + static image PiPs + captions).
        val globalVideoEffects = mutableListOf<Effect>()
        if (plan.canvasLayout != CanvasLayout.SINGLE) {
            globalVideoEffects += CanvasLayoutEffect(plan.canvasLayout, outW, outH)
        }
        val overlays = mutableListOf<TextureOverlay>()
        val customTypeface = if (context != null) {
            VideoFontLibrary.resolveTypeface(context, plan.captionFontId)
        } else {
            null
        }
        livePreviewCollector?.initialTypeface = customTypeface
        overlays.addAll(titleTracks(plan, outW, outH, customTypeface))
        val stickerOverlays = plan.overlays.filter { it.kind == OverlayKind.STICKER || it.kind == OverlayKind.IMAGE }
        if (context != null) {
            for (pip in imagePips) {
                val uri = resolvedUris.getValue(pip.assetId)
                overlays += StickerBitmapOverlay(
                    context = context,
                    uri = uri,
                    outStartMs = pip.outStartMs,
                    outEndMs = pip.outEndMs,
                    anchorX = pip.x,
                    anchorY = pip.y,
                    baseScale = pip.scale,
                    canvasWidth = outW,
                    baseRotationDegrees = pip.rotationDegrees,
                    baseOpacity = pip.opacity,
                    mask = pip.mask,
                    keyframes = pip.keyframes,
                )
            }
            for (item in stickerOverlays) {
                val assetId = requireNotNull(item.assetId)
                val uri = resolvedUris.getValue(assetId)
                val (ax, ay) = overlayAnchorForPosition(item.position, item.x, item.y)
                overlays += StickerBitmapOverlay(
                    context = context,
                    uri = uri,
                    outStartMs = item.outStartMs,
                    outEndMs = item.outEndMs,
                    anchorX = ax,
                    anchorY = ay,
                    baseScale = item.scale,
                    baseRotationDegrees = item.rotationDegrees,
                    baseOpacity = item.opacity,
                    entranceAnim = item.entranceAnim,
                    mask = item.mask,
                    keyframes = item.keyframes,
                )
            }
        }
        if (livePreviewCollector != null || (plan.captionPreset != CaptionPreset.OFF && plan.captions.isNotEmpty())) {
            val captionOverlay = CaptionBitmapOverlay(
                frameWidth = outW,
                frameHeight = outH,
                preset = plan.captionPreset,
                safeZone = plan.safeZone,
                captions = plan.captions,
                customTypeface = customTypeface,
                captionStyle = plan.spokenStyle(),
            )
            overlays += captionOverlay
            onCaptionOverlay?.invoke(captionOverlay)
            livePreviewCollector?.captionOverlay = captionOverlay
        }
        // Leave sampler headroom for the background and HDR conversion on mobile GLES.
        overlays.chunked(7).forEach { globalVideoEffects += OverlayEffect(it) }

        val hasAnyAudio = mainSequenceHasAudio || plan.audioTracks.any { it.volume > 0.01f }
        val globalAudioProcessors = if (hasAnyAudio && plan.targetLufs in -30f..-6f) {
            listOf<AudioProcessor>(LoudnessNormalizerAudioProcessor(targetLufs = plan.targetLufs))
        } else {
            emptyList()
        }
        val builder = Composition.Builder(sequences)
            .setEffects(Effects(globalAudioProcessors, globalVideoEffects))
        compositorSettings?.let { builder.setVideoCompositorSettings(it) }
        val hdrMode = hdrModeOverride ?: VideoExportPolicy.forPlan(plan, resolution).hdrMode
        builder.setHdrMode(hdrMode)
        return builder.build()
    }

    /**
     * Builds the per-clip GPU visual look effects (12 fragment shader FX, mask, color grading,
     * pure-GLSL beauty, and `.cube` 3D LUT) so live ExoPlayer preview matches hardware export 1:1.
     */
    @OptIn(UnstableApi::class)
    fun buildPreviewVideoEffects(segment: KeptSegment?): List<Effect> {
        if (segment == null) return emptyList()
        val effects = mutableListOf<Effect>()
        appendClipVisualLookEffects(segment, effects, sharpWindowForBlurBg = null)
        return effects
    }

    @OptIn(UnstableApi::class)
    private fun appendClipVisualLookEffects(
        seg: KeptSegment,
        videoEffects: MutableList<Effect>,
        sharpWindowForBlurBg: CropRect?,
        liveBeautyCollector: MutableList<BeautyAndColorGlEffect>? = null,
    ) {
        fun fxIntensity(kind: VisualEffectKind): Float =
            seg.effects.firstOrNull { it.kind == kind }?.intensity ?: 0f
        val vignetteIntensity = fxIntensity(VisualEffectKind.VIGNETTE)
        val explicitBlur = fxIntensity(VisualEffectKind.BLUR_BG)
        val isBlurBgFit = seg.cropFitMode == CropFitMode.BLUR_BG
        val blurIntensity = if (isBlurBgFit) maxOf(explicitBlur, 0.72f) else explicitBlur
        val glitchIntensity = fxIntensity(VisualEffectKind.GLITCH)
        val chromaticIntensity = fxIntensity(VisualEffectKind.CHROMATIC)
        val filmGrainIntensity = fxIntensity(VisualEffectKind.FILM_GRAIN)
        val bloomIntensity = fxIntensity(VisualEffectKind.BLOOM)
        val vhsIntensity = fxIntensity(VisualEffectKind.VHS)
        val radialBlurIntensity = fxIntensity(VisualEffectKind.RADIAL_BLUR)
        val flashBlackIntensity = fxIntensity(VisualEffectKind.FLASH_BLACK)
        val pixelateIntensity = fxIntensity(VisualEffectKind.PIXELATE)
        val neonEdgeIntensity = fxIntensity(VisualEffectKind.NEON_EDGE)
        val retroWarmIntensity = fxIntensity(VisualEffectKind.RETRO_WARM)

        val hasShaderFx = vignetteIntensity > 1e-3f ||
            blurIntensity > 1e-3f ||
            glitchIntensity > 1e-3f ||
            chromaticIntensity > 1e-3f ||
            filmGrainIntensity > 1e-3f ||
            bloomIntensity > 1e-3f ||
            vhsIntensity > 1e-3f ||
            radialBlurIntensity > 1e-3f ||
            flashBlackIntensity > 1e-3f ||
            pixelateIntensity > 1e-3f ||
            neonEdgeIntensity > 1e-3f ||
            retroWarmIntensity > 1e-3f
        if (hasShaderFx) {
            videoEffects += ShortFormEffectGlEffect(
                vignetteIntensity = vignetteIntensity,
                blurIntensity = blurIntensity,
                cropRectForBlurBg = sharpWindowForBlurBg,
                glitchIntensity = glitchIntensity,
                chromaticIntensity = chromaticIntensity,
                filmGrainIntensity = filmGrainIntensity,
                bloomIntensity = bloomIntensity,
                vhsIntensity = vhsIntensity,
                radialBlurIntensity = radialBlurIntensity,
                flashBlackIntensity = flashBlackIntensity,
                pixelateIntensity = pixelateIntensity,
                neonEdgeIntensity = neonEdgeIntensity,
                retroWarmIntensity = retroWarmIntensity,
            )
        }

        // Per-clip GPU shader mask
        seg.mask?.takeIf { it.kind != MaskKind.NONE }?.let { activeMask ->
            videoEffects += MaskGlEffect(activeMask)
        }

        // Per-clip GPU color grading, pure-GLSL beauty, and 3D LUT
        val grade = seg.colorGrade
        if (grade != null && !grade.isIdentity()) {
            val (b, c, s) = grade.resolved()
            if (abs(b) > 1e-3f) videoEffects += Brightness(b)
            if (abs(c) > 1e-3f) videoEffects += Contrast(c)
            if (abs(s) > 1e-3f) {
                videoEffects += HslAdjustment.Builder()
                    .adjustSaturation((s * 100f).coerceIn(-100f, 100f))
                    .build()
            }
        }
        if (liveBeautyCollector != null) {
            val effect = BeautyAndColorGlEffect(BeautyAndColorGlEffect.Params.from(grade))
            videoEffects += effect
            liveBeautyCollector += effect
        } else if (grade != null && grade.hasProOrBeauty()) {
            videoEffects += BeautyAndColorGlEffect(BeautyAndColorGlEffect.Params.from(grade))
        }
        if (grade != null) {
            grade.lutPath?.takeIf { it.isNotBlank() && grade.lutIntensity > 1e-3f }?.let { path ->
                CubeLutParser.parseFile(path)?.let { parsedLut ->
                    videoEffects += CubeLutGlEffect(parsedLut, grade.lutIntensity)
                }
            }
        }
    }

    /**
     * Exports [plan] to [outputFile] using Media3 `1.11.2` hardware `Transformer`, emitting progress updates.
     */
    fun exportPlan(
        context: Context,
        sourceUri: Uri,
        plan: EditPlan,
        outputFile: File,
        resolution: ExportResolution = ExportResolution.P1080,
        srtContent: String? = null,
        assetUris: Map<String, Uri> = emptyMap(),
        aiInterpolation: Boolean = false,
    ): Flow<ExportState> = VideoExportRun.exportPlan(
        context, sourceUri, plan, outputFile, resolution, srtContent, assetUris, aiInterpolation,
    )
}
