package com.agclio.ui.video

import android.net.Uri
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.CompositionPlayer
import com.agclio.core.video.AspectRatio
import com.agclio.core.video.EditPlan
import com.agclio.core.video.Media3VideoEngine
import com.agclio.core.video.VideoBrollLibrary
import com.agclio.core.video.VideoStickerLibrary
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsMaterialBackdrop
import com.agclio.ui.designsystem.dsSurfaceInnerRim
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * WYSIWYG Media3 `CompositionPlayer` preview stage sharing the exact same [Media3VideoEngine]
 * `Composition` graph as hardware export (720p preview canvas, RIFE disabled).
 *
 * - Debounces plan edits by 120ms so continuous slider drags stay responsive.
 * - Automatically falls back to the legacy `ExoPlayer` stage on any playback or surface error
 *   via [onFallbackToCompat], guaranteeing zero black-screen dead ends on quirky Android ROMs.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun VideoCompositionPreviewStage(
    sourceUri: Uri,
    plan: EditPlan,
    currentSourceMs: Long,
    isVisible: Boolean,
    showSafeZone: Boolean,
    seekRequestMs: Long?,
    onSeekConsumed: () -> Unit,
    onComparingChanged: (Boolean) -> Unit,
    onPlaybackTick: (sourceMs: Long, isPlaying: Boolean) -> Unit,
    onFallbackToCompat: (reason: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val latestPlan by rememberUpdatedState(plan)
    val latestOnTick by rememberUpdatedState(onPlaybackTick)
    val latestVisible by rememberUpdatedState(isVisible)
    val latestFallback by rememberUpdatedState(onFallbackToCompat)

    val compositionPlayer = remember(context, sourceUri, plan.planId) {
        runCatching {
            CompositionPlayer.Builder(context).build().apply {
                repeatMode = Player.REPEAT_MODE_OFF
            }
        }.onFailure { err ->
            latestFallback(err.message ?: "CompositionPlayer 初始化失败")
        }.getOrNull()
    }

    if (compositionPlayer == null) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .background(Color(0xFF0A0B0E)),
        )
        return
    }

    var actualPlaying by remember(compositionPlayer) { mutableStateOf(false) }
    var isPrepared by remember(compositionPlayer) { mutableStateOf(false) }
    var liveOutMs by remember(compositionPlayer) {
        mutableLongStateOf(VideoStudioUiLogic.mapSourceToOutputMs(plan, currentSourceMs))
    }

    fun publishPosition() {
        val outDuration = latestPlan.stats.outputDurationMs.coerceAtLeast(1L)
        val outMs = compositionPlayer.currentPosition.coerceIn(0L, outDuration)
        liveOutMs = outMs
        val srcMs = VideoStudioUiLogic.mapOutputToSourceMs(latestPlan, outMs)
        latestOnTick(srcMs, latestVisible && compositionPlayer.isPlaying)
    }

    DisposableEffect(compositionPlayer) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                actualPlaying = compositionPlayer.isPlaying
                if (isPrepared && compositionPlayer.playbackState == Player.STATE_ENDED) {
                    compositionPlayer.pause()
                    compositionPlayer.seekTo(0L)
                }
                publishPosition()
            }

            override fun onPlayerError(error: PlaybackException) {
                latestFallback(error.message ?: "同源硬件预览异常（${error.errorCodeName}）")
            }
        }
        compositionPlayer.addListener(listener)
        onDispose {
            compositionPlayer.removeListener(listener)
            runCatching { compositionPlayer.release() }
        }
    }

    // Debounce plan mutations (120ms) so slider drags don't hammer CompositionPlayer.setComposition().
    LaunchedEffect(compositionPlayer, sourceUri, plan) {
        delay(120L)
        val wasPlaying = compositionPlayer.playWhenReady && isVisible
        val anchorOutMs = VideoStudioUiLogic.mapSourceToOutputMs(plan, currentSourceMs)
            .coerceIn(0L, plan.stats.outputDurationMs.coerceAtLeast(0L))
        val result = withContext(Dispatchers.IO) {
            runCatching {
                VideoStickerLibrary.ensurePlanStickersDownloaded(context, plan)
                VideoBrollLibrary.ensurePlanBrollsDownloaded(context, plan)
                Media3VideoEngine.buildPreviewComposition(
                    sourceUri = sourceUri,
                    plan = plan,
                    context = context,
                )
            }
        }
        val comp = result.getOrElse { err ->
            latestFallback(err.message ?: "构建同源预览管线失败")
            return@LaunchedEffect
        }
        runCatching {
            compositionPlayer.setComposition(comp)
            compositionPlayer.prepare()
            compositionPlayer.seekTo(anchorOutMs)
            isPrepared = true
            if (wasPlaying) compositionPlayer.play() else compositionPlayer.pause()
            publishPosition()
        }.onFailure { err ->
            latestFallback(err.message ?: "加载同源预览失败")
        }
    }

    LaunchedEffect(compositionPlayer, isVisible) {
        if (!isVisible && compositionPlayer.playWhenReady) {
            compositionPlayer.pause()
        }
        publishPosition()
    }

    LaunchedEffect(compositionPlayer, seekRequestMs, isPrepared, isVisible) {
        if (seekRequestMs != null && isPrepared && isVisible) {
            val targetOutMs = VideoStudioUiLogic.mapSourceToOutputMs(latestPlan, seekRequestMs)
                .coerceIn(0L, latestPlan.stats.outputDurationMs.coerceAtLeast(0L))
            compositionPlayer.seekTo(targetOutMs)
            publishPosition()
            onSeekConsumed()
        }
    }

    LaunchedEffect(compositionPlayer, isVisible, actualPlaying) {
        if (!isVisible || !actualPlaying) return@LaunchedEffect
        while (isActive && compositionPlayer.isPlaying) {
            publishPosition()
            delay(33L)
        }
    }

    val sourceRatio = remember(plan.probe.width, plan.probe.height) {
        val w = plan.probe.width.coerceAtLeast(1)
        val h = plan.probe.height.coerceAtLeast(1)
        w.toFloat() / h.toFloat()
    }
    val targetRatio = remember(plan.aspectRatio, sourceRatio) {
        when (plan.aspectRatio) {
            AspectRatio.PORTRAIT_9X16 -> 9f / 16f
            AspectRatio.LANDSCAPE_16X9 -> 16f / 9f
            AspectRatio.SQUARE_1X1 -> 1f
            AspectRatio.ORIGINAL -> sourceRatio
        }
    }
    val stageShape = DsSquircleShape(AgclioDesign.radii.lg)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(stageShape)
            .background(Color(0xFF0A0B0E))
            .dsSurfaceInnerRim(shape = stageShape, tier = DsSurfaceRimTier.TACTILE, enabled = true),
        contentAlignment = Alignment.Center,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxHeight()
                .aspectRatio(targetRatio, matchHeightConstraintsFirst = targetRatio < 1f)
                .clip(DsSquircleShape(AgclioDesign.radii.md))
                .background(Color.Black)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {
                    if (compositionPlayer.isPlaying) {
                        compositionPlayer.pause()
                    } else {
                        if (compositionPlayer.playbackState == Player.STATE_ENDED) {
                            compositionPlayer.seekTo(0L)
                        }
                        compositionPlayer.play()
                    }
                },
        ) {
            AndroidView(
                factory = { ctx ->
                    SurfaceView(ctx).also { sv ->
                        compositionPlayer.setVideoSurfaceView(sv)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )

            if (showSafeZone) {
                SafeZoneGuideOverlay(plan = plan)
            }

            if (!actualPlaying) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(44.dp)
                        .clip(CircleShape)
                        .dsMaterialBackdrop(CircleShape, Color.Black.copy(alpha = 0.56f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.PlayArrow,
                        contentDescription = "播放",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }

        // Subtle top-left WYSIWYG engine pill & top-right compare-original toggle
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(AgclioDesign.spacing.sm)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.52f))
                .padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "同源 GPU · ${formatMsShort(liveOutMs)}",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = Color.White.copy(alpha = 0.90f),
            )
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(AgclioDesign.spacing.sm)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.52f))
                .clickable { onComparingChanged(true) }
                .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text(
                text = "对比原片",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = Color.White,
            )
        }
    }
}

private fun formatMsShort(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format("%d:%02d", min, sec)
}
