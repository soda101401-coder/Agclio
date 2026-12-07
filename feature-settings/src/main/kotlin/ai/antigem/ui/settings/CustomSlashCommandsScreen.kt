package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.theme.AntiGemDesign
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Add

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

@Composable
fun CustomSlashCommandsScreen() {
    val context = LocalContext.current
    LaunchedEffect(Unit) { CustomSlashCommands.init(context) }
    var editing by remember { mutableStateOf<CustomSlashCommand?>(null) }
    var creating by remember { mutableStateOf(false) }
    var confirmRestore by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(AntiGemDesign.spacing.screenHorizontal),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)) {
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.custom_slash_commands_screen_restore_defaults),
                icon = DsRoundedIcons.Refresh, showChevron = true,
                onClick = { confirmRestore = true }
            )
        }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            DsSectionHeader(stringResource(R.string.agclio_chat_commands), modifier = Modifier.weight(1f))
            DsButton(text = stringResource(R.string.custom_slash_commands_screen_add_command),
                onClick = { creating = true }, kind = DsButtonKind.TEXT, leadingIcon = DsRoundedIcons.Add)
        }
        if (CustomSlashCommands.commands.isEmpty()) {
            DsEmptyState(icon = DsRoundedIcons.Command,
                title = stringResource(R.string.custom_slash_commands_screen_no_custom_commands_yet))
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
                    onClick = { editing = command }
                )
            }
        }
    }

    if (creating || editing != null) CustomSlashCommandEditor(
        initial = editing,
        onDismiss = { creating = false; editing = null }
    )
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
private fun CustomSlashCommandEditor(initial: CustomSlashCommand?, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var description by remember { mutableStateOf(initial?.description.orEmpty()) }
    var expansion by remember { mutableStateOf(initial?.expansion.orEmpty()) }
    var pluginId by remember { mutableStateOf(initial?.pluginId.orEmpty()) }
    var skill by remember { mutableStateOf(initial?.skill.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }

    SettingsEditor(
        title = if (initial == null) stringResource(R.string.custom_slash_commands_screen_new_slash_command)
            else stringResource(R.string.custom_slash_commands_screen_edit, initial.name),
        onBack = onDismiss,
        onSave = {
            runCatching { CustomSlashCommands.save(CustomSlashCommand(name, description.trim(), expansion.trim(), pluginId.trim(), skill.trim()), initial?.name) }
                .onSuccess { onDismiss() }.onFailure { error = it.message }
        }
    ) {
        DsTextField(
            value = name,
            onValueChange = { name = it.removePrefix("/").trim() },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.browser_screen_name),
            leadingIcon = { Text("/", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) },
            singleLine = true,
            placeholder = "例如 review",
            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
        )
        DsTextField(
            value = description,
            onValueChange = { description = it },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.custom_slash_commands_screen_description_shown_in_the_list),
            singleLine = true,
            placeholder = "简短说明该命令的用途（可选）",
            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
        )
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
        DsTextField(
            value = pluginId, onValueChange = { pluginId = it },
            modifier = Modifier.fillMaxWidth(), label = "插件 ID（可选）",
            placeholder = "plugin-name@marketplace", singleLine = true,
            colors = fieldColors
        )
        DsTextField(
            value = skill, onValueChange = { skill = it },
            modifier = Modifier.fillMaxWidth(), label = "Skill 名称或原生路径（可选）",
            placeholder = "/path/to/SKILL.md", singleLine = true,
            colors = fieldColors
        )
        SettingsSectionFooter("Codex 使用原生插件 ID 和 Skill 名称或路径；AGY 使用已安装插件名称及当前会话返回的 Skill 名称。绑定 Skill 的提示词从消息开头使用。旧绑定不会自动跨 Agent 转换。")
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        if (initial != null) {
            DsButton(
                text = stringResource(R.string.browser_screen_delete),
                onClick = { confirmDelete = true },
                kind = DsButtonKind.OUTLINE,
                minHeight = 36.dp,
                modifier = Modifier.fillMaxWidth(),
                contentColor = MaterialTheme.colorScheme.error
            )
        }
    }
    if (confirmDelete && initial != null) {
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
