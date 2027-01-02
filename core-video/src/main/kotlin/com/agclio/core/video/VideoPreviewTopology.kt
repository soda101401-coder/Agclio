package com.agclio.core.video

import android.content.Context
import android.graphics.Typeface
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Structural render key for live `CompositionPlayer` preview.
 *
 * Captures ONLY [EditPlan] fields that require rebuilding the Media3 [Composition] graph and
 * calling `prepare()`. Excludes:
 * - Non-render metadata (`version`, `style`, `tokens`, non-duration `stats`, `shortFormPreset`,
 *   `showBilingualCaptions`, `referenceAudio`).
 * - Hot-updatable pro-color/beauty uniforms (`temperature`, `highlights`, `shadows`, `sharpen`,
 *   `skinSmooth`, `skinWhiten`, `skinRosy`), which are updated live on [BeautyAndColorGlEffect].
 * - Hot-updatable caption fields (`captionPreset`, `captions`, `captionStyle`, `captionFontId`,
 *   `safeZone`) unless non-sticker text overlays exist that depend on them for [TitleOverlay].
 */
data class VideoPreviewTopologyKey(
    val planId: String,
    val aspectRatio: AspectRatio,
    val canvasLayout: CanvasLayout,
    val probe: MediaProbe,
    val outputDurationMs: Long,
    val targetLufs: Float,
    val voiceDenoise: Boolean,
    val voiceDenoiseStrength: Float,
    val assets: List<MediaAsset>,
    val structuralSegments: List<KeptSegment>,
    val audioTracks: List<AudioTrackClip>,
    val ducking: AudioDuckingConfig,
    val overlays: List<OverlayItem>,
    val pipTracks: List<PipTrackItem>,
    val titleSafeZone: SafeZone?,
    val titleFontId: String?,
    val titleApplyFont: Boolean?,
    val titleShowTitle: Boolean?,
    val titlePlacement: TextPlacement?,
)

/**
 * Key for caching [VideoPlanSources.resolve] results across edits that do not change any
 * referenced asset ID or asset content URI.
 */
data class VideoPreviewAssetKey(
    val sourceUri: String,
    val referencedAssets: List<Pair<String, String?>>,
)

/**
 * Snapshot of hot-updatable preview parameters (per-segment pro-color/beauty + captions).
 */
data class VideoPreviewLiveUpdateKey(
    val segmentColorParams: List<HotColorParams>,
    val captionPreset: CaptionPreset,
    val safeZone: SafeZone,
    val captions: List<CaptionEvent>,
    val captionFontId: String?,
    val spokenStyle: CaptionStyleConfig,
) {
    data class HotColorParams(
        val temperature: Float,
        val highlights: Float,
        val shadows: Float,
        val sharpen: Float,
        val skinSmooth: Float,
        val skinWhiten: Float,
        val skinRosy: Float,
    )
}

enum class PreviewLiveApplyResult {
    NO_CHANGE,
    APPLIED,
    NEEDS_REBUILD,
}

/**
 * Computes the structural topology key for [CompositionPlayer] rebuild gating.
 */
fun EditPlan.previewTopologyKey(): VideoPreviewTopologyKey {
    val hasTextOverlays = overlays.any { it.kind != OverlayKind.STICKER && it.kind != OverlayKind.IMAGE }
    val layout = captionStyle?.layout
    return VideoPreviewTopologyKey(
        planId = planId,
        aspectRatio = aspectRatio,
        canvasLayout = canvasLayout,
        probe = probe,
        outputDurationMs = stats.outputDurationMs,
        targetLufs = targetLufs,
        voiceDenoise = voiceDenoise,
        voiceDenoiseStrength = if (voiceDenoise) voiceDenoiseStrength else 0f,
        assets = assets,
        structuralSegments = keptSegments.map { it.withoutHotUpdatableColorGrade() },
        audioTracks = audioTracks,
        ducking = ducking,
        overlays = overlays,
        pipTracks = pipTracks,
        titleSafeZone = if (hasTextOverlays) safeZone else null,
        titleFontId = if (hasTextOverlays && applyFontToTitles) captionFontId else null,
        titleApplyFont = if (hasTextOverlays) applyFontToTitles else null,
        titleShowTitle = if (hasTextOverlays) layout?.showTitle else null,
        titlePlacement = if (hasTextOverlays && layout?.showTitle == true) layout.title else null,
    )
}

/**
 * Computes the asset-source resolution cache key for [VideoPlanSources.resolve].
 */
fun EditPlan.previewAssetSourceKey(sourceUri: String): VideoPreviewAssetKey {
    val assetsById = assets.associateBy { it.assetId }
    val ids = buildSet {
        keptSegments.forEach { add(it.assetId) }
        pipTracks.forEach { add(it.assetId) }
        audioTracks.forEach { add(it.assetId) }
        overlays.asSequence()
            .filter { it.kind == OverlayKind.IMAGE || it.kind == OverlayKind.STICKER }
            .mapNotNull { it.assetId }
            .forEach { add(it) }
    }
    val referenced = ids.asSequence()
        .filter { it.isNotEmpty() && it != PRIMARY_ASSET_ID }
        .sorted()
        .map { id -> id to assetsById[id]?.probe?.contentUri }
        .toList()
    return VideoPreviewAssetKey(sourceUri = sourceUri, referencedAssets = referenced)
}

/**
 * Computes the hot-updatable live preview parameter snapshot.
 */
