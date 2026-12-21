package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.remote.CustomSlashCommand
import ai.antigem.data.remote.CustomSlashCommands
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup

@Composable
fun CustomSlashCommandsScreen() {
    val context = LocalContext.current
    LaunchedEffect(Unit) { CustomSlashCommands.init(context) }
    var editing by remember { mutableStateOf<CustomSlashCommand?>(null) }
    var creating by remember { mutableStateOf(false) }
    var confirmRestore by remember { mutableStateOf(false) }

    SettingsTopBarActions {
        DsTopBarExpandButton(
            expanded = creating,
            onToggle = {
                creating = !creating
                if (creating) editing = null
            },
            contentDescription = stringResource(R.string.custom_slash_commands_screen_add_command)
        )
    }

    SettingsPageBody {
        CustomSlashCommandCreateCard(
            expanded = creating,
            onDismiss = { creating = false }
        )

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.agclio_chat_commands))
            if (CustomSlashCommands.commands.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Command,
                    title = stringResource(R.string.custom_slash_commands_screen_no_custom_commands_yet),
                    actionLabel = stringResource(R.string.custom_slash_commands_screen_add_command),
                    onAction = {
                        editing = null
                        creating = true
                    }
                )
            } else {
                DsSettingsGroup(CustomSlashCommands.commands.size) { index ->
                    val command = CustomSlashCommands.commands[index]
                    DsSettingsRow(
                        title = "/${command.name}",
                        subtitle = command.description.takeIf { it.isNotBlank() },
                        icon = DsRoundedIcons.Command,
                        trailingText = if (CustomSlashCommands.isDefault(command.name))
                            stringResource(R.string.custom_slash_commands_screen_built_in) else null,
                        showChevron = true,
                        onClick = {
                            creating = false
                            editing = command
                        }
                    )
                }
            }
        }
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.custom_slash_commands_screen_restore_defaults),
                icon = DsRoundedIcons.Refresh,
                showChevron = true,
                onClick = { confirmRestore = true }
            )
        }
    }

    editing?.let { target ->
        CustomSlashCommandEditor(
            initial = target,
            onDismiss = { editing = null }
        )
    }
    if (confirmRestore) {
        DsConfirmDialog(
            title = stringResource(R.string.custom_slash_commands_screen_restore_defaults),
            message = stringResource(R.string.agclio_chat_restore_commands_scope),
            confirmLabel = stringResource(R.string.custom_slash_commands_screen_restore_defaults),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { CustomSlashCommands.restoreDefaults(); confirmRestore = false },
            onDismiss = { confirmRestore = false }
        )
    }
}

@Composable
private fun CustomSlashCommandCreateCard(
    expanded: Boolean,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var expansion by remember { mutableStateOf("") }
    var pluginId by remember { mutableStateOf("") }
    var skill by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(expanded) {
        if (expanded) {
            name = ""
            description = ""
            expansion = ""
            pluginId = ""
            skill = ""
            error = null
        }
    }

    DsTopBarExpandCard(
        expanded = expanded,
        title = stringResource(R.string.custom_slash_commands_screen_new_slash_command),
        label = "custom_slash_command_create_card"
    ) {
        DsFormGroup {
            DsFormFieldRow(
                label = stringResource(R.string.browser_screen_name),
                value = name,
                onValueChange = {
                    name = it.removePrefix("/").trim()
                    error = null
                },
                placeholder = "/" + stringResource(R.string.custom_slash_commands_screen_name_example)
            )
            DsFormFieldRow(
                label = stringResource(R.string.custom_slash_commands_screen_description_shown_in_the_list),
                value = description,
                onValueChange = { description = it },
                placeholder = stringResource(R.string.custom_slash_commands_screen_description_hint),
                showDivider = false
            )
        }
        DsTextField(
            value = expansion,
            onValueChange = {
                expansion = it
                error = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.custom_slash_commands_screen_expands_to),
            placeholder = stringResource(R.string.custom_slash_commands_screen_e_g_review_arguments_for_bugs_and),
            singleLine = false,
            minLines = 3,
            maxLines = 8
        )
        DsFormGroup {
            DsFormFieldRow(
                label = stringResource(R.string.custom_slash_commands_screen_optional_plugin_id),
                value = pluginId,
                onValueChange = {
                    pluginId = it
                    error = null
                },
                placeholder = "plugin-name@marketplace"
            )
            DsFormFieldRow(
                label = stringResource(R.string.custom_slash_commands_screen_optional_skill_reference),
                value = skill,
                onValueChange = {
                    skill = it
                    error = null
                },
                placeholder = "/path/to/SKILL.md",
                showDivider = false
            )
        }
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = stringResource(R.string.claude_providers_page_save),
            primaryEnabled = name.isNotBlank() && (expansion.isNotBlank() || pluginId.isNotBlank() || skill.isNotBlank()),
            onSecondary = onDismiss,
            onPrimary = {
                runCatching {
                    CustomSlashCommands.save(
                        CustomSlashCommand(name, description.trim(), expansion.trim(), pluginId.trim(), skill.trim()),
                        null
                    )
                }.onSuccess { onDismiss() }.onFailure { error = it.message }
            }
        )
    }
}

