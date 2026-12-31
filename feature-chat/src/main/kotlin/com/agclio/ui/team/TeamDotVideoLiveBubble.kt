package com.agclio.ui.team

import android.graphics.BitmapFactory
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.agclio.data.local.AgentPersistentStorage
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.ui.platform.LocalContext
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.localTeamHosts
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.core.video.VideoLivePhase
import com.agclio.core.video.VideoLivePreviewBridge
import com.agclio.core.video.VideoLivePreviewState
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.components.agentLabelShimmer
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsBorder
import com.agclio.ui.designsystem.dsGroupedCardColor

/**
 * Light-info in-stream live video preview bubble for DOT Video Editing rooms.
 * Strictly 3 elements: 2-line minimal header (vector icon + shimmer status label + subtitle),
 * 100% clean live frame viewport, and a single solid pill takeover CTA.
 */
@Composable
internal fun rememberCurrentVideoProject(controller: TeamDotController, roomId: String, enabled: Boolean): DotVideoProjectRef? {
    if (!enabled) return null
    val context = LocalContext.current
    val profile by remember(context) { AgentPersistentStorage.observeActiveProfile(context) }
        .collectAsStateWithLifecycle(initialValue = null)
    val currentProfile = profile ?: return null
    return key(roomId, currentProfile) {
        val projects = remember(controller, roomId, currentProfile) {
            combine(controller.selectedVideoProject, controller.pendingAttachments, controller.timelineMessagesFlow) { selected, attachments, timeline ->
                resolveVideoProject(roomId, currentProfile, selected, attachments, timeline.messagesFor(roomId).orEmpty())
            }.distinctUntilChanged()
        }
        val project by projects.collectAsStateWithLifecycle(initialValue = null)
        project
    }
}

@Composable
internal fun rememberVideoLivePreview(project: DotVideoProjectRef?): State<VideoLivePreviewState?> {
    val context = LocalContext.current
    val host by RustPublicServices.localTeamHosts.collectAsStateWithLifecycle()
    val generation = host?.generation
    if (generation == null || project == null) return remember { mutableStateOf(null) }
    return key(project, generation) {
        val receipt = remember(project, generation) {
            VideoLivePreviewBridge.observe(context, generation, project.planId)
        }
        receipt.collectAsStateWithLifecycle(initialValue = null)
    }
}

@Composable
internal fun TeamDotVideoLiveBubbleHost(
    project: DotVideoProjectRef,
    liveState: VideoLivePreviewState,
    onTakeOver: (DotVideoProjectRef, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    TeamDotVideoLiveBubble(
        state = liveState,
        onTakeOver = { onTakeOver(project, liveState.running) },
        modifier = modifier,
    )
}

@Composable
private fun TeamDotVideoLiveBubble(
    state: VideoLivePreviewState,
    onTakeOver: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val spacing = AgclioDesign.spacing
    val isDark = isAppInDarkTheme()
    val reduced = AgclioDesign.reducedMotion

    val isRunning = state.running
    val bubbleShape = DsSquircleShape(AgclioDesign.radii.lg)
    val frameShape = DsSquircleShape(AgclioDesign.radii.md)

    // Decode only a confirmed current-version frame, and never block Compose's UI thread.
    val (decodeFinished, previewBitmap) = key(state.planId, state.version, state.frameSeq, state.frameVersion, state.hasCurrentFrame) {
        val result by produceState<Pair<Boolean, ImageBitmap?>>(false to null) {
            if (!state.hasCurrentFrame) return@produceState
            val bitmap = withContext(Dispatchers.Default) {
                state.previewJpegBytes?.let { bytes ->
                    runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
                }
            }
            value = true to bitmap
        }
        result
    }
    val headerTitle = stringResource(when {
        isRunning -> videoPhaseLabelRes(state.phase)
        previewBitmap != null -> R.string.team_dot_video_phase_ready
        state.previewError != null || decodeFinished -> R.string.team_dot_video_phase_unavailable
        else -> R.string.team_dot_video_phase_preparing
    })

    val ctaBg = if (isDark) scheme.surfaceContainerHighest else scheme.inverseSurface
    val ctaFg = if (isDark) scheme.onSurface else scheme.inverseOnSurface

    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 304.dp)
                .fillMaxWidth(0.86f)
                .clip(bubbleShape)
                .background(dsGroupedCardColor())
                .dsBorder(
                    BorderStroke(AgclioDesign.borders.hairline, scheme.onSurface.copy(alpha = 0.08f)),
                    bubbleShape,
                )
                .padding(bottom = spacing.sm),
        ) {
            // 1. Minimal 2-line header: vector icon (no breathing dot) + shimmer action label + short subtitle.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = spacing.md, vertical = spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Video,
                    contentDescription = null,
                    tint = scheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = headerTitle,
                        style = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.agentLabelShimmer(
                            active = isRunning,
                            color = scheme.onSurface,
                        ),
                    )
                    Text(
                        text = stringResource(R.string.team_dot_video_bubble_subtitle),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // 2. 100% clean live frame + 3. Single solid pill takeover CTA.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = spacing.sm)
                    .height(184.dp)
                    .clip(frameShape)
                    .background(scheme.surfaceContainerLow)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = stringResource(R.string.team_dot_video_takeover),
                        onClick = onTakeOver,
                    ),
            ) {
                Crossfade(
                    targetState = previewBitmap,
                    animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
                    label = "dot_video_live_frame",
                    modifier = Modifier.fillMaxSize(),
                ) { bitmap ->
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = headerTitle,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(scheme.surfaceContainerLow),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Video,
                                contentDescription = null,
                                tint = scheme.onSurfaceVariant.copy(alpha = 0.28f),
                                modifier = Modifier.size(32.dp),
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = spacing.sm, vertical = spacing.sm)
                        .height(40.dp)
                        .clip(CircleShape)
                        .background(ctaBg)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = stringResource(R.string.team_dot_video_takeover),
                            onClick = onTakeOver,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.team_dot_video_takeover),
                        style = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Medium),
                        color = ctaFg,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

internal fun videoPhaseLabelRes(phase: VideoLivePhase): Int = when (phase) {
    VideoLivePhase.INSPECTING -> R.string.team_dot_video_phase_inspecting
    VideoLivePhase.TRANSCRIBING -> R.string.team_dot_video_phase_transcribing
    VideoLivePhase.VOICEOVER -> R.string.team_dot_video_phase_voiceover
    VideoLivePhase.TEMPLATE -> R.string.team_dot_video_phase_template
    VideoLivePhase.PLANNING -> R.string.team_dot_video_phase_planning
    VideoLivePhase.REVIEWING -> R.string.team_dot_video_phase_reviewing
    VideoLivePhase.EXPORTING -> R.string.team_dot_video_phase_exporting
    VideoLivePhase.READY -> R.string.team_dot_video_phase_ready
}
