package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarIconButton
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Composable
private fun TeamDotDiscussionPaceSetting() {
    val prefs = TeamDotPreferences.get(LocalContext.current)
    val paceFlow = remember(prefs) { prefs.config.map { it.autonomousChatPace }.distinctUntilChanged() }
    val pace by paceFlow.collectAsStateWithLifecycle(initialValue = prefs.config.value.autonomousChatPace)
    DsSettingsGroup(count = 1) {
        DsOptionRow(
            title = stringResource(R.string.team_dot_discussion_pace),
            options = listOf(
                DsSegmentOption(AutonomousChatPace.QUIET, stringResource(R.string.team_dot_discussion_pace_quiet)),
                DsSegmentOption(AutonomousChatPace.BALANCED, stringResource(R.string.team_dot_discussion_pace_balanced)),
                DsSegmentOption(AutonomousChatPace.LIVELY, stringResource(R.string.team_dot_discussion_pace_lively)),
            ),
            selected = pace,
            onSelect = { next -> prefs.update { it.copy(autonomousChatPace = next) } },
        )
    }
    DsSectionFooter(text = stringResource(R.string.team_dot_discussion_pace_hint))
}

/**
 * WeChat/Telegram-style Group Info sheet for Dot Group Chat:
 * - 5-column member avatar grid (Owner + AI members + "+" invite + "-" remove mode)
 * - Group profile & owner profile editor (group name, group avatar, owner nickname/avatar)
 * - Group Announcement (global context), Pinned Messages, Shared Group Files, One-tap Group Digest
 * - Routing policy, mode switcher, and clear history
 */
