package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarIconButton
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
