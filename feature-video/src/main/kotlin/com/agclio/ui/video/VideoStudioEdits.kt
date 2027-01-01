package com.agclio.ui.video

import com.agclio.core.resources.R
import com.agclio.core.video.AspectRatio
import com.agclio.core.video.AudioTrackClip
import com.agclio.core.video.ClipEditOp
import com.agclio.core.video.ClipTransition
import com.agclio.core.video.ColorGrade
import com.agclio.core.video.CropFitMode
import com.agclio.core.video.CropRect
import com.agclio.core.video.EasingKind
import com.agclio.core.video.EditPatch
import com.agclio.core.video.KeyframeInterpolator
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.PipTrackItem
import com.agclio.core.video.TransformKeyframe
import com.agclio.core.video.TransitionKind
import com.agclio.core.video.VisualEffectKind
import com.agclio.core.video.VisualEffectSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun VideoStudioController.setCropPreset(preset: CropPreset, fitMode: CropFitMode? = null) {
    val rect = VideoStudioUiLogic.cropRectForPreset(preset)
    applyPatch(
        EditPatch(
            addClipOps = listOf(
                ClipEditOp.SetClipCrop(
                    segmentIndex = null,
                    cropRect = rect,
                    cropFitMode = fitMode,
                ),
            ),
        ),
    )
}

internal fun VideoStudioController.setCropFitMode(fitMode: CropFitMode) {
    val currentCrop = state.plan?.keptSegments?.firstOrNull()?.cropRect
    applyPatch(
        EditPatch(
            addClipOps = listOf(
                ClipEditOp.SetClipCrop(
                    segmentIndex = null,
                    cropRect = currentCrop,
                    cropFitMode = fitMode,
                ),
            ),
        ),
    )
}