@Composable
internal fun TeamDotGroupInfoSheet(
    state: TeamDotUiState,
    onDismiss: () -> Unit,
    onSetMode: (TeamDotMode) -> Unit,
    onUpdateGroupProfile: (groupName: String, groupAvatarEmoji: String, ownerNickname: String, ownerAvatarEmoji: String) -> Unit,
    onUpdateAnnouncement: suspend (text: String, notifyAll: Boolean) -> Boolean,
    onAddMember: (option: TeamDotModelOption, displayName: String, roleTitle: String) -> Unit,
    onUpdateMember: (memberId: String, (GroupMemberConfig) -> GroupMemberConfig) -> Unit,
    onRemoveMember: (memberId: String) -> Unit,
    onUnpinMessage: (String) -> Unit,
    onAddGroupFile: suspend (title: String, content: String) -> Boolean,
    onRemoveGroupFile: (String) -> Unit,
    onSummarizeGroup: (saveToAnnouncement: Boolean) -> Unit,
    onSetRoutingPolicy: (GroupRoutingPolicy) -> Unit,
    onSetMaxRelayRounds: (Int) -> Unit,
    onOpenDotSettings: () -> Unit,
    onClearHistory: () -> Unit,
) {
    var removeMode by remember { mutableStateOf(false) }
    var editingMemberId by remember { mutableStateOf<String?>(null) }
    var showAddMember by remember { mutableStateOf(false) }
    var showProfileEditor by remember { mutableStateOf(false) }
    var showAnnouncementEditor by remember { mutableStateOf(false) }
    var showFiles by remember(state.activeThreadId) { mutableStateOf(false) }
    var showSummaryConfirm by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var pendingRemoveMemberId by remember(state.activeThreadId) { mutableStateOf<String?>(null) }
    var pendingUnpinIds by remember(state.activeThreadId) { mutableStateOf<List<String>?>(null) }

    val displayGroupName = state.groupName.ifBlank {
        stringResource(R.string.team_dot_group_default_name)
    }
    val displayOwnerName = state.ownerNickname.ifBlank {
        stringResource(R.string.team_dot_you)
    }

    val groupPageState = rememberSaveableStateHolder()
    DsBottomSheet(onDismiss = onDismiss) {
        BackHandler(enabled = showFiles) { showFiles = false }
        DsMorphingContent(
            targetState = showFiles,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, filesPage -> if (filesPage) 1 else -1 },
            label = "team_dot_group_info_route",
        ) { filesPage ->
            groupPageState.SaveableStateProvider(if (filesPage) "group_files" else "group_info") {
                Column(Modifier.fillMaxWidth()) {
                    if (filesPage) {
                        TeamDotGroupFilesContent(
                            threadId = state.activeThreadId,
                            files = state.groupFiles,
                            onBack = { showFiles = false },
                            onAddFile = onAddGroupFile,
                            onRemoveFile = onRemoveGroupFile,
                        )
                    } else {
                        DsSheetHeader(
                            title = stringResource(R.string.team_dot_group_info_title, state.groupMembers.size + 1),
                            subtitle = displayGroupName,
                            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
                        )
                        DsSheetScrollColumn(
                            contentPadding = PaddingValues(
                                horizontal = AgclioDesign.spacing.screenHorizontal,
                                vertical = AgclioDesign.spacing.sm,
                            ),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                        ) {
                            TeamDotMemberAvatarGrid(
                                ownerName = displayOwnerName,
                                ownerAvatarEmoji = state.ownerAvatarEmoji,
                                members = state.groupMembers,
                                removeMode = removeMode,
                                onClickOwner = { showProfileEditor = true },
                                onClickMember = { member ->
                                    if (removeMode) {
                                        if (state.groupMembers.size > TeamDotPreferences.MIN_GROUP_MEMBERS) {
                                            pendingRemoveMemberId = member.memberId
                                        }
                                    } else {
                                        editingMemberId = member.memberId
                                    }
                                },
                                onClickAdd = {
                                    removeMode = false
                                    showAddMember = true
                                },
                                onToggleRemoveMode = {
                                    removeMode = !removeMode
                                },
                            )
                            DsSectionFooter(
                                text = stringResource(
                                    if (removeMode) R.string.team_dot_group_grid_remove_hint else R.string.team_dot_group_grid_hint,
                                ),
                            )

                            // 2. Group Profile, Announcement, Pins, Files, Digest
                            DsSettingsGroup(count = 5, dividerStartIndent = 54.dp) { index ->
                                when (index) {
                                    0 -> DsSettingsRow(
                                        title = stringResource(R.string.team_dot_group_profile_row_title),
                                        subtitle = "$displayGroupName · $displayOwnerName",
                                        icon = DsRoundedIcons.Edit,
                                        showChevron = true,
                                        onClick = { showProfileEditor = true },
                                    )
                                    1 -> DsSettingsRow(
                                        title = stringResource(R.string.team_dot_group_announcement_label),
                                        subtitle = state.groupAnnouncement.ifBlank {
                                            stringResource(R.string.team_dot_group_announcement_empty)
                                        },
                                        icon = DsRoundedIcons.Notifications,
                                        showChevron = true,
                                        onClick = { showAnnouncementEditor = true },
                                    )
                                    2 -> DsSettingsRow(
                                        title = stringResource(R.string.team_dot_group_files_title),
                                        subtitle = if (state.groupFiles.isEmpty()) {
                                            stringResource(R.string.team_dot_group_files_none)
                                        } else {
                                            stringResource(R.string.team_dot_group_files_count, state.groupFiles.size)
                                        },
                                        icon = DsRoundedIcons.FolderOpen,
                                        showChevron = true,
                                        onClick = { showFiles = true },
                                    )
                                    3 -> DsSettingsRow(
                                        title = stringResource(R.string.team_dot_group_pins_row_title),
                                        subtitle = if (state.pinnedMessages.isEmpty()) {
                                            stringResource(R.string.team_dot_group_pins_empty)
                                        } else {
                                            stringResource(R.string.team_dot_group_pins_count, state.pinnedMessages.size)
                                        },
                                        icon = DsRoundedIcons.Pin,
                                        trailingText = if (state.pinnedMessages.isNotEmpty()) {
                                            stringResource(R.string.team_dot_action_clear_all)
                                        } else null,
                                        onClick = if (state.pinnedMessages.isNotEmpty()) {
                                            { pendingUnpinIds = state.pinnedMessages.map { it.id } }
                                        } else null,
                                    )
                                    else -> DsSettingsRow(
                                        title = stringResource(R.string.team_dot_group_digest_row_title),
                                        subtitle = stringResource(
                                            if (state.isSummarizingGroup) R.string.team_dot_group_digest_running
                                            else R.string.team_dot_group_digest_subtitle,
                                        ),
                                        icon = DsRoundedIcons.Reasoning,
                                        enabled = !state.isSummarizingGroup && state.timeline.isNotEmpty(),
                                        showChevron = !state.isSummarizingGroup,
                                        onClick = { showSummaryConfirm = true },
                                    )
                                }
                            }

                            // 3. Mode & Routing
                            TeamDotModeSelector(mode = state.mode, onSetMode = onSetMode)

                            val showMaxRelayRounds = state.groupRoutingPolicy == GroupRoutingPolicy.AUTO_RELAY
                            DsSettingsGroup(count = if (showMaxRelayRounds) 2 else 1) { index ->
                                when (index) {
                                    0 -> DsOptionRow(
                                        title = stringResource(R.string.team_dot_group_routing_section),
                                        options = listOf(
                                            DsSegmentOption(GroupRoutingPolicy.AUTONOMOUS, stringResource(R.string.team_dot_routing_autonomous)),
                                            DsSegmentOption(GroupRoutingPolicy.MENTION_ONLY, stringResource(R.string.team_dot_routing_mention)),
                                            DsSegmentOption(GroupRoutingPolicy.AUTO_RELAY, stringResource(R.string.team_dot_routing_auto_relay)),
                                            DsSegmentOption(GroupRoutingPolicy.ROUND_ROBIN, stringResource(R.string.team_dot_routing_round_robin)),
                                        ),
                                        selected = state.groupRoutingPolicy,
                                        onSelect = onSetRoutingPolicy,
                                    )
                                    else -> DsOptionRow(
                                        title = stringResource(R.string.team_dot_group_max_rounds_section),
                                        options = (3..5).map {
                                            DsSegmentOption(it, stringResource(R.string.team_dot_group_round_value, it))
                                        },
                                        selected = state.maxRelayRounds,
                                        onSelect = onSetMaxRelayRounds,
                                    )
                                }
                            }

                            if (state.groupRoutingPolicy == GroupRoutingPolicy.AUTONOMOUS && state.dotWorkProfile == DotWorkProfile.PURE_CHAT) {
                                TeamDotDiscussionPaceSetting()
                            }

                            DsSettingsGroup(count = 1) {
                                DsSettingsRow(
                                    title = stringResource(R.string.team_dot_group_open_dot_settings),
                                    subtitle = stringResource(R.string.team_dot_group_open_dot_settings_subtitle),
                                    icon = DsRoundedIcons.Settings,
                                    showChevron = true,
                                    onClick = onOpenDotSettings,
                                )
                            }

                            // 5. Clear chat history
                            DsDangerRow(
                                label = stringResource(R.string.team_dot_clear_history),
                                detail = stringResource(R.string.team_dot_clear_history_subtitle),
                                icon = DsRoundedIcons.Delete,
                                onClick = { showClearConfirm = true },
                            )
                        }
                    }
                }
            }
        }
    }

    val editingMember = editingMemberId?.let { id -> state.groupMembers.firstOrNull { it.memberId == id } }
    if (editingMember != null) {
        // ui-native: independent member edit keeps the group information underneath.
        TeamDotMemberProfileSheet(
            member = editingMember,
            canRemove = state.groupMembers.size > TeamDotPreferences.MIN_GROUP_MEMBERS,
            onDismiss = { editingMemberId = null },
            onSave = { name, role, persona, avatar, activityLevel ->
                onUpdateMember(editingMember.memberId) { prev ->
                    prev.copy(
                        displayName = name,
                        roleTitle = role,
                        persona = persona,
                        avatarEmoji = avatar,
                        mentionOnly = activityLevel == MemberActivityLevel.LURKER,
                        activityLevel = activityLevel,
                    )
                }
            },
            onRemove = { pendingRemoveMemberId = editingMember.memberId },
        )
    }

    if (showAddMember) {
        TeamDotAddMemberSheet(
            options = state.groupModelOptions,
            currentMembers = state.groupMembers,
            onDismiss = { showAddMember = false },
            onAddMember = onAddMember,
        )
    }

    if (showProfileEditor) {
        // ui-native: independent group profile edit keeps the group information underneath.
        TeamDotGroupProfileEditorSheet(
            groupName = state.groupName,
            groupAvatarEmoji = state.groupAvatarEmoji,
            ownerNickname = state.ownerNickname,
            ownerAvatarEmoji = state.ownerAvatarEmoji,
            onDismiss = { showProfileEditor = false },
            onSave = onUpdateGroupProfile,
        )
    }

    if (showAnnouncementEditor) {
        // ui-native: independent announcement edit keeps the group information underneath.
        TeamDotGroupAnnouncementSheet(
            initialText = state.groupAnnouncement,
            onDismiss = { showAnnouncementEditor = false },
            onSave = onUpdateAnnouncement,
        )
    }

    val removableMember = pendingRemoveMemberId?.let { id ->
        state.groupMembers.firstOrNull { it.memberId == id }
            ?.takeIf { state.groupMembers.size > TeamDotPreferences.MIN_GROUP_MEMBERS }
    }
    if (removableMember != null) {
        DsConfirmDialog(
            title = stringResource(R.string.team_dot_member_remove_action),
            message = stringResource(R.string.team_dot_group_member_remove_confirm_message, removableMember.displayName),
            confirmLabel = stringResource(R.string.team_dot_member_remove_action),
            dismissLabel = stringResource(R.string.team_dot_clear_history_cancel),
            destructive = true,
            onConfirm = {
                pendingRemoveMemberId = null
                onRemoveMember(removableMember.memberId)
                if (editingMemberId == removableMember.memberId) editingMemberId = null
            },
            onDismiss = { pendingRemoveMemberId = null },
        )
    }

    pendingUnpinIds?.let { requestedIds ->
        val stillPinned = state.pinnedMessages.map { it.id }.toSet()
        val currentIds = requestedIds.filter(stillPinned::contains)
        if (currentIds.isNotEmpty()) {
            DsConfirmDialog(
                title = stringResource(R.string.team_dot_action_clear_all),
                message = stringResource(R.string.team_dot_group_unpin_confirm_message, currentIds.size),
                confirmLabel = stringResource(R.string.team_dot_action_clear_all),
                dismissLabel = stringResource(R.string.team_dot_clear_history_cancel),
                destructive = true,
                onConfirm = {
                    pendingUnpinIds = null
                    currentIds.forEach(onUnpinMessage)
                },
                onDismiss = { pendingUnpinIds = null },
            )
        }
    }

    if (showSummaryConfirm) {
        var saveToAnnouncement by remember { mutableStateOf(false) }
        DsConfirmDialog(
            title = stringResource(R.string.team_dot_group_digest_dialog_title),
            message = stringResource(R.string.team_dot_group_digest_dialog_body),
            confirmLabel = stringResource(
                if (saveToAnnouncement) R.string.team_dot_group_digest_announce_btn
                else R.string.team_dot_group_digest_pin_btn,
            ),
            dismissLabel = stringResource(R.string.team_dot_clear_history_cancel),
            onConfirm = {
                showSummaryConfirm = false
                onSummarizeGroup(saveToAnnouncement)
                onDismiss()
            },
            onDismiss = { showSummaryConfirm = false },
        ) {
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(false, stringResource(R.string.team_dot_group_digest_pin_btn)),
                    DsSegmentOption(true, stringResource(R.string.team_dot_group_digest_announce_btn)),
                ),
                selected = saveToAnnouncement,
                onSelect = { saveToAnnouncement = it },
            )
        }
    }

    if (showClearConfirm) {
        DsConfirmDialog(
            title = stringResource(R.string.team_dot_clear_history_confirm_title),
            message = stringResource(R.string.team_dot_clear_history_confirm_message),
            confirmLabel = stringResource(R.string.team_dot_clear_history_confirm_action),
            dismissLabel = stringResource(R.string.team_dot_clear_history_cancel),
            destructive = true,
            onConfirm = {
                showClearConfirm = false
                onClearHistory()
                onDismiss()
            },
            onDismiss = { showClearConfirm = false },
        )
    }
}

