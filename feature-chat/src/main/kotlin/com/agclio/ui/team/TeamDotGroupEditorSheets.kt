package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsFormGroup
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSheetCardGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.DsTopBarIconButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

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
    var editingGroupAvatar by remember { mutableStateOf(false) }
    var editingOwnerAvatar by remember { mutableStateOf(false) }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        title = stringResource(R.string.team_dot_group_profile_row_title),
        headerActions = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Check,
                contentDescription = stringResource(R.string.team_dot_action_save),
                onClick = {
                    onSave(name, groupAvatar, ownerName, ownerAvatar)
                    onDismiss()
                },
            )
        },
    ) {
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                bottom = AgclioDesign.spacing.md,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsSheetCardGroup(count = 2) { index ->
                if (index == 0) {
                    DsSettingsRow(
                        title = stringResource(R.string.team_dot_group_avatar_label),
                        subtitle = teamDotAvatarSummary(groupAvatar),
                        leading = {
                            TeamDotAvatarBadge(
                                avatarText = groupAvatar,
                                agentKind = null,
                                size = 36.dp,
                            )
                        },
                        showChevron = true,
                        onClick = { editingGroupAvatar = true },
                    )
                } else {
                    DsSettingsRow(
                        title = stringResource(R.string.team_dot_owner_avatar_label),
                        subtitle = teamDotAvatarSummary(ownerAvatar),
                        leading = {
                            TeamDotAvatarBadge(
                                avatarText = ownerAvatar,
                                agentKind = null,
                                size = 36.dp,
                            )
                        },
                        showChevron = true,
                        onClick = { editingOwnerAvatar = true },
                    )
                }
            }
            DsFormGroup {
                DsFormFieldRow(
                    label = stringResource(R.string.team_dot_group_name_label),
                    value = name,
                    onValueChange = { name = it.take(TeamDotPreferences.MAX_GROUP_NAME_CHARS) },
                    placeholder = stringResource(R.string.team_dot_group_default_name),
                )
                DsFormFieldRow(
                    label = stringResource(R.string.team_dot_owner_nickname_label),
                    value = ownerName,
                    onValueChange = { ownerName = it.take(TeamDotPreferences.MAX_OWNER_NICKNAME_CHARS) },
                    placeholder = stringResource(R.string.team_dot_you),
                    showDivider = false,
                )
            }
            DsSectionFooter(text = stringResource(R.string.team_dot_group_profile_editor_subtitle))
        }
    }

    if (editingGroupAvatar) {
        TeamDotAvatarPickerSheet(
            currentAvatar = groupAvatar,
            agentKind = null,
            onDismiss = { editingGroupAvatar = false },
            onSelectAvatar = { groupAvatar = it.take(TeamDotPreferences.MAX_AVATAR_EMOJI_CHARS) },
        )
    }
    if (editingOwnerAvatar) {
        TeamDotAvatarPickerSheet(
            currentAvatar = ownerAvatar,
            agentKind = null,
            onDismiss = { editingOwnerAvatar = false },
            onSelectAvatar = { ownerAvatar = it.take(TeamDotPreferences.MAX_AVATAR_EMOJI_CHARS) },
        )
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

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        title = stringResource(R.string.team_dot_group_announcement_label),
        headerActions = {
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
    ) {
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                bottom = AgclioDesign.spacing.md,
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
            DsSheetCardGroup(count = 1) {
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
