package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsSheetActionRow
import com.agclio.ui.designsystem.DsSheetDivider
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsPagePushContent
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsDangerRow
import com.agclio.ui.components.copyPlainTextToClipboard
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsIconButton
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.animation.animateContentSize
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsSelectionSheet
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetScrollColumn
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
private fun TeamDotDiscussionPaceSetting(roomId: String) {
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
            onSelect = { next -> prefs.update { current ->
                if (current.activeRoomProfileId == roomId ||
                    current.activeRoomProfileId.isBlank() && roomId == TeamDotConversationStore.GROUP_STREAM_ID)
                    current.copy(autonomousChatPace = next) else current
            } },
        )
    }
    DsSectionFooter(text = stringResource(R.string.team_dot_discussion_pace_hint))
}

@Composable
internal fun WorkAdministratorSetting(
    state: TeamDotUiState,
    onSelect: (String, GroupAdministratorRef?) -> Unit,
) {
    val roomId = state.activeThreadId
    val title = stringResource(R.string.team_dot_work_administrator)
    val automatic = stringResource(R.string.team_dot_work_administrator_auto)
    val members = state.groupMembers
    val refs = members.associate { GroupAdministratorRef(it.memberId, it.membershipId) to it.displayName }
    val choices = listOf<GroupAdministratorRef?>(null) + refs.keys
    val selected = state.workAdministrator.validFor(members)
    var picker by remember(roomId) { mutableStateOf(false) }
    val select: (GroupAdministratorRef?) -> Unit = { onSelect(roomId, it) }
    DsSettingsGroup(count = 1) {
        if (choices.size <= 5) {
            androidx.compose.runtime.key(roomId) {
                DsOptionRow(
                    title = title,
                    options = choices.map { DsSegmentOption(it, refs[it] ?: automatic) },
                    selected = selected,
                    onSelect = select,
                )
            }
        } else {
            DsSettingsRow(title = title, trailingText = refs[selected] ?: automatic,
                showChevron = true, onClick = { picker = true })
        }
    }
    if (picker && choices.size > 5) {
        // ui-native: L4 selection from the group detail, reusing the existing long-list selection sheet.
        DsSelectionSheet(title = title, items = choices, selectedItem = selected,
            itemLabel = { refs[it] ?: automatic }, onSelect = select, onDismiss = { picker = false },
            itemKey = { it?.memberId ?: "" })
    }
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
    onApplyGroupPreset: (TeamDotGroupPreset) -> Unit,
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
    onSetWorkAdministrator: (String, GroupAdministratorRef?) -> Unit,
    onSetMaxRelayRounds: (Int) -> Unit,
    onOpenDotSettings: () -> Unit,
    onClearHistory: () -> Unit,
    onDeleteGroup: suspend (String) -> Boolean,
    isActive: Boolean = true,
) {
    var removeMode by remember { mutableStateOf(false) }
    var editingMemberId by remember { mutableStateOf<String?>(null) }
    var showAddMember by remember { mutableStateOf(false) }
    var showPresetPicker by remember { mutableStateOf(false) }
    var showProfileEditor by remember { mutableStateOf(false) }
    var showAnnouncementEditor by remember { mutableStateOf(false) }
    var subpage by remember(state.activeThreadId) { mutableStateOf(GroupInfoSubpage.INFO) }
    var showSummaryConfirm by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var deleteGroupId by remember { mutableStateOf<String?>(null) }
    var deletingGroup by remember { mutableStateOf(false) }
    val deletionScope = rememberCoroutineScope()
    var pendingRemoveMemberId by remember(state.activeThreadId) { mutableStateOf<String?>(null) }
    var pendingUnpinIds by remember(state.activeThreadId) { mutableStateOf<List<String>?>(null) }

    val displayGroupName = state.groupName.ifBlank {
        stringResource(R.string.team_dot_group_default_name)
    }
    val displayOwnerName = state.ownerNickname.ifBlank {
        stringResource(R.string.team_dot_you)
    }

    val groupPageState = rememberSaveableStateHolder()
    val reducedMotion = AgclioDesign.reducedMotion
    BackHandler(enabled = isActive) {
        if (subpage != GroupInfoSubpage.INFO) subpage = GroupInfoSubpage.INFO else onDismiss()
    }
    DsPagePushContent(
        targetState = subpage,
        forward = { _, target -> target != GroupInfoSubpage.INFO },
        label = "team_dot_group_info_route",
    ) { activeSubpage ->
        groupPageState.SaveableStateProvider(activeSubpage.name) {
            Column(Modifier.fillMaxSize()) {
                if (activeSubpage == GroupInfoSubpage.FILES) {
                    TeamDotGroupFilesContent(
                        threadId = state.activeThreadId,
                        files = state.groupFiles,
                        onBack = { subpage = GroupInfoSubpage.INFO },
                        onAddFile = onAddGroupFile,
                        onRemoveFile = onRemoveGroupFile,
                    )
                } else if (activeSubpage == GroupInfoSubpage.PINS) {
                    TeamDotGroupPinsContent(
                        pinnedMessages = state.pinnedMessages,
                        onBack = { subpage = GroupInfoSubpage.INFO },
                        onUnpinMessage = onUnpinMessage,
                        onRequestClearAll = { pendingUnpinIds = state.pinnedMessages.map { it.id } },
                    )
                } else {
                    DsTopBar(
                        title = stringResource(R.string.team_dot_group_info_title, state.groupMembers.size + 1),
                        navigationIcon = DsRoundedIcons.Back,
                        navigationDescription = stringResource(R.string.team_dot_back_cd),
                        onNavigateBack = onDismiss,
                    )
                    DsSheetScrollColumn(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(
                            horizontal = AgclioDesign.spacing.screenHorizontal,
                            vertical = AgclioDesign.spacing.md,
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

                        // 2. Group Preset, Profile, Announcement, Files, Pins, Digest
                        val activePreset = TeamDotGroupPreset.fromId(state.groupPresetId)
                        DsSettingsGroup(count = 6, dividerStartIndent = 54.dp) { index ->
                            when (index) {
                                0 -> DsSettingsRow(
                                    title = stringResource(R.string.team_dot_group_preset_row_title),
                                    subtitle = stringResource(
                                        when (activePreset) {
                                            TeamDotGroupPreset.VIDEO_TEAM -> R.string.team_dot_group_preset_video_title
                                            TeamDotGroupPreset.NOVEL_TEAM -> R.string.team_dot_group_preset_novel_title
                                            TeamDotGroupPreset.GENERAL -> R.string.team_dot_group_preset_general_title
                                        },
                                    ),
                                    icon = DsRoundedIcons.Model,
                                    showChevron = true,
                                    onClick = { showPresetPicker = true },
                                )
                                1 -> DsSettingsRow(
                                    title = stringResource(R.string.team_dot_group_profile_row_title),
                                    subtitle = "$displayGroupName · $displayOwnerName",
                                    icon = DsRoundedIcons.Edit,
                                    showChevron = true,
                                    onClick = { showProfileEditor = true },
                                )
                                2 -> DsSettingsRow(
                                    title = stringResource(R.string.team_dot_group_announcement_label),
                                    subtitle = state.groupAnnouncement.ifBlank {
                                        stringResource(R.string.team_dot_group_announcement_empty)
                                    },
                                    icon = DsRoundedIcons.Notifications,
                                    showChevron = true,
                                    onClick = { showAnnouncementEditor = true },
                                )
                                3 -> DsSettingsRow(
                                    title = stringResource(R.string.team_dot_group_files_title),
                                    subtitle = if (state.groupFiles.isEmpty()) {
                                        stringResource(R.string.team_dot_group_files_none)
                                    } else {
                                        stringResource(R.string.team_dot_group_files_count, state.groupFiles.size)
                                    },
                                    icon = DsRoundedIcons.FolderOpen,
                                    showChevron = true,
                                    onClick = { subpage = GroupInfoSubpage.FILES },
                                )
                                4 -> DsSettingsRow(
                                    title = stringResource(R.string.team_dot_group_pins_row_title),
                                    subtitle = if (state.pinnedMessages.isEmpty()) {
                                        stringResource(R.string.team_dot_group_pins_empty)
                                    } else {
                                        stringResource(R.string.team_dot_group_pins_count, state.pinnedMessages.size)
                                    },
                                    icon = DsRoundedIcons.Pin,
                                    showChevron = true,
                                    onClick = { subpage = GroupInfoSubpage.PINS },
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
                        if (activePreset == TeamDotGroupPreset.VIDEO_TEAM) {
                            DsSectionFooter(text = stringResource(R.string.team_dot_video_vision_model_hint))
                        }

                        // 3. Mode & Routing
                        TeamDotModeSelector(mode = state.mode, onSetMode = onSetMode)

                        if (state.dotWorkProfile == DotWorkProfile.WORK) {
                            WorkAdministratorSetting(state, onSetWorkAdministrator)
                            DsSettingsGroup(count = 1) {
                                DsOptionRow(
                                    title = stringResource(R.string.team_dot_work_max_handoff_rounds),
                                    options = (3..5).map {
                                        DsSegmentOption(it, stringResource(R.string.team_dot_group_round_value, it))
                                    },
                                    selected = state.maxRelayRounds,
                                    onSelect = onSetMaxRelayRounds,
                                )
                            }
                        } else {
                        val showMaxRelayRounds = state.groupRoutingPolicy == GroupRoutingPolicy.AUTO_RELAY ||
                            state.groupRoutingPolicy == GroupRoutingPolicy.AUTONOMOUS
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .animateContentSize(AppMotion.Springs.disclosureSize(reducedMotion)),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                        ) {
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
                            TeamDotDiscussionPaceSetting(state.activeThreadId)
                        }
                        }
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
                        if (isDeletableDotGroup(state.activeThreadId, state.mode)) {
                            DsDangerRow(
                                label = stringResource(R.string.team_dot_delete_group),
                                detail = stringResource(R.string.team_dot_delete_group_detail),
                                icon = DsRoundedIcons.Delete,
                                onClick = { if (!deletingGroup) deleteGroupId = state.activeThreadId },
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
            enableCasualPersonaPresets = state.dotWorkProfile == DotWorkProfile.PURE_CHAT &&
                TeamDotGroupPreset.fromId(state.groupPresetId) == TeamDotGroupPreset.GENERAL,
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

    if (showPresetPicker) {
        val currentPreset = TeamDotGroupPreset.fromId(state.groupPresetId)
        DsSnapBottomSheet(
            onDismiss = { showPresetPicker = false },
        ) { dismiss ->
            DsSheetHeader(
                title = stringResource(R.string.team_dot_group_preset_sheet_title),
                modifier = Modifier.padding(
                    start = AgclioDesign.spacing.screenHorizontal,
                    end = AgclioDesign.spacing.screenHorizontal,
                    bottom = AgclioDesign.spacing.sm,
                ),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = AgclioDesign.spacing.lg),
            ) {
                val presetEntries = listOf(
                    Triple(
                        TeamDotGroupPreset.VIDEO_TEAM,
                        DsRoundedIcons.Video,
                        R.string.team_dot_group_preset_video_title to R.string.team_dot_group_preset_video_subtitle,
                    ),
                    Triple(
                        TeamDotGroupPreset.NOVEL_TEAM,
                        DsRoundedIcons.Edit,
                        R.string.team_dot_group_preset_novel_title to R.string.team_dot_group_preset_novel_subtitle,
                    ),
                    Triple(
                        TeamDotGroupPreset.GENERAL,
                        DsRoundedIcons.Agent,
                        R.string.team_dot_group_preset_general_title to R.string.team_dot_group_preset_general_subtitle,
                    ),
                )
                presetEntries.forEachIndexed { idx, (preset, icon, copy) ->
                    val selected = currentPreset == preset
                    DsSheetActionRow(
                        title = stringResource(copy.first),
                        subtitle = stringResource(copy.second),
                        icon = icon,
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
                            if (currentPreset != preset) {
                                onApplyGroupPreset(preset)
                            }
                        },
                    )
                    if (idx < presetEntries.lastIndex) {
                        DsSheetDivider(hasLeadingIcon = true)
                    }
                }
            }
        }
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

    deleteGroupId?.let { roomId ->
        DsConfirmDialog(
            title = stringResource(R.string.team_dot_delete_group_confirm),
            message = stringResource(R.string.team_dot_delete_group_detail),
            confirmLabel = stringResource(R.string.team_dot_action_delete),
            dismissLabel = stringResource(R.string.team_dot_clear_history_cancel),
            destructive = true,
            onConfirm = {
                deleteGroupId = null
                deletingGroup = true
                deletionScope.launch {
                    try { if (onDeleteGroup(roomId)) onDismiss() }
                    finally { deletingGroup = false }
                }
            },
            onDismiss = { deleteGroupId = null },
        )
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

private enum class GroupInfoSubpage { INFO, FILES, PINS }

@Composable
private fun TeamDotGroupPinsContent(
    pinnedMessages: List<TeamDotPinnedMessage>,
    onBack: () -> Unit,
    onUnpinMessage: (String) -> Unit,
    onRequestClearAll: () -> Unit,
) {
    val context = LocalContext.current
    DsTopBar(
        title = stringResource(R.string.team_dot_group_pins_row_title),
        navigationIcon = DsRoundedIcons.Back,
        navigationDescription = stringResource(R.string.team_dot_back_cd),
        onNavigateBack = onBack,
    )
    if (pinnedMessages.isEmpty()) {
        DsEmptyState(
            icon = DsRoundedIcons.Pin,
            title = stringResource(R.string.team_dot_group_pins_empty),
            kind = DsEmptyStateKind.PAGE,
            modifier = Modifier.fillMaxSize(),
        )
        return
    }
    DsSheetScrollColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            horizontal = AgclioDesign.spacing.screenHorizontal,
            vertical = AgclioDesign.spacing.md,
        ),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        DsSettingsGroup(count = pinnedMessages.size) { index ->
            val pin = pinnedMessages[index]
            val title = pin.senderName.ifBlank { stringResource(R.string.team_dot_group_default_name) }
            DsSettingsRow(
                title = title,
                subtitle = pin.content.trim(),
                icon = DsRoundedIcons.Pin,
                trailing = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        DsIconButton(
                            icon = DsRoundedIcons.Copy,
                            label = stringResource(R.string.team_dot_group_pins_copy_cd),
                            onClick = {
                                copyPlainTextToClipboard(
                                    context = context,
                                    label = title,
                                    text = pin.content,
                                    toastMessage = context.getString(R.string.code_block_copied),
                                )
                            },
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = stringResource(R.string.team_dot_group_pins_unpin_cd),
                            onClick = { onUnpinMessage(pin.id) },
                        )
                    }
                },
            )
        }
        DsDangerRow(
            label = stringResource(R.string.team_dot_action_clear_all),
            icon = DsRoundedIcons.Delete,
            onClick = onRequestClearAll,
        )
    }
}