fun EditPlan.previewLiveUpdateKey(): VideoPreviewLiveUpdateKey = VideoPreviewLiveUpdateKey(
    segmentColorParams = keptSegments.map { seg ->
        val g = seg.colorGrade
        VideoPreviewLiveUpdateKey.HotColorParams(
            temperature = (g?.temperature ?: 0f).coerceIn(-1f, 1f),
            highlights = (g?.highlights ?: 0f).coerceIn(-1f, 1f),
            shadows = (g?.shadows ?: 0f).coerceIn(-1f, 1f),
            sharpen = (g?.sharpen ?: 0f).coerceIn(0f, 1f),
            skinSmooth = (g?.skinSmooth ?: 0f).coerceIn(0f, 1f),
            skinWhiten = (g?.skinWhiten ?: 0f).coerceIn(0f, 1f),
            skinRosy = (g?.skinRosy ?: 0f).coerceIn(0f, 1f),
        )
    },
    captionPreset = captionPreset,
    safeZone = safeZone,
    captions = captions,
    captionFontId = captionFontId,
    spokenStyle = spokenStyle(),
)

internal fun KeptSegment.withoutHotUpdatableColorGrade(): KeptSegment {
    val g = colorGrade ?: return this
    val (b, c, s) = g.resolved()
    val hasLut = !g.lutPath.isNullOrBlank() && g.lutIntensity > 1e-3f
    val structuralGrade = if (
        abs(b) > 1e-3f ||
        abs(c) > 1e-3f ||
        abs(s) > 1e-3f ||
        hasLut
    ) {
        ColorGrade(
            brightness = b,
            contrast = c,
            saturation = s,
            preset = null,
            lutPath = if (hasLut) g.lutPath else null,
            lutIntensity = if (hasLut) g.lutIntensity else 0f,
        )
    } else {
        null
    }
    return copy(colorGrade = structuralGrade)
}

/**
 * Bundle returned by [Media3VideoEngine.buildLivePreviewComposition] containing both the
 * Media3 [Composition] and the [VideoPreviewLiveHandle] for zero-rebuild hot updates.
 */
@OptIn(UnstableApi::class)
data class LivePreviewComposition(
    val composition: Composition,
    val liveHandle: VideoPreviewLiveHandle,
)

/**
 * Live handle to hot-updatable GPU shader effects and caption overlay inside an active
 * `CompositionPlayer` preview graph.
 */
@OptIn(UnstableApi::class)
class VideoPreviewLiveHandle internal constructor(
    private val segmentBeautyEffects: List<BeautyAndColorGlEffect>,
    private val captionOverlay: CaptionBitmapOverlay?,
    initialPlan: EditPlan,
    initialTypeface: Typeface?,
) {
    private data class CaptionStateKey(
        val preset: CaptionPreset,
        val safeZone: SafeZone,
        val captions: List<CaptionEvent>,
        val fontId: String?,
        val spokenStyle: CaptionStyleConfig,
    )

    private var lastCaptionKey: CaptionStateKey = captionKeyOf(initialPlan)
    private var lastFontId: String? = initialPlan.captionFontId
    private var lastTypeface: Typeface? = initialTypeface

    /**
     * Applies any changed hot-updatable parameters (per-segment pro-color/beauty uniforms and
     * caption text/style/font) directly into the active preview pipeline without calling
     * `setComposition` or `prepare()`.
     */
    suspend fun apply(context: Context, plan: EditPlan): PreviewLiveApplyResult {
        if (plan.keptSegments.size != segmentBeautyEffects.size) {
            return PreviewLiveApplyResult.NEEDS_REBUILD
        }

        var changed = false
        plan.keptSegments.forEachIndexed { idx, seg ->
            if (segmentBeautyEffects[idx].updateParams(BeautyAndColorGlEffect.Params.from(seg.colorGrade))) {
                changed = true
            }
        }

        val overlay = captionOverlay
        if (overlay != null) {
            val nextCaptionKey = captionKeyOf(plan)
            if (nextCaptionKey != lastCaptionKey) {
                val typeface = if (plan.captionFontId == lastFontId) {
                    lastTypeface
                } else {
                    withContext(Dispatchers.IO) {
                        VideoFontLibrary.resolveTypeface(context, plan.captionFontId)
                    }.also { resolved ->
                        lastFontId = plan.captionFontId
                        lastTypeface = resolved
                    }
                }
                overlay.update(
                    preset = plan.captionPreset,
                    safeZone = plan.safeZone,
                    captions = plan.captions,
                    customTypeface = typeface,
                    captionStyle = nextCaptionKey.spokenStyle,
                )
                lastCaptionKey = nextCaptionKey
                changed = true
            }
        }

        return if (changed) PreviewLiveApplyResult.APPLIED else PreviewLiveApplyResult.NO_CHANGE
    }

    private companion object {
        fun captionKeyOf(plan: EditPlan): CaptionStateKey = CaptionStateKey(
            preset = plan.captionPreset,
            safeZone = plan.safeZone,
            captions = plan.captions,
            fontId = plan.captionFontId,
            spokenStyle = plan.spokenStyle(),
        )
    }
}

@OptIn(UnstableApi::class)
internal class LivePreviewCollector {
    val segmentBeautyEffects = mutableListOf<BeautyAndColorGlEffect>()
    var captionOverlay: CaptionBitmapOverlay? = null
    var initialTypeface: Typeface? = null

    fun buildHandle(plan: EditPlan): VideoPreviewLiveHandle = VideoPreviewLiveHandle(
        segmentBeautyEffects = segmentBeautyEffects.toList(),
        captionOverlay = captionOverlay,
        initialPlan = plan,
        initialTypeface = initialTypeface,
    )
}
