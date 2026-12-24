package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil.compose.AsyncImage
import ai.antigem.data.media.YouTubeMediaSessionManager
import ai.antigem.theme.isAppInDarkTheme
import kotlin.math.roundToInt
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.ui.designsystem.dsElasticPress
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import ai.antigem.ui.designsystem.dsSoftPopoverShadow
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import ai.antigem.theme.AgclioDesign
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Floating in-app controller for active YouTube playback across Chat, IDE, Browser, and Terminal.
 * Provides instant Play/Pause toggle and Stop/Kill button to terminate background playback and free CPU & RAM.
 */
@Composable
fun FloatingVideoPlayerOverlay(
    modifier: Modifier = Modifier
) {
    val playback by YouTubeMediaSessionManager.playbackState.collectAsStateWithLifecycle()
    val activeState = playback ?: return
    val context = androidx.compose.ui.platform.LocalContext.current
    val thumbnailRequest = remember(context, activeState.thumbnailUrl) {
        activeState.thumbnailUrl?.takeIf { it.isNotBlank() }?.let { url ->
            buildAgclioImageRequest(context, url, crossfade = false)
        }
    }

    var isExpanded by remember { mutableStateOf(false) }

    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val screenWidthPx = with(density) { configuration.screenWidthDp.dp.toPx() }
    val screenHeightPx = with(density) { configuration.screenHeightDp.dp.toPx() }

    val minX = 16f
    val minY = 40f
    val maxX = (screenWidthPx - with(density) { if (isExpanded) 290.dp.toPx() else 56.dp.toPx() }).coerceAtLeast(minX)
    val maxY = (screenHeightPx - with(density) { 120.dp.toPx() }).coerceAtLeast(minY)

    var offsetX by remember { mutableStateOf((screenWidthPx - with(density) { 68.dp.toPx() }).coerceIn(minX, maxX)) }
    var offsetY by remember { mutableStateOf((screenHeightPx * 0.25f).coerceIn(minY, maxY)) }

    LaunchedEffect(maxX, maxY) {
        offsetX = offsetX.coerceIn(minX, maxX)
        offsetY = offsetY.coerceIn(minY, maxY)
    }

    val isDark = isAppInDarkTheme()
    val bgColor = ai.antigem.theme.AppColors.card
    val contentColor = ai.antigem.theme.AppColors.current.onBackground

    Box(
        modifier = modifier
            .fillMaxSize()
            .zIndex(120f)
    ) {
        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = offsetX.roundToInt(),
                        y = offsetY.roundToInt()
                    )
                }
                .pointerInput(isExpanded, maxX, maxY) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        offsetX = (offsetX + dragAmount.x).coerceIn(minX, maxX)
                        offsetY = (offsetY + dragAmount.y).coerceIn(minY, maxY)
                    }
                }
        ) {
            if (!isExpanded) {
                val expandLabel = stringResource(R.string.floating_video_player_overlay_expand_controls, activeState.title)
                // Compact Floating Circle Button
                Surface(
                    onClick = { isExpanded = true },
                    shape = CircleShape,
                    color = bgColor,
                    border = null,
                    shadowElevation = 0.dp,
                    modifier = Modifier
                        .size(50.dp)
                        .dsElasticPress(highlightShape = CircleShape)
                        .dsFloatingControlElevation(shape = CircleShape, isDark = isDark)
                        .dsSurfaceInnerRim(shape = CircleShape, tier = DsSurfaceRimTier.FLOATING)
                        .semantics {
                            contentDescription = expandLabel
                            role = Role.Button
                        }
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        if (!activeState.thumbnailUrl.isNullOrBlank()) {
                            AsyncImage(
                                model = thumbnailRequest,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(CircleShape)
                            )
                            // Translucent dark veil
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color.Black.copy(alpha = 0.45f))
                            )
                        }

                        // Central Play/Pause badge
                        Icon(
                            imageVector = if (activeState.isPlaying) DsRoundedIcons.Pause else DsRoundedIcons.Play,
                            contentDescription = null,
                            tint = if (!activeState.thumbnailUrl.isNullOrBlank()) Color.White else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(22.dp)
                        )

                        // Active Playback Status Dot
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(3.dp)
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.error)
                        )
                    }
                }
            } else {
                // Expanded Floating Control Card
                val expandedShape = RoundedCornerShape(14.dp)
                Surface(
                    shape = expandedShape,
                    color = bgColor.copy(alpha = 0.96f),
                    border = null,
                    shadowElevation = 0.dp,
                    modifier = Modifier
                        .width(280.dp)
                        .wrapContentHeight()
                        .dsSoftPopoverShadow(
                            elevation = if (isDark) 14.dp else 16.dp,
                            cornerRadius = 14.dp,
                            isDark = isDark,
                            alphaScale = 0.96f,
                        )
                        .dsSurfaceInnerRim(shape = expandedShape, tier = DsSurfaceRimTier.FLOATING)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Mini Video Thumbnail
                            Box(
                                modifier = Modifier
                                    .size(width = 44.dp, height = 28.dp)
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(Color.Black),
                                contentAlignment = Alignment.Center
                            ) {
                                if (!activeState.thumbnailUrl.isNullOrBlank()) {
                                    AsyncImage(
                                        model = thumbnailRequest,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Icon(
                                        imageVector = DsRoundedIcons.Play,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.width(8.dp))

                            // Title and Time info
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = activeState.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = contentColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val posFormatted = formatMs(activeState.positionMs)
                                val durFormatted = formatMs(activeState.durationMs)
                                Text(
                                    text = "$posFormatted / $durFormatted",
                                    fontSize = 11.sp,
                                    color = contentColor.copy(alpha = 0.65f)
                                )
                            }

                            // Header actions: Collapse & Close
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                // Collapse Button
                                DsIconButton(
                                    icon = DsRoundedIcons.Up,
                                    label = stringResource(R.string.agent_tool_call_card_collapse),
                                    onClick = { isExpanded = false },
                                    tint = contentColor.copy(alpha = 0.6f),
                                    iconSize = 16.dp,
                                    modifier = Modifier.size(28.dp)
                                )

                                // Close / Stop Playback Button
                                DsIconButton(
                                    icon = DsIconKind.Close.vector,
                                    label = stringResource(R.string.floating_video_player_overlay_stop_close),
                                    onClick = {
                                        isExpanded = false
                                        YouTubeMediaSessionManager.release()
                                    },
                                    tint = MaterialTheme.colorScheme.error.copy(alpha = 0.75f),
                                    iconSize = 16.dp,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // Controls Row: Play/Pause, Seek Back/Forward
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Seek -10s
                            DsButton(
                                text = stringResource(R.string.floating_video_player_overlay_10s),
                                onClick = {
                                    val newPos = (activeState.positionMs - 10000L).coerceAtLeast(0L)
                                    YouTubeMediaSessionManager.seekTo(newPos)
                                },
                                kind = DsButtonKind.SECONDARY,
                                minHeight = 32.dp
                            )

                            Spacer(modifier = Modifier.width(10.dp))

                            // Play / Pause Toggle
                            DsCircleIconButton(
                                icon = if (activeState.isPlaying) DsRoundedIcons.Pause else DsRoundedIcons.Play,
                                contentDescription = if (activeState.isPlaying) stringResource(R.string.chat_audio_player_pause) else stringResource(R.string.chat_audio_player_play),
                                onClick = {
                                    if (activeState.isPlaying) {
                                        YouTubeMediaSessionManager.pause()
                                    } else {
                                        YouTubeMediaSessionManager.play()
                                    }
                                },
                                size = 34.dp,
                                iconSize = 18.dp,
                                containerColor = if (activeState.isPlaying) AppColors.current.danger else MaterialTheme.colorScheme.primary,
                                contentColor = if (activeState.isPlaying) Color.White else MaterialTheme.colorScheme.onPrimary,
                                border = null
                            )

                            Spacer(modifier = Modifier.width(10.dp))

                            // Seek +10s
                            DsButton(
                                text = stringResource(R.string.floating_video_player_overlay_10s_2),
                                onClick = {
                                    val newPos = (activeState.positionMs + 10000L).coerceAtMost(activeState.durationMs.coerceAtLeast(0L))
                                    YouTubeMediaSessionManager.seekTo(newPos)
                                },
                                kind = DsButtonKind.SECONDARY,
                                minHeight = 32.dp
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatMs(ms: Long): String {
    if (ms <= 0L) return "0:00"
    val totalSec = ms / 1000
    val minutes = totalSec / 60
    val seconds = totalSec % 60
    return String.format("%d:%02d", minutes, seconds)
}
