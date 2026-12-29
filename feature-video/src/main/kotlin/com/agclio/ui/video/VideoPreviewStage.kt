package com.agclio.ui.video

import android.graphics.Matrix
import com.agclio.core.video.AssetKind
import com.agclio.core.video.VideoPlanSources
import com.agclio.core.video.spokenStyle
import kotlinx.coroutines.CancellationException
import android.net.Uri
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import com.agclio.core.video.AspectRatio
import com.agclio.core.video.AudioTrackRole
import com.agclio.core.video.CaptionBackground
import com.agclio.core.video.CaptionBackgroundStyle
import com.agclio.core.video.CaptionBitmapOverlay
import com.agclio.core.video.CaptionEvent
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.CaptionStyleConfig
import com.agclio.core.video.VideoFontLibrary
import com.agclio.core.video.CropRect
import com.agclio.core.video.EditPlan
import com.agclio.core.video.KeptSegment
import com.agclio.core.video.KeyframeInterpolator
import com.agclio.core.video.MaskKind
import com.agclio.core.video.Media3VideoEngine
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.OverlayKind
import com.agclio.core.video.OverlayPosition
import com.agclio.core.video.PipTrackItem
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
import com.agclio.core.video.outputAtSource
import com.agclio.core.video.detachedSegment
import com.agclio.core.video.sourceAtOutput
import com.agclio.core.video.speedAtSource

/**
 * Hardware-decoded Media3 ExoPlayer preview stage with:
 * - Seamless pre-buffered `MediaItem.ClippingConfiguration` playlist playback across jump cuts
 * - Hold-to-compare original uncut clip toggle
 * - Center-crop `TextureView` transform + GPU punch-in preview matching [Media3VideoEngine]
 * - Live Compose caption rendering aligned with [EditPlan.safeZone] and [CaptionBitmapOverlay]
 */
