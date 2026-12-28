package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.remote.CustomSlashCommand
import com.agclio.data.remote.CustomSlashCommands
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsDangerRow
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.DsTopBarIconButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsFormGroup
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp

@Composable
fun CustomSlashCommandsScreen() {
    val context = LocalContext.current
    val catalogue = CustomSlashCommands.catalog
    val commands = catalogue?.commands.orEmpty()
    val coroutineScope = rememberCoroutineScope()
    val failureMessage = stringResource(R.string.custom_slash_commands_screen_sync_failed)
    var loading by remember { mutableStateOf(true) }
    var restoreBusy by remember { mutableStateOf(false) }
    var catalogueError by remember { mutableStateOf<String?>(null) }
    suspend fun refresh() {
        loading = true
        try {
            CustomSlashCommands.syncFromRust()
                .onSuccess { catalogueError = null }
                .onFailure { catalogueError = it.message ?: failureMessage }
        } finally {
            loading = false
        }
    }
    LaunchedEffect(context) {
        CustomSlashCommands.init(context)
        refresh()
    }
    var editing by remember { mutableStateOf<Pair<CustomSlashCommands.Catalog, CustomSlashCommand>?>(null) }
    var createOwner by remember { mutableStateOf<CustomSlashCommands.Catalog?>(null) }
    var confirmRestore by remember { mutableStateOf<CustomSlashCommands.Catalog?>(null) }

    SettingsTopBarActions {
        DsTopBarIconButton(
            icon = DsRoundedIcons.Add,
            onClick = {
                if (catalogue == null) {
                    if (!loading) coroutineScope.launch { refresh() }
                } else {
                    createOwner = catalogue
                    editing = null
                }
            },
            contentDescription = stringResource(R.string.custom_slash_commands_screen_add_command)
        )
    }

    SettingsPageBody {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.agclio_chat_commands))
            catalogueError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            if (catalogue == null && loading) {
                DsLoadingRow(stringResource(R.string.custom_slash_commands_screen_loading))
            } else if (catalogue == null || catalogueError != null) {
                DsSettingsGroup(1) {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_connection_retry),
                        icon = DsRoundedIcons.Refresh,
                        onClick = { if (!loading) coroutineScope.launch { refresh() } }
                    )
                }
            }
            if (catalogue != null && commands.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Command,
                    title = stringResource(R.string.custom_slash_commands_screen_no_custom_commands_yet),
                    actionLabel = stringResource(R.string.custom_slash_commands_screen_add_command),
                    onAction = {
                        editing = null
                        createOwner = catalogue
                    }
                )
            } else if (commands.isNotEmpty()) {
                DsSettingsGroup(commands.size, dividerStartIndent = 54.dp) { index ->
                    val command = commands[index]
                    DsSettingsRow(
                        title = "/${command.name}",
                        subtitle = command.description.takeIf { it.isNotBlank() },
                        icon = DsRoundedIcons.Command,
                        trailingText = if (command.builtin)
                            stringResource(R.string.custom_slash_commands_screen_built_in) else null,
                        showChevron = true,
                        onClick = {
                            createOwner = null
                            editing = catalogue?.let { it to command }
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
                onClick = { if (catalogue != null && !restoreBusy) confirmRestore = catalogue }
            )
        }
    }

    val createTarget = createOwner
    if (catalogue != null && createTarget != null && createTarget.scope == catalogue.scope && createTarget.profile == catalogue.profile) {
        key(createTarget.scope, createTarget.profile) {
            CustomSlashCommandCreateSheet(owner = createTarget, onDismiss = { createOwner = null })
        }
    }
    editing?.let { (owner, target) ->
        if (catalogue != null && owner.scope == catalogue.scope && owner.profile == catalogue.profile) {
            CustomSlashCommandEditor(
                initial = target,
                owner = owner,
                onDismiss = { editing = null }
            )
        }
    }
    val restoreTarget = confirmRestore
    if (catalogue != null && restoreTarget != null && restoreTarget.scope == catalogue.scope && restoreTarget.profile == catalogue.profile) {
        DsConfirmDialog(
            title = stringResource(R.string.custom_slash_commands_screen_restore_defaults),
            message = stringResource(R.string.agclio_chat_restore_commands_scope),
            confirmLabel = stringResource(R.string.custom_slash_commands_screen_restore_defaults),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                confirmRestore = null
                restoreBusy = true
                coroutineScope.launch {
                    try {
                        CustomSlashCommands.restoreDefaults(restoreTarget)
                            .onSuccess { catalogueError = null }
                            .onFailure { catalogueError = it.message ?: failureMessage }
                    } finally {
                        restoreBusy = false
                    }
                }
            },
            onDismiss = { confirmRestore = null }
        )
    }
}

