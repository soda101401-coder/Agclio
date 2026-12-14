package ai.antigem.ui.opencode

import ai.antigem.core.resources.R

import androidx.compose.material3.MaterialTheme
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.PluginMonogramBadge
import ai.antigem.ui.settings.rememberSettingsOperation
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import ai.antigem.ui.settings.SettingsSection

internal enum class OpenCodePluginLoadStatus { LOADED, FAILED, UNCONFIRMED }

internal fun openCodePluginLoadStatus(state: String): OpenCodePluginLoadStatus = when (state) {
    "active" -> OpenCodePluginLoadStatus.LOADED
    "failed" -> OpenCodePluginLoadStatus.FAILED
    else -> OpenCodePluginLoadStatus.UNCONFIRMED
}

/** OpenCode owns the plugin runtime; shared Skills remain a separate inventory. */
@Composable
internal fun OpenCodeNativePluginsPanel(backend: OpenCodeChatBackend) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }
        .collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    key(backend, runtime.id, remote, endpoint) {
        OpenCodeNativePluginsContent(backend, canInstall = !remote)
    }
}

@Composable
private fun OpenCodeNativePluginsContent(backend: OpenCodeChatBackend, canInstall: Boolean) {
    val resources = LocalResources.current
    val project by IdeDaemonManager.activeProject.collectAsState()
    val revision by backend.nativePluginRevision.collectAsState()
    val scope = rememberCoroutineScope()
    var inventory by remember(backend, project?.path) { mutableStateOf<OpenCodeChatBackend.NativePluginInventory?>(null) }
    val pageOperation = rememberSettingsOperation(backend, project?.path)
    val busy by pageOperation.busy
    var failure by remember(backend, project?.path) { mutableStateOf<String?>(null) }
    var confirm by remember(backend, project?.path) { mutableStateOf<OpenCodeBridgeClient.NativePlugin?>(null) }
    var showAddPlugin by remember(backend, project?.path) { mutableStateOf(false) }
    var pluginSpec by remember(backend, project?.path) { mutableStateOf("") }
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current

    suspend fun reload(checkUpdates: Boolean = false) {
        failure = null
        try {
            val previous = if (checkUpdates) inventory ?: error(resources.getString(R.string.agclio_opencode_native_plugin_load_first)) else null
            inventory = backend.readNativePlugins(previous, checkUpdates).getOrThrow()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            inventory = null
            failure = e.message ?: resources.getString(R.string.agclio_opencode_native_plugin_read_failed)
        }
    }

    LaunchedEffect(backend, project?.path, revision) {
        pageOperation.run { reload() }
    }
    SettingsSection(
        title = resources.getString(R.string.agclio_opencode_native_plugin_title),
        footer = resources.getString(R.string.agclio_opencode_native_plugin_scope)
    ) {
        val actionRows = buildList {
            if (canInstall) add(Triple(resources.getString(R.string.agclio_opencode_native_plugin_add), DsRoundedIcons.Add, { pluginSpec = ""; showAddPlugin = true }))
            if (inventory?.canCheck == true) add(Triple(resources.getString(R.string.agclio_opencode_native_plugin_check_updates), DsRoundedIcons.Download, { scope.launch { pageOperation.run { reload(checkUpdates = true) } }; Unit }))
            add(Triple(resources.getString(R.string.agclio_opencode_native_plugin_browse), DsRoundedIcons.External, { uriHandler.openUri("https://github.com/awesome-opencode/awesome-opencode") }))
        }
        DsSettingsGroup(actionRows.size) { idx ->
            val (label, icon, click) = actionRows[idx]
            DsSettingsRow(
                title = label,
                subtitle = if (icon == DsRoundedIcons.External) resources.getString(R.string.agclio_opencode_native_plugin_browse_subtitle) else null,
                icon = icon,
                showChevron = true,
                enabled = icon == DsRoundedIcons.External || (!busy && (icon != DsRoundedIcons.Add || inventory != null)),
                onClick = click,
            )
        }
        SettingsContentCard {
            inventory?.directory?.takeIf { it.isNotBlank() }?.let { dir ->
                Text(dir, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        if (busy) DsLoadingRow(label = resources.getString(R.string.agclio_opencode_native_plugin_loading))
        val items = inventory?.entries
        if (!busy && items?.isEmpty() == true) DsEmptyState(icon = DsRoundedIcons.Extensions,
            title = resources.getString(R.string.agclio_opencode_native_plugin_empty), kind = DsEmptyStateKind.INLINE)
        items.orEmpty().forEachIndexed { index, plugin ->
            if (index > 0) DsHairlineDivider()
            val pluginTitle = plugin.id ?: plugin.target ?: plugin.path ?: plugin.sourceType
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                PluginMonogramBadge(name = pluginTitle, seed = pluginTitle)
                Column(Modifier.weight(1f)) {
                    Text(pluginTitle,
                        style = AgclioDesign.typography.rowTitle)
                    val source = when (plugin.sourceType) {
                        "package" -> resources.getString(R.string.agclio_opencode_native_plugin_package)
                        "builtin" -> resources.getString(R.string.agclio_opencode_native_plugin_builtin)
                        "local" -> resources.getString(R.string.agclio_opencode_native_plugin_local)
                        "sdk" -> "SDK"
                        else -> plugin.sourceType
                    }
                    val updates = when {
                        plugin.updating -> resources.getString(R.string.agclio_opencode_native_plugin_updating)
                        plugin.outdated -> resources.getString(R.string.agclio_opencode_native_plugin_update_available)
                        else -> null
                    }
                    Text(listOfNotNull(source, plugin.version, updates).joinToString(" · "), style = AgclioDesign.typography.rowSubtitle)
                    val (label, tone) = when (openCodePluginLoadStatus(plugin.state)) {
                        OpenCodePluginLoadStatus.LOADED -> resources.getString(R.string.agclio_opencode_native_plugin_loaded) to DsStatusTone.SUCCESS
                        OpenCodePluginLoadStatus.FAILED -> resources.getString(R.string.agclio_opencode_native_plugin_load_failed) to DsStatusTone.DANGER
                        OpenCodePluginLoadStatus.UNCONFIRMED -> resources.getString(R.string.agclio_opencode_native_plugin_load_unknown) to DsStatusTone.NEUTRAL
                    }
                    DsStatusPill(label = label, tone = tone)
                    if (plugin.features.isNotEmpty()) Text(plugin.features.joinToString(" · "),
                        style = AgclioDesign.typography.rowSubtitle)
                    plugin.failure?.let {
                        DsHintBanner(text = it, tone = DsStatusTone.DANGER)
                    }
                }
                if (inventory?.canUpdate == true && plugin.sourceType == "package" && plugin.outdated && !plugin.updating) {
                    DsButton(text = resources.getString(R.string.agclio_opencode_native_plugin_update), kind = DsButtonKind.TEXT, enabled = !busy,
                        onClick = { confirm = plugin })
                }
            }
        }
        }
    }
    if (canInstall && showAddPlugin) {
        val trimmed = pluginSpec.trim()
        val validSpec = trimmed.length in 1..214 &&
            trimmed.matches(Regex("^(@[a-z0-9-~][a-z0-9-._~]*/)?[a-z0-9-~][a-z0-9-._~]*(@[A-Za-z0-9._^~-]+)?$"))
        DsConfirmDialog(
            title = resources.getString(R.string.agclio_opencode_native_plugin_add_title),
            message = resources.getString(R.string.agclio_opencode_native_plugin_add_warning),
            confirmLabel = resources.getString(R.string.agclio_opencode_native_plugin_install),
            dismissLabel = resources.getString(R.string.accounts_ui_cancel),
            confirmEnabled = !busy && validSpec,
            onDismiss = { showAddPlugin = false },
            onConfirm = {
                val before = inventory
                val spec = trimmed
                showAddPlugin = false
                if (before != null) {
                    scope.launch {
                        pageOperation.run {
                            backend.installNativePlugin(before, spec)
                                .onSuccess {
                                    AppToastHelper.showToast(resources.getString(R.string.agclio_opencode_native_plugin_added), ChatToastType.INFO)
                                }
                                .onFailure { e ->
                                    AppToastHelper.showToast(e.message ?: resources.getString(R.string.agclio_opencode_native_plugin_install_failed), ChatToastType.ERROR)
                                }
                            reload()
                        }
                    }
                }
            },
            content = {
                DsTextField(
                    value = pluginSpec,
                    onValueChange = { pluginSpec = it },
                    label = resources.getString(R.string.agclio_opencode_native_plugin_npm_name),
                    placeholder = resources.getString(R.string.agclio_opencode_native_plugin_npm_example),
                    singleLine = true,
                    colors = dsTextFieldColors(dsGroupedCardColor())
                )
            }
        )
    }

    confirm?.let { plugin ->
        DsConfirmDialog(title = resources.getString(R.string.agclio_opencode_native_plugin_update_title),
            message = resources.getString(R.string.agclio_opencode_native_plugin_update_warning, plugin.target.orEmpty()),
            confirmLabel = resources.getString(R.string.agclio_opencode_native_plugin_update), dismissLabel = resources.getString(R.string.accounts_ui_cancel), confirmEnabled = !busy,
            onDismiss = { confirm = null },
            onConfirm = {
                val before = inventory
                confirm = null
                if (before != null) {
                    scope.launch {
                        pageOperation.run {
                            try {
                                backend.updateNativePlugin(before, plugin).getOrThrow()
                                AppToastHelper.showToast(resources.getString(R.string.agclio_opencode_native_plugin_updated), ChatToastType.INFO)
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                AppToastHelper.showToast(resources.getString(R.string.agclio_opencode_native_plugin_update_unconfirmed, e.message.orEmpty()), ChatToastType.ERROR)
                            }
                            reload()
                        }
                    }
                }
            })
    }
}
