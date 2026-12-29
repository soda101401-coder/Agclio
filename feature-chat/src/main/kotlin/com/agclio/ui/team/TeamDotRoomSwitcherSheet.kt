package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsChoiceRow
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsElevatedFloatingSurfaceColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lightweight handoff channel allowing Video Studio to send an editing prompt
 * directly into Dot's Video Editing room instead of the developer code workspace.
 */
object TeamDotVideoHandoff {
    private val _pendingPrompt = MutableStateFlow<String?>(null)
    val pendingPrompt: StateFlow<String?> = _pendingPrompt.asStateFlow()

    fun requestEdit(prompt: String) {
        val clean = prompt.trim()
        if (clean.isNotEmpty()) _pendingPrompt.value = clean
    }

    fun consume(): String? {
        val value = _pendingPrompt.value
        _pendingPrompt.value = null
        return value
    }
}

/**
 * Plan B top-bar room switcher sheet: keeps Dot chat-first on launch while letting
 * the user switch between Solo, Video Editing, Novel Team, and custom rooms in one tap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TeamDotRoomSwitcherSheet(
    rooms: List<TeamDotRoomSummary>,
    activeRoomId: String,
    onDismiss: () -> Unit,
    onSelectRoom: (String) -> Unit,
    onCreateRoom: (preset: TeamDotGroupPreset?, mode: TeamDotMode) -> Unit,
) {
    val spacing = AgclioDesign.spacing
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        title = stringResource(R.string.team_dot_room_switcher_title),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = spacing.screenHorizontal,
                    end = spacing.screenHorizontal,
                    bottom = spacing.md,
                ),
            verticalArrangement = Arrangement.spacedBy(spacing.xs),
        ) {
            rooms.forEachIndexed { index, room ->
                val title = roomDisplayTitle(room)
                val subtitle = roomDisplaySubtitle(room)
                DsChoiceRow(
                    title = title,
                    subtitle = subtitle,
                    selected = room.id == activeRoomId,
                    onClick = {
                        onDismiss()
                        onSelectRoom(room.id)
                    },
                )
                if (index < rooms.lastIndex) {
                    DsInsetDivider(startIndent = spacing.md)
                }
            }

            DsSectionHeader(
                title = stringResource(R.string.team_dot_room_create_section),
                modifier = Modifier.padding(top = spacing.sm),
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing.xs),
                verticalArrangement = Arrangement.spacedBy(spacing.xs),
            ) {
                DsButton(
                    text = stringResource(R.string.team_dot_room_create_video),
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    onClick = {
                        onDismiss()
                        onCreateRoom(TeamDotGroupPreset.VIDEO_TEAM, TeamDotMode.GROUP_CHAT)
                    },
                )
                DsButton(
                    text = stringResource(R.string.team_dot_room_create_novel),
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    onClick = {
                        onDismiss()
                        onCreateRoom(TeamDotGroupPreset.NOVEL_TEAM, TeamDotMode.GROUP_CHAT)
                    },
                )
                DsButton(
                    text = stringResource(R.string.team_dot_room_create_general),
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    onClick = {
                        onDismiss()
                        onCreateRoom(TeamDotGroupPreset.GENERAL, TeamDotMode.GROUP_CHAT)
                    },
                )
            }
        }
    }
}

@Composable
internal fun roomDisplayTitle(room: TeamDotRoomSummary): String = when {
    room.id == TeamDotConversationStore.SOLO_STREAM_ID -> stringResource(R.string.team_dot_room_solo_title)
    room.title.isNotBlank() && room.title != "Dot" -> room.title
    TeamDotGroupPreset.fromId(room.presetId) == TeamDotGroupPreset.VIDEO_TEAM -> VIDEO_TEAM_DEFAULT_GROUP_NAME
    TeamDotGroupPreset.fromId(room.presetId) == TeamDotGroupPreset.NOVEL_TEAM -> NOVEL_TEAM_DEFAULT_GROUP_NAME
    room.mode == TeamDotMode.GROUP_CHAT -> stringResource(R.string.team_dot_group_default_name)
    else -> stringResource(R.string.team_dot_room_solo_title)
}

@Composable
private fun roomDisplaySubtitle(room: TeamDotRoomSummary): String {
    if (room.lastPreview.isNotBlank()) return room.lastPreview
    return when {
        room.mode == TeamDotMode.COORDINATOR -> stringResource(R.string.team_dot_room_solo_subtitle)
        TeamDotGroupPreset.fromId(room.presetId) == TeamDotGroupPreset.VIDEO_TEAM ->
            stringResource(R.string.team_dot_room_video_subtitle)
        TeamDotGroupPreset.fromId(room.presetId) == TeamDotGroupPreset.NOVEL_TEAM ->
            stringResource(R.string.team_dot_room_novel_subtitle)
        else -> stringResource(R.string.team_dot_room_general_subtitle, room.memberCount)
    }
}

/**
 * Compact context strip shown under the Dot top bar in Video Editing rooms,
 * providing one-tap jump back to Video Studio live preview.
 */
@Composable
internal fun TeamDotVideoContextBar(
    onOpenVideoStudio: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = AgclioDesign.spacing
    val shape = DsSquircleShape(AgclioDesign.radius.md)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = spacing.screenHorizontal, vertical = spacing.xxs)
            .clip(shape)
            .background(dsElevatedFloatingSurfaceColor())
            .border(
                BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant),
                shape,
            )
            .padding(horizontal = spacing.sm, vertical = spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.sm),
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(DsSquircleShape(AgclioDesign.radius.sm))
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = DsRoundedIcons.Video,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(16.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.team_dot_video_context_title),
                style = AgclioDesign.typography.rowTitle,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.team_dot_video_context_subtitle),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DsButton(
            text = stringResource(R.string.team_dot_video_open_studio),
            kind = DsButtonKind.SECONDARY,
            size = DsButtonSize.COMPACT,
            onClick = onOpenVideoStudio,
        )
    }
}
