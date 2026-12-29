package com.agclio.core.video

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import kotlin.math.abs

@OptIn(UnstableApi::class)
internal class SegmentSpeedProvider(private val segment: KeptSegment) : SpeedProvider {
    override fun getSpeed(timeUs: Long): Float =
        segment.speedAtSource(segment.srcStartMs + timeUs / 1000L)

    override fun getNextSpeedChangeTimeUs(timeUs: Long): Long {
        val index = segment.nextChangeIndex(segment.srcStartMs + timeUs / 1000L)
        val next = segment.speedChanges.getOrNull(index) ?: return C.TIME_UNSET
        return (next.srcMs - segment.srcStartMs) * 1000L
    }
}

@OptIn(UnstableApi::class)
private fun appendDetachedAudio(
    plan: EditPlan,
    context: Context?,
    resolvedUris: Map<String, Uri>,
    sequences: MutableList<EditedMediaItemSequence>,
    previewDurations: Boolean,
) {
    // 1) Combine all DetachedVoice clips (primary voice preserved under B-roll) into 1 timeline-aligned audio sequence.
    val detachedClips = plan.audioTracks
        .filter { it.role == AudioTrackRole.DETACHED_VOICE && it.volume > 0.01f }
        .sortedBy { it.outStartMs }
    if (detachedClips.isNotEmpty()) {
        val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
        var cursorMs = 0L
        for (clip in detachedClips) {
            val clipUri = resolvedUris.getValue(clip.assetId)
            if (clip.outStartMs > cursorMs) {
                seqBuilder.addGap((clip.outStartMs - cursorMs) * 1000L)
            }
            val endMs = clip.srcEndMs ?: plan.probe.durationMs
            val clipping = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(clip.srcStartMs)
            clipping.setEndPositionMs(endMs)
            val mediaItem = MediaItem.Builder()
                .setUri(clipUri)
                .setClippingConfiguration(clipping.build())
                .build()
            val clipOutEnd = clip.outEndMs ?: (clip.outStartMs + (endMs - clip.srcStartMs).coerceAtLeast(0L))
            val clipDurMs = (clipOutEnd - clip.outStartMs).coerceAtLeast(0L)
            val processors = mutableListOf<AudioProcessor>()
            if (context != null && plan.voiceDenoise && plan.voiceDenoiseStrength > 0.01f) {
                processors += VoiceDenoiseAudioProcessor(context, plan.voiceDenoiseStrength)
            }
            if (abs(clip.volume - 1f) > 1e-3f) {
                processors += GainAndDuckingAudioProcessor(baseGain = clip.volume, clipDurationMs = clipDurMs)
            }
            if (clip.fadeInMs > 0 || clip.fadeOutMs > 0) {
                processors += DeclickAudioProcessor(
                    segmentDurationMs = clipDurMs,
                    fadeMs = maxOf(clip.fadeInMs, clip.fadeOutMs),
                    fadeIn = clip.fadeInMs > 0,
                    fadeOut = clip.fadeOutMs > 0,
                )
            }
            seqBuilder.addItem(
                EditedMediaItem.Builder(mediaItem)
                    .setRemoveVideo(true)
                    .apply {
                        val segment = clip.detachedSegment()
                        val hasSpeed = segment != null && (segment.speed != 1f || segment.speedChanges.isNotEmpty())
                        if (previewDurations || hasSpeed) {
                            val probe = if (clip.assetId == PRIMARY_ASSET_ID) plan.probe
                                else plan.assets.first { it.assetId == clip.assetId }.probe
                            setDurationUs(probe.durationMs * 1000L)
                        }
                        if (hasSpeed && segment != null) setSpeed(SegmentSpeedProvider(segment))
                    }
                    .setEffects(Effects(processors, emptyList()))
                    .build(),
            )
            cursorMs = maxOf(cursorMs, clipOutEnd)
        }
        sequences += seqBuilder.build()
    }
}

