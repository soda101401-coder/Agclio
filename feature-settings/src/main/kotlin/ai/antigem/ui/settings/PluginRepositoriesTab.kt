package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsGroup

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.ui.browser.PluginRepo
import ai.antigem.ui.browser.PluginRepositories
import ai.antigem.ui.browser.PluginVersions
import ai.antigem.ui.browser.RepoPlugin
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import kotlinx.coroutines.launch

/**
 * Settings → Custom AntiGem Plugins → Repositories: GitHub repositories of plugin folders, their plugins with
 * install/update status, and the guide for hosting one. [runOperation]'s result is shown as a notice.
 */
@Composable
fun PluginRepositoriesTab(busy: Boolean, runOperation: (suspend () -> String?) -> Unit, folderTaken: (String) -> Boolean, freeFolder: (String) -> String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var addError by remember { mutableStateOf<String?>(null) }
    var guide by remember { mutableStateOf<String?>(null) }
    // A new install whose default folder name is taken waits here for another name
    var pending by remember { mutableStateOf<Pair<PluginRepo, RepoPlugin>?>(null) }
    var folder by remember { mutableStateOf("") }

    fun install(repo: PluginRepo, plugin: RepoPlugin, name: String) = runOperation {
        val installed = PluginRepositories.install(repo, plugin, name, updateId = null)
        "已安装 ${installed.folderName} ${PluginVersions.label(installed.version)}（来自 ${repo.label}）"
    }
    fun installOrUpdate(repo: PluginRepo, plugin: RepoPlugin) {
        val installed = PluginRepositories.installedFor(repo, plugin)
        if (installed != null) runOperation {
            val updated = PluginRepositories.install(repo, plugin, installed.folderName, installed.id)
            "已更新 ${updated.folderName}：${PluginVersions.label(installed.version)} → ${PluginVersions.label(updated.version)}"
        } else {
            val name = plugin.path.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "-").trimStart('.', '-', '_').take(64).ifBlank { "plugin" }
            if (folderTaken(name)) { pending = repo to plugin; folder = freeFolder(name) } else install(repo, plugin, name)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DsGroupedCard(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.plugin_repositories_tab_host_your_own_repository), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.plugin_repositories_tab_how_to_lay_out_a_github_repo, PluginRepositories.INDEX.toString()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DsIconButton(
                    icon = DsRoundedIcons.Eye,
                    label = stringResource(R.string.plugin_repositories_tab_view_guide),
                    onClick = { guide = runCatching { readBundledGuide(context) }.getOrElse { "找不到指南：${it.message}" } }
                )
                DsIconButton(
                    icon = DsRoundedIcons.Download,
                    label = stringResource(R.string.plugin_repositories_tab_download_guide),
                    onClick = { scope.launch { saveToDownloads(context, "agclio-plugin-repository.md", readBundledGuide(context)) } }
                )
            }
        }
        DsGroupedCard(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.plugin_repositories_tab_plugin_sdk_for_pc), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.plugin_repositories_tab_all_plugin_docs_and_examples_as_a), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DsIconButton(
                    icon = Icons.Outlined.FolderZip,
                    label = stringResource(R.string.plugin_repositories_tab_download_plugin_sdk_zip),
                    onClick = { scope.launch { saveToDownloads(context, "agclio-plugin-sdk.zip", bundledSdkZip(context), "application/zip") } }
                )
            }
        }
        DsTextField(
            value = input,
            onValueChange = { input = it; addError = null },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.plugin_repositories_tab_github_repository),
            placeholder = stringResource(R.string.plugin_repositories_tab_owner_repo_owner_repo_branch_or_url),
            singleLine = true,
            isError = addError != null,
            supportingText = addError ?: stringResource(R.string.plugin_repositories_tab_only_add_repositories_you_trust_plugins_run)
        )
        DsButton(
            text = stringResource(R.string.plugin_repositories_tab_add_repository),
            onClick = {
                runCatching { PluginRepositories.parse(input).also { PluginRepositories.add(it) } }
                    .onSuccess { repo -> input = ""; scope.launch { PluginRepositories.refresh(repo) } }
                    .onFailure { addError = it.message }
            },
            kind = DsButtonKind.PRIMARY,
            enabled = input.isNotBlank()
        )

        if (PluginRepositories.repos.isEmpty()) Text(stringResource(R.string.plugin_repositories_tab_no_repositories_added), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        var expandedRepos by remember { mutableStateOf(setOf<String>()) }
        PluginRepositories.repos.forEach { repo ->
            val listing = PluginRepositories.listings[repo.label]
            DsGroupedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(listing?.title ?: repo.label, style = MaterialTheme.typography.titleMedium)
                            if (listing?.title != null && listing.title != repo.label) Text(repo.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (repo.label in PluginRepositories.loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        else DsIconButton(
                            icon = DsRoundedIcons.Refresh,
                            label = stringResource(R.string.bridge_ui_check_for_updates),
                            onClick = { scope.launch { PluginRepositories.refresh(repo) } }
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = stringResource(R.string.plugin_repositories_tab_remove_repository),
                            onClick = { PluginRepositories.remove(repo) }
                        )
                    }
                    PluginRepositories.errors[repo.label]?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    if (listing != null && listing.plugins.isEmpty()) Text(stringResource(R.string.plugin_repositories_tab_this_repository_lists_no_plugins), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (listing != null && listing.plugins.isNotEmpty()) {
                        DsSettingsRow(title = "插件", trailingText = listing.plugins.size.toString(), showChevron = true,
                            onClick = { expandedRepos = if (repo.label in expandedRepos) expandedRepos - repo.label else expandedRepos + repo.label })
                        DsExpandableContent(expanded = repo.label in expandedRepos) {
                            Column { listing.plugins.forEach { plugin -> RepoPluginRow(repo, plugin, busy) { installOrUpdate(repo, plugin) } } }
                        }
                    }
                }
            }
        }
    }

    guide?.let { MarkdownViewerDialog("插件仓库指南", it, "agclio-plugin-repository.md") { guide = null } }
    pending?.let { (repo, plugin) ->
        val taken = folderTaken(folder)
        DsConfirmDialog(
            title = stringResource(R.string.plugin_repositories_tab_install, plugin.name.toString()),
            message = stringResource(R.string.plugin_repositories_tab_a_plugin_already_uses_the_folder_choose, (plugin.path.substringAfterLast('/')).toString()),
            confirmLabel = stringResource(R.string.claude_settings_screen_install),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { val name = folder.trim(); pending = null; install(repo, plugin, name) },
            onDismiss = { pending = null },
            confirmEnabled = folder.isNotBlank() && !taken
        ) {
            DsTextField(
                value = folder,
                onValueChange = { folder = it },
                label = stringResource(R.string.plugin_repositories_tab_folder_name),
                singleLine = true,
                isError = taken,
                supportingText = if (taken) stringResource(R.string.plugin_repositories_tab_a_plugin_already_uses_this_folder_name) else null
            )
        }
    }
}

