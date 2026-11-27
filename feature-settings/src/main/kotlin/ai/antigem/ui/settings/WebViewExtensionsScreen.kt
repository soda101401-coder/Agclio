package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.material.icons.outlined.Refresh

import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.bouncyVerticalScroll
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.ui.browser.BrowserExtension
import ai.antigem.ui.browser.BrowserExtensionManager
import ai.antigem.ui.browser.PluginRepositories
import ai.antigem.ui.browser.PluginVersions
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsObjectRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.material.icons.outlined.Extension
import kotlinx.coroutines.launch

@Composable
fun WebViewExtensionsScreen(onChanged: () -> Unit) {
    val manager = remember { BrowserExtensionManager.instance }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var update by remember { mutableStateOf<BrowserExtension?>(null) }
    var zip by remember { mutableStateOf<Uri?>(null) }
    // Set when a new ZIP matches an installed plugin (same folder or ID): ask to update it or install a separate copy
    var conflict by remember { mutableStateOf<BrowserExtension?>(null) }
    var asNew by remember { mutableStateOf(false) }
    var folder by remember { mutableStateOf("") }
    var zipVersion by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<String?>(null) }
    fun folderTaken(name: String) = manager.extensions.any { it.folderName.equals(name.trim(), ignoreCase = true) }
    fun freeFolder(base: String) = generateSequence(2) { it + 1 }.map { "${base.take(60)}-$it" }.first { !folderTaken(it) }
    var tab by remember { mutableIntStateOf(0) }
    // ID of the plugin being zipped for download, and the plugin waiting for remove confirmation
    var exporting by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<BrowserExtension?>(null) }
    var deleteData by remember { mutableStateOf(false) }
    /** Runs a plugin change; the text it returns is shown as a notice. */
    fun runOperation(action: suspend () -> String?) {
        scope.launch {
            busy = true; error = null; notice = null
            runCatching { action() }.onSuccess { notice = it; onChanged() }.onFailure { error = it.message ?: "插件操作失败" }
            busy = false
        }
    }
    fun install(uri: Uri, name: String, updateId: String?, copy: Boolean, previousVersion: String?) = runOperation {
        val installed = manager.installArchive(uri, name, updateId, asNew = copy)
        if (previousVersion != null) "已更新 ${installed.folderName}：${PluginVersions.label(previousVersion)} → ${PluginVersions.label(installed.version)}"
            else "已安装 ${installed.folderName} ${PluginVersions.label(installed.version)}"
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        asNew = false
        val filename = runCatching { context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull()
        folder = update?.folderName ?: filename.orEmpty().substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]"), "-").take(64).ifBlank { "my-extension" }
        scope.launch {
            busy = true
            // An unreadable ZIP is reported by the install itself
            val manifest = runCatching { manager.archiveManifest(uri) }.getOrNull()
            busy = false
            zipVersion = manifest?.optString("version").orEmpty()
            val id = manifest?.optString("id").orEmpty()
            if (update == null) conflict = manager.extensions.firstOrNull { it.folderName.equals(folder, ignoreCase = true) || (id.isNotBlank() && it.id == id) }
            zip = uri
        }
    }
    LaunchedEffect(Unit) {
        runCatching { manager.loadExtensions(); manager.refreshExtensions() }.onFailure { error = it.message }
    }
    // Repository listings also drive the "update available" line on installed plugins
    LaunchedEffect(Unit) { PluginRepositories.refreshAll() }
    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        ai.antigem.ui.designsystem.DsSlidingSelector(
            options = listOf(
                ai.antigem.ui.designsystem.DsSegmentOption(0, stringResource(R.string.claude_settings_screen_installed)),
                ai.antigem.ui.designsystem.DsSegmentOption(1, stringResource(R.string.git_hub_screen_repositories))
            ),
            selected = tab,
            onSelect = { tab = it },
            style = DsSlidingSelectorStyle.HighContrast,
            equalWidth = true,
            contentPadding = PaddingValues(4.dp),
            itemSpacing = 4.dp,
            itemContentPadding = PaddingValues(horizontal = 10.dp, vertical = 9.dp),
            minItemHeight = 38.dp,
            textStyle = MaterialTheme.typography.labelMedium.copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
        val errors = listOfNotNull(error, manager.lastError).distinct()
        var showErrors by remember(errors) { mutableStateOf(false) }
        if (errors.isNotEmpty()) {
            DsSettingsGroup(1) {
                DsSettingsRow(title = "插件服务异常", subtitle = "查看错误详情",
                    showChevron = true, onClick = { showErrors = !showErrors })
            }
            DsExpandableContent(expanded = showErrors) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    errors.forEach { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    AgentSettingAction("重试", DsRoundedIcons.Refresh, enabled = !busy) {
                        runOperation { manager.refreshExtensions(); null }
                    }
                }
            }
        }
        notice?.let { DsHintBanner(text = it, tone = DsStatusTone.SUCCESS) }
        if (tab == 1) {
            val progress = PluginRepositories.installProgress
            if (progress != null) PluginInstallProgress(progress)
            else if (busy) DsLoadingRow(label = "正在处理…")
            PluginRepositoriesTab(busy, ::runOperation, ::folderTaken, ::freeFolder)
            return@Column
        }
        DsSettingsGroup(1) {
            AgentSettingAction(stringResource(R.string.web_view_extensions_screen_install_zip),
                DsRoundedIcons.Download, enabled = !busy, busy = busy) { update = null; picker.launch(arrayOf("*/*")) }
        }
        PluginRepositories.installProgress?.let { PluginInstallProgress(it) }
        if (manager.extensions.isEmpty()) {
            DsEmptyState(
                icon = DsRoundedIcons.Extensions,
                title = stringResource(R.string.web_view_extensions_screen_no_plugins_installed_choose_a_zip_containing)
            )
        }
        var expandedPlugins by remember { mutableStateOf(setOf<String>()) }
        if (manager.extensions.isNotEmpty()) DsSettingsGroup(manager.extensions.size) { index ->
            val extension = manager.extensions[index]
            Column {
                    DsSettingsRow(title = extension.folderName,
                        subtitle = "${PluginVersions.label(extension.version)} · ${extension.toolCount} 个 MCP 工具 · ${extension.skillCount} 个技能",
                        leading = { PluginIcon(extension.iconPath, size = 28.dp) },
                        trailing = { SettingsSwitch(checked = extension.isEnabled, enabled = !busy,
                            onCheckedChange = { enabled -> runOperation { manager.setEnabled(extension.id, enabled); null } }) },
                        showChevron = true, onClick = {
                            expandedPlugins = if (extension.id in expandedPlugins) expandedPlugins - extension.id else expandedPlugins + extension.id
                        })
                    DsExpandableContent(expanded = extension.id in expandedPlugins) {
                    Column(Modifier.padding(horizontal = SettingsDesign.PageGutter, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(extension.name, style = MaterialTheme.typography.bodyMedium)
                            extension.source?.let { Text("来自 ${it.repo}" + (if (it.ref.isNotBlank()) "@${it.ref}" else ""), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                        if (exporting == extension.id) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp) }
                        else DsIconButton(
                            icon = DsRoundedIcons.Download,
                            label = stringResource(R.string.web_view_extensions_screen_download_as_zip),
                            enabled = exporting == null,
                            onClick = {
                                scope.launch {
                                    exporting = extension.id; error = null
                                    runCatching {
                                        val zip = manager.exportZip(extension.id)
                                        try { saveToDownloads(context, zip, "application/zip") } finally { zip.parentFile?.deleteRecursively() }
                                    }.onFailure { error = "无法打包 ${extension.folderName}：${it.message}" }
                                    exporting = null
                                }
                            }
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = stringResource(R.string.browser_screen_remove),
                            tint = MaterialTheme.colorScheme.error,
                            enabled = !busy,
                            onClick = { removing = extension; deleteData = false }
                        )

                    }
                    if (extension.description.isNotBlank()) Text(extension.description, style = MaterialTheme.typography.bodySmall)
                    val source = extension.source
                    val repo = source?.let { s -> PluginRepositories.repos.firstOrNull { it.slug.equals(s.repo, ignoreCase = true) && it.ref == s.ref } }
                    val offered = PluginRepositories.updateFor(extension)
                    offered?.let { Text(stringResource(R.string.plugin_repositories_tab_update_available, (PluginVersions.label(extension.version)).toString(), (PluginVersions.label(it.version)).toString()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        if (repo != null && offered != null) DsButton(
                            text = stringResource(R.string.claude_settings_screen_update),
                            onClick = {
                                runOperation {
                                    val updated = PluginRepositories.install(repo, offered, extension.folderName, extension.id)
                                    "已更新 ${updated.folderName}：${PluginVersions.label(extension.version)} → ${PluginVersions.label(updated.version)}"
                                }
                            },
                            kind = DsButtonKind.TEXT,
                            enabled = !busy,
                            minHeight = 36.dp
                        )
                        DsButton(
                            text = stringResource(R.string.web_view_extensions_screen_update_zip),
                            onClick = { update = extension; picker.launch(arrayOf("*/*")) },
                            kind = DsButtonKind.TEXT,
                            enabled = !busy,
                            minHeight = 36.dp
                        )
                        DsButton(
                            text = stringResource(R.string.browser_screen_reload),
                            onClick = { runOperation { manager.reload(extension.id); null } },
                            kind = DsButtonKind.TEXT,
                            enabled = !busy && extension.isEnabled,
                            minHeight = 36.dp
                        )
                    }
                    }
                }
            }
        }
    }
    conflict?.takeIf { zip != null }?.let { existing ->
        DsConfirmDialog(
            title = stringResource(R.string.web_view_extensions_screen_plugin_already_installed),
            message = stringResource(R.string.web_view_extensions_screen_is_already_installed_update_it_with_this, existing.folderName.toString(), existing.name.toString()),
            confirmLabel = stringResource(R.string.claude_settings_screen_update),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val uri = zip!!; zip = null; conflict = null
                install(uri, existing.folderName, existing.id, copy = false, previousVersion = existing.version)
            },
            onDismiss = { zip = null; conflict = null }
        ) {
            VersionChange(existing.version, zipVersion)
            DsButton(
                text = stringResource(R.string.web_view_extensions_screen_install_as_new),
                onClick = { conflict = null; asNew = true; folder = freeFolder(folder) },
                kind = DsButtonKind.OUTLINE,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
    removing?.let { extension ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_providers_page_remove, extension.folderName.toString()),
            message = when (extension.location) {
                BrowserExtension.Location.BUNDLED -> stringResource(R.string.web_view_extensions_screen_this_is_built_into_the_app_it)
                BrowserExtension.Location.USER_FOLDER -> stringResource(R.string.web_view_extensions_screen_this_deletes_the_folder_from_your_files, extension.dirPath.toString())
                BrowserExtension.Location.INSTALLED -> stringResource(R.string.web_view_extensions_screen_deletes_the_plugin_from, extension.dirPath.toString())
            },
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val wipe = deleteData; removing = null
                runOperation { manager.uninstall(extension.id, wipe); "已移除 ${extension.folderName}" }
            },
            onDismiss = { removing = null },
            destructive = true
        ) {
            Text(stringResource(R.string.web_view_extensions_screen_if_you_added_it_in_mcp_settings), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                DsCheckbox(checked = deleteData, onCheckedChange = { deleteData = it })
                Text(stringResource(R.string.web_view_extensions_screen_also_delete_its_stored_data_otherwise_kept), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (zip != null && conflict == null) {
        val taken = update == null && folderTaken(folder)
        DsConfirmDialog(
            title = if (update != null) stringResource(R.string.web_view_extensions_screen_update_plugin) else if (asNew) stringResource(R.string.web_view_extensions_screen_install_as_new_plugin) else stringResource(R.string.web_view_extensions_screen_install_plugin),
            confirmLabel = if (update == null) stringResource(R.string.claude_settings_screen_install) else stringResource(R.string.claude_settings_screen_update),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val uri = zip!!; val id = update?.id; val name = folder.trim(); val copy = asNew; val previous = update?.version; zip = null
                install(uri, name, id, copy, previous)
            },
            onDismiss = { zip = null },
            confirmEnabled = folder.isNotBlank() && !taken
        ) {
            DsTextField(
                value = folder,
                onValueChange = { folder = it },
                enabled = update == null,
                label = stringResource(R.string.plugin_repositories_tab_folder_name),
                singleLine = true,
                isError = taken,
                supportingText = if (taken) stringResource(R.string.plugin_repositories_tab_a_plugin_already_uses_this_folder_name) else null
            )
            update?.let { VersionChange(it.version, zipVersion) }
            if (update == null) Text(stringResource(R.string.web_view_extensions_screen_version, (PluginVersions.label(zipVersion)).toString()), style = MaterialTheme.typography.bodySmall)
            Text(when {
                update != null -> stringResource(R.string.web_view_extensions_screen_the_plugin_s_id_and_stored_data)
                asNew -> stringResource(R.string.web_view_extensions_screen_installed_as_a_separate_plugin_next_to)
                else -> stringResource(R.string.web_view_extensions_screen_the_zip_may_contain_manifest_json_directly)
            }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebViewExtensionMcpPicker(onDismiss: () -> Unit, onSelect: (BrowserExtension) -> Unit) {
    val manager = remember { BrowserExtensionManager.instance }
    LaunchedEffect(Unit) { manager.loadExtensions() }
    DsBottomSheet(onDismiss = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("自定义插件 MCP", style = MaterialTheme.typography.titleMedium)
            val available = manager.extensions.filter { it.isEnabled && (it.toolCount > 0 || it.skillCount > 0) }
            if (available.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Extensions,
                    title = stringResource(R.string.web_view_extensions_screen_enable_or_install_a_plugin_in_settings)
                )
            } else {
                DsSettingsGroup(available.size) { index ->
                    val extension = available[index]
                    DsSettingsRow(
                            title = extension.folderName,
                            subtitle = "${extension.name} · ${extension.toolCount} 个工具" + (if (extension.skillCount > 0) " · ${extension.skillCount} 个技能" else ""),
                            leading = { PluginIcon(extension.iconPath, 28.dp) },
                            showChevron = true,
                            onClick = { onSelect(extension) }
                        )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
