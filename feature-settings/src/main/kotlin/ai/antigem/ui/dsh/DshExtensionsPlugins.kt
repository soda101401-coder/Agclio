package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalResources

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshConnectorButton
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginEntry
import ai.antigem.protocol.dsh.DshPluginRegistries
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSpacedColumn

@Composable
internal fun DshPluginsPageContent(backend: DshChatBackend) {
    val resources = LocalResources.current
    val connected by backend.connected.collectAsState()
    val installRequestId by backend.pluginInstallRequestId.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var selectedTab by remember { mutableIntStateOf(0) } // 0: 已安装, 1: 插件市场
    var bundles by remember { mutableStateOf<List<DshPluginBundle>>(emptyList()) }
    var bundlesReadFailed by remember { mutableStateOf(false) }
    var pluginEntries by remember { mutableStateOf<Result<List<DshPluginEntry>>?>(null) }
    var busyEntryId by remember { mutableStateOf<String?>(null) }
    var registries by remember { mutableStateOf(DshPluginRegistries()) }
    var marketIndexes by remember { mutableStateOf<List<DshMarketIndexSummary>>(emptyList()) }
    var selectedMarketUrl by remember { mutableStateOf<String?>(null) }
    var marketQuery by remember { mutableStateOf("") }
    var marketPlugins by remember { mutableStateOf<List<DshMarketPlugin>>(emptyList()) }
    var marketVersions by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var connectorAccounts by remember { mutableStateOf<Map<String, DshConnectorAccount>>(emptyMap()) }
    var followedOpIds by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var openedAuthUrls by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busyConnectorKey by remember { mutableStateOf<String?>(null) }
    var confirmConnectorAction by remember { mutableStateOf<Pair<DshConnectorAccount, DshConnectorButton>?>(null) }

    var loading by remember { mutableStateOf(false) }
    var marketLoading by remember { mutableStateOf(false) }
    var busyName by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var showInstallDialog by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf<DshPluginBundle?>(null) }

    fun reloadInstalled() {
        if (!backend.connected.value) return
        scope.launch {
            loading = true
            backend.listPluginBundles()
                .onSuccess {
                    bundles = it
                    bundlesReadFailed = false
                }
                .onFailure {
                    bundlesReadFailed = true
                    feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_list_failed)) to false
                }
            pluginEntries = backend.listPluginEntries()
            backend.pluginRegistries().onSuccess { registries = it }
            loading = false
        }
    }

    fun reloadMarket(query: String = marketQuery, indexUrl: String? = selectedMarketUrl) {
        if (!backend.connected.value) return
        scope.launch {
            marketLoading = true
            val indexes = backend.listMarketIndexes().getOrElse { err ->
                marketLoading = false
                if (err is CancellationException) throw err
                feedback = (err.message ?: resources.getString(R.string.agclio_dsh_plugins_market_failed)) to false
                return@launch
            }
            marketIndexes = indexes
            val target = indexUrl?.takeIf { u -> indexes.any { it.url == u } } ?: indexes.firstOrNull()?.url
            selectedMarketUrl = target
            if (target != null) {
                backend.searchMarket(target, text = query)
                    .onSuccess {
                        marketPlugins = it
                        marketVersions = it.mapNotNull { plugin ->
                            plugin.latestVersion?.takeIf { v -> v.isNotBlank() }?.let { v -> plugin.name to v }
                        }.toMap()
                    }
                    .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_market_failed)) to false }
            } else {
                marketPlugins = emptyList()
                marketVersions = emptyMap()
            }
            marketLoading = false
        }
    }

    fun checkUpdates() {
        if (!backend.connected.value) return
        scope.launch {
            marketLoading = true
            val installedBundles = backend.listPluginBundles().getOrElse { err ->
                marketLoading = false
                if (err is CancellationException) throw err
                feedback = (err.message ?: resources.getString(R.string.agclio_dsh_plugins_list_failed)) to false
                return@launch
            }
            val indexes = backend.listMarketIndexes().getOrElse { err ->
                feedback = (err.message ?: resources.getString(R.string.agclio_dsh_plugins_update_check_failed)) to false
                marketLoading = false
                return@launch
            }
            marketIndexes = indexes
            val target = selectedMarketUrl?.takeIf { u -> indexes.any { it.url == u } } ?: indexes.firstOrNull()?.url
            selectedMarketUrl = target
            if (indexes.isEmpty()) {
                marketPlugins = emptyList()
                marketVersions = emptyMap()
                feedback = resources.getString(R.string.agclio_dsh_plugins_no_index_for_update) to false
            } else {
                val aggregatedVersions = linkedMapOf<String, String>()
                var anySuccess = false
                var firstError: String? = null
                indexes.forEach { idx ->
                    backend.searchMarket(idx.url, text = "")
                        .onSuccess { plugins ->
                            anySuccess = true
                            if (idx.url == target) {
                                marketPlugins = plugins
                            }
                            plugins.forEach { plugin ->
                                plugin.latestVersion?.takeIf { v -> v.isNotBlank() }?.let { v ->
                                    aggregatedVersions[plugin.name] = v
                                }
                            }
                        }
                        .onFailure { err ->
                            if (firstError == null) firstError = err.message ?: resources.getString(R.string.agclio_dsh_plugins_update_check_failed)
                        }
                }
                if (anySuccess) {
                    marketVersions = aggregatedVersions
                    val available = installedBundles.count { bundle ->
                        val latest = aggregatedVersions[bundle.name]
                        latest != null && latest != bundle.version
                    }
                    val failure = firstError
                    feedback = if (failure != null) {
                        failure to false
                    } else if (available > 0) {
                        resources.getString(R.string.agclio_dsh_plugins_updates_found, available) to true
                    } else {
                        resources.getString(R.string.agclio_dsh_plugins_all_latest) to true
                    }
                } else {
                    feedback = (firstError ?: resources.getString(R.string.agclio_dsh_plugins_update_check_failed)) to false
                }
            }
            marketLoading = false
        }
    }

    fun runConnectorButton(account: DshConnectorAccount, button: DshConnectorButton) {
        when (button.commandKind) {
            "start" -> {
                val op = button.operation?.takeIf { it.isNotBlank() } ?: return
                scope.launch {
                    busyConnectorKey = account.key
                    backend.startConnectorOperation(account.key, op)
                        .onSuccess { opId ->
                            followedOpIds = followedOpIds + (account.key to opId)
                            val current = connectorAccounts[account.packageName]
                            val url = current?.operation?.takeIf { it.id == opId }?.authorizationUrl
                            if (url != null && url !in openedAuthUrls) {
                                openedAuthUrls = openedAuthUrls + url
                                openConnectorAuthorizationUrl(context, url)?.let { err ->
                                    feedback = err to false
                                }
                            }
                        }
                        .onFailure { err ->
                            feedback = (err.message ?: resources.getString(R.string.agclio_dsh_plugins_connector_auth_failed)) to false
                        }
                    busyConnectorKey = null
                }
            }
            "cancel" -> {
                val opId = account.operation?.id?.takeIf { it.isNotBlank() } ?: return
                scope.launch {
                    busyConnectorKey = account.key
                    backend.cancelConnectorOperation(account.key, opId)
                        .onSuccess {
                            if (followedOpIds[account.key] == opId) {
                                followedOpIds = followedOpIds - account.key
                            }
                        }
                        .onFailure { err ->
                            feedback = (err.message ?: resources.getString(R.string.agclio_dsh_plugins_connector_cancel_failed)) to false
                        }
                    busyConnectorKey = null
                }
            }
            "open" -> {
                val url = account.operation?.authorizationUrl?.takeIf { it.isNotBlank() }
                if (url != null) {
                    openedAuthUrls = openedAuthUrls + url
                    openConnectorAuthorizationUrl(context, url)?.let { err ->
                        feedback = err to false
                    }
                } else {
                    feedback = resources.getString(R.string.agclio_dsh_plugins_auth_link_unavailable) to false
                }
            }
        }
    }

    fun handleConnectorButtonClick(account: DshConnectorAccount, button: DshConnectorButton) {
        if (!button.confirmTitle.isNullOrBlank() || !button.confirmBody.isNullOrBlank()) {
            confirmConnectorAction = account to button
        } else {
            runConnectorButton(account, button)
        }
    }

    var overflowOpen by remember { mutableStateOf(false) }

    LaunchedEffect(connected) {
        if (connected) reloadInstalled()
    }

    LaunchedEffect(connected) {
        if (!connected) {
            connectorAccounts = emptyMap()
            followedOpIds = emptyMap()
            return@LaunchedEffect
        }
        val flow = backend.watchConnectorAccounts() ?: return@LaunchedEffect
        try {
            flow.collect { accounts ->
                connectorAccounts = accounts.associateBy { it.packageName }
                val activeKeys = accounts.map { it.key }.toSet()
                if (followedOpIds.keys.any { it !in activeKeys }) {
                    followedOpIds = followedOpIds.filterKeys { it in activeKeys }
                }
                accounts.forEach { acc ->
                    val followedId = followedOpIds[acc.key] ?: return@forEach
                    val op = acc.operation
                    val url = op?.takeIf { it.id == followedId }?.authorizationUrl
                    if (url != null && url !in openedAuthUrls) {
                        openedAuthUrls = openedAuthUrls + url
                        openConnectorAuthorizationUrl(context, url)?.let { err ->
                            feedback = err to false
                        }
                    }
                    if (op != null && op.id != followedId) {
                        followedOpIds = followedOpIds - acc.key
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Keep plugins page usable if connector stream is unavailable
        }
    }

    LaunchedEffect(connected, selectedTab) {
        if (connected && selectedTab == 1 && marketIndexes.isEmpty()) {
            reloadMarket()
        }
    }

    SettingsPageBody {
        if (!connected) {
            DshNotConnectedCard(backend)
            return@SettingsPageBody
        }

        DsAdaptiveSlidingSelector(
            options = listOf(
                DsSegmentOption(0, resources.getString(R.string.agclio_dsh_plugins_installed_count, bundles.count { it.readOnlyReason == null || it.optional })),
                DsSegmentOption(1, resources.getString(R.string.agclio_dsh_plugins_market))
            ),
            selected = selectedTab,
            onSelect = { selectedTab = it },
            style = DsSlidingSelectorStyle.HighContrast
        )

        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                actionLabel = resources.getString(R.string.agclio_dsh_plugins_close),
                onAction = { feedback = null }
            )
        }

        if (installRequestId != null) {
            DsHintBanner(
                text = resources.getString(R.string.agclio_dsh_plugins_installing_can_cancel),
                icon = DsRoundedIcons.Warning,
                tone = DsStatusTone.WARNING,
                actionLabel = resources.getString(R.string.agclio_dsh_plugins_cancel_install),
                onAction = {
                    scope.launch {
                        backend.cancelPluginInstall()
                            .onSuccess { feedback = resources.getString(R.string.agclio_dsh_plugins_cancelled_install) to true }
                            .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_cancel_install_failed)) to false }
                    }
                }
            )
        }

        DsSegmentedContent(
            selected = selectedTab,
            indexOf = { it },
            modifier = Modifier.fillMaxWidth(),
            label = "dsh_extensions_plugins_tab"
        ) { activeTab ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
        if (activeTab == 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DsButton(
                    text = resources.getString(R.string.agclio_dsh_plugins_install_action),
                    leadingIcon = DsRoundedIcons.Download,
                    onClick = { showInstallDialog = true },
                    modifier = Modifier.weight(1f)
                )
                Box {
                    DsIconButton(
                        icon = DsRoundedIcons.More,
                        label = resources.getString(R.string.agclio_dsh_plugins_more),
                        onClick = { overflowOpen = true },
                    )
                    DsAnchoredPopup(expanded = overflowOpen, onDismissRequest = { overflowOpen = false }) {
                        DsActionItem(
                            text = { Text(if (marketLoading) resources.getString(R.string.agclio_dsh_plugins_checking) else resources.getString(R.string.agclio_dsh_plugins_check_updates)) },
                            leadingIcon = { Icon(DsRoundedIcons.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                            enabled = !loading && !marketLoading,
                            onClick = {
                                overflowOpen = false
                                checkUpdates()
                            },
                        )
                    }
                }
            }

            val entries = pluginEntries?.getOrNull().orEmpty()
            val entriesError = pluginEntries?.exceptionOrNull()
            if (!loading && entriesError != null) {
                val title = resources.getString(R.string.agclio_dsh_plugins_entries_load_failed)
                val detail = entriesError.message?.takeIf { it.isNotBlank() }
                DsHintBanner(
                    text = if (detail == null) title else "$title\n$detail",
                    tone = DsStatusTone.DANGER
                )
            }
            if ((loading || pluginEntries == null) && bundles.isEmpty() && entries.isEmpty()) {
                DsLoadingRow(resources.getString(R.string.agclio_dsh_plugins_installed_loading))
            } else if (bundles.isNotEmpty() || entries.isNotEmpty()) {
                val installedThirdParty = remember(bundles) { bundles.filter { !it.optional && it.readOnlyReason == null } }
                val optionalOfficial = remember(bundles) { bundles.filter { it.optional } }
                val builtinReadOnly = remember(bundles) { bundles.filter { !it.optional && it.readOnlyReason != null } }
                var showBuiltinBundles by remember { mutableStateOf(false) }

                if (installedThirdParty.isNotEmpty()) {
                    DsSectionHeader(resources.getString(R.string.agclio_dsh_plugins_installed_title))
                    installedThirdParty.forEach { bundle ->
                        val connector = connectorAccounts[bundle.name]
                        DshBundleCard(
                            bundle = bundle,
                            busy = busyName == bundle.name,
                            connectorAccount = connector,
                            connectorBusy = connector != null && busyConnectorKey == connector.key,
                            onConnectorButton = { acc, btn -> handleConnectorButtonClick(acc, btn) },
                            onToggle = { next ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.setPluginBundleEnabled(bundle.name, next)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) resources.getString(R.string.agclio_dsh_plugins_reboot_suffix) else ""
                                            feedback = if (res.applied) {
                                                resources.getString(if (next) R.string.agclio_dsh_plugins_now_enabled else R.string.agclio_dsh_plugins_now_disabled, bundle.displayTitle, suffix) to true
                                            } else {
                                                (res.errorMessage ?: resources.getString(R.string.agclio_dsh_plugins_operation_denied)) to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_toggle_failed)) to false }
                                    busyName = null
                                }
                            },
                            onRemove = if (bundle.removable) { { confirmRemove = bundle } } else null,
                            latestVersion = marketVersions[bundle.name]?.takeIf { it.isNotBlank() && it != bundle.version },
                            onUpdate = { version ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.updatePluginBundle(bundle.name, version)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) resources.getString(R.string.agclio_dsh_plugins_reboot_suffix) else ""
                                            feedback = if (res.applied) {
                                                resources.getString(R.string.agclio_dsh_plugins_bundle_updated, bundle.displayTitle, version, suffix) to true
                                            } else {
                                                (res.errorMessage ?: resources.getString(R.string.agclio_dsh_plugins_update_not_applied)) to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_update_failed)) to false }
                                    busyName = null
                                }
                            }
                        )
                    }
                }

                if (optionalOfficial.isNotEmpty()) {
                    DsSectionHeader(resources.getString(R.string.agclio_dsh_plugins_optional))
                    optionalOfficial.forEach { bundle ->
                        val connector = connectorAccounts[bundle.name]
                        DshBundleCard(
                            bundle = bundle,
                            busy = busyName == bundle.name,
                            connectorAccount = connector,
                            connectorBusy = connector != null && busyConnectorKey == connector.key,
                            onConnectorButton = { acc, btn -> handleConnectorButtonClick(acc, btn) },
                            onToggle = { next ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.setPluginBundleEnabled(bundle.name, next)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) resources.getString(R.string.agclio_dsh_plugins_reboot_suffix) else ""
                                            feedback = if (res.applied) {
                                                resources.getString(if (next) R.string.agclio_dsh_plugins_now_enabled else R.string.agclio_dsh_plugins_now_disabled, bundle.displayTitle, suffix) to true
                                            } else {
                                                (res.errorMessage ?: resources.getString(R.string.agclio_dsh_plugins_operation_denied)) to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_toggle_failed)) to false }
                                    busyName = null
                                }
                            },
                            onRemove = null,
                            latestVersion = marketVersions[bundle.name]?.takeIf { it.isNotBlank() && it != bundle.version },
                            onUpdate = { version ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.updatePluginBundle(bundle.name, version)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) resources.getString(R.string.agclio_dsh_plugins_reboot_suffix) else ""
                                            feedback = if (res.applied) {
                                                resources.getString(R.string.agclio_dsh_plugins_bundle_updated, bundle.displayTitle, version, suffix) to true
                                            } else {
                                                (res.errorMessage ?: resources.getString(R.string.agclio_dsh_plugins_update_not_applied)) to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_update_failed)) to false }
                                    busyName = null
                                }
                            }
                        )
                    }
                }

                if (builtinReadOnly.isNotEmpty()) {
                    DsSpacedColumn(verticalSpacing = AgclioDesign.spacing.sm) {
                        DsGroupedCard {
                            DsDisclosureHeader(
                                title = resources.getString(R.string.agclio_dsh_plugins_builtin_count, builtinReadOnly.size),
                                expanded = showBuiltinBundles,
                                onToggle = { showBuiltinBundles = !showBuiltinBundles }
                            )
                        }
                        DsExpandableContent(expanded = showBuiltinBundles) {
                            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                                builtinReadOnly.forEach { bundle ->
                                    DshBundleCard(
                                        bundle = bundle,
                                        busy = false,
                                        onToggle = {},
                                        onRemove = null
                                    )
                                }
                            }
                        }
                    }
                }

                if (entries.isNotEmpty()) {
                    DsSectionHeader(resources.getString(R.string.agclio_dsh_plugins_runtime_entries))
                    SettingsContentCard {
                        entries.forEachIndexed { index, entry ->
                            if (index > 0) DsHairlineDivider()
                            val entryBusy = busyEntryId == entry.entryId
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        entry.moduleName?.takeIf { it.isNotBlank() } ?: entry.entryId,
                                        style = AgclioDesign.typography.rowTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    entry.rowId?.takeIf { it.isNotBlank() && it != entry.entryId }?.let { row ->
                                        Text(
                                            row,
                                            style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    entry.phase?.takeIf { it.isNotBlank() }?.let { phase ->
                                        Text(
                                            phase,
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    entry.diagnostic?.takeIf { it.isNotBlank() }?.let { diagnostic ->
                                        Text(
                                            diagnostic,
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = AppColors.danger
                                        )
                                    }
                                }
                                DsSwitch(
                                    checked = entry.enabled,
                                    enabled = bundles.isNotEmpty() && !entryBusy && busyName == null,
                                    onCheckedChange = { next ->
                                        scope.launch {
                                            busyEntryId = entry.entryId
                                            backend.setPluginEntryEnabled(entry.entryId, next)
                                                .onSuccess { res ->
                                                    val suffix = if (res.restartRequired) resources.getString(R.string.agclio_dsh_plugins_reboot_suffix) else ""
                                                    feedback = if (res.applied) {
                                                        resources.getString(if (next) R.string.agclio_dsh_plugins_now_enabled else R.string.agclio_dsh_plugins_now_disabled, entry.moduleName ?: entry.entryId, suffix) to true
                                                    } else {
                                                        (res.errorMessage ?: resources.getString(R.string.agclio_dsh_plugins_operation_denied)) to false
                                                    }
                                                    reloadInstalled()
                                                }
                                                .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_entry_toggle_failed)) to false }
                                            busyEntryId = null
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            } else if (!bundlesReadFailed && pluginEntries?.isSuccess == true) {
                DsEmptyState(
                    icon = DsRoundedIcons.Extensions,
                    title = resources.getString(R.string.agclio_dsh_plugins_installed_empty),
                    subtitle = resources.getString(R.string.agclio_dsh_plugins_installed_empty_detail)
                )
            }
        } else {
            DshPluginMarketTab(
                marketQuery = marketQuery,
                onMarketQueryChange = { marketQuery = it },
                marketLoading = marketLoading,
                marketIndexes = marketIndexes,
                marketPlugins = marketPlugins,
                busyName = busyName,
                onSearch = { reloadMarket(query = marketQuery) },
                onInstallPlugin = { plugin ->
                    scope.launch {
                        busyName = plugin.name
                        backend.installPluginBundle(
                            spec = plugin.installSpec,
                            enabled = true,
                            registry = plugin.installRegistry ?: registries.mirror
                        ).onSuccess { res ->
                            val suffix = if (res.restartRequired) resources.getString(R.string.agclio_dsh_plugins_reboot_suffix) else ""
                            feedback = if (res.applied) {
                                (resources.getString(R.string.agclio_dsh_plugins_installed_enabled, plugin.displayTitle) + suffix) to true
                            } else {
                                (res.errorMessage ?: resources.getString(R.string.agclio_dsh_plugins_install_not_applied)) to false
                            }
                            reloadInstalled()
                            reloadMarket()
                        }.onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_install_failed)) to false }
                        busyName = null
                    }
                },
                onUpdatePlugin = { plugin, updateTarget ->
                    scope.launch {
                        busyName = plugin.name
                        backend.updatePluginBundle(plugin.name, updateTarget)
                            .onSuccess { res ->
                                val suffix = if (res.restartRequired) resources.getString(R.string.agclio_dsh_plugins_reboot_suffix) else ""
                                feedback = if (res.applied) {
                                    resources.getString(R.string.agclio_dsh_plugins_bundle_updated, plugin.displayTitle, updateTarget, suffix) to true
                                } else {
                                    (res.errorMessage ?: resources.getString(R.string.agclio_dsh_plugins_update_not_applied)) to false
                                }
                                reloadInstalled()
                                reloadMarket()
                            }
                            .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_update_failed)) to false }
                        busyName = null
                    }
                }
            )
        }
            }
        }
    }

    if (showInstallDialog) {
        DshInstallPluginDialog(
            registries = registries,
            onDismiss = { showInstallDialog = false },
            onInstall = { spec, registry ->
                showInstallDialog = false
                scope.launch {
                    busyName = spec
                    feedback = resources.getString(R.string.agclio_dsh_plugins_installing_named, spec) to true
                    backend.installPluginBundle(spec = spec, enabled = true, registry = registry)
                        .onSuccess { res ->
                            val suffix = if (res.restartRequired) resources.getString(R.string.agclio_dsh_plugins_reboot_suffix) else ""
                            feedback = if (res.applied) {
                                (resources.getString(R.string.agclio_dsh_plugins_installed_enabled, spec) + suffix) to true
                            } else {
                                (res.errorMessage ?: resources.getString(R.string.agclio_dsh_plugins_install_failed)) to false
                            }
                            reloadInstalled()
                        }
                        .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_install_failed)) to false }
                    busyName = null
                }
            }
        )
    }

    confirmRemove?.let { target ->
        DsConfirmDialog(
            title = resources.getString(R.string.agclio_dsh_plugins_uninstall_title),
            message = resources.getString(R.string.agclio_dsh_plugins_uninstall_warning, target.displayTitle, target.name),
            confirmLabel = resources.getString(R.string.agclio_dsh_plugins_uninstall),
            dismissLabel = resources.getString(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                confirmRemove = null
                scope.launch {
                    busyName = target.name
                    backend.removePluginBundle(target.name)
                        .onSuccess { res ->
                            val suffix = if (res.restartRequired) resources.getString(R.string.agclio_dsh_plugins_reboot_suffix) else ""
                            feedback = if (res.applied) {
                                (resources.getString(R.string.agclio_dsh_plugins_uninstalled, target.displayTitle) + suffix) to true
                            } else {
                                (res.errorMessage ?: resources.getString(R.string.agclio_dsh_plugins_uninstall_failed)) to false
                            }
                            reloadInstalled()
                        }
                        .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_plugins_uninstall_failed)) to false }
                    busyName = null
                }
            },
            onDismiss = { confirmRemove = null }
        )
    }

    confirmConnectorAction?.let { (account, button) ->
        DsConfirmDialog(
            title = button.confirmTitle?.takeIf { it.isNotBlank() } ?: button.label,
            message = button.confirmBody?.takeIf { it.isNotBlank() },
            confirmLabel = button.confirmLabel?.takeIf { it.isNotBlank() } ?: resources.getString(R.string.agclio_dsh_plugins_confirm),
            dismissLabel = resources.getString(R.string.accounts_ui_cancel),
            onConfirm = {
                confirmConnectorAction = null
                runConnectorButton(account, button)
            },
            onDismiss = { confirmConnectorAction = null }
        )
    }
}