@Composable
private fun RepoPluginRow(repo: PluginRepo, plugin: RepoPlugin, busy: Boolean, onInstall: () -> Unit) {
    val installed = PluginRepositories.installedFor(repo, plugin)
    val comparison = installed?.let { PluginVersions.compare(plugin.version, it.version) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        PluginIcon(plugin.iconUrl, 36.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("${plugin.name} · ${PluginVersions.label(plugin.version)}", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (plugin.description.isNotBlank()) Text(plugin.description, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (installed != null) Text(when {
                comparison == null -> stringResource(R.string.plugin_repositories_tab_installed_as, (PluginVersions.label(installed.version)).toString(), installed.folderName.toString())
                comparison > 0 -> stringResource(R.string.plugin_repositories_tab_update_available, (PluginVersions.label(installed.version)).toString(), (PluginVersions.label(plugin.version)).toString())
                comparison == 0 -> stringResource(R.string.plugin_repositories_tab_installed_up_to_date)
                else -> stringResource(R.string.plugin_repositories_tab_installed_is_newer_than_this_repository_s, (PluginVersions.label(installed.version)).toString())
            }, style = MaterialTheme.typography.labelSmall, color = if (comparison != null && comparison > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(6.dp))
        when {
            installed == null -> DsButton(text = stringResource(R.string.claude_settings_screen_install), onClick = onInstall, kind = DsButtonKind.PRIMARY, enabled = !busy, minHeight = 36.dp)
            comparison != null && comparison > 0 -> DsButton(text = stringResource(R.string.claude_settings_screen_update), onClick = onInstall, kind = DsButtonKind.PRIMARY, enabled = !busy, minHeight = 36.dp)
            else -> DsButton(text = stringResource(R.string.android_dev_screen_reinstall), onClick = onInstall, kind = DsButtonKind.TEXT, enabled = !busy, minHeight = 36.dp)
        }
    }
}

/** Real progress of a repository install or update; the bar only moves without a percentage while the size is unknown. */
@Composable
internal fun PluginInstallProgress(progress: ai.antigem.ui.browser.RepoInstallProgress, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    fun size(bytes: Long) = android.text.format.Formatter.formatShortFileSize(context, bytes)
    val fraction = progress.fraction
    val files = if (progress.filesTotal > 0) "${progress.filesDone}/${progress.filesTotal} 个文件" else null
    val label = when (progress.phase) {
        "listing" -> "正在读取仓库…"
        "downloading" -> listOfNotNull(
            "正在下载", files,
            if (progress.bytesTotal > 0) "${size(progress.bytesDone)} / ${size(progress.bytesTotal)}" else size(progress.bytesDone)
        ).joinToString(" · ")
        "extracting" -> listOfNotNull("正在解压", files).joinToString(" · ")
        "installing" -> "正在安装…"
        else -> "正在启动插件…"
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (fraction != null) {
            DsProgress(progress = fraction, label = "$label · ${(fraction * 100).toInt()}%")
        } else {
            ai.antigem.ui.designsystem.DsIndeterminateProgress(label = label)
        }
        if (progress.note.isNotBlank()) Text(progress.note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
    }
}
