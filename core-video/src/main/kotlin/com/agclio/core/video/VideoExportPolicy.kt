package com.agclio.core.video

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import kotlin.math.abs

/** Only the native engine may choose packet-copy; never discard effects for a faster export. */
@OptIn(UnstableApi::class)
internal data class VideoExportPolicy(
    val hdrMode: Int,
    val optimizeStartTrim: Boolean,
    val forceVideoEncoding: Boolean,
) {
    companion object {
        fun forPlan(plan: EditPlan, resolution: Media3VideoEngine.ExportResolution): VideoExportPolicy {
            val hdrMode = if (plan.probe.isHdr && resolution != Media3VideoEngine.ExportResolution.SOURCE)
                Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
            else Composition.HDR_MODE_KEEP_HDR
            val single = plan.keptSegments.singleOrNull()
            // Even in single-clip no-effect exports, end trim must discard decoded frames
            // after the specified end (upstream issue androidx/media#3647).
            val forceVideoEncoding = single != null && single.isPrimaryAsset &&
                single.srcEndMs < plan.probe.durationMs
            val nativeSize = Media3VideoEngine.resolveOutputDimensions(plan.probe, plan.aspectRatio, resolution) ==
                (plan.probe.width to plan.probe.height)
            val hasCaptions = plan.captionPreset != CaptionPreset.OFF && plan.captions.isNotEmpty()
            val hasMultiTrackOrEffects = plan.canvasLayout != CanvasLayout.SINGLE || plan.audioTracks.isNotEmpty() ||
                plan.overlays.isNotEmpty() ||
                plan.pipTracks.isNotEmpty() ||
                (single != null && (
                    !single.isPrimaryAsset ||
                        single.speedChanges.isNotEmpty() || single.speed != 1f ||
                        abs(single.volume - 1f) > 1e-3f ||
                        single.muted ||
                        single.audioDetached ||
                        single.rotationDegrees != 0 ||
                        single.flipHorizontal ||
                        single.flipVertical ||
                        single.cropRect != null ||
                        (single.mask != null && single.mask.kind != MaskKind.NONE) ||
                        single.effects.isNotEmpty() ||
                        single.keyframes.isNotEmpty() ||
                        (single.colorGrade != null && !single.colorGrade.isIdentity()) ||
                        (single.transitionIn != null && single.transitionIn.kind != TransitionKind.NONE) ||
                        (single.transitionOut != null && single.transitionOut.kind != TransitionKind.NONE)
                    ))
            val optimizeStartTrim = single != null && single.srcStartMs > 0L &&
                !forceVideoEncoding && nativeSize && abs(single.scale - 1f) <= 0.005f && !hasCaptions &&
                !hasMultiTrackOrEffects && hdrMode == Composition.HDR_MODE_KEEP_HDR
            return VideoExportPolicy(hdrMode, optimizeStartTrim, forceVideoEncoding)
        }
    }
}