@OptIn(UnstableApi::class)
@Composable
internal fun VideoPreviewStage(
    sourceUri: Uri,
    plan: EditPlan,
    currentSourceMs: Long,
    isPlaying: Boolean,
    isVisible: Boolean,
    isComparingOriginal: Boolean,
    showSafeZone: Boolean,
    seekRequestMs: Long?,
    onSeekConsumed: () -> Unit,
    onComparingChanged: (Boolean) -> Unit,
    onPlaybackTick: (sourceMs: Long, isPlaying: Boolean) -> Unit,
    previewEngine: PreviewRenderEngine = PreviewRenderEngine.COMPOSITION_WYSIWYG,
    onFallbackToCompat: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (previewEngine == PreviewRenderEngine.COMPOSITION_WYSIWYG &&
        !isComparingOriginal &&
        plan.keptSegments.isNotEmpty()
    ) {
        VideoCompositionPreviewStage(
            sourceUri = sourceUri,
            plan = plan,
            currentSourceMs = currentSourceMs,
            isVisible = isVisible,
            showSafeZone = showSafeZone,
            seekRequestMs = seekRequestMs,
            onSeekConsumed = onSeekConsumed,
            onComparingChanged = onComparingChanged,
            onPlaybackTick = onPlaybackTick,
            onFallbackToCompat = onFallbackToCompat,
            modifier = modifier,
        )
        return
    }
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val latestPlan by rememberUpdatedState(plan)
    val latestOnTick by rememberUpdatedState(onPlaybackTick)

    val player = remember(context, sourceUri, plan.planId) {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }
    val voiceoverPlayer = remember(context, plan.planId) {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }
    DisposableEffect(voiceoverPlayer) {
        onDispose { voiceoverPlayer.release() }
    }

    var textureViewRef by remember(player) { mutableStateOf<TextureView?>(null) }

    val useClippedPlaylist = !isComparingOriginal && plan.keptSegments.isNotEmpty()
    var assetUris by remember(plan.assets, sourceUri) { mutableStateOf(mapOf(com.agclio.core.video.PRIMARY_ASSET_ID to sourceUri)) }
    var sourceError by remember(plan.planId, sourceUri) { mutableStateOf<String?>(null) }
    LaunchedEffect(plan, sourceUri, isVisible, isComparingOriginal) {
        if (!isVisible || isComparingOriginal) return@LaunchedEffect
        try {
            assetUris = VideoPlanSources.resolve(context, plan, sourceUri)
            sourceError = null
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            player.pause()
            sourceError = error.message ?: "预览素材不可用"
        }
    }
    val segmentTopology = remember(plan.keptSegments, assetUris) {
        plan.keptSegments.map { Triple("${it.assetId}:${assetUris[it.assetId]}", it.srcStartMs, it.srcEndMs) }
    }
    val playlistKey = remember(sourceUri, useClippedPlaylist, segmentTopology) {
        Triple(sourceUri, useClippedPlaylist, segmentTopology)
    }

    var actualPlaying by remember(player) { mutableStateOf(false) }
    var activeSegmentIndex by remember(player) { mutableIntStateOf(0) }
    var liveOutputMs by remember(player) { mutableLongStateOf(0L) }
    var loadedPlaylist by remember(player) {
        mutableStateOf<Triple<Uri, Boolean, List<Triple<String, Long, Long>>>?>(null)
    }
    val latestKey by rememberUpdatedState(playlistKey)
    val latestVisible by rememberUpdatedState(isVisible)

    fun publishPosition() {
        if (loadedPlaylist != latestKey) return
        val segs = latestPlan.keptSegments
        val position = if (latestKey.second && segs.isNotEmpty()) {
            val index = player.currentMediaItemIndex.coerceIn(0, segs.lastIndex)
            val seg = segs[index]
            activeSegmentIndex = index
            val localSrcOffset = player.currentPosition.coerceAtLeast(0L)
            liveOutputMs = seg.outputAtSource(seg.srcStartMs + localSrcOffset).coerceAtMost(seg.outEndMs)
            (seg.srcStartMs + localSrcOffset).coerceIn(seg.srcStartMs, seg.srcEndMs)
        } else {
            val pos = player.currentPosition.coerceIn(0L, latestPlan.probe.durationMs)
            liveOutputMs = VideoStudioUiLogic.mapSourceToOutputMs(latestPlan, pos)
            pos
        }
        val speed = if (latestKey.second) segs.getOrNull(activeSegmentIndex)?.speedAtSource(position) ?: 1f else 1f
        if (kotlin.math.abs(player.playbackParameters.speed - speed) > 1e-3f) {
            player.setPlaybackSpeed(speed)
        }
        latestOnTick(position, latestVisible && player.isPlaying)
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onEvents(playerEventsSource: Player, events: Player.Events) {
                actualPlaying = player.isPlaying
                if (loadedPlaylist == latestKey && player.playbackState == Player.STATE_ENDED && latestKey.second) {
                    player.pause()
                    player.seekTo(0, 0L)
                }
                publishPosition()
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    // The exact loaded source/segments are authoritative, not the just-composed desired list.
    LaunchedEffect(player, playlistKey) {
        if (loadedPlaylist == playlistKey) return@LaunchedEffect
        val wasPlaying = player.playWhenReady && isVisible
        val anchorSrcMs = currentSourceMs.coerceIn(0L, plan.probe.durationMs)
        loadedPlaylist = null
        if (useClippedPlaylist) {
            val items = plan.keptSegments.map { seg ->
                val segUri = if (seg.isPrimaryAsset) sourceUri else assetUris[seg.assetId] ?: return@LaunchedEffect
                if (plan.assets.any { it.assetId == seg.assetId && it.kind == AssetKind.IMAGE }) {
                    return@map MediaItem.Builder().setUri(segUri).setImageDurationMs(seg.outputDurationMs).build()
                }
                MediaItem.Builder().setUri(segUri).setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(seg.srcStartMs).setEndPositionMs(seg.srcEndMs).build()
                ).build()
            }
            val (segIdx, offsetMs) = resolvePlaylistPosition(plan.keptSegments, anchorSrcMs)
            player.setMediaItems(items, segIdx, offsetMs)
        } else {
            player.setMediaItem(MediaItem.fromUri(sourceUri), anchorSrcMs)
        }
        loadedPlaylist = playlistKey
        player.prepare()
        if (wasPlaying) player.play() else player.pause()
        publishPosition()
    }

    LaunchedEffect(player, isVisible, plan.version) {
        if (!isVisible && player.playWhenReady) player.pause()
        publishPosition()
    }

    LaunchedEffect(player, seekRequestMs, loadedPlaylist, isVisible) {
        if (seekRequestMs != null && loadedPlaylist == playlistKey && isVisible) {
            val targetSrcMs = seekRequestMs.coerceIn(0L, latestPlan.probe.durationMs)
            if (useClippedPlaylist) {
                val (segIdx, offsetMs) = resolvePlaylistPosition(latestPlan.keptSegments, targetSrcMs)
                player.seekTo(segIdx, offsetMs)
            } else player.seekTo(targetSrcMs)
            publishPosition()
            onSeekConsumed()
        }
    }

    // Only actual playback needs periodic ticks; pause, buffering, seek and end use native events.
    LaunchedEffect(player, isVisible, actualPlaying) {
        if (!isVisible || !actualPlaying) return@LaunchedEffect
        while (isActive && player.isPlaying) {
            publishPosition()
            delay(33L)
        }
    }

    val activeSegment = remember(plan, activeSegmentIndex, currentSourceMs, isComparingOriginal, useClippedPlaylist) {
        when {
            isComparingOriginal -> null
            useClippedPlaylist -> plan.keptSegments.getOrNull(activeSegmentIndex)
                ?: VideoStudioUiLogic.findActiveSegment(plan, currentSourceMs)
            else -> VideoStudioUiLogic.findActiveSegment(plan, currentSourceMs)
        }
    }
    val currentOutMs = remember(plan, currentSourceMs, liveOutputMs, useClippedPlaylist, loadedPlaylist, playlistKey) {
        if (useClippedPlaylist && loadedPlaylist == playlistKey) {
            liveOutputMs
        } else {
            VideoStudioUiLogic.mapSourceToOutputMs(plan, currentSourceMs)
        }
    }
    val activeCaption = remember(plan, currentOutMs, isComparingOriginal) {
        if (isComparingOriginal || plan.captionPreset == CaptionPreset.OFF) {
            null
        } else {
            VideoStudioUiLogic.findActiveCaption(plan, currentOutMs)
        }
    }
    val activeOverlays = remember(plan, currentOutMs, isComparingOriginal) {
        if (isComparingOriginal) emptyList() else VideoStudioUiLogic.findActiveOverlays(plan, currentOutMs)
    }
    val activePipTracks = remember(plan, currentOutMs, isComparingOriginal) {
        if (isComparingOriginal) emptyList() else VideoStudioUiLogic.findActivePipTracks(plan, currentOutMs)
    }
    val customFontFamily by produceState<FontFamily?>(initialValue = null, plan.captionFontId) {
        value = withContext(Dispatchers.IO) {
            VideoFontLibrary.resolveTypeface(context, plan.captionFontId)?.let { FontFamily(it) }
        }
    }
    val activeCompanionAudioTrack = remember(plan.audioTracks, currentOutMs, isComparingOriginal) {
        if (isComparingOriginal) {
            null
        } else {
            plan.audioTracks.firstOrNull { clip ->
                (clip.role == AudioTrackRole.DUBBING || clip.role == AudioTrackRole.VOICEOVER || clip.role == AudioTrackRole.DETACHED_VOICE) &&
                    clip.volume > 0.01f &&
                    currentOutMs >= clip.outStartMs &&
                    currentOutMs < (clip.outEndMs ?: Long.MAX_VALUE)
            }
        }
    }
    val activeCompanionAudioUri = remember(assetUris, activeCompanionAudioTrack?.assetId) {
        activeCompanionAudioTrack?.let { assetUris[it.assetId] }
    }
    var loadedVoiceoverUri by remember(voiceoverPlayer) { mutableStateOf<Uri?>(null) }

    if (isVisible && !isComparingOriginal) PreviewSfx(plan, assetUris, currentOutMs, actualPlaying)
    BindPreviewBgmPlayer(
        plan = plan,
        assetUris = assetUris,
        currentOutMs = currentOutMs,
        actualPlaying = actualPlaying,
        isVisible = isVisible,
        isComparingOriginal = isComparingOriginal,
    )
    val latestOutMs by rememberUpdatedState(currentOutMs)
    val latestCompanionTrack by rememberUpdatedState(activeCompanionAudioTrack)

    // Live WYSIWYG GPU effects (beauty, pro color grading, 3D LUT, shader FX, and masks) on ExoPlayer.
    val previewLookKey = remember(
        isComparingOriginal,
        activeSegment?.colorGrade,
        activeSegment?.effects,
        activeSegment?.mask,
        activeSegment?.cropFitMode,
    ) {
        if (isComparingOriginal) {
            null
        } else {
            listOf(
                activeSegment?.colorGrade,
                activeSegment?.effects,
                activeSegment?.mask,
                activeSegment?.cropFitMode,
            )
        }
    }
    LaunchedEffect(player, previewLookKey) {
        val effects = if (isComparingOriginal || activeSegment == null) {
            emptyList()
        } else {
            withContext(Dispatchers.IO) {
                Media3VideoEngine.buildPreviewVideoEffects(activeSegment)
            }
        }
        runCatching { player.setVideoEffects(effects) }
    }

    // Speed follows the live player position in publishPosition.
    LaunchedEffect(player, activeSegment?.muted, activeSegment?.audioDetached, activeSegment?.volume, isComparingOriginal) {
        player.volume = when {
            isComparingOriginal -> 1f
            activeSegment?.muted == true || activeSegment?.audioDetached == true -> 0f
            else -> (activeSegment?.volume ?: 1f).coerceIn(0f, 2f)
        }
    }

    // Keep voiceover / detached primary voice synchronized without cancelling coroutine 30 times/sec.
    LaunchedEffect(voiceoverPlayer, activeCompanionAudioUri, actualPlaying, isVisible, isComparingOriginal) {
        val voUri = activeCompanionAudioUri
        if (voUri == null || !isVisible || isComparingOriginal) {
            if (voiceoverPlayer.isPlaying) voiceoverPlayer.pause()
            return@LaunchedEffect
        }
        if (loadedVoiceoverUri != voUri) {
            voiceoverPlayer.setMediaItem(MediaItem.fromUri(voUri))
            voiceoverPlayer.prepare()
            loadedVoiceoverUri = voUri
        }
        fun syncOnce() {
            val clip = latestCompanionTrack ?: return
            voiceoverPlayer.volume = clip.volume.coerceIn(0f, 2f)
            val detached = clip.detachedSegment()
            val targetVoMs = detached?.sourceAtOutput(latestOutMs)
                ?: clip.srcStartMs + (latestOutMs - clip.outStartMs).coerceAtLeast(0L)
            voiceoverPlayer.setPlaybackSpeed(detached?.speedAtSource(targetVoMs) ?: 1f)
            if (kotlin.math.abs(voiceoverPlayer.currentPosition - targetVoMs) > 220L) {
                voiceoverPlayer.seekTo(targetVoMs)
            }
        }
        syncOnce()
        if (actualPlaying) {
            if (!voiceoverPlayer.isPlaying) voiceoverPlayer.play()
            while (isActive && actualPlaying) {
                syncOnce()
                delay(120L)
            }
        } else if (voiceoverPlayer.isPlaying) {
            voiceoverPlayer.pause()
        }
    }

    // When paused and scrubbing, snap companion audio playhead to scrubbed output position.
    LaunchedEffect(voiceoverPlayer, currentOutMs, actualPlaying, activeCompanionAudioUri, isVisible, isComparingOriginal) {
        if (actualPlaying || !isVisible || isComparingOriginal) return@LaunchedEffect
        val clip = activeCompanionAudioTrack ?: return@LaunchedEffect
        if (loadedVoiceoverUri != activeCompanionAudioUri) return@LaunchedEffect
        val detached = clip.detachedSegment()
        val targetVoMs = detached?.sourceAtOutput(currentOutMs)
            ?: clip.srcStartMs + (currentOutMs - clip.outStartMs).coerceAtLeast(0L)
        voiceoverPlayer.setPlaybackSpeed(detached?.speedAtSource(targetVoMs) ?: 1f)
        if (kotlin.math.abs(voiceoverPlayer.currentPosition - targetVoMs) > 120L) {
            voiceoverPlayer.seekTo(targetVoMs)
        }
    }

    // `SafMediaProber` already stores display-oriented width/height; never swap rotation twice.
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
                    if (player.isPlaying) {
                        player.pause()
                    } else {
                        if (useClippedPlaylist && player.playbackState == Player.STATE_ENDED) {
                            player.seekTo(0, 0L)
                        } else if (!useClippedPlaylist && !isComparingOriginal) {
                            val jump = Media3VideoEngine.nextPreviewJumpTargetMs(plan, player.currentPosition)
                            if (jump == Media3VideoEngine.PREVIEW_END_SENTINEL) {
                                player.seekTo(plan.keptSegments.firstOrNull()?.srcStartMs ?: 0L)
                            } else if (jump != null) {
                                player.seekTo(jump)
                            }
                        }
                        player.play()
                    }
                },
        ) {
            val baseScale = if (isComparingOriginal) 1f else (activeSegment?.scale?.coerceIn(0.5f, 3.0f) ?: 1f)
            val focusX = activeSegment?.focusX ?: 0.5f
            val focusY = activeSegment?.focusY ?: 0.38f
            val cropRect = if (isComparingOriginal) null else activeSegment?.cropRect
            val segElapsedMs = if (activeSegment != null) {
                (currentOutMs - activeSegment.outStartMs).coerceAtLeast(0L)
            } else {
                0L
            }
            val kfState = remember(activeSegment, segElapsedMs, isComparingOriginal) {
                if (isComparingOriginal || activeSegment == null || activeSegment.keyframes.isEmpty()) {
                    KeyframeInterpolator.TransformState()
                } else {
                    KeyframeInterpolator.evaluate(activeSegment.keyframes, segElapsedMs)
                }
            }
            val scale = (baseScale * kfState.scale).coerceIn(0.5f, 4f)
            val stageHeight = maxHeight
            val effectiveCropRect = remember(cropRect, kfState.translateX, kfState.translateY) {
                if (cropRect != null &&
                    (kotlin.math.abs(kfState.translateX) > 1e-4f || kotlin.math.abs(kfState.translateY) > 1e-4f)
                ) {
                    val winW = (cropRect.right - cropRect.left).coerceIn(0.05f, 1f)
                    val winH = (cropRect.bottom - cropRect.top).coerceIn(0.05f, 1f)
                    val dx = (-kfState.translateX * winW).coerceIn(-cropRect.left, 1f - cropRect.right)
                    val dy = (-kfState.translateY * winH).coerceIn(-cropRect.top, 1f - cropRect.bottom)
                    CropRect(
                        left = (cropRect.left + dx).coerceIn(0f, 1f - winW),
                        top = (cropRect.top + dy).coerceIn(0f, 1f - winH),
                        right = (cropRect.right + dx).coerceIn(winW, 1f),
                        bottom = (cropRect.bottom + dy).coerceIn(winH, 1f),
                    )
                } else {
                    cropRect
                }
            }
            val latestSourceRatio by rememberUpdatedState(sourceRatio)
            val latestTargetRatio by rememberUpdatedState(targetRatio)
            val latestFocusX by rememberUpdatedState(focusX)
            val latestCropRect by rememberUpdatedState(effectiveCropRect)

            // Keep TextureView aspect-ratio + CropRect transform synchronized with Media3 export.
            LaunchedEffect(textureViewRef, sourceRatio, targetRatio, focusX, effectiveCropRect) {
                textureViewRef?.let { tv ->
                    applyCenterCropTransform(tv, sourceRatio, targetRatio, focusX, effectiveCropRect)
                }
            }

            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).also { tv ->
                        textureViewRef = tv
                        player.setVideoTextureView(tv)
                        tv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                            applyCenterCropTransform(tv, latestSourceRatio, latestTargetRatio, latestFocusX, latestCropRect)
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val flipH = !isComparingOriginal && activeSegment?.flipHorizontal == true
                        val flipV = !isComparingOriginal && activeSegment?.flipVertical == true
                        scaleX = if (flipH) -scale else scale
                        scaleY = if (flipV) -scale else scale
                        rotationZ = (activeSegment?.rotationDegrees?.toFloat() ?: 0f) + kfState.rotationDegrees
                        alpha = kfState.opacity.coerceIn(0.05f, 1f)
                        // When cropRect is active, pan is already applied in pre-crop source coordinates.
                        // Otherwise match Media3 NDC [-1, 1] scale (0.5 * viewport dimension).
                        var tx = if (cropRect == null) kfState.translateX * size.width * 0.5f else 0f
                        var ty = if (cropRect == null) kfState.translateY * size.height * 0.5f else 0f
                        if (baseScale > 1.001f) {
                            val maxTx = (size.width * (baseScale - 1f)) / 2f
                            val maxTy = (size.height * (baseScale - 1f)) / 2f
                            tx += ((0.5f - focusX) * size.width * (baseScale - 1f)).coerceIn(-maxTx, maxTx)
                            ty += ((0.5f - focusY) * size.height * (baseScale - 1f)).coerceIn(-maxTy, maxTy)
                        }
                        translationX = tx
                        translationY = ty
                    },
            )

            if (isVisible && !isComparingOriginal) {
                val mainId = activeSegment?.assetId
                if (mainId != null && plan.assets.any { it.assetId == mainId && it.kind == AssetKind.IMAGE }) {
                    assetUris[mainId]?.let { PreviewImage(it) }
                }
                activePipTracks.forEach { pip ->
                    val asset = plan.assets.firstOrNull { it.assetId == pip.assetId } ?: return@forEach
                    val uri = assetUris[pip.assetId] ?: return@forEach
                    androidx.compose.runtime.key(pip.pipId) {
                        PreviewPip(pip, asset, uri, currentOutMs, actualPlaying, maxWidth, maxHeight)
                    }
                }
                sourceError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            if (showSafeZone) SafeZoneGuideOverlay(plan = plan)

            // Live title / callout / sticker overlays synced to output time
            val typography = plan.captionStyle
            val template = typography?.layout
            if (typography != null && template != null && !isComparingOriginal) {
                TemplateLayers(
                    style = typography, fontId = plan.captionFontId, applyFontToTitles = plan.applyFontToTitles,
                    preset = plan.captionPreset, safe = plan.safeZone, cue = activeCaption, timeMs = currentOutMs,
                    title = activeOverlays.firstOrNull { it.kind == OverlayKind.TITLE },
                )
            }
            activeOverlays.forEach { overlay ->
                if (template != null && overlay.kind == OverlayKind.TITLE) return@forEach
                if (overlay.kind == OverlayKind.IMAGE || overlay.kind == OverlayKind.STICKER) {
                    val uri = overlay.assetId?.let(assetUris::get) ?: return@forEach
                    PreviewSticker(overlay, uri, currentOutMs, maxWidth, maxHeight)
                    return@forEach
                }
                LiveShortFormOverlay(
                    overlay = overlay,
                    currentOutMs = currentOutMs,
                    fontFamily = if (plan.applyFontToTitles) customFontFamily else null,
                )
            }

            if (activeCaption != null && template == null) {
                TemplateLayers(
                    style = plan.spokenStyle(), fontId = plan.captionFontId, applyFontToTitles = false,
                    preset = plan.captionPreset, safe = plan.safeZone, cue = activeCaption, timeMs = currentOutMs,
                    title = null,
                )
            }

            // Center Play badge when paused
            AnimatedVisibility(
                visible = !isPlaying,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.Center),
            ) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .dsMaterialBackdrop(
                            shape = CircleShape,
                            base = Color.Black.copy(alpha = 0.56f),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Play,
                        contentDescription = "播放",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }

        // Top-left compare-mode status badge
        if (isComparingOriginal) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(AgclioDesign.spacing.md)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.68f))
                    .border(AgclioDesign.borders.hairline, Color.White.copy(alpha = 0.24f), CircleShape)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    text = "原片",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
            }
        }

        // Top-right hold-to-compare pill (press & hold to view raw uncut footage)
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(AgclioDesign.spacing.md)
                .dsMaterialBackdrop(
                    shape = CircleShape,
                    base = if (isComparingOriginal) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.88f)
                    } else {
                        Color.Black.copy(alpha = 0.52f)
                    },
                )
                .pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onComparingChanged(true)
                            try {
                                tryAwaitRelease()
                            } finally {
                                onComparingChanged(false)
                            }
                        },
                    )
                }
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (isComparingOriginal) DsRoundedIcons.Eye else DsRoundedIcons.EyeOff,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = "按住对比原片",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = Color.White,
            )
        }
    }
}