@OptIn(UnstableApi::class)
internal fun appendAudioSequences(
    plan: EditPlan,
    context: Context?,
    resolvedUris: Map<String, Uri>,
    assetsById: Map<String, MediaAsset>,
    sequences: MutableList<EditedMediaItemSequence>,
    previewDurations: Boolean = false,
) {
    val totalOutputMs = plan.stats.outputDurationMs.coerceAtLeast(
        plan.keptSegments.maxOfOrNull { it.outEndMs } ?: 0L,
    )
    val speechWindows = GainAndDuckingAudioProcessor.speechWindowsForPlan(plan)

    appendDetachedAudio(plan, context, resolvedUris, sequences, previewDurations)

    // 2) Independent BGM, Voiceover, and SFX audio sequences.
    val otherAudioClips = plan.audioTracks.filter {
        it.role != AudioTrackRole.DETACHED_VOICE && it.volume > 0.01f
    }
    for (clip in otherAudioClips) {
        val clipUri = resolvedUris[clip.assetId]
            ?: throw IllegalStateException("找不到音频素材 ${clip.assetId} 的本地文件地址")
        val assetProbe = if (clip.assetId == PRIMARY_ASSET_ID) plan.probe else assetsById[clip.assetId]?.probe
        val clipping = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(clip.srcStartMs)
        val effectiveOutEnd = minOf(clip.outEndMs ?: totalOutputMs, totalOutputMs)
        val clipDurationMs = effectiveOutEnd - clip.outStartMs
        if (clipDurationMs <= 0L) continue
        val effectiveSrcEnd = minOf(clip.srcEndMs ?: Long.MAX_VALUE, clip.srcStartMs + clipDurationMs)
        if (assetProbe == null || effectiveSrcEnd < assetProbe.durationMs) {
            clipping.setEndPositionMs(effectiveSrcEnd)
        }
        val mediaItem = MediaItem.Builder()
            .setUri(clipUri)
            .setClippingConfiguration(clipping.build())
            .build()

        val applyDucking = clip.role == AudioTrackRole.BGM && clip.duckUnderSpeech && plan.ducking.enabled
        val processor = GainAndDuckingAudioProcessor(
            baseGain = clip.volume,
            clipDurationMs = clipDurationMs,
            clipOutputStartMs = clip.outStartMs,
            fadeInMs = clip.fadeInMs,
            fadeOutMs = clip.fadeOutMs,
            speechWindowsMs = if (applyDucking) speechWindows else emptyList(),
            ducking = if (applyDucking) plan.ducking else AudioDuckingConfig(enabled = false),
        )

        fun editAudio(item: MediaItem): EditedMediaItem = EditedMediaItem.Builder(item)
            .setRemoveVideo(true)
            .apply { if (previewDurations) setDurationUs(requireNotNull(assetProbe).durationMs * 1000L) }
            .setEffects(Effects(listOf(processor), emptyList()))
            .build()
        val editedAudio = editAudio(mediaItem)

        val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
        if (clip.outStartMs > 0L) {
            seqBuilder.addGap(clip.outStartMs * 1000L)
        }
        if (clip.looping && clip.outStartMs == 0L && effectiveOutEnd == totalOutputMs) {
            seqBuilder.addItem(editedAudio)
            seqBuilder.setIsLooping(true)
        } else if (clip.looping) {
            val end = minOf(effectiveSrcEnd, assetProbe?.durationMs?.takeIf { it > 0L } ?: effectiveSrcEnd)
            val srcDur = end - clip.srcStartMs
            require(srcDur > 0L) { "循环音轨没有可播放的时间范围" }
            repeat((clipDurationMs / srcDur).toInt()) { seqBuilder.addItem(editedAudio) }
            val tail = clipDurationMs % srcDur
            if (tail > 0L) {
                val last = mediaItem.buildUpon().setClippingConfiguration(
                    clipping.setEndPositionMs(clip.srcStartMs + tail).build(),
                ).build()
                seqBuilder.addItem(editAudio(last))
            }
        } else {
            seqBuilder.addItem(editedAudio)
        }
        sequences += seqBuilder.build()
    }
}
