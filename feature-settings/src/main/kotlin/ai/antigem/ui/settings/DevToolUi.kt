package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

internal data class DevToolEntry(
    val title: String, val icon: ImageVector, val status: String? = null,
    val ready: Boolean = false, val enabled: Boolean = true, val statusOnly: Boolean = false,
    val onClick: () -> Unit
)

@Composable
internal fun DevToolMenu(entries: List<DevToolEntry>, cardBg: Color) {
    DsSettingsGroup(entries.size, containerColor = cardBg) { index ->
        val entry = entries[index]
        DsSettingsRow(title = entry.title, icon = entry.icon, enabled = entry.enabled,
            trailing = entry.status?.let { status ->
                @Composable {
                    Text(status, style = AntiGemDesign.typography.rowSubtitle,
                        color = if (entry.ready) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            showChevron = !entry.statusOnly, onClick = if (entry.statusOnly) null else entry.onClick)
    }
}

/** Completed logs are secondary; active tasks retain live progress and stop actions. */
@Composable
internal fun DevToolLog(lines: List<String>) {
    if (lines.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    DsDisclosureHeader(title = "任务日志", summary = lines.size.toString(), expanded = expanded,
        onToggle = { expanded = !expanded }, compact = true)
    DsExpandableContent(expanded = expanded) { LogBox(lines) }
}

@Composable
internal fun DevToolSource(source: String, defaultSource: String, enabled: Boolean,
    onSave: (String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    var draft by remember(source) { mutableStateOf(source) }
    var error by remember { mutableStateOf<String?>(null) }
    DsSettingsRow(title = "下载来源", subtitle = source, icon = DsRoundedIcons.Download,
        enabled = enabled, showChevron = true, onClick = { draft = source; error = null; editing = true })
    if (editing) SettingsEditor(title = "下载来源", onBack = { editing = false },
        canSave = draft.isNotBlank() && enabled,
        onSave = { runCatching { onSave(draft) }.onSuccess { editing = false }.onFailure { error = it.message ?: "无法保存来源" } }) {
        DsTextField(value = draft, onValueChange = { draft = it; error = null },
            label = stringResource(R.string.android_dev_screen_owner_repo_branch), singleLine = true,
            isError = error != null, supportingText = error, modifier = Modifier.fillMaxWidth())
        DsButton(text = stringResource(R.string.android_dev_screen_default), kind = DsButtonKind.OUTLINE,
            onClick = { draft = defaultSource; error = null })
    }
}

/** Shared file installer presentation; setup scripts and installation remain manager-owned. */
@Composable
internal fun DevToolSetupFiles(cardBg: Color, version: String?, update: String?, source: String,
    defaultSource: String, busy: Boolean, description: String,
    onSource: (String) -> Unit, onDownload: () -> Unit, onCheck: () -> Unit,
    output: @Composable () -> Unit) {
    SettingsGroupCard(color = cardBg) {
        Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("安装文件", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                Text(version?.let { "v$it" } ?: "未下载", style = AntiGemDesign.typography.rowSubtitle,
                    color = if (version != null) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Hint(description)
            DevToolSource(source, defaultSource, !busy, onSource)
            DsButton(text = when {
                update != null -> stringResource(R.string.android_dev_screen_update_to_v, update)
                version == null -> stringResource(R.string.android_dev_screen_get_setup_files)
                else -> stringResource(R.string.android_dev_screen_download_again)
            }, enabled = !busy, kind = if (version == null || update != null) DsButtonKind.PRIMARY else DsButtonKind.OUTLINE,
                onClick = onDownload, modifier = Modifier.fillMaxWidth())
            if (version != null && update == null) AgentSettingAction(
                title = stringResource(R.string.android_dev_screen_check_for_update), icon = DsRoundedIcons.Refresh,
                enabled = !busy, onClick = onCheck)
            output()
        }
    }
}

@Composable
internal fun DevToolPartRow(title: String, detail: String, description: String, installed: Boolean,
    running: Boolean, checked: Boolean, busy: Boolean, missing: String?,
    onCheck: ((Boolean) -> Unit)?, actionLabel: String?, onAction: () -> Unit) {
    var expanded by remember(title) { mutableStateOf(false) }
    Column {
        DsSettingsRow(title = title, subtitle = detail,
            leading = {
                when {
                    installed -> androidx.compose.material3.Icon(DsRoundedIcons.Check, null, tint = QuotaGreen,
                        modifier = Modifier.size(DsRoundedIcons.settingsSize))
                    onCheck != null -> DsCheckbox(checked = checked, enabled = !busy, onCheckedChange = onCheck)
                    else -> androidx.compose.material3.Icon(Icons.Outlined.RadioButtonUnchecked, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }, trailing = {
                if (!running && actionLabel != null) DsButton(text = actionLabel, kind = DsButtonKind.TEXT,
                    enabled = !busy, onClick = onAction)
            }, expanded = expanded || running,
            onClick = if (running) null else ({ expanded = !expanded }))
        DsExpandableContent(expanded = expanded || running) {
            Column(Modifier.padding(start = SettingsDesign.PageGutter, end = SettingsDesign.PageGutter, bottom = AntiGemDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
                if (running) DsLoadingRow(label = stringResource(R.string.agclio_cli_running, title))
                Hint(description)
                missing?.let { Hint(it) }
            }
        }
    }
}