private sealed interface GridCell {
    data object Owner : GridCell
    data class Member(val member: GroupMemberConfig) : GridCell
    data object Add : GridCell
    data object Remove : GridCell
}

@Composable
private fun TeamDotMemberAvatarGrid(
    ownerName: String,
    ownerAvatarEmoji: String,
    members: List<GroupMemberConfig>,
    removeMode: Boolean,
    onClickOwner: () -> Unit,
    onClickMember: (GroupMemberConfig) -> Unit,
    onClickAdd: () -> Unit,
    onToggleRemoveMode: () -> Unit,
) {
    val cells = buildList<GridCell> {
        add(GridCell.Owner)
        members.forEach { add(GridCell.Member(it)) }
        if (members.size < TeamDotPreferences.MAX_GROUP_MEMBERS) add(GridCell.Add)
        if (members.size > TeamDotPreferences.MIN_GROUP_MEMBERS) add(GridCell.Remove)
    }
    val rows = cells.chunked(5)
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        rows.forEach { rowCells ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowCells.forEach { cell ->
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        when (cell) {
                            GridCell.Owner -> Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                    .clickable(onClick = onClickOwner)
                                    .padding(vertical = 2.dp),
                            ) {
                                Box(contentAlignment = Alignment.BottomCenter) {
                                    TeamDotAvatarBadge(
                                        avatarText = ownerAvatarEmoji,
                                        agentKind = null,
                                        size = 46.dp,
                                    )
                                    DsStatusPill(
                                        label = stringResource(R.string.team_dot_owner_badge),
                                        tone = DsStatusTone.NEUTRAL,
                                        modifier = Modifier.offset(y = 4.dp),
                                    )
                                }
                                Text(
                                    text = ownerName,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }

                            is GridCell.Member -> {
                                val m = cell.member
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                        .clickable { onClickMember(m) }
                                        .padding(vertical = 2.dp),
                                ) {
                                    Box {
                                        TeamDotAvatarBadge(
                                            avatarText = m.avatarEmoji,
                                            agentKind = m.agentKind,
                                            size = 46.dp,
                                        )
                                        if (removeMode) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.TopEnd)
                                                    .size(18.dp)
                                                    .clip(CircleShape)
                                                    .background(MaterialTheme.colorScheme.error),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    imageVector = DsRoundedIcons.Remove,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onError,
                                                    modifier = Modifier.size(12.dp),
)
                                            }
                                        } else if (m.isLurker) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.BottomEnd)
                                                    .size(17.dp)
                                                    .clip(CircleShape)
                                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    imageVector = DsRoundedIcons.NotificationsOff,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(11.dp),
)
                                            }
                                        }
                                    }
                                    Text(
                                        text = m.displayName,
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center,
                                    )
                                    if (m.roleTitle.isNotBlank()) {
                                        Text(
                                            text = m.roleTitle,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.Medium,
                                            ),
                                            color = MaterialTheme.colorScheme.primary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }

                            GridCell.Add -> TeamDotGridActionTile(
                                icon = DsRoundedIcons.Add,
                                label = stringResource(R.string.team_dot_grid_invite),
                                active = false,
                                onClick = onClickAdd,
                            )

                            GridCell.Remove -> TeamDotGridActionTile(
                                icon = DsRoundedIcons.Remove,
                                label = stringResource(
                                    if (removeMode) R.string.team_dot_grid_done else R.string.team_dot_grid_remove,
                                ),
                                active = removeMode,
                                onClick = onToggleRemoveMode,
                            )
                        }
                    }
                }
                repeat(5 - rowCells.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun TeamDotGridActionTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(CircleShape)
                .background(
                    if (active) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.surfaceContainerHighest,
                )
                .border(
                    width = AgclioDesign.borders.hairline,
                    color = if (active) MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (active) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
            color = if (active) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun TeamDotGroupProfileEditorSheet(
    groupName: String,
    groupAvatarEmoji: String,
    ownerNickname: String,
    ownerAvatarEmoji: String,
    onDismiss: () -> Unit,
    onSave: (groupName: String, groupAvatarEmoji: String, ownerNickname: String, ownerAvatarEmoji: String) -> Unit,
) {
    var name by remember(groupName) { mutableStateOf(groupName) }
    var groupAvatar by remember(groupAvatarEmoji) { mutableStateOf(groupAvatarEmoji) }
    var ownerName by remember(ownerNickname) { mutableStateOf(ownerNickname) }
    var ownerAvatar by remember(ownerAvatarEmoji) { mutableStateOf(ownerAvatarEmoji) }

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        DsSheetHeader(
            title = stringResource(R.string.team_dot_group_profile_row_title),
            subtitle = stringResource(R.string.team_dot_group_profile_editor_subtitle),
            leading = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.team_dot_clear_history_cancel),
                    onClick = onDismiss,
                )
            },
            actions = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Check,
                    contentDescription = stringResource(R.string.team_dot_action_save),
                    onClick = {
                        onSave(name, groupAvatar, ownerName, ownerAvatar)
                        onDismiss()
                    },
                )
            },
        )
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.md,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsFormGroup {
                DsFormFieldRow(
                    label = stringResource(R.string.team_dot_group_name_label),
                    value = name,
                    onValueChange = { name = it.take(TeamDotPreferences.MAX_GROUP_NAME_CHARS) },
                    placeholder = stringResource(R.string.team_dot_group_default_name),
                )
                DsFormFieldRow(
                    label = stringResource(R.string.team_dot_group_avatar_label),
                    value = groupAvatar,
                    onValueChange = { groupAvatar = it.take(TeamDotPreferences.MAX_AVATAR_EMOJI_CHARS) },
                    placeholder = stringResource(R.string.team_dot_avatar_symbol_placeholder),
                )
                DsFormFieldRow(
                    label = stringResource(R.string.team_dot_owner_nickname_label),
                    value = ownerName,
                    onValueChange = { ownerName = it.take(TeamDotPreferences.MAX_OWNER_NICKNAME_CHARS) },
                    placeholder = stringResource(R.string.team_dot_you),
                )
                DsFormFieldRow(
                    label = stringResource(R.string.team_dot_owner_avatar_label),
                    value = ownerAvatar,
                    onValueChange = { ownerAvatar = it.take(TeamDotPreferences.MAX_AVATAR_EMOJI_CHARS) },
                    placeholder = stringResource(R.string.team_dot_avatar_symbol_placeholder),
                    showDivider = false,
                )
            }
        }
    }
}

