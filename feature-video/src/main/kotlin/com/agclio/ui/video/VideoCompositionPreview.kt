package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import android.net.Uri
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.key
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
import androidx.media3.effect.MultipleInputVideoGraph
import androidx.media3.transformer.CompositionPlayer
import com.agclio.core.video.AspectRatio
import com.agclio.core.video.AssetKind
import com.agclio.core.video.EditPlan
import com.agclio.core.video.Media3VideoEngine
import com.agclio.core.video.PreviewLiveApplyResult
import com.agclio.core.video.VideoPlanSources
import com.agclio.core.video.VideoPreviewAssetKey
import com.agclio.core.video.VideoPreviewLiveHandle
import com.agclio.core.video.VideoPreviewTopologyKey
import com.agclio.core.video.previewAssetSourceKey
import com.agclio.core.video.previewLiveUpdateKey
import com.agclio.core.video.previewTopologyKey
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
 * - Gates `setComposition()` + `prepare()` behind [VideoPreviewTopologyKey] and caches
 *   [VideoPlanSources.resolve] by [VideoPreviewAssetKey] so non-render metadata edits never
 *   tear down the player.
 * - Hot-updates pro-color/beauty shader uniforms and caption bitmaps via [VideoPreviewLiveHandle]
 *   in place without rebuilding the `Composition`.
 * - Debounces structural edits by 120ms so continuous edits stay responsive.
 * - Automatically falls back to the legacy `ExoPlayer` stage on any playback or surface error
 *   via [onFallbackToCompat], guaranteeing zero black-screen dead ends on quirky Android ROMs.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun VideoCompositionPreviewStage(
    sourceUri: Uri,
    plan: EditPlan,
    currentOutputMs: Long,
    isVisible: Boolean,
    showSafeZone: Boolean,
    seekRequestMs: VideoSeekRequest?,
    onSeekConsumed: () -> Unit,
    onPlaybackTick: (sourceMs: Long, outputMs: Long, isPlaying: Boolean) -> Unit,
    onFallbackToCompat: (reason: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val topologyKey = remember(plan) { plan.previewTopologyKey() }
    val liveUpdateKey = remember(plan) { plan.previewLiveUpdateKey() }
    val latestPlan by rememberUpdatedState(plan)
    val latestTopologyKey by rememberUpdatedState(topologyKey)
    val latestCurrentOutputMs by rememberUpdatedState(currentOutputMs)
    val latestOnTick by rememberUpdatedState(onPlaybackTick)
    val latestVisible by rememberUpdatedState(isVisible)
    val latestFallback by rememberUpdatedState(onFallbackToCompat)

    val hasVideoPip = plan.pipTracks.any { pip -> plan.assets.any { it.assetId == pip.assetId && it.kind == AssetKind.VIDEO } }
    val compositionPlayer = remember(context, sourceUri, plan.planId, hasVideoPip) {
        runCatching {
            CompositionPlayer.Builder(context).apply {
                if (hasVideoPip) setVideoGraphFactory(MultipleInputVideoGraph.Factory())
            }.build().apply {
                repeatMode = Player.REPEAT_MODE_OFF
            }
        }.onFailure { err ->
            latestFallback(err.message ?: context.getString(R.string.video_preview_composition_init_failed))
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
    var preparedTopologyKey by remember(compositionPlayer) { mutableStateOf<VideoPreviewTopologyKey?>(null) }
    var attemptedTopologyKey by remember(compositionPlayer) { mutableStateOf<VideoPreviewTopologyKey?>(null) }
    var liveHandle by remember(compositionPlayer) { mutableStateOf<VideoPreviewLiveHandle?>(null) }
    var cachedAssetKey by remember(compositionPlayer) { mutableStateOf<VideoPreviewAssetKey?>(null) }
    var cachedAssetUris by remember(compositionPlayer) { mutableStateOf<Map<String, Uri>?>(null) }
    var liveOutMs by remember(compositionPlayer) {
        mutableLongStateOf(currentOutputMs)
    }

    fun publishPosition() {
        if (preparedTopologyKey != latestTopologyKey) return
        val outDuration = latestPlan.stats.outputDurationMs.coerceAtLeast(1L)
        val outMs = compositionPlayer.currentPosition.coerceIn(0L, outDuration)
        liveOutMs = outMs
        val srcMs = VideoStudioUiLogic.mapOutputToSourceMs(latestPlan, outMs)
        latestOnTick(srcMs, outMs, latestVisible && compositionPlayer.isPlaying)
    }

    DisposableEffect(compositionPlayer) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                actualPlaying = compositionPlayer.isPlaying
                if (preparedTopologyKey == latestTopologyKey && compositionPlayer.playbackState == Player.STATE_ENDED) {
                    compositionPlayer.pause()
                    compositionPlayer.seekTo(0L)
                }
                publishPosition()
            }

            override fun onPlayerError(error: PlaybackException) {
                val failedKey = attemptedTopologyKey ?: latestTopologyKey
                android.util.Log.w(
                    "VideoCompositionPreview",
                    "CompositionPlayer failed ${latestPlan.planId} v${latestPlan.version}: ${error.errorCodeName}",
                    error,
                )
                if (failedKey != latestTopologyKey) return
                val root = generateSequence<Throwable>(error) { it.cause?.takeUnless { cause -> cause === it } }
                    .take(8).last()
                val detail = root.message?.takeIf { it.isNotBlank() } ?: root.javaClass.simpleName
                latestFallback("${error.errorCodeName}: $detail")
            }
        }
        compositionPlayer.addListener(listener)
        onDispose {
            compositionPlayer.removeListener(listener)
            runCatching { compositionPlayer.release() }
        }
    }

    // Rebuild Composition only when structural topology changes (120ms debounce); reuse resolved asset URIs.
    LaunchedEffect(compositionPlayer, sourceUri, topologyKey) {
        delay(120L)
        val targetPlan = latestPlan
        val wasPlaying = compositionPlayer.playWhenReady && latestVisible
        val anchorOutMs = latestCurrentOutputMs
            .coerceIn(0L, targetPlan.stats.outputDurationMs.coerceAtLeast(0L))
        val assetKey = targetPlan.previewAssetSourceKey(sourceUri.toString())
        val existingAssets = if (cachedAssetKey == assetKey) cachedAssetUris else null
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val assets = existingAssets ?: VideoPlanSources.resolve(context, targetPlan, sourceUri)
                val built = Media3VideoEngine.buildLivePreviewComposition(
                    assetUris = assets,
                    sourceUri = sourceUri,
                    plan = targetPlan,
                    context = context,
                )
                assets to built
            }
        }
        val (resolvedAssets, built) = result.getOrElse { err ->
            latestFallback(err.message ?: context.getString(R.string.video_preview_composition_build_failed))
            return@LaunchedEffect
        }
        cachedAssetKey = assetKey
        cachedAssetUris = resolvedAssets
        runCatching {
            preparedTopologyKey = null
            liveHandle = null
            attemptedTopologyKey = topologyKey
            compositionPlayer.setComposition(built.composition, anchorOutMs)
            compositionPlayer.prepare()
            liveHandle = built.liveHandle
            preparedTopologyKey = topologyKey
            // Catch any hot-update that landed while buildLivePreviewComposition ran on IO.
            if (latestTopologyKey == topologyKey) {
                built.liveHandle.apply(context, latestPlan)
            }
            if (wasPlaying) compositionPlayer.play() else compositionPlayer.pause()
            publishPosition()
        }.onFailure { err ->
            latestFallback(err.message ?: context.getString(R.string.video_preview_composition_load_failed))
        }
    }

    // Hot-update beauty/pro-color uniforms and caption bitmaps without tearing down CompositionPlayer.
    LaunchedEffect(compositionPlayer, liveUpdateKey, preparedTopologyKey) {
        if (preparedTopologyKey != topologyKey) return@LaunchedEffect
        val handle = liveHandle ?: return@LaunchedEffect
        val applyResult = handle.apply(context, latestPlan)
        if (applyResult == PreviewLiveApplyResult.APPLIED && !compositionPlayer.isPlaying) {
            // Coalesce paused slider drags (~30Hz) and nudge the paused frame to repaint with updated uniforms/captions.
            delay(32L)
            if (preparedTopologyKey == latestTopologyKey && !compositionPlayer.isPlaying) {
                compositionPlayer.seekTo(compositionPlayer.currentPosition)
            }
        }
    }

    LaunchedEffect(compositionPlayer, isVisible) {
        if (!isVisible && compositionPlayer.playWhenReady) {
            compositionPlayer.pause()
        }
        publishPosition()
    }

    LaunchedEffect(compositionPlayer, seekRequestMs, preparedTopologyKey, isVisible) {
        if (seekRequestMs != null && preparedTopologyKey == latestTopologyKey && isVisible) {
            val targetOutMs = when (seekRequestMs) {
                is VideoSeekRequest.Output -> seekRequestMs.ms
                is VideoSeekRequest.Source -> VideoStudioUiLogic.mapSourceToOutputMs(latestPlan, seekRequestMs.ms)
            }.coerceIn(0L, latestPlan.stats.outputDurationMs.coerceAtLeast(0L))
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
        Box(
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
            key(compositionPlayer) {
                AndroidView(
                    factory = { ctx ->
                        SurfaceView(ctx).also { sv -> compositionPlayer.setVideoSurfaceView(sv) }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }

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
                        imageVector = DsRoundedIcons.Play,
                        contentDescription = stringResource(R.string.video_preview_play),
                        tint = Color.White,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }

        // Subtle top-left WYSIWYG engine pill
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
                text = stringResource(R.string.video_preview_gpu_badge, formatMsShort(liveOutMs)),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = Color.White.copy(alpha = 0.90f),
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
