package ai.antigem.ui.video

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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import ai.antigem.core.video.AspectRatio
import ai.antigem.core.video.CaptionEvent
import ai.antigem.core.video.CaptionPreset
import ai.antigem.core.video.EditPlan
import ai.antigem.core.video.Media3VideoEngine
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSquircleShape
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.ui.designsystem.dsMaterialBackdrop
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Hardware-decoded Media3 ExoPlayer preview stage with:
 * - Real-time cut-skipping driven by [Media3VideoEngine.nextPreviewJumpTargetMs]
 * - Hold-to-compare original clip toggle
 * - Live GPU punch-in preview honoring eye-line `focusX` / `focusY`
 * - Live Compose caption rendering inside [EditPlan.safeZone]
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
    val latestComparing by rememberUpdatedState(isComparingOriginal)
    val latestOnTick by rememberUpdatedState(onPlaybackTick)

    val player = remember(context) {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    DisposableEffect(player) {
        onDispose {
            player.release()
        }
    }

    LaunchedEffect(sourceUri) {
        player.setMediaItem(MediaItem.fromUri(sourceUri))
        player.prepare()
        val firstStart = latestPlan.keptSegments.firstOrNull()?.srcStartMs ?: 0L
        if (firstStart > 0L) player.seekTo(firstStart)
    }

    LaunchedEffect(isVisible) {
        if (!isVisible && player.isPlaying) {
            player.pause()
        }
    }

    LaunchedEffect(seekRequestMs) {
        if (seekRequestMs != null) {
            player.seekTo(seekRequestMs.coerceAtLeast(0L))
            latestOnTick(seekRequestMs.coerceAtLeast(0L), player.isPlaying)
            onSeekConsumed()
        }
    }

    // 30 Hz playhead sync + real-time cut-skip loop.
    LaunchedEffect(player) {
        while (isActive) {
            val playing = player.isPlaying
            val posMs = player.currentPosition.coerceAtLeast(0L)
            if (playing && !latestComparing) {
                val jumpTo = Media3VideoEngine.nextPreviewJumpTargetMs(latestPlan, posMs)
                if (jumpTo != null) {
                    if (jumpTo == Long.MAX_VALUE) {
                        val restartMs = latestPlan.keptSegments.firstOrNull()?.srcStartMs ?: 0L
                        player.pause()
                        player.seekTo(restartMs)
                        latestOnTick(restartMs, false)
                    } else {
                        player.seekTo(jumpTo)
                        latestOnTick(jumpTo, true)
                    }
                } else {
                    latestOnTick(posMs, true)
                }
            } else {
                latestOnTick(posMs, playing)
            }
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

    val targetRatio = remember(plan.aspectRatio, plan.probe) {
        when (plan.aspectRatio) {
            AspectRatio.PORTRAIT_9X16 -> 9f / 16f
            AspectRatio.LANDSCAPE_16X9 -> 16f / 9f
            AspectRatio.SQUARE_1X1 -> 1f
            AspectRatio.ORIGINAL -> {
                val w = plan.probe.width.coerceAtLeast(1)
                val h = plan.probe.height.coerceAtLeast(1)
                if (plan.probe.rotationDegrees % 180 != 0) h.toFloat() / w.toFloat()
                else w.toFloat() / h.toFloat()
            }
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
                        if (!isComparingOriginal) {
                            val jump = Media3VideoEngine.nextPreviewJumpTargetMs(plan, player.currentPosition)
                            if (jump == Long.MAX_VALUE) {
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

            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).also { tv ->
                        player.setVideoTextureView(tv)
                    }
                },
                update = { tv ->
                    player.setVideoTextureView(tv)
                },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        if (scale > 1.001f) {
                            val maxTx = (size.width * (scale - 1f)) / 2f
                            val maxTy = (size.height * (scale - 1f)) / 2f
                            val desiredTx = (0.5f - focusX) * size.width * scale
                            val desiredTy = (0.5f - focusY) * size.height * scale
                            translationX = desiredTx.coerceIn(-maxTx, maxTx)
                            translationY = desiredTy.coerceIn(-maxTy, maxTy)
                        }
                    },
            )

            // Optional 9:16 platform safe-zone overlay guide
            if (showSafeZone) {
                SafeZoneGuideOverlay(plan = plan)
            }

            // Live Compose caption overlay inside safe zone
            if (activeCaption != null) {
                LiveCaptionOverlay(
                    caption = activeCaption,
                    preset = plan.captionPreset,
                    bottomFraction = plan.safeZone.bottom,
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
    bottomFraction: Float,
    modifier: Modifier = Modifier,
) {
    val lines = if (caption.lines.isNotEmpty()) caption.lines else listOf(caption.text)
    val bottomPad = (bottomFraction * 180f).coerceIn(14f, 64f).dp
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