@Composable
internal fun TeamDotGroupAnnouncementSheet(
    initialText: String,
    onDismiss: () -> Unit,
    onSave: suspend (text: String, notifyAll: Boolean) -> Boolean,
) {
    var draft by remember { mutableStateOf<String?>(null) }
    val text = draft ?: initialText
    var notifyAll by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        DsSheetHeader(
            title = stringResource(R.string.team_dot_group_announcement_label),
            subtitle = stringResource(R.string.team_dot_group_announcement_editor_subtitle),
            leading = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.team_dot_clear_history_cancel),
                    onClick = onDismiss,
                )
            },
            actions = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Check,
                    contentDescription = stringResource(R.string.team_dot_action_save),
                    enabled = !saving,
                    onClick = {
                        if (!saving) {
                            val submitted = text
                            val shouldNotify = notifyAll
                            saving = true
                            scope.launch {
                                try {
                                    if (onSave(submitted, shouldNotify) && (draft ?: initialText) == submitted && notifyAll == shouldNotify) {
                                        onDismiss()
                                    }
                                } finally {
                                    saving = false
                                }
                            }
                        }
                    },
                )
            },
        )
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.md,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsTextField(
                value = text,
                onValueChange = { draft = it.take(TeamDotPreferences.MAX_GROUP_ANNOUNCEMENT_CHARS) },
                label = stringResource(R.string.team_dot_group_announcement_field_label),
                placeholder = stringResource(R.string.team_dot_group_announcement_placeholder),
                singleLine = false,
                minLines = 5,
                maxLines = 10,
                modifier = Modifier.fillMaxWidth(),
            )
            DsSettingsGroup(count = 1) {
                DsSettingsRow(
                    title = stringResource(R.string.team_dot_group_announcement_notify_all),
                    icon = DsRoundedIcons.Notifications,
                    trailing = {
                        DsSwitch(checked = notifyAll, onCheckedChange = { notifyAll = it })
                    },
                    onClick = { notifyAll = !notifyAll },
                )
            }
            DsSectionFooter(text = stringResource(R.string.team_dot_group_announcement_notify_hint))
        }
    }
}
