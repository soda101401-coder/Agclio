package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.DsPopupTriggerState
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsNestedPopupContent
import com.agclio.ui.designsystem.DsPopupBackHeader
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsSheetActionRow
import com.agclio.ui.designsystem.DsSheetDivider
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.dsElevatedFloatingSurfaceColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val DOT_ROOM_SHEET_UPGRADE_THRESHOLD = 6

/**
 * Lightweight handoff channel allowing Video Studio to send an editing prompt
 * directly into Dot's Video Editing room instead of the developer code workspace.
 */
object TeamDotVideoHandoff {
    data class EditRequest(val prompt: String, val project: com.agclio.core.video.VideoStudioProjectHandoff.Request?)
    private val _pendingPrompt = MutableStateFlow<EditRequest?>(null)
    val pendingPrompt: StateFlow<EditRequest?> = _pendingPrompt.asStateFlow()

    fun requestEdit(prompt: String, project: com.agclio.core.video.VideoStudioProjectHandoff.Request? = null) {
        val clean = prompt.trim()
        if (clean.isNotEmpty()) _pendingPrompt.value = EditRequest(clean, project)
    }

    fun consume(): EditRequest? {
        val value = _pendingPrompt.value
        _pendingPrompt.value = null
        return value
    }
}

internal fun roomDisplayIcon(room: TeamDotRoomSummary): ImageVector = when {
    room.id == TeamDotConversationStore.SOLO_STREAM_ID || room.mode == TeamDotMode.COORDINATOR ->
        DsRoundedIcons.Chat
    TeamDotGroupPreset.fromId(room.presetId) == TeamDotGroupPreset.VIDEO_TEAM ->
        DsRoundedIcons.Video
    TeamDotGroupPreset.fromId(room.presetId) == TeamDotGroupPreset.NOVEL_TEAM ->
        DsRoundedIcons.Edit
    else -> DsRoundedIcons.Agent
}

/**
 * L1 top-bar anchored room switcher popup (used when room count < 6).
 * Uses in-place [DsNestedPopupContent] for creating Video/Novel/Custom rooms
 * without FlowRow pill clutter or empty half-sheet dead space.
 */
@Composable
internal fun TeamDotRoomSwitcherPopup(
    expanded: Boolean,
    trigger: DsPopupTriggerState,
    preferAbove: Boolean = false,
    rooms: List<TeamDotRoomSummary>,
    activeRoomId: String,
    onDismiss: () -> Unit,
    onClosed: () -> Unit,
    onSelectRoom: (String) -> Unit,
    onCreateRoom: (preset: TeamDotGroupPreset?, mode: TeamDotMode) -> Unit,
) {
    var showingCreateMenu by remember { mutableStateOf(false) }
    var afterClose by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun close(action: () -> Unit = {}) {
        if (!expanded || afterClose != null) return
        afterClose = action
        onDismiss()
    }

    DsAnchoredPopup(
        expanded = expanded,
        onDismissRequest = { close() },
        onClosed = {
            // Keep the selected source and create submenu intact throughout exit.
            val action = afterClose
            afterClose = null
            showingCreateMenu = false
            onClosed()
            action?.invoke()
        },
        trigger = trigger,
        detachedMotion = false,
        maxMenuWidth = 304.dp,
        fitContent = true,
        belowAnchor = !preferAbove,
        preferAbove = preferAbove,
    ) {
        DsNestedPopupContent(
            targetState = showingCreateMenu,
            isForward = { from, to -> !from && to },
        ) { inCreateMenu ->
            if (!inCreateMenu) {
                rooms.forEachIndexed { index, room ->
                    val title = roomDisplayTitle(room)
                    val subtitle = roomDisplaySubtitle(room)
                    val selected = room.id == activeRoomId
                    DsActionItem(
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = title,
                                    style = AgclioDesign.typography.rowTitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = subtitle,
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = roomDisplayIcon(room),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        selected = selected,
                        onClick = { close { onSelectRoom(room.id) } },
                    )
                    if (index < rooms.lastIndex) {
                        DsInsetDivider(startIndent = 54.dp)
                    }
                }
                DsHairlineDivider()
                DsActionItem(
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.team_dot_room_create_section),
                                style = AgclioDesign.typography.rowTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${stringResource(R.string.team_dot_room_create_video)} · ${stringResource(R.string.team_dot_room_create_novel)} · ${stringResource(R.string.team_dot_room_create_general)}",
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Add,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    trailingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Right,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    onClick = { showingCreateMenu = true },
                )
            } else {
                DsPopupBackHeader(
                    title = stringResource(R.string.team_dot_room_create_section),
                    onBack = { showingCreateMenu = false },
                )
                DsActionItem(
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.team_dot_room_create_video),
                                style = AgclioDesign.typography.rowTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(R.string.team_dot_group_preset_video_subtitle),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Video,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    onClick = { close { onCreateRoom(TeamDotGroupPreset.VIDEO_TEAM, TeamDotMode.GROUP_CHAT) } },
                )
                DsInsetDivider(startIndent = 54.dp)
                DsActionItem(
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.team_dot_room_create_novel),
                                style = AgclioDesign.typography.rowTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(R.string.team_dot_group_preset_novel_subtitle),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Edit,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    onClick = { close { onCreateRoom(TeamDotGroupPreset.NOVEL_TEAM, TeamDotMode.GROUP_CHAT) } },
                )
                DsInsetDivider(startIndent = 54.dp)
                DsActionItem(
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.team_dot_room_create_general),
                                style = AgclioDesign.typography.rowTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(R.string.team_dot_group_preset_general_subtitle),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Agent,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    onClick = { close { onCreateRoom(TeamDotGroupPreset.GENERAL, TeamDotMode.GROUP_CHAT) } },
                )
            }
        }
    }
}