@Composable
private fun CustomSlashCommandEditor(initial: CustomSlashCommand?, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var description by remember { mutableStateOf(initial?.description.orEmpty()) }
    var expansion by remember { mutableStateOf(initial?.expansion.orEmpty()) }
    var pluginId by remember { mutableStateOf(initial?.pluginId.orEmpty()) }
    var skill by remember { mutableStateOf(initial?.skill.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val hasUnsavedChanges = name != initial?.name.orEmpty() || description != initial?.description.orEmpty() ||
        expansion != initial?.expansion.orEmpty() || pluginId != initial?.pluginId.orEmpty() ||
        skill != initial?.skill.orEmpty()

    SettingsEditor(
        title = if (initial == null) stringResource(R.string.custom_slash_commands_screen_new_slash_command)
            else stringResource(R.string.custom_slash_commands_screen_edit, initial.name),
        onBack = {
            if (!confirmDelete && !confirmDiscard) {
                if (hasUnsavedChanges) confirmDiscard = true else onDismiss()
            }
        },
        onSave = {
            runCatching { CustomSlashCommands.save(CustomSlashCommand(name, description.trim(), expansion.trim(), pluginId.trim(), skill.trim()), initial?.name) }
                .onSuccess { onDismiss() }.onFailure { error = it.message }
        }
    ) {
        DsFormGroup {
            DsFormFieldRow(
                label = stringResource(R.string.browser_screen_name),
                value = name,
                onValueChange = { name = it.removePrefix("/").trim() },
                placeholder = "/" + stringResource(R.string.custom_slash_commands_screen_name_example)
            )
            DsFormFieldRow(
                label = stringResource(R.string.custom_slash_commands_screen_description_shown_in_the_list),
                value = description,
                onValueChange = { description = it },
                placeholder = stringResource(R.string.custom_slash_commands_screen_description_hint),
                showDivider = false
            )
        }
        val fieldColors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
        DsTextField(
            value = expansion,
            onValueChange = { expansion = it },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.custom_slash_commands_screen_expands_to),
            placeholder = stringResource(R.string.custom_slash_commands_screen_e_g_review_arguments_for_bugs_and),
            singleLine = false,
            minLines = 4,
            maxLines = 10,
            colors = fieldColors
        )
        DsFormGroup {
            DsFormFieldRow(
                label = stringResource(R.string.custom_slash_commands_screen_optional_plugin_id),
                value = pluginId,
                onValueChange = { pluginId = it },
                placeholder = "plugin-name@marketplace"
            )
            DsFormFieldRow(
                label = stringResource(R.string.custom_slash_commands_screen_optional_skill_reference),
                value = skill,
                onValueChange = { skill = it },
                placeholder = "/path/to/SKILL.md",
                showDivider = false
            )
        }
        SettingsSectionFooter(stringResource(R.string.custom_slash_commands_screen_binding_help))
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        if (initial != null) {
            DsDangerRow(
                label = stringResource(R.string.browser_screen_delete),
                icon = DsRoundedIcons.Delete,
                onClick = { confirmDelete = true }
            )
        }
    }
    if (confirmDiscard) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_context_ui_discard_title),
            message = stringResource(R.string.agclio_context_ui_unsaved),
            confirmLabel = stringResource(R.string.agclio_context_ui_discard),
            dismissLabel = stringResource(R.string.agclio_context_ui_continue),
            onConfirm = { confirmDiscard = false; onDismiss() },
            onDismiss = { confirmDiscard = false },
            destructive = true
        )
    } else if (confirmDelete && initial != null) {
        DsConfirmDialog(
            title = stringResource(R.string.custom_slash_commands_screen_delete, initial.name),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { CustomSlashCommands.delete(initial.name); onDismiss() },
            onDismiss = { confirmDelete = false },
            destructive = true
        )
    }
}
