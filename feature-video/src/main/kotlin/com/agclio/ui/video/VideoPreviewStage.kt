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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.agclio.core.video.AspectRatio
import com.agclio.core.video.CaptionEvent
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.EditPlan
import com.agclio.core.video.KeptSegment
import com.agclio.core.video.Media3VideoEngine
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

    var textureViewRef by remember(player) { mutableStateOf<TextureView?>(null) }

    val useClippedPlaylist = !isComparingOriginal && plan.keptSegments.isNotEmpty()
    val playlistKey = remember(sourceUri, useClippedPlaylist, plan.planId, plan.version, plan.keptSegments) {
        Triple(sourceUri, useClippedPlaylist, plan.keptSegments.map { it.srcStartMs to it.srcEndMs })
    }

    var actualPlaying by remember(player) { mutableStateOf(false) }
    var loadedPlaylist by remember(player) { mutableStateOf<Triple<Uri, Boolean, List<Pair<Long, Long>>>?>(null) }
    val latestKey by rememberUpdatedState(playlistKey)
    val latestVisible by rememberUpdatedState(isVisible)

    fun publishPosition() {
        if (loadedPlaylist != latestKey) return
        val ranges = latestKey.third
        val position = if (latestKey.second && ranges.isNotEmpty()) {
            val index = player.currentMediaItemIndex.coerceIn(0, ranges.lastIndex)
            val (start, end) = ranges[index]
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
                MediaItem.Builder().setUri(sourceUri).setClippingConfiguration(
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
            val scale = activeSegment?.scale?.coerceAtLeast(1f) ?: 1f
            val focusX = activeSegment?.focusX ?: 0.5f
            val focusY = activeSegment?.focusY ?: 0.38f
            val stageHeight = maxHeight

            // Keep TextureView aspect-ratio transform synchronized with `LAYOUT_SCALE_TO_FIT_WITH_CROP`.
            LaunchedEffect(textureViewRef, sourceRatio, targetRatio, focusX) {
                textureViewRef?.let { tv ->
                    applyCenterCropTransform(tv, sourceRatio, targetRatio, focusX)
                }
            }

            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).also { tv ->
                        textureViewRef = tv
                        player.setVideoTextureView(tv)
                        tv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                            applyCenterCropTransform(tv, sourceRatio, targetRatio, focusX)
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        if (scale > 1.001f) {
                            val maxTx = (size.width * (scale - 1f)) / 2f
                            val maxTy = (size.height * (scale - 1f)) / 2f
                            val desiredTx = (0.5f - focusX) * size.width * (scale - 1f)
                            val desiredTy = (0.5f - focusY) * size.height * (scale - 1f)
                            translationX = desiredTx.coerceIn(-maxTx, maxTx)
                            translationY = desiredTy.coerceIn(-maxTy, maxTy)
                        }
                    },
            )

            // Optional 9:16 platform safe-zone overlay guide
            if (showSafeZone) {
                SafeZoneGuideOverlay(plan = plan)
            }

            // Live Compose caption overlay positioned proportionally inside safeZone.bottom
            if (activeCaption != null) {
                LiveCaptionOverlay(
                    caption = activeCaption,
                    preset = plan.captionPreset,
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
) {
    val viewW = tv.width.toFloat()
    val viewH = tv.height.toFloat()
    if (viewW <= 0f || viewH <= 0f || sourceRatio <= 0f || targetRatio <= 0f) return

    var sx = 1f
    var sy = 1f
    if (sourceRatio > targetRatio) {
        sx = sourceRatio / targetRatio
    } else if (sourceRatio < targetRatio) {
        sy = targetRatio / sourceRatio
    }

    val matrix = Matrix()
    matrix.setScale(sx, sy, viewW / 2f, viewH / 2f)
    if (sx > 1.01f) {
        val maxShiftPx = viewW * (sx - 1f) / 2f
        val desiredShiftPx = ((0.5f - focusX.coerceIn(0f, 1f)) * 2f * maxShiftPx)
            .coerceIn(-maxShiftPx, maxShiftPx)
        matrix.postTranslate(desiredShiftPx, 0f)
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
private fun LiveCaptionOverlay(
    caption: CaptionEvent,
    preset: CaptionPreset,
    bottomPad: Dp,
    modifier: Modifier = Modifier,
) {
    val lines = if (caption.lines.isNotEmpty()) caption.lines else listOf(caption.text)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, bottom = bottomPad),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        val bgColor = when (preset) {
            CaptionPreset.CLEAN -> Color.Transparent
            CaptionPreset.BOLD_CARD -> Color(0xE014171F)
            CaptionPreset.MINIMAL -> Color(0x8814171F)
            CaptionPreset.OFF -> Color.Transparent
        }
        val textColor = when (preset) {
            CaptionPreset.BOLD_CARD -> Color(0xFFFFD166)
            else -> Color.White
        }
        val containerShape = DsSquircleShape(AgclioDesign.radii.sm)
        Column(
            modifier = Modifier
                .clip(containerShape)
                .background(bgColor)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            lines.forEach { line ->
                Text(
                    text = line,
                    color = textColor,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = if (preset == CaptionPreset.BOLD_CARD) 14.sp else 13.sp,
                        fontWeight = FontWeight.Bold,
                        shadow = Shadow(
                            color = Color.Black.copy(alpha = 0.85f),
                            offset = Offset(0f, 1.5f),
                            blurRadius = 4f,
                        ),
                    ),
                )
            }
        }
    }
}