private fun resolvePlaylistPosition(segments: List<KeptSegment>, srcMs: Long): Pair<Int, Long> {
    if (segments.isEmpty()) return 0 to 0L
    segments.forEachIndexed { idx, seg ->
        if (srcMs < seg.srcStartMs) return idx to 0L
        if (srcMs in seg.srcStartMs..seg.srcEndMs) return idx to (srcMs - seg.srcStartMs)
    }
    return 0 to 0L
}

private fun applyCenterCropTransform(
    tv: TextureView,
    sourceRatio: Float,
    targetRatio: Float,
    focusX: Float,
    cropRect: CropRect? = null,
) {
    val viewW = tv.width.toFloat()
    val viewH = tv.height.toFloat()
    if (viewW <= 0f || viewH <= 0f || sourceRatio <= 0f || targetRatio <= 0f) return

    val cropW = cropRect?.let { (it.right - it.left).coerceIn(0.1f, 1f) } ?: 1f
    val cropH = cropRect?.let { (it.bottom - it.top).coerceIn(0.1f, 1f) } ?: 1f
    val effectiveSourceRatio = sourceRatio * (cropW / cropH)

    var sx = 1f / cropW
    var sy = 1f / cropH
    if (effectiveSourceRatio > targetRatio) {
        sx *= effectiveSourceRatio / targetRatio
    } else if (effectiveSourceRatio < targetRatio) {
        sy *= targetRatio / effectiveSourceRatio
    }

    val matrix = Matrix()
    matrix.setScale(sx, sy, viewW / 2f, viewH / 2f)
    val anchorX = cropRect?.let { (it.left + it.right) * 0.5f } ?: focusX.coerceIn(0f, 1f)
    val anchorY = cropRect?.let { (it.top + it.bottom) * 0.5f } ?: 0.5f
    if (sx > 1.01f) {
        val maxShiftPx = viewW * (sx - 1f) / 2f
        val desiredShiftPx = ((0.5f - anchorX) * 2f * maxShiftPx).coerceIn(-maxShiftPx, maxShiftPx)
        matrix.postTranslate(desiredShiftPx, 0f)
    }
    if (sy > 1.01f) {
        val maxShiftPy = viewH * (sy - 1f) / 2f
        val desiredShiftPy = ((0.5f - anchorY) * 2f * maxShiftPy).coerceIn(-maxShiftPy, maxShiftPy)
        matrix.postTranslate(0f, desiredShiftPy)
    }
    tv.setTransform(matrix)
}

@Composable
internal fun SafeZoneGuideOverlay(plan: EditPlan) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val left = size.width * plan.safeZone.left
        val right = size.width * (1f - plan.safeZone.right)
        val top = size.height * plan.safeZone.top
        val bottom = size.height * (1f - plan.safeZone.bottom)
        drawRect(
            color = Color(0xCCFFD166),
            topLeft = Offset(left, top),
            size = Size((right - left).coerceAtLeast(0f), (bottom - top).coerceAtLeast(0f)),
            style = Stroke(
                width = 1.5.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
            ),
        )
    }
}
