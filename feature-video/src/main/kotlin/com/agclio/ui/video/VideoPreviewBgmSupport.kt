package com.agclio.ui.video

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.agclio.core.video.AudioTrackRole
import com.agclio.core.video.EditPlan
import com.agclio.core.video.PRIMARY_ASSET_ID
import com.agclio.core.video.VideoBgmLibrary
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.abs
import kotlin.math.pow

/**
 * Synchronizes a lightweight secondary ExoPlayer for `AudioTrackRole.BGM` tracks during live
 * preview, supporting looping, `srcStartMs` offset, personal `bgm_*` resolution, and real-time
 * speech-window ducking so users hear the actual mix before exporting.
 */
@Composable
internal fun BindPreviewBgmPlayer(
    plan: EditPlan,
    sourceUri: Uri,
    currentOutMs: Long,
    actualPlaying: Boolean,
    isVisible: Boolean,
    isComparingOriginal: Boolean,
) {
    val context = LocalContext.current
    val bgmPlayer = remember(context, plan.planId) {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }
    DisposableEffect(bgmPlayer) {
        onDispose { bgmPlayer.release() }
    }

    val activeBgmTrack = remember(plan.audioTracks, currentOutMs, isComparingOriginal) {
        if (isComparingOriginal) {
            null
        } else {
            plan.audioTracks.firstOrNull { clip ->
                clip.role == AudioTrackRole.BGM &&
                    clip.volume > 0.01f &&
                    currentOutMs >= clip.outStartMs &&
                    (clip.outEndMs?.let { currentOutMs < it } ?: true)
            }
        }
    }
    val activeBgmUri = remember(activeBgmTrack?.assetId, plan.assets, sourceUri, context) {
        val aid = activeBgmTrack?.assetId ?: return@remember null
        if (aid == PRIMARY_ASSET_ID) {
            sourceUri
        } else {
            plan.assets.firstOrNull { it.assetId == aid }?.probe?.contentUri
                ?.takeIf { it.isNotBlank() }?.let(Uri::parse)
                ?: VideoBgmLibrary.resolveUriIfPersonalBgm(context, aid)
        }
    }

    var loadedBgmUri by remember(bgmPlayer) { mutableStateOf<Uri?>(null) }
    val latestOutMs by rememberUpdatedState(currentOutMs)
    val latestBgmTrack by rememberUpdatedState(activeBgmTrack)
    val latestPlan by rememberUpdatedState(plan)

    fun computePreviewVolume(outMs: Long): Float {
        val clip = latestBgmTrack ?: return 0f
        val baseVol = clip.volume.coerceIn(0f, 1f)
        val p = latestPlan
        if (!clip.duckUnderSpeech || !p.ducking.enabled) return baseVol
        val isSpeaking = p.captions.any { cue -> outMs in cue.outStartMs..cue.outEndMs }
        if (!isSpeaking) return baseVol
        val duckFactor = 10f.pow(p.ducking.duckDb.coerceIn(-30f, 0f) / 20f)
        return (baseVol * duckFactor).coerceIn(0f, 1f)
    }

    fun targetBgmPositionMs(outMs: Long): Long {
        val clip = latestBgmTrack ?: return 0L
        val elapsed = (outMs - clip.outStartMs).coerceAtLeast(0L)
        val rawPos = clip.srcStartMs + elapsed
        val mediaDur = bgmPlayer.duration.takeIf { it > 0L }
        val clipEnd = clip.srcEndMs?.takeIf { it > clip.srcStartMs }
        val loopSpan = when {
            clipEnd != null -> clipEnd - clip.srcStartMs
            mediaDur != null && mediaDur > clip.srcStartMs -> mediaDur - clip.srcStartMs
            else -> null
        }
        return if (clip.looping && loopSpan != null && loopSpan > 0L) {
            clip.srcStartMs + (elapsed % loopSpan)
        } else {
            rawPos
        }
    }

    LaunchedEffect(bgmPlayer, activeBgmUri, activeBgmTrack?.looping, actualPlaying, isVisible, isComparingOriginal) {
        val uri = activeBgmUri
        if (uri == null || !isVisible || isComparingOriginal) {
            if (bgmPlayer.isPlaying) bgmPlayer.pause()
            return@LaunchedEffect
        }
        bgmPlayer.repeatMode = if (latestBgmTrack?.looping == true) {
            Player.REPEAT_MODE_ONE
        } else {
            Player.REPEAT_MODE_OFF
        }
        if (loadedBgmUri != uri) {
            bgmPlayer.setMediaItem(MediaItem.fromUri(uri))
            bgmPlayer.prepare()
            loadedBgmUri = uri
        }
        fun syncOnce() {
            val outMs = latestOutMs
            bgmPlayer.volume = computePreviewVolume(outMs)
            val targetMs = targetBgmPositionMs(outMs)
            if (abs(bgmPlayer.currentPosition - targetMs) > 260L) {
                bgmPlayer.seekTo(targetMs)
            }
        }
        syncOnce()
        if (actualPlaying) {
            if (!bgmPlayer.isPlaying) bgmPlayer.play()
            while (isActive && actualPlaying) {
                syncOnce()
                delay(120L)
            }
        } else if (bgmPlayer.isPlaying) {
            bgmPlayer.pause()
        }
    }

    LaunchedEffect(bgmPlayer, currentOutMs, activeBgmTrack?.volume, activeBgmTrack?.duckUnderSpeech, actualPlaying, activeBgmUri, isVisible, isComparingOriginal) {
        if (activeBgmUri == null || !isVisible || isComparingOriginal) return@LaunchedEffect
        bgmPlayer.volume = computePreviewVolume(currentOutMs)
        if (!actualPlaying) {
            val targetMs = targetBgmPositionMs(currentOutMs)
            if (abs(bgmPlayer.currentPosition - targetMs) > 150L) {
                bgmPlayer.seekTo(targetMs)
            }
        }
    }
}