/**
 * L3 content-fit room switcher sheet (used when room count >= 6).
 * Includes search filtering and in-place [DsMorphingContent] for room creation.
 */
@Composable
internal fun TeamDotRoomSwitcherSheet(
    rooms: List<TeamDotRoomSummary>,
    activeRoomId: String,
    onDismiss: () -> Unit,
    onSelectRoom: (String) -> Unit,
    onCreateRoom: (preset: TeamDotGroupPreset?, mode: TeamDotMode) -> Unit,
) {
    val spacing = AgclioDesign.spacing
    var query by remember { mutableStateOf("") }
    var showingCreatePage by remember { mutableStateOf(false) }

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        DsSheetHeader(
            title = if (showingCreatePage) {
                stringResource(R.string.team_dot_room_create_section)
            } else {
                stringResource(R.string.team_dot_room_switcher_title)
            },
            leading = if (showingCreatePage) {
                {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Back,
                        contentDescription = stringResource(R.string.team_dot_back_cd),
                        onClick = { showingCreatePage = false },
                    )
                }
            } else {
                null
            },
            modifier = Modifier.padding(
                start = spacing.screenHorizontal,
                end = spacing.screenHorizontal,
                bottom = spacing.sm,
            ),
        )

        DsMorphingContent(
            targetState = showingCreatePage,
            direction = { from, to -> if (!from && to) 1 else -1 },
            modifier = Modifier.fillMaxWidth(),
        ) { inCreate ->
            if (!inCreate) {
                val filteredRooms = rooms.filter { room ->
                    val q = query.trim()
                    q.isEmpty() ||
                        room.title.contains(q, ignoreCase = true) ||
                        room.lastPreview.contains(q, ignoreCase = true)
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = spacing.lg),
                ) {
                    if (rooms.size >= DOT_ROOM_SHEET_UPGRADE_THRESHOLD) {
                        DsSearchField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = stringResource(R.string.team_dot_room_switcher_title),
                            clearDescription = stringResource(R.string.accounts_ui_close),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = spacing.screenHorizontal,
                                    end = spacing.screenHorizontal,
                                    bottom = spacing.sm,
                                ),
                        )
                    }
                    filteredRooms.forEachIndexed { index, room ->
                        val selected = room.id == activeRoomId
                        DsSheetActionRow(
                            title = roomDisplayTitle(room),
                            subtitle = roomDisplaySubtitle(room),
                            icon = roomDisplayIcon(room),
                            showChevron = false,
                            trailing = if (selected) {
                                {
                                    Icon(
                                        imageVector = DsRoundedIcons.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                dismiss()
                                onSelectRoom(room.id)
                            },
                        )
                        if (index < filteredRooms.lastIndex) {
                            DsSheetDivider(hasLeadingIcon = true)
                        }
                    }
                    DsHairlineDivider(modifier = Modifier.padding(vertical = spacing.xs))
                    DsSheetActionRow(
                        title = stringResource(R.string.team_dot_room_create_section),
                        subtitle = "${stringResource(R.string.team_dot_room_create_video)} · ${stringResource(R.string.team_dot_room_create_novel)} · ${stringResource(R.string.team_dot_room_create_general)}",
                        icon = DsRoundedIcons.Add,
                        showChevron = true,
                        onClick = { showingCreatePage = true },
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = spacing.lg),
                ) {
                    DsSheetActionRow(
                        title = stringResource(R.string.team_dot_room_create_video),
                        subtitle = stringResource(R.string.team_dot_group_preset_video_subtitle),
                        icon = DsRoundedIcons.Video,
                        showChevron = true,
                        onClick = {
                            dismiss()
                            onCreateRoom(TeamDotGroupPreset.VIDEO_TEAM, TeamDotMode.GROUP_CHAT)
                        },
                    )
                    DsSheetDivider(hasLeadingIcon = true)
                    DsSheetActionRow(
                        title = stringResource(R.string.team_dot_room_create_novel),
                        subtitle = stringResource(R.string.team_dot_group_preset_novel_subtitle),
                        icon = DsRoundedIcons.Edit,
                        showChevron = true,
                        onClick = {
                            dismiss()
                            onCreateRoom(TeamDotGroupPreset.NOVEL_TEAM, TeamDotMode.GROUP_CHAT)
                        },
                    )
                    DsSheetDivider(hasLeadingIcon = true)
                    DsSheetActionRow(
                        title = stringResource(R.string.team_dot_room_create_general),
                        subtitle = stringResource(R.string.team_dot_group_preset_general_subtitle),
                        icon = DsRoundedIcons.Agent,
                        showChevron = true,
                        onClick = {
                            dismiss()
                            onCreateRoom(TeamDotGroupPreset.GENERAL, TeamDotMode.GROUP_CHAT)
                        },
                    )
                }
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
    val shape = DsSquircleShape(AgclioDesign.radii.md)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = spacing.screenHorizontal, vertical = spacing.xxs)
            .clip(shape)
            .background(dsElevatedFloatingSurfaceColor())
            .border(
                BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)),
                shape,
            )
            .padding(horizontal = spacing.sm, vertical = spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.sm),
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(DsSquircleShape(AgclioDesign.radii.sm))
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
