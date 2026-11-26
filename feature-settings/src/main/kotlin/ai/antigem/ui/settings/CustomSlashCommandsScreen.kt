package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.data.remote.CustomSlashCommand
import ai.antigem.data.remote.CustomSlashCommands
import ai.antigem.ui.browser.BrowserExtensionManager

@Composable
fun CustomSlashCommandsScreen() {
    val context = LocalContext.current
    LaunchedEffect(Unit) { CustomSlashCommands.init(context) }
    var editing by remember { mutableStateOf<CustomSlashCommand?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<CustomSlashCommand?>(null) }

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.custom_slash_commands_screen_create_your_own_commands_for_chat_when), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.custom_slash_commands_screen_use_arguments_in_the_expansion_to_insert), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsButton(
                text = stringResource(R.string.custom_slash_commands_screen_add_command),
                onClick = { creating = true },
                kind = DsButtonKind.PRIMARY
            )
            DsButton(
                text = stringResource(R.string.custom_slash_commands_screen_restore_defaults),
                onClick = { CustomSlashCommands.restoreDefaults() },
                kind = DsButtonKind.OUTLINE
            )
        }
        if (CustomSlashCommands.commands.isEmpty()) {
            DsEmptyState(
                icon = Icons.Outlined.Terminal,
                title = stringResource(R.string.custom_slash_commands_screen_no_custom_commands_yet)
            )
        }
        CustomSlashCommands.commands.forEach { command ->
            DsGroupedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("/${command.name}", style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
                        if (CustomSlashCommands.isDefault(command.name)) {
                            DsStatusPill(
                                label = stringResource(R.string.custom_slash_commands_screen_built_in),
                                tone = DsStatusTone.NEUTRAL
                            )
                        }
                    }
                    if (command.description.isNotBlank()) Text(command.description, style = MaterialTheme.typography.bodySmall)
                    if (command.pluginId.isNotBlank()) Text(stringResource(R.string.custom_slash_commands_screen_plugin, command.pluginId.toString(), (if (command.skill.isNotBlank()) " · skill: ${command.skill}" else "").toString()), style = MaterialTheme.typography.bodySmall)
                    if (command.expansion.isNotBlank()) Text(command.expansion, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        DsButton(
                            text = stringResource(R.string.chat_screen_edit),
                            onClick = { editing = command },
                            kind = DsButtonKind.TEXT,
                            minHeight = 36.dp
                        )
                        DsButton(
                            text = stringResource(R.string.browser_screen_delete),
                            onClick = { deleting = command },
                            kind = DsButtonKind.TEXT,
                            contentColor = MaterialTheme.colorScheme.error,
                            minHeight = 36.dp
                        )
                    }
                }
            }
        }
    }

    if (creating || editing != null) CustomSlashCommandEditor(
        initial = editing,
        onDismiss = { creating = false; editing = null }
    )
    deleting?.let { command ->
        DsConfirmDialog(
            title = stringResource(R.string.custom_slash_commands_screen_delete, command.name.toString()),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { CustomSlashCommands.delete(command.name); deleting = null },
            onDismiss = { deleting = null },
            destructive = true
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
    val plugins = BrowserExtensionManager.instance.extensions.filter { it.isEnabled || it.id == pluginId }
    val plugin = plugins.firstOrNull { it.id == pluginId }
    val skills = plugin?.skills.orEmpty()

    SettingsEditor(
        title = if (initial == null) stringResource(R.string.custom_slash_commands_screen_new_slash_command)
            else stringResource(R.string.custom_slash_commands_screen_edit, initial.name),
        onBack = onDismiss,
        onSave = {
            runCatching { CustomSlashCommands.save(CustomSlashCommand(name, description.trim(), expansion.trim(), pluginId, skill), initial?.name) }
                .onSuccess { onDismiss() }.onFailure { error = it.message }
        }
    ) {
        DsTextField(
            value = name,
            onValueChange = { name = it.removePrefix("/").trim() },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.browser_screen_name),
            leadingIcon = { Text("/", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) },
            singleLine = true
        )
        DsTextField(
            value = description,
            onValueChange = { description = it },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.custom_slash_commands_screen_description_shown_in_the_list),
            singleLine = true
        )
        DsTextField(
            value = expansion,
            onValueChange = { expansion = it },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.custom_slash_commands_screen_expands_to),
            placeholder = stringResource(R.string.custom_slash_commands_screen_e_g_review_arguments_for_bugs_and),
            singleLine = false,
            minLines = 4,
            maxLines = 10
        )
        DsGroupedCard(Modifier.fillMaxWidth()) {
            DsAnchoredChoiceRow(
                title = "插件",
                options = listOf(DsSegmentOption("", "无")) + plugins.map { DsSegmentOption(it.id, "${it.folderName} (${it.name})") },
                selected = pluginId,
                onSelect = { pluginId = it; skill = "" }
            )
            if (plugin != null && skills.isNotEmpty()) {
                DsAnchoredChoiceRow(
                    title = "技能",
                    options = listOf(DsSegmentOption("", "无（整个插件）")) + skills.map { DsSegmentOption(it.name, it.name) },
                    selected = skill,
                    onSelect = { skill = it }
                )
            }
        }
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
    }
}
