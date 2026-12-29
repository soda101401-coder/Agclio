package com.agclio.ui.opencode

import com.agclio.core.resources.R

import androidx.compose.material3.MaterialTheme
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.data.agent.opencode.OpenCodeBridgeClient
import com.agclio.data.agent.opencode.OpenCodeSessionFacade
import com.agclio.data.agent.opencode.observeNativeSettingsInventoryChanges
import com.agclio.data.agent.opencode.matchesObservedPluginInventory
import com.agclio.data.agent.opencode.readObservedPluginInventory
import com.agclio.data.session.collectConflatedInventoryChanges
import kotlinx.coroutines.flow.first
import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.*
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.settings.PluginMonogramBadge
import com.agclio.ui.settings.rememberSettingsOperation
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal enum class OpenCodePluginLoadStatus { LOADED, FAILED, UNCONFIRMED }

internal fun openCodePluginLoadStatus(state: String): OpenCodePluginLoadStatus = when (state) {
    "active" -> OpenCodePluginLoadStatus.LOADED
    "failed" -> OpenCodePluginLoadStatus.FAILED
    else -> OpenCodePluginLoadStatus.UNCONFIRMED
}

/** OpenCode owns the plugin runtime; shared Skills remain a separate inventory. */
@Composable
internal fun OpenCodeNativePluginsPanel(backend: OpenCodeSessionFacade) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val runtime by remember(context) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { com.agclio.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = com.agclio.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    key(backend, runtime.id, remote, endpoint) {
        OpenCodeNativePluginsContent(backend, canInstall = !remote)
    }
}

@Composable
private fun OpenCodeNativePluginsContent(backend: OpenCodeSessionFacade, canInstall: Boolean) {
    val resources = LocalResources.current
    val project by IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var inventory by remember(backend, project?.path) { mutableStateOf<OpenCodeSessionFacade.NativePluginInventory?>(null) }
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

    LaunchedEffect(backend, project?.path) {
        pageOperation.run { reload() }
    }
    LaunchedEffect(backend,project?.path) {
        backend.nativePluginChanges.collect { receipt ->
            if(inventory?.directory==receipt.directory) pageOperation.run { reload() }
        }
    }
    LaunchedEffect(backend,project?.path) {
        backend.observeNativeSettingsInventoryChanges("openCodePluginChange").collectConflatedInventoryChanges(
            matches = { backend.matchesObservedPluginInventory(it) },
            awaitIdle = { snapshotFlow { pageOperation.busy.value }.first { !it } },
        ) { change ->
            pageOperation.run {
                backend.readObservedPluginInventory(change).onSuccess { fresh ->
                    if (fresh != null) { inventory=fresh; failure=null }
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    failure=error.message
                }
            }
        }
    }
    DsSpacedColumn(Modifier.fillMaxWidth(), verticalSpacing = AgclioDesign.spacing.sm) {
        DsSectionHeader(
            title = resources.getString(R.string.agclio_opencode_native_plugin_title),
            modifier = Modifier.fillMaxWidth(),
            trailingAction = if (canInstall) {
                {
                    DsTopBarExpandButton(
                        expanded = showAddPlugin,
                        onToggle = {
                            if (showAddPlugin) {
                                showAddPlugin = false
                            } else {
                                pluginSpec = ""
                                showAddPlugin = true
                            }
                        },
                        contentDescription = resources.getString(R.string.agclio_opencode_native_plugin_add),
                        enabled = !busy && inventory != null
                    )
                }
            } else null
        )
        if (canInstall) {
            val trimmed = pluginSpec.trim()
            val validSpec = trimmed.length in 1..214 &&
                trimmed.matches(Regex("^(@[a-z0-9-~][a-z0-9-._~]*/)?[a-z0-9-~][a-z0-9-._~]*(@[A-Za-z0-9._^~-]+)?$"))
            DsTopBarExpandCard(
                expanded = showAddPlugin,
                title = resources.getString(R.string.agclio_opencode_native_plugin_add_title),
                subtitle = resources.getString(R.string.agclio_opencode_native_plugin_add_warning),
                autoScrollToTop = false,
                label = "opencode_add_native_plugin_card"
            ) {
                DsSettingsGroup(1) {
                    Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                        DsTextField(
                            value = pluginSpec,
                            onValueChange = { pluginSpec = it },
                            label = resources.getString(R.string.agclio_opencode_native_plugin_npm_name),
                            placeholder = resources.getString(R.string.agclio_opencode_native_plugin_npm_example),
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                DsActionPair(
                    secondaryLabel = resources.getString(R.string.accounts_ui_cancel),
                    primaryLabel = resources.getString(R.string.agclio_opencode_native_plugin_install),
                    onSecondary = { showAddPlugin = false },
                    secondaryEnabled = !busy,
                    primaryEnabled = !busy && validSpec && inventory != null,
                    primaryLoading = busy,
                    onPrimary = {
                        val before = inventory ?: return@DsActionPair
                        val spec = trimmed
                        showAddPlugin = false
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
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
                )
            }
        }
        val actionRows = buildList {
            if (inventory?.canCheck == true) add(Triple(resources.getString(R.string.agclio_opencode_native_plugin_check_updates), DsRoundedIcons.Download, { scope.launch { pageOperation.run { reload(checkUpdates = true) } }; Unit }))
            add(Triple(resources.getString(R.string.agclio_opencode_native_plugin_browse), DsRoundedIcons.External, { uriHandler.openUri("https://github.com/awesome-opencode/awesome-opencode") }))
        }
        if (actionRows.isNotEmpty()) {
            DsSettingsGroup(actionRows.size, dividerStartIndent = 54.dp) { idx ->
                val (label, icon, click) = actionRows[idx]
                DsSettingsRow(
                    title = label,
                    subtitle = if (icon == DsRoundedIcons.External) resources.getString(R.string.agclio_opencode_native_plugin_browse_subtitle) else null,
                    icon = icon,
                    showChevron = true,
                    enabled = icon == DsRoundedIcons.External || !busy,
                    onClick = click,
                )
            }
        }
        SettingsContentCard {
            inventory?.directory?.takeIf { it.isNotBlank() }?.let { dir ->
                Text(dir, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            failure?.let {
                DsHintBanner(
                    text = it,
                    tone = DsStatusTone.DANGER,
                    actionLabel = if (busy) null else resources.getString(R.string.ext_plaza_retry),
                    onAction = { pageOperation.launch(scope) { reload() } },
                )
            }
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
        DsSectionFooter(text = resources.getString(R.string.agclio_opencode_native_plugin_scope))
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
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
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
