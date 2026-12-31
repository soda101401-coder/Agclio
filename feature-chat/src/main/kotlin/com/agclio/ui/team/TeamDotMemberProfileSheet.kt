package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.ui.models.ModelChoiceGroupLabel
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.components.ModelBrandLogo
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsChoiceRow
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsCompactSearchField
import com.agclio.ui.designsystem.DsDangerRow
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsFormGroup
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.dsSheetHeightCap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * Group owner's Member Profile sheet: edit nickname, role title, custom avatar symbol,
 * persona instructions, lurker ("mention-only") toggle, or remove member from group.
 */
@Composable
internal fun TeamDotMemberProfileSheet(
    member: GroupMemberConfig,
    canRemove: Boolean,
    enableCasualPersonaPresets: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (displayName: String, roleTitle: String, persona: String, avatarEmoji: String, activityLevel: MemberActivityLevel) -> Unit,
    onRemove: () -> Unit,
) {
    var displayName by remember(member.memberId) { mutableStateOf(member.displayName) }
    var roleTitle by remember(member.memberId) { mutableStateOf(member.roleTitle) }
    var avatarEmoji by remember(member.memberId) { mutableStateOf(member.avatarEmoji) }
    var showAvatarPicker by remember { mutableStateOf(false) }
    var persona by remember(member.memberId) { mutableStateOf(member.persona) }
    var activityLevel by remember(member.memberId) {
        mutableStateOf(if (member.isLurker) MemberActivityLevel.LURKER else member.activityLevel)
    }

    var choosingPersonaPreset by remember(member.memberId) { mutableStateOf(false) }
    var pendingPersonaReplacement by remember(member.memberId) { mutableStateOf<String?>(null) }
    val pickingPersona = enableCasualPersonaPresets && choosingPersonaPreset
    val editorStates = key(member.memberId) { rememberSaveableStateHolder() }
    val personaTemplates = if (enableCasualPersonaPresets) {
        DotPersonaPreset.entries.associateWith { stringResource(it.instructions) }
    } else emptyMap()

    val presetRoles = listOf(
        stringResource(R.string.team_dot_role_preset_architect),
        stringResource(R.string.team_dot_role_preset_critic),
        stringResource(R.string.team_dot_role_preset_pm),
        stringResource(R.string.team_dot_role_preset_summarizer),
    )

    DsBottomSheet(
        onDismiss = onDismiss,
        title = stringResource(if (pickingPersona) R.string.team_dot_persona_presets_title else R.string.team_dot_member_profile_title),
        subtitle = if (pickingPersona) null else "${providerDisplayName(member.agentKind)} · @${member.mentionHandle}",
        leading = if (pickingPersona) {
            {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Back,
                    contentDescription = stringResource(R.string.agent_approval_panel_back),
                    onClick = { choosingPersonaPreset = false },
                )
            }
        } else null,
        headerActions = {
            if (!pickingPersona) DsTopBarIconButton(
                icon = DsRoundedIcons.Check,
                contentDescription = stringResource(R.string.team_dot_action_save),
                onClick = {
                    onSave(displayName, roleTitle, persona, avatarEmoji, activityLevel)
                    onDismiss()
                },
            )
        },
        skipPartiallyExpanded = true,
    ) {
        BackHandler(enabled = pickingPersona) { choosingPersonaPreset = false }
        DsMorphingContent(
            targetState = pickingPersona,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, to -> if (to) 1 else -1 },
            label = "team_member_persona_route",
        ) { choosing ->
            editorStates.SaveableStateProvider(if (choosing) "persona_presets" else "member_form") {
                if (choosing) {
                    DsSheetScrollColumn(
                        contentPadding = PaddingValues(
                            horizontal = AgclioDesign.spacing.screenHorizontal,
                            vertical = AgclioDesign.spacing.md,
                        ),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        DsSectionFooter(text = stringResource(R.string.team_dot_persona_presets_hint))
                        DsSettingsGroup(count = personaTemplates.size) { index ->
                            val preset = DotPersonaPreset.entries[index]
                            val template = personaTemplates.getValue(preset)
                            DsChoiceRow(
                                title = stringResource(preset.title),
                                subtitle = template,
                                subtitleMaxLines = 4,
                                selected = persona == template,
                                onClick = {
                                    if (pickingPersona) {
                                        val next = personaDraftWithPreset(persona, template, personaTemplates.values)
                                        if (next != null) {
                                            persona = next
                                            choosingPersonaPreset = false
                                        } else pendingPersonaReplacement = template
                                    }
                                },
                            )
                        }
                    }
                } else {
                    DsSheetScrollColumn(
                        contentPadding = PaddingValues(
                            start = AgclioDesign.spacing.screenHorizontal,
                            end = AgclioDesign.spacing.screenHorizontal,
                            bottom = AgclioDesign.spacing.lg,
                        ),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                    ) {
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            TeamDotAvatarTrigger(
                                avatarValue = avatarEmoji,
                                agentKind = member.agentKind,
                                onClick = { showAvatarPicker = true },
                            )
                        }
                        DsFormGroup {
                            DsFormFieldRow(
                                label = stringResource(R.string.team_dot_member_nickname_label),
                                value = displayName,
                                onValueChange = { displayName = it.take(TeamDotPreferences.MAX_MEMBER_NAME_CHARS) },
                                placeholder = member.displayName,
                            )
                            DsFormFieldRow(
                                label = stringResource(R.string.team_dot_member_role_label),
                                value = roleTitle,
                                onValueChange = { roleTitle = it.take(TeamDotPreferences.MAX_MEMBER_ROLE_TITLE_CHARS) },
                                placeholder = stringResource(R.string.team_dot_member_role_placeholder),
                                showDivider = false,
                            )
                        }
                        DsOptionRow(
                            title = stringResource(R.string.team_dot_member_role_presets_label),
                            options = presetRoles.map { DsSegmentOption(it, it) },
                            selected = roleTitle.trim(),
                            onSelect = { preset -> roleTitle = if (roleTitle.trim() == preset) "" else preset },
                        )
                        if (enableCasualPersonaPresets) {
                            DsSettingsGroup(count = 1) {
                                DsSettingsRow(
                                    title = stringResource(R.string.team_dot_persona_presets_title),
                                    showChevron = true,
                                    onClick = { choosingPersonaPreset = true },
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
                        DsSectionFooter(text = stringResource(R.string.team_dot_member_activity_subtitle))
                        if (canRemove) {
                            DsDangerRow(
                                label = stringResource(R.string.team_dot_member_remove_action),
                                icon = DsRoundedIcons.Remove,
                                onClick = onRemove,
                            )
                        }
                    }
                }
            }
        }
    }

    pendingPersonaReplacement?.takeIf { pickingPersona }?.let { template ->
        DsConfirmDialog(
            title = stringResource(R.string.team_dot_persona_preset_overflow_title),
            message = stringResource(R.string.team_dot_persona_preset_overflow_body),
            confirmLabel = stringResource(R.string.team_dot_persona_preset_replace),
            dismissLabel = stringResource(R.string.team_dot_persona_preset_keep),
            onConfirm = {
                if (pickingPersona && template.length <= TeamDotPreferences.MAX_MEMBER_PERSONA_CHARS) {
                    persona = template
                    choosingPersonaPreset = false
                }
                pendingPersonaReplacement = null
            },
            onDismiss = { pendingPersonaReplacement = null },
        )
    }

    if (showAvatarPicker) {
        TeamDotAvatarPickerSheet(
            currentAvatar = avatarEmoji,
            agentKind = member.agentKind,
            onDismiss = { showAvatarPicker = false },
            onSelectAvatar = { avatarEmoji = it.take(TeamDotPreferences.MAX_AVATAR_EMOJI_CHARS) },
        )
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
    var choosingModel by remember { mutableStateOf(false) }
    var modelQuery by remember { mutableStateOf("") }
    val memberCounts = remember(currentMembers) {
        currentMembers.groupingBy { it.baseModelKey }.eachCount()
    }
    val horizontalPadding = AgclioDesign.spacing.screenHorizontal
    val visibleOptions = remember(options, modelQuery) {
        val query = modelQuery.trim()
        if (query.isEmpty() || options.size < 10) options else options.filter { option ->
            option.displayName.contains(query, ignoreCase = true) ||
                option.modelId.contains(query, ignoreCase = true) ||
                option.manufacturer.contains(query, ignoreCase = true)
        }
    }

    fun backToForm() {
        choosingModel = false
    }

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        BackHandler(enabled = choosingModel, onBack = ::backToForm)
        DsSheetHeader(
            title = stringResource(
                if (choosingModel) R.string.team_dot_add_member_pick_model else R.string.team_dot_add_member_title,
            ),
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
            subtitle = if (choosingModel) null else stringResource(R.string.team_dot_add_member_subtitle),
            leading = {
                DsTopBarIconButton(
                    icon = if (choosingModel) DsRoundedIcons.Back else DsRoundedIcons.Close,
                    contentDescription = stringResource(
                        if (choosingModel) R.string.agent_approval_panel_back else R.string.team_dot_clear_history_cancel,
                    ),
                    onClick = { if (choosingModel) backToForm() else onDismiss() },
                )
            },
        )
        DsMorphingContent(
            targetState = choosingModel,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, to -> if (to) 1 else -1 },
            label = "team_invite_model_route",
        ) { showingModels ->
            if (showingModels) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .dsSheetHeightCap(0.78f)
                        .padding(horizontal = horizontalPadding),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    if (options.size >= 10) {
                        DsCompactSearchField(
                            value = modelQuery,
                            onValueChange = { modelQuery = it },
                            placeholder = stringResource(R.string.team_dot_models_search_placeholder),
                            clearDescription = stringResource(R.string.team_dot_models_search_clear_cd),
                            onRequestFocus = {},
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (visibleOptions.isEmpty()) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Model,
                            title = stringResource(
                                if (options.isEmpty()) R.string.team_dot_add_member_empty
                                else R.string.team_dot_models_search_empty,
                            ),
                            kind = if (options.isEmpty()) DsEmptyStateKind.INLINE else DsEmptyStateKind.SEARCH,
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                            contentPadding = PaddingValues(bottom = AgclioDesign.spacing.md),
                        ) {
                            dotManufacturerGroups(visibleOptions).entries.forEachIndexed { groupIndex, (manufacturer, models) ->
                                item(key = "manufacturer:$manufacturer") {
                                    ModelChoiceGroupLabel(manufacturer, models.size, groupIndex == 0)
                                }
                                itemsIndexed(models, key = { _, opt -> opt.groupMemberId }) { index, opt ->
                                if (index > 0) DsInsetDivider()
                                val existingCount = memberCounts[opt.groupMemberId] ?: 0
                                DsSettingsRow(
                                    title = opt.displayName,
                                    subtitle = if (existingCount > 0) {
                                        stringResource(R.string.team_dot_add_member_in_group_count, existingCount)
                                    } else {
                                        agentDisplayName(opt.agentKind)
                                    },
                                    subtitleMaxLines = 1,
                                    leading = { ModelBrandLogo(modelId = opt.modelId, displayName = opt.displayName, size = 22.dp) },
                                    trailing = {
                                        Text(
                                            text = stringResource(
                                                if (existingCount > 0) R.string.team_dot_add_member_clone
                                                else R.string.team_dot_add_member_invite,
                                            ),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    },
                                    onClick = {
                                        if (choosingModel) {
                                            choosingModel = false
                                            onAddMember(opt, customNickname, customRole)
                                            onDismiss()
                                        }
                                    },
                                )
                                }
                            }
                        }
                    }
                }
            } else {
                DsSheetScrollColumn(
                    contentPadding = PaddingValues(
                        horizontal = horizontalPadding,
                        vertical = AgclioDesign.spacing.md,
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                ) {
                    DsFormGroup {
                        DsFormFieldRow(
                            label = stringResource(R.string.team_dot_member_nickname_optional),
                            value = customNickname,
                            onValueChange = { customNickname = it.take(TeamDotPreferences.MAX_MEMBER_NAME_CHARS) },
                            placeholder = stringResource(R.string.team_dot_member_nickname_hint),
                        )
                        DsFormFieldRow(
                            label = stringResource(R.string.team_dot_member_role_label),
                            value = customRole,
                            onValueChange = { customRole = it.take(TeamDotPreferences.MAX_MEMBER_ROLE_TITLE_CHARS) },
                            placeholder = stringResource(R.string.team_dot_member_role_placeholder),
                            showDivider = false,
                        )
                    }
                    if (options.isEmpty()) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Model,
                            title = stringResource(R.string.team_dot_add_member_empty),
                            kind = DsEmptyStateKind.INLINE,
                        )
                    } else {
                        DsSettingsRow(
                            title = stringResource(R.string.team_dot_add_member_pick_model),
                            icon = DsRoundedIcons.Model,
                            showChevron = true,
                            onClick = { choosingModel = true },
                        )
                    }
                    DsSectionFooter(text = stringResource(R.string.team_dot_add_member_footer))
                }
            }
        }
    }
}
