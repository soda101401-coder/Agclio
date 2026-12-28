package com.agclio.ui.video

import android.graphics.Matrix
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
import androidx.compose.runtime.mutableStateOf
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
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Hardware-decoded Media3 ExoPlayer preview stage with:
 * - Seamless pre-buffered `MediaItem.ClippingConfiguration` playlist playback across jump cuts
 * - Hold-to-compare original uncut clip toggle
 * - Center-crop `TextureView` transform + GPU punch-in preview matching [Media3VideoEngine]
 * - Live Compose caption rendering aligned with [EditPlan.safeZone] and [CaptionBitmapOverlay]
 */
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
    modifier: Modifier = Modifier,
) {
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
    val playlistKey = remember(sourceUri, useClippedPlaylist, plan.planId, plan.version, plan.keptSegments, plan.assets) {
        Triple(
            sourceUri,
            useClippedPlaylist,
            plan.keptSegments.map { Triple(it.assetId, it.srcStartMs, it.srcEndMs) },
        )
    }

    var actualPlaying by remember(player) { mutableStateOf(false) }
    var loadedPlaylist by remember(player) {
        mutableStateOf<Triple<Uri, Boolean, List<Triple<String, Long, Long>>>?>(null)
    }
    val latestKey by rememberUpdatedState(playlistKey)
    val latestVisible by rememberUpdatedState(isVisible)

    fun publishPosition() {
        if (loadedPlaylist != latestKey) return
        val ranges = latestKey.third
        val position = if (latestKey.second && ranges.isNotEmpty()) {
            val index = player.currentMediaItemIndex.coerceIn(0, ranges.lastIndex)
            val (_, start, end) = ranges[index]
            (start + player.currentPosition.coerceAtLeast(0L)).coerceIn(start, end)
        } else player.currentPosition.coerceIn(0L, latestPlan.probe.durationMs)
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
        val wasPlaying = player.playWhenReady && isVisible
        val anchorSrcMs = currentSourceMs.coerceIn(0L, plan.probe.durationMs)
        loadedPlaylist = null
        if (useClippedPlaylist) {
            val items = plan.keptSegments.map { seg ->
                val segUri = VideoStudioUiLogic.resolveAssetUri(plan, sourceUri, seg.assetId)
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

    LaunchedEffect(player, isVisible) {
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

    val activeSegment = remember(plan, currentSourceMs, isComparingOriginal) {
        if (isComparingOriginal) null else VideoStudioUiLogic.findActiveSegment(plan, currentSourceMs)
    }
    val currentOutMs = remember(plan, currentSourceMs) {
        VideoStudioUiLogic.mapSourceToOutputMs(plan, currentSourceMs)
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
    val customFontFamily = remember(plan.captionFontId) {
        VideoFontLibrary.resolveTypeface(context, plan.captionFontId)?.let { FontFamily(it) }
    }
    val activeVoiceoverTrack = remember(plan.audioTracks, currentOutMs, isComparingOriginal) {
        if (isComparingOriginal) {
            null
        } else {
            plan.audioTracks.firstOrNull { clip ->
                clip.role == AudioTrackRole.VOICEOVER &&
                    clip.volume > 0.01f &&
                    currentOutMs >= clip.outStartMs &&
                    (clip.outEndMs == null || currentOutMs <= clip.outEndMs)
            }
        }
    }
    val activeVoiceoverUri = remember(plan, sourceUri, activeVoiceoverTrack?.assetId) {
        activeVoiceoverTrack?.let { VideoStudioUiLogic.resolveAssetUri(plan, sourceUri, it.assetId) }
    }
    var loadedVoiceoverUri by remember(voiceoverPlayer) { mutableStateOf<Uri?>(null) }

    // Mirror primary segment mute/volume in preview so voiceover replaces muted original audio cleanly.
    LaunchedEffect(player, activeSegment?.muted, activeSegment?.volume, isComparingOriginal) {
        player.volume = when {
            isComparingOriginal -> 1f
            activeSegment?.muted == true -> 0f
            else -> (activeSegment?.volume ?: 1f).coerceIn(0f, 1.5f)
        }
    }

    // Keep external voiceover track synchronized with main preview playback & scrubbing.
    LaunchedEffect(voiceoverPlayer, activeVoiceoverUri, activeVoiceoverTrack, actualPlaying, isVisible, isComparingOriginal, currentOutMs) {
        val clip = activeVoiceoverTrack
        val voUri = activeVoiceoverUri
        if (clip == null || voUri == null || !isVisible || isComparingOriginal) {
            if (voiceoverPlayer.isPlaying) voiceoverPlayer.pause()
            return@LaunchedEffect
        }
        if (loadedVoiceoverUri != voUri) {
            voiceoverPlayer.setMediaItem(MediaItem.fromUri(voUri))
            voiceoverPlayer.prepare()
            loadedVoiceoverUri = voUri
        }
        voiceoverPlayer.volume = clip.volume.coerceIn(0f, 1.5f)
        val targetVoMs = (clip.srcStartMs + (currentOutMs - clip.outStartMs).coerceAtLeast(0L))
            .let { pos -> clip.srcEndMs?.let { end -> pos.coerceAtMost(end) } ?: pos }
        if (kotlin.math.abs(voiceoverPlayer.currentPosition - targetVoMs) > 220L) {
            voiceoverPlayer.seekTo(targetVoMs)
        }
        if (actualPlaying && !voiceoverPlayer.isPlaying) {
            voiceoverPlayer.play()
        } else if (!actualPlaying && voiceoverPlayer.isPlaying) {
            voiceoverPlayer.pause()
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
            val baseScale = activeSegment?.scale?.coerceAtLeast(1f) ?: 1f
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

            // Keep TextureView aspect-ratio + CropRect transform synchronized with Media3 export.
            LaunchedEffect(textureViewRef, sourceRatio, targetRatio, focusX, cropRect) {
                textureViewRef?.let { tv ->
                    applyCenterCropTransform(tv, sourceRatio, targetRatio, focusX, cropRect)
                }
            }

            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).also { tv ->
                        textureViewRef = tv
                        player.setVideoTextureView(tv)
                        tv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                            applyCenterCropTransform(tv, sourceRatio, targetRatio, focusX, cropRect)
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        rotationZ = kfState.rotationDegrees
                        alpha = kfState.opacity.coerceIn(0.05f, 1f)
                        var tx = kfState.translateX * size.width
                        var ty = kfState.translateY * size.height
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

            // Optional 9:16 platform safe-zone overlay guide
            if (showSafeZone) {
                SafeZoneGuideOverlay(plan = plan)
            }

            // Live PiP placement & mask geometry preview
            activePipTracks.forEach { pip ->
                LivePipPreviewBadge(
                    pip = pip,
                    stageWidth = maxWidth,
                    stageHeight = maxHeight,
                )
            }

            // Live title / callout / sticker overlays synced to output time
            activeOverlays.forEach { overlay ->
                LiveShortFormOverlay(
                    overlay = overlay,
                    currentOutMs = currentOutMs,
                    fontFamily = if (plan.applyFontToTitles) customFontFamily else null,
                )
            }

            // Live Compose caption overlay positioned proportionally inside safeZone.bottom
            if (activeCaption != null) {
                LiveCaptionOverlay(
                    caption = activeCaption,
                    currentOutMs = currentOutMs,
                    preset = plan.captionPreset,
                    captionStyle = plan.captionStyle,
                    fontFamily = customFontFamily,
                    bottomPad = (stageHeight * plan.safeZone.bottom.coerceIn(0.04f, 0.55f))
                        .coerceAtLeast(12.dp),
                    modifier = Modifier.align(Alignment.BottomCenter),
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
private fun SafeZoneGuideOverlay(plan: EditPlan) {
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

@Composable
private fun LivePipPreviewBadge(
    pip: PipTrackItem,
    stageWidth: Dp,
    stageHeight: Dp,
) {
    val boxW = (stageWidth * pip.scale.coerceIn(0.18f, 0.52f)).coerceAtLeast(48.dp)
    val boxH = if (pip.mask?.kind == MaskKind.CIRCLE) boxW else boxW * 1.25f
    val shape = when (pip.mask?.kind) {
        MaskKind.CIRCLE -> CircleShape
        else -> DsSquircleShape(AgclioDesign.radii.md)
    }
    val offsetX = (stageWidth * pip.x.coerceIn(0.12f, 0.88f) - boxW / 2f).coerceIn(4.dp, (stageWidth - boxW).coerceAtLeast(4.dp))
    val offsetY = (stageHeight * pip.y.coerceIn(0.12f, 0.88f) - boxH / 2f).coerceIn(4.dp, (stageHeight - boxH).coerceAtLeast(4.dp))

    Box(
        modifier = Modifier
            .padding(start = offsetX, top = offsetY)
            .size(width = boxW, height = boxH)
            .graphicsLayer {
                alpha = pip.opacity.coerceIn(0.2f, 1f)
                rotationZ = pip.rotationDegrees
            }
            .clip(shape)
            .background(Color(0xB8181C24))
            .border(1.2.dp, Color.White.copy(alpha = 0.65f), shape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "PiP · ${pip.assetId}",
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
            color = Color.White,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun LiveShortFormOverlay(
    overlay: OverlayItem,
    currentOutMs: Long,
    fontFamily: FontFamily? = null,
) {
    val elapsedMs = (currentOutMs - overlay.outStartMs).coerceAtLeast(0L)
    val anim = KeyframeInterpolator.evaluateEntrance(overlay.entranceAnim, elapsedMs)
    val align = when (overlay.position) {
        OverlayPosition.TOP -> Alignment.TopCenter
        OverlayPosition.CENTER -> Alignment.Center
        OverlayPosition.BOTTOM -> Alignment.BottomCenter
        OverlayPosition.TOP_LEFT -> Alignment.TopStart
        OverlayPosition.TOP_RIGHT -> Alignment.TopEnd
        OverlayPosition.BOTTOM_LEFT -> Alignment.BottomStart
        OverlayPosition.BOTTOM_RIGHT -> Alignment.BottomEnd
    }
    val badgeBg = when (overlay.kind) {
        OverlayKind.CALLOUT, OverlayKind.STICKER -> Color(0xE6FFD166)
        else -> Color(0xCC14171F)
    }
    val badgeFg = when (overlay.kind) {
        OverlayKind.CALLOUT, OverlayKind.STICKER -> Color(0xFF14171F)
        else -> Color.White
    }
    val label = overlay.text.ifBlank { overlay.subtitle.orEmpty().ifBlank { overlay.kind.name } }

    Box(modifier = Modifier.fillMaxSize().padding(14.dp)) {
        Column(
            modifier = Modifier
                .align(align)
                .graphicsLayer {
                    val s = (overlay.scale * anim.scale).coerceIn(0.4f, 2.5f)
                    scaleX = s
                    scaleY = s
                    rotationZ = overlay.rotationDegrees + anim.rotationDegrees
                    alpha = (overlay.opacity * anim.opacity).coerceIn(0f, 1f)
                    translationY = anim.translateY * 40f
                }
                .clip(DsSquircleShape(AgclioDesign.radii.sm))
                .background(badgeBg)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.Bold,
                    fontFamily = fontFamily ?: FontFamily.Default,
                ),
                color = badgeFg,
                textAlign = TextAlign.Center,
            )
            if (!overlay.subtitle.isNullOrBlank() && overlay.text.isNotBlank()) {
                Text(
                    text = overlay.subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = fontFamily ?: FontFamily.Default,
                    ),
                    color = badgeFg.copy(alpha = 0.82f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun LiveCaptionOverlay(
    caption: CaptionEvent,
    currentOutMs: Long,
    preset: CaptionPreset,
    captionStyle: CaptionStyleConfig? = null,
    fontFamily: FontFamily? = null,
    bottomPad: Dp,
    modifier: Modifier = Modifier,
) {
    val lines = if (caption.lines.isNotEmpty()) caption.lines else listOf(caption.text)
    val activeWordIdx = remember(caption, currentOutMs) {
        VideoStudioUiLogic.findActiveCaptionWordIndex(caption, currentOutMs)
    }
    val effectiveBg = remember(captionStyle, preset) {
        when {
            captionStyle != null -> captionStyle.background?.takeIf { it.style != CaptionBackgroundStyle.NONE }
            preset == CaptionPreset.BOLD_CARD -> CaptionBackground(
                style = CaptionBackgroundStyle.BLOCK,
                color = "#14171F",
                alpha = 0.88f,
            )
            preset == CaptionPreset.MINIMAL -> CaptionBackground(
                style = CaptionBackgroundStyle.PER_LINE,
                color = "#14171F",
                alpha = 0.54f,
            )
            else -> null
        }
    }
    val useOutline = captionStyle?.outline ?: (preset == CaptionPreset.CLEAN)
    val softFadeMs = (captionStyle?.softFadeMs ?: 0).coerceIn(0, 600)
    val fadeAlpha = CaptionBitmapOverlay.computeSoftFadeAlpha(
        timeMs = currentOutMs,
        startMs = caption.outStartMs,
        endMs = caption.outEndMs,
        fadeMs = softFadeMs,
    )
    val textColor = remember(captionStyle, preset) {
        captionStyle?.textColor?.let { hex ->
            runCatching { Color(android.graphics.Color.parseColor(hex.trim())) }.getOrNull()
        } ?: when (preset) {
            CaptionPreset.BOLD_CARD -> Color(0xFFFFD166)
            else -> Color.White
        }
    }
    val bgTint = remember(effectiveBg) {
        effectiveBg?.let { bg ->
            val base = runCatching { Color(android.graphics.Color.parseColor(bg.color.trim())) }.getOrDefault(Color.Black)
            base.copy(alpha = bg.alpha.coerceIn(0f, 1f))
        }
    }
    val highlightColor = Color(0xFFFFD166)
    val containerShape = DsSquircleShape(AgclioDesign.radii.sm)
    val resolvedFontFamily = fontFamily ?: FontFamily.Default
    val outlineColor = remember(captionStyle?.outlineColor) {
        captionStyle?.outlineColor?.let { hex ->
            runCatching { Color(android.graphics.Color.parseColor(hex.trim())) }.getOrNull()
        } ?: Color(0xFF0C0C0E)
    }
    val outlineWeight = (captionStyle?.outlineWidth ?: 0.35f).coerceIn(0f, 1f)
    val textShadow = if (useOutline || effectiveBg == null) {
        Shadow(
            color = (if (useOutline) outlineColor else Color.Black).copy(alpha = if (useOutline) 0.96f else 0.78f),
            offset = Offset(0f, if (useOutline) 0.8f + outlineWeight * 1.4f else 1.5f),
            blurRadius = if (useOutline) 1.6f + outlineWeight * 3.0f else 4f,
        )
    } else {
        null
    }
    val textSize = if (preset == CaptionPreset.BOLD_CARD) 14.sp else 13.sp

    Column(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = fadeAlpha }
            .padding(start = 12.dp, end = 12.dp, bottom = bottomPad),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (effectiveBg?.style == CaptionBackgroundStyle.PER_LINE && bgTint != null) {
            lines.forEach { line ->
                Box(
                    modifier = Modifier
                        .clip(containerShape)
                        .background(bgTint)
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = line,
                        color = textColor,
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = textSize,
                            fontWeight = FontWeight.Bold,
                            fontFamily = resolvedFontFamily,
                            shadow = textShadow,
                        ),
                    )
                }
            }
        } else {
            val containerModifier = when {
                effectiveBg?.style == CaptionBackgroundStyle.GRADIENT_FADE && bgTint != null -> Modifier
                    .clip(containerShape)
                    .background(
                        Brush.horizontalGradient(
                            0f to Color.Transparent,
                            0.18f to bgTint,
                            0.82f to bgTint,
                            1f to Color.Transparent,
                        ),
                    )
                    .padding(horizontal = 22.dp, vertical = 4.dp)
                effectiveBg?.style == CaptionBackgroundStyle.BLOCK && bgTint != null -> Modifier
                    .clip(containerShape)
                    .background(bgTint)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                else -> Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            }
            Column(
                modifier = containerModifier,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (captionStyle == null && caption.words.isNotEmpty() && lines.size == 1 && preset == CaptionPreset.BOLD_CARD) {
                    val annotated = buildAnnotatedString {
                        caption.words.forEachIndexed { idx, w ->
                            val isCurrent = idx == activeWordIdx
                            withStyle(
                                SpanStyle(
                                    color = if (isCurrent) highlightColor else textColor,
                                    fontWeight = if (isCurrent) FontWeight.ExtraBold else FontWeight.Bold,
                                ),
                            ) {
                                append(w.text)
                            }
                        }
                    }
                    Text(
                        text = annotated,
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = textSize,
                            fontFamily = resolvedFontFamily,
                            shadow = textShadow,
                        ),
                    )
                } else {
                    lines.forEach { line ->
                        Text(
                            text = line,
                            color = textColor,
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = textSize,
                                fontWeight = FontWeight.Bold,
                                fontFamily = resolvedFontFamily,
                                shadow = textShadow,
                            ),
                        )
                    }
                }
            }
        }
    }
}