internal fun VideoStudioController.runAutoReframe(targetAspect: AspectRatio = AspectRatio.PORTRAIT_9X16) {
    val plan = state.plan ?: return
    val uri = state.sourceUri ?: return
    val previous = sessionScope ?: return
    if (state.isAutoReframing || state.isApplyingPatch) return
    val revision = beginOperation()
    state = state.copy(isAutoReframing = true, errorMessage = null)
    activeJob = scope.launch {
        try {
            val owner = selectedScope(previous)
            if (!operations.isCurrent(revision)) return@launch
            val reframe = pipeline.analyzeAutoReframe(uri, plan, targetAspect)
            if (!operations.isCurrent(revision)) return@launch
            val ops = buildList<ClipEditOp> {
                val primaryIndices = plan.keptSegments.mapIndexedNotNull { idx, seg ->
                    if (seg.isPrimaryAsset) idx to seg else null
                }
                if (primaryIndices.isEmpty()) {
                    add(
                        ClipEditOp.SetClipCrop(
                            segmentIndex = null,
                            cropRect = reframe.cropRect,
                            cropFitMode = CropFitMode.FILL,
                        ),
                    )
                    if (reframe.keyframes.isNotEmpty()) {
                        add(
                            ClipEditOp.SetClipKeyframes(
                                segmentIndex = null,
                                keyframes = reframe.keyframes,
                            ),
                        )
                    }
                } else {
                    val baseStartMs = primaryIndices.minOf { it.second.srcStartMs }
                    for ((idx, seg) in primaryIndices) {
                        add(
                            ClipEditOp.SetClipCrop(
                                segmentIndex = idx,
                                cropRect = reframe.cropRect,
                                cropFitMode = CropFitMode.FILL,
                            ),
                        )
                        if (reframe.keyframes.isNotEmpty()) {
                            val segRelStart = (seg.srcStartMs - baseStartMs).coerceAtLeast(0L)
                            val segRelEnd = (seg.srcEndMs - baseStartMs).coerceAtLeast(segRelStart + 1L)
                            val segKfs = buildList {
                                val startState = KeyframeInterpolator.evaluate(reframe.keyframes, segRelStart)
                                add(
                                    TransformKeyframe(
                                        timeMs = 0L,
                                        scale = startState.scale,
                                        translateX = startState.translateX,
                                        translateY = startState.translateY,
                                        rotationDegrees = startState.rotationDegrees,
                                        opacity = startState.opacity,
                                        easing = EasingKind.EASE_IN_OUT,
                                    ),
                                )
                                for (kf in reframe.keyframes) {
                                    if (kf.timeMs in (segRelStart + 1L)..segRelEnd) {
                                        add(kf.copy(timeMs = kf.timeMs - segRelStart))
                                    }
                                }
                            }
                            add(
                                ClipEditOp.SetClipKeyframes(
                                    segmentIndex = idx,
                                    keyframes = segKfs,
                                ),
                            )
                        }
                    }
                }
            }
            val snapshot = pipeline.applyPatchSnapshot(
                planId = plan.planId,
                patch = EditPatch(expectedVersion = plan.version, aspectRatio = targetAspect, addClipOps = ops),
                scope = owner,
            )
            if (!operations.isCurrent(revision)) return@launch
            check(pipeline.isCurrentScope(owner) && snapshot.plan.planId == plan.planId) { str(R.string.video_err_project_switched_refresh) }
            publish(
                snapshot = snapshot,
                owner = owner,
                uri = uri,
                replaceSource = false,
                syncNotice = str(R.string.video_edits_reframe_done_fmt, reframe.keyframes.size),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (operations.isCurrent(revision)) {
                state = state.copy(
                    isAutoReframing = false,
                    errorMessage = failure.message ?: str(R.string.video_edits_reframe_failed),
                )
            }
        }
    }
}

internal fun VideoStudioController.replaceTranscriptTerm(from: String, to: String) {
    val src = from.trim()
    val dst = to.trim()
    if (src.isEmpty() || dst.isEmpty() || src == dst) return
    applyPatch(EditPatch(mergeReplaceTerms = mapOf(src to dst)))
}

internal fun VideoStudioController.setCustomCrop(cropRect: CropRect?, scale: Float, fitMode: CropFitMode? = null) {
    val ops = mutableListOf<ClipEditOp>(
        ClipEditOp.SetClipCrop(
            segmentIndex = null,
            cropRect = cropRect,
            cropFitMode = fitMode,
        ),
        ClipEditOp.SetClipTransform(
            segmentIndex = null,
            scale = scale.coerceIn(0.5f, 3.0f),
        ),
    )
    applyPatch(EditPatch(addClipOps = ops))
}

internal fun VideoStudioController.setFlipTransform(flipHorizontal: Boolean? = null, flipVertical: Boolean? = null) {
    applyPatch(
        EditPatch(
            addClipOps = listOf(
                ClipEditOp.SetClipTransform(
                    segmentIndex = null,
                    flipHorizontal = flipHorizontal,
                    flipVertical = flipVertical,
                ),
            ),
        ),
    )
}

internal fun VideoStudioController.setPrimaryAudio(volume: Float?, muted: Boolean?) {
    applyPatch(
        EditPatch(
            addClipOps = listOf(
                ClipEditOp.SetClipAudio(
                    segmentIndex = null,
                    volume = volume?.coerceIn(0f, 2f),
                    muted = muted,
                ),
            ),
        ),
    )
}

internal fun VideoStudioController.applySpeedCurvePreset(preset: String?, intensity: Float = 0.8f) {
    val plan = state.plan ?: return
    val activeSeg = VideoStudioUiLogic.findActiveSegment(plan, state.currentSourceMs)
        ?: plan.keptSegments.firstOrNull()
        ?: return
    val op: ClipEditOp = if (preset.isNullOrBlank()) {
        ClipEditOp.SetClipSpeed(segmentIndex = activeSeg.index, speed = 1f)
    } else {
        ClipEditOp.SetSpeedCurve(
            segmentIndex = activeSeg.index,
            preset = preset,
            intensity = intensity.coerceIn(0.3f, 1f),
        )
    }
    applyPatch(EditPatch(addClipOps = listOf(op)))
}

internal fun VideoStudioController.updateAudioTrack(updated: AudioTrackClip) {
    applyPatch(EditPatch(addAudioTracks = listOf(updated)))
}

internal fun VideoStudioController.removeAudioTrack(clipId: String) {
    applyPatch(EditPatch(removeAudioTrackIds = listOf(clipId)))
}

internal fun VideoStudioController.updateOverlay(updated: OverlayItem) {
    applyPatch(EditPatch(addOverlays = listOf(updated)))
}

internal fun VideoStudioController.removeOverlay(overlayId: String) {
    applyPatch(EditPatch(removeOverlayIds = listOf(overlayId)))
}

internal fun VideoStudioController.updatePipTrack(updated: PipTrackItem) {
    applyPatch(EditPatch(addPipTracks = listOf(updated)))
}

internal fun VideoStudioController.removePipTrack(pipId: String) {
    applyPatch(EditPatch(removePipTrackIds = listOf(pipId)))
}

internal fun VideoStudioController.setVisualEffect(kind: VisualEffectKind?, intensity: Float = 0.6f) {
    val effects = if (kind == null) {
        emptyList()
    } else {
        listOf(VisualEffectSpec(kind = kind, intensity = intensity.coerceIn(0.1f, 1f)))
    }
    applyPatch(
        EditPatch(
            addClipOps = listOf(
                ClipEditOp.SetClipEffects(
                    segmentIndex = null,
                    effects = effects,
                ),
            ),
        ),
    )
}

internal fun VideoStudioController.setClipTransition(kind: TransitionKind, durationMs: Int = 280) {
    val transition = if (kind == TransitionKind.NONE) {
        null
    } else {
        ClipTransition(kind = kind, durationMs = durationMs.coerceIn(100, 1200))
    }
    applyPatch(
        EditPatch(
            addClipOps = listOf(
                ClipEditOp.SetClipTransition(
                    segmentIndex = null,
                    transitionIn = transition,
                ),
            ),
        ),
    )
}

internal fun VideoStudioController.setColorGrade(grade: ColorGrade?) {
    applyPatch(
        EditPatch(
            addClipOps = listOf(
                ClipEditOp.SetClipColor(
                    segmentIndex = null,
                    colorGrade = grade,
                ),
            ),
        ),
    )
}