@Composable
private fun CustomSlashCommandCreateSheet(
    owner: CustomSlashCommands.Catalog,
    onDismiss: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val failureMessage = stringResource(R.string.custom_slash_commands_screen_sync_failed)
    var saving by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var expansion by remember { mutableStateOf("") }
    var pluginId by remember { mutableStateOf("") }
    var skill by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    SettingsSheet(
        title = stringResource(R.string.custom_slash_commands_screen_new_slash_command),
        dismissible = !saving,
        onDismiss = { if (!saving) onDismiss() },
        leading = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Close,
                contentDescription = stringResource(R.string.accounts_ui_cancel),
                enabled = !saving,
                onClick = onDismiss
            )
        },
        headerActions = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Check,
                contentDescription = stringResource(R.string.claude_providers_page_save),
                enabled = !saving && name.isNotBlank() && (expansion.isNotBlank() || pluginId.isNotBlank() || skill.isNotBlank()),
                onClick = {
                    val draft = CustomSlashCommand(name, description.trim(), expansion.trim(), pluginId.trim(), skill.trim())
                    saving = true
                    error = null
                    coroutineScope.launch {
                        try {
                            CustomSlashCommands.save(owner, draft)
                                .onSuccess { onDismiss() }.onFailure { error = it.message ?: failureMessage }
                        } finally {
                            saving = false
                        }
                    }
                }
            )
        }
    ) {
        if (saving) DsLoadingRow(stringResource(R.string.custom_slash_commands_screen_loading))
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        DsFormFieldRow(
            label = stringResource(R.string.browser_screen_name),
            value = name,
            onValueChange = {
                name = it.removePrefix("/").trim()
                error = null
            },
            placeholder = "/" + stringResource(R.string.custom_slash_commands_screen_name_example),
            required = true,
            enabled = !saving
        )
        DsFormFieldRow(
            label = stringResource(R.string.custom_slash_commands_screen_description_shown_in_the_list),
            value = description,
            onValueChange = { description = it },
            placeholder = stringResource(R.string.custom_slash_commands_screen_description_hint),
            enabled = !saving,
            showDivider = false
        )
        DsTextField(
            value = expansion,
            onValueChange = {
                expansion = it
                error = null
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !saving,
            label = stringResource(R.string.custom_slash_commands_screen_expands_to),
            placeholder = stringResource(R.string.custom_slash_commands_screen_e_g_review_arguments_for_bugs_and),
            singleLine = false,
            minLines = 3,
            maxLines = 8
        )
        DsFormFieldRow(
            label = stringResource(R.string.custom_slash_commands_screen_optional_plugin_id),
            value = pluginId,
            onValueChange = {
                pluginId = it
                error = null
            },
            placeholder = "plugin-name@marketplace",
            enabled = !saving
        )
        DsFormFieldRow(
            label = stringResource(R.string.custom_slash_commands_screen_optional_skill_reference),
            value = skill,
            onValueChange = {
                skill = it
                error = null
            },
            placeholder = "/path/to/SKILL.md",
            enabled = !saving,
            showDivider = false
        )
    }
}

@Composable
private fun CustomSlashCommandEditor(
    initial: CustomSlashCommand,
    owner: CustomSlashCommands.Catalog,
    onDismiss: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    val failureMessage = stringResource(R.string.custom_slash_commands_screen_sync_failed)
    var saving by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf(initial.name) }
    var description by remember { mutableStateOf(initial.description) }
    var expansion by remember { mutableStateOf(initial.expansion) }
    var pluginId by remember { mutableStateOf(initial.pluginId) }
    var skill by remember { mutableStateOf(initial.skill) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val hasUnsavedChanges = name != initial.name || description != initial.description ||
        expansion != initial.expansion || pluginId != initial.pluginId || skill != initial.skill

    SettingsEditor(
        title = stringResource(R.string.custom_slash_commands_screen_edit, initial.name),
        canSave = !saving,
        onBack = {
            if (!saving && !confirmDelete && !confirmDiscard) {
                if (hasUnsavedChanges) confirmDiscard = true else onDismiss()
            }
        },
        onSave = {
            val draft = initial.copy(name = name, description = description.trim(), expansion = expansion.trim(),
                pluginId = pluginId.trim(), skill = skill.trim())
            saving = true
            coroutineScope.launch {
                try {
                    CustomSlashCommands.save(owner, draft, initial.name)
                        .onSuccess { onDismiss() }.onFailure { error = it.message ?: failureMessage }
                } finally {
                    saving = false
                }
            }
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
        val fieldColors = com.agclio.ui.designsystem.dsTextFieldColors(com.agclio.ui.designsystem.dsGroupedCardColor())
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
        DsDangerRow(
            label = stringResource(R.string.browser_screen_delete),
            icon = DsRoundedIcons.Delete,
            onClick = { if (!saving) confirmDelete = true }
        )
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
    } else if (confirmDelete) {
        DsConfirmDialog(
            title = stringResource(R.string.custom_slash_commands_screen_delete, initial.name),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                confirmDelete = false
                saving = true
                coroutineScope.launch {
                    try {
                        CustomSlashCommands.delete(owner, initial)
                            .onSuccess { onDismiss() }.onFailure { error = it.message ?: failureMessage }
                    } finally {
                        saving = false
                    }
                }
            },
            onDismiss = { confirmDelete = false },
            destructive = true
        )
    }
}
