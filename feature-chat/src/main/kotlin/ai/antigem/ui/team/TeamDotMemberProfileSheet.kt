package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * Group owner's Member Profile sheet: edit nickname, role title, custom avatar symbol,
 * persona instructions, lurker ("mention-only") toggle, or remove member from group.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TeamDotMemberProfileSheet(
    member: GroupMemberConfig,
    canRemove: Boolean,
    onDismiss: () -> Unit,
    onSave: (displayName: String, roleTitle: String, persona: String, avatarEmoji: String, activityLevel: MemberActivityLevel) -> Unit,
    onRemove: () -> Unit,
) {
    var displayName by remember(member.memberId) { mutableStateOf(member.displayName) }
    var roleTitle by remember(member.memberId) { mutableStateOf(member.roleTitle) }
    var avatarEmoji by remember(member.memberId) { mutableStateOf(member.avatarEmoji) }
    var persona by remember(member.memberId) { mutableStateOf(member.persona) }
    var activityLevel by remember(member.memberId) {
        mutableStateOf(if (member.isLurker) MemberActivityLevel.LURKER else member.activityLevel)
    }

    val presetRoles = listOf(
        stringResource(R.string.team_dot_role_preset_architect),
        stringResource(R.string.team_dot_role_preset_critic),
        stringResource(R.string.team_dot_role_preset_pm),
        stringResource(R.string.team_dot_role_preset_summarizer),
    )

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        DsSheetHeader(
            title = stringResource(R.string.team_dot_member_profile_title),
            subtitle = "${providerDisplayName(member.agentKind)} · @${member.mentionHandle}",
            leading = {
                TeamDotAvatarBadge(
                    avatarText = avatarEmoji,
                    agentKind = member.agentKind,
                    size = 40.dp,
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
                value = displayName,
                onValueChange = { displayName = it.take(TeamDotPreferences.MAX_MEMBER_NAME_CHARS) },
                label = stringResource(R.string.team_dot_member_nickname_label),
                placeholder = member.displayName,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                DsTextField(
                    value = roleTitle,
                    onValueChange = { roleTitle = it.take(TeamDotPreferences.MAX_MEMBER_ROLE_TITLE_CHARS) },
                    label = stringResource(R.string.team_dot_member_role_label),
                    placeholder = stringResource(R.string.team_dot_member_role_placeholder),
                    singleLine = true,
                    modifier = Modifier.weight(1.4f),
                )
                DsTextField(
                    value = avatarEmoji,
                    onValueChange = { avatarEmoji = it.take(TeamDotPreferences.MAX_AVATAR_EMOJI_CHARS) },
                    label = stringResource(R.string.team_dot_avatar_symbol_label),
                    placeholder = stringResource(R.string.team_dot_avatar_symbol_placeholder),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                presetRoles.forEach { preset ->
                    DsPresetChip(
                        label = preset,
                        selected = roleTitle.trim() == preset,
                        onClick = { roleTitle = if (roleTitle.trim() == preset) "" else preset },
                    )
                }
            }
            DsTextField(
                value = persona,
                onValueChange = { persona = it.take(TeamDotPreferences.MAX_MEMBER_PERSONA_CHARS) },
                label = stringResource(R.string.team_dot_member_persona_label),
                placeholder = stringResource(R.string.team_dot_member_persona_placeholder),
                singleLine = false,
                minLines = 3,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
            )
            DsSettingsGroup(count = 1) {
                DsOptionRow(
                    title = stringResource(R.string.team_dot_member_activity_title),
                    options = listOf(
                        DsSegmentOption(MemberActivityLevel.LURKER, stringResource(R.string.team_dot_activity_lurker)),
                        DsSegmentOption(MemberActivityLevel.MODERATE, stringResource(R.string.team_dot_activity_moderate)),
                        DsSegmentOption(MemberActivityLevel.CHATTY, stringResource(R.string.team_dot_activity_chatty)),
                    ),
                    selected = activityLevel,
                    onSelect = { activityLevel = it },
                )
            }
            DsSectionFooter(text = stringResource(R.string.team_dot_member_activity_subtitle))
            DsActionPair(
                secondaryLabel = stringResource(R.string.team_dot_clear_history_cancel),
                primaryLabel = stringResource(R.string.team_dot_action_save),
                onSecondary = onDismiss,
                onPrimary = {
                    onSave(displayName, roleTitle, persona, avatarEmoji, activityLevel)
                    onDismiss()
                },
            )
            if (canRemove) {
                DsDangerRow(
                    label = stringResource(R.string.team_dot_member_remove_action),
                    icon = DsRoundedIcons.Remove,
                    onClick = {
                        onRemove()
                        onDismiss()
                    },
                )
            }
        }
    }
}

/**
 * Sheet for inviting a new model (or a fresh persona clone of an existing model) into the group.
 */
@Composable
internal fun TeamDotAddMemberSheet(
    options: List<TeamDotModelOption>,
    currentMembers: List<GroupMemberConfig>,
    onDismiss: () -> Unit,
    onAddMember: (option: TeamDotModelOption, displayName: String, roleTitle: String) -> Unit,
) {
    var customNickname by remember { mutableStateOf("") }
    var customRole by remember { mutableStateOf("") }
    val memberCounts = remember(currentMembers) {
        currentMembers.groupingBy { it.baseModelKey }.eachCount()
    }

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        DsSheetHeader(
            title = stringResource(R.string.team_dot_add_member_title),
            subtitle = stringResource(R.string.team_dot_add_member_subtitle),
        )
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.md,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                DsTextField(
                    value = customNickname,
                    onValueChange = { customNickname = it.take(TeamDotPreferences.MAX_MEMBER_NAME_CHARS) },
                    label = stringResource(R.string.team_dot_member_nickname_optional),
                    placeholder = stringResource(R.string.team_dot_member_nickname_hint),
                    singleLine = true,
                    modifier = Modifier.weight(1.2f),
                )
                DsTextField(
                    value = customRole,
                    onValueChange = { customRole = it.take(TeamDotPreferences.MAX_MEMBER_ROLE_TITLE_CHARS) },
                    label = stringResource(R.string.team_dot_member_role_label),
                    placeholder = stringResource(R.string.team_dot_member_role_placeholder),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            DsSectionHeader(title = stringResource(R.string.team_dot_add_member_pick_model))
            if (options.isEmpty()) {
                Text(
                    text = stringResource(R.string.team_dot_add_member_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            } else {
                DsSettingsGroup(count = options.size) { index ->
                    val opt = options[index]
                    val existingCount = memberCounts[opt.groupMemberId] ?: 0
                    DsSettingsRow(
                        title = opt.displayName,
                        subtitle = if (existingCount > 0) {
                            stringResource(R.string.team_dot_add_member_in_group_count, existingCount)
                        } else {
                            providerDisplayName(opt.agentKind)
                        },
                        leading = {
                            AgentBrandLogo(agent = opt.agentKind, size = 22.dp)
                        },
                        trailing = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        if (existingCount > 0) R.string.team_dot_add_member_clone else R.string.team_dot_add_member_invite,
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        },
                        onClick = {
                            onAddMember(opt, customNickname, customRole)
                            onDismiss()
                        },
                    )
                }
            }
            DsSectionFooter(text = stringResource(R.string.team_dot_add_member_footer))
        }
    }
}
