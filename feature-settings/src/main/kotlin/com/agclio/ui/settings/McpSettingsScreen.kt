@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.settings

import com.agclio.core.resources.R
import androidx.compose.runtime.CompositionLocalProvider
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Settings → Antigravity → MCP Servers: self-contained slice backed directly by
 * [com.agclio.data.agent.agy.AgyMcpManager].
 */
@Composable
internal fun McpSettingsScreen(
    mcpManager: com.agclio.data.agent.agy.AgyMcpManager,
    cardBg: Color,
    useNativeSettings: Boolean? = null,
    targetRuntimeId: String? = null,
    targetWorkspace: String? = null
) {
    if (useNativeSettings ?: usesNativeAgySettings()) {
        val project by com.agclio.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
        val projectPath = if (targetRuntimeId != null) targetWorkspace?.takeIf { it.isNotBlank() }
            else project?.path?.takeIf { it.isNotBlank() }
        var workspace by remember(projectPath) { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().padding(top = LocalPageHeaderHeight.current)) {
            DsAdaptiveSlidingSelector(options = listOf(DsSegmentOption(false, stringResource(R.string.agy_mcp_scope_global)),
                DsSegmentOption(true, stringResource(R.string.agy_mcp_scope_workspace), enabled = projectPath != null)),
                selected = workspace, onSelect = { if (!it || projectPath != null) workspace = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter, vertical = 8.dp))
            Box(Modifier.weight(1f)) {
                CompositionLocalProvider(LocalPageHeaderHeight provides 0.dp) {
                    AgyNativeConfigScreen(com.agclio.data.agent.agy.AgyNativeConfigKind.MCP,
                        com.agclio.data.agent.agy.AgyNativeConfigTarget(com.agclio.data.agent.agy.AgyNativeConfigKind.MCP,
                            workspace = projectPath.takeIf { workspace }), targetRuntimeId = targetRuntimeId)
                }
            }
        }
        return
    }
    val configAndLastFetch by mcpManager.mcpServers.collectAsStateWithLifecycle()
    val nativeMcpStreamError by mcpManager.nativeMcpStreamError.collectAsStateWithLifecycle()
    val hubStatus by com.agclio.data.remote.AgyBridgeService.instance.hubStatus.collectAsStateWithLifecycle()
    val ownerStatus by com.agclio.data.local.LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
    val rustAuthCatalog by com.agclio.data.session.RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val accountEmail = com.agclio.data.session.RustBridgeControlStore.currentAuthRows(rustAuthCatalog)[com.agclio.data.session.ProviderId.AGY]?.email
    val accountBusy by com.agclio.data.session.RustBridgeControlStore.refreshing.collectAsStateWithLifecycle()
    val loadedOrigin by mcpManager.mcpReadOrigin.collectAsStateWithLifecycle()
    val origin = mcpManager.readOrigin()
    val online = hubStatus.status == "online" && !accountBusy
    var streamRevision by remember { mutableIntStateOf(0) }
    var nativeMcp by remember(origin, online, streamRevision, ownerStatus.accountRevision, accountEmail) {
        mutableStateOf<com.agclio.data.remote.services.AgyMcpService.Snapshot?>(null)
    }
    var observedRead by remember { mutableStateOf<Pair<com.agclio.data.agent.agy.AgyMcpManager.ReadOrigin, Boolean>?>(null) }
    LaunchedEffect(origin, online) {
        val firstEntry = observedRead == null
        observedRead = origin to online
        mcpManager.loadMcpServers(onlyIfMissing = firstEntry)
    }
    LaunchedEffect(origin, online, streamRevision, ownerStatus.accountRevision, accountEmail) {
        if (online) mcpManager.observeNativeMcp { nativeMcp = it }
    }
    val lastFetch = configAndLastFetch.takeIf { loadedOrigin == origin }.orEmpty()
    val cached = lastFetch.map {
        it.copy(status = "MCP_SERVER_STATUS_UNKNOWN", error = null, hasAuthToken = false,
            oauthAvailable = online && it.oauthAvailable, needsPluginSignIn = online && it.needsPluginSignIn)
    }
    val mcpServers = nativeMcp?.let { live ->
        val liveNames = live.servers.map { it.name }.toSet()
        (live.servers + cached.filter { it.name !in liveNames }.map {
            it.copy(tools = emptyList(), instructions = null, oauthAvailable = false,
                needsPluginSignIn = false, toolErrors = emptyList(), serverVersion = null)
        }).sortedBy { it.name.lowercase() }
    } ?: if (online) lastFetch else cached
    val isMcpLoading by mcpManager.isMcpLoading.collectAsStateWithLifecycle()
    val isMcpRefreshing by mcpManager.isMcpRefreshing.collectAsStateWithLifecycle()
    val refreshingMcpServer by mcpManager.refreshingMcpServer.collectAsStateWithLifecycle()
    val mcpErrorMessage by mcpManager.mcpErrorMessage.collectAsStateWithLifecycle()
    val mcpStatusMessage by mcpManager.mcpStatusMessage.collectAsStateWithLifecycle()
    val availableCascadePlugins by mcpManager.availableCascadePlugins.collectAsStateWithLifecycle()
    val isCascadePluginsLoading by mcpManager.isCascadePluginsLoading.collectAsStateWithLifecycle()
    val cascadePluginsError by mcpManager.cascadePluginsError.collectAsStateWithLifecycle()
    val installingCascadePluginId by mcpManager.installingCascadePluginId.collectAsStateWithLifecycle()

    val nativeNotice = when {
        accountBusy -> stringResource(R.string.agy_mcp_checking_account)
        !online -> stringResource(R.string.agy_mcp_hub_offline)
        nativeMcp == null -> stringResource(
            R.string.agy_mcp_cached_state,
            nativeMcpStreamError ?: stringResource(R.string.agy_mcp_waiting_for_state),
        )
        else -> null
    }
    key(origin, online, accountEmail) {
        McpSubScreen(
            mcpServers = mcpServers,
            isLoading = isMcpLoading || nativeMcp?.loading == true || (accountBusy && lastFetch.isEmpty()),
            isRefreshing = isMcpRefreshing,
            nativeStateNotice = nativeNotice,
            refreshingServerName = refreshingMcpServer,
            errorMessage = mcpErrorMessage,
            statusMessage = mcpStatusMessage,
            onClearStatus = { mcpManager.clearMcpStatus() },
            cardBg = cardBg,
            onRefreshAll = { streamRevision++; mcpManager.refreshMcpServers() },
            onRefreshServer = { name -> mcpManager.refreshMcpServers(name) },
            onToggleServer = { name, enabled -> mcpManager.toggleMcpServer(name, enabled) },
            onSaveServer = { spec, rawJson -> mcpManager.saveMcpServer(spec, rawJson) },
            onDeleteServer = { name -> mcpManager.deleteMcpServer(name) },
            availableCascadePlugins = availableCascadePlugins,
            isCascadePluginsLoading = isCascadePluginsLoading,
            cascadePluginsError = cascadePluginsError,
            installingCascadePluginId = installingCascadePluginId,
            onSearchCascadePlugins = { q -> mcpManager.loadAvailableCascadePlugins(q) },
            onInstallCascadePlugin = { p -> mcpManager.installCascadeMcpPlugin(p) }
        )
    }
}

/**
 * Settings → Antigravity → Skills & Plugins: self-contained slice backed directly by
 * [com.agclio.data.agent.agy.AgyPluginsManager], reusing [SkillsAndPluginsSubScreen].
 */
@Composable
internal fun SkillsAndPluginsSettingsScreen(
    pluginsManager: com.agclio.data.agent.agy.AgyPluginsManager,
    cardBg: Color,
    cardBorder: BorderStroke?,
    useNativeSettings: Boolean? = null,
) {
    if (useNativeSettings ?: usesNativeAgySettings()) {
        AgyNativeExtensionsScreen()
        return
    }
    val allSkills by pluginsManager.allSkills.collectAsStateWithLifecycle()
    val isSkillsLoading by pluginsManager.isSkillsLoading.collectAsStateWithLifecycle()
    val skillsFilterScope by pluginsManager.skillsFilterScope.collectAsStateWithLifecycle()
    val installedPlugins by pluginsManager.installedPlugins.collectAsStateWithLifecycle()
    val isInstalledPluginsLoading by pluginsManager.isInstalledPluginsLoading.collectAsStateWithLifecycle()
    val googlePluginsCatalog by pluginsManager.googlePluginsCatalog.collectAsStateWithLifecycle()
    val isGooglePluginsLoading by pluginsManager.isGooglePluginsLoading.collectAsStateWithLifecycle()
    val installingGooglePluginId by pluginsManager.installingGooglePluginId.collectAsStateWithLifecycle()
    val deletingPluginId by pluginsManager.deletingPluginId.collectAsStateWithLifecycle()
    val pluginActionStatusMessage by pluginsManager.pluginActionStatusMessage.collectAsStateWithLifecycle()
    val pluginActionErrorMessage by pluginsManager.pluginActionErrorMessage.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val auth = remember(context) { com.agclio.data.preferences.AuthPreferences.getInstance(context) }
    val hub by auth.agyHubUrl.collectAsStateWithLifecycle(initialValue = com.agclio.data.preferences.AuthPreferences.currentHubUrl)
    val owner by com.agclio.data.local.LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
    val rustAuthCatalog by com.agclio.data.session.RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val accountEmail = com.agclio.data.session.RustBridgeControlStore.currentAuthRows(rustAuthCatalog)[com.agclio.data.session.ProviderId.AGY]?.email
    val project by com.agclio.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val origin = remember(hub, owner.accountRevision, owner.hostGeneration, owner.generation, accountEmail) {
        pluginsManager.readOrigin()
    }
    key(origin, project?.path) {
    SkillsAndPluginsSubScreen(
        skills = allSkills,
        isSkillsLoading = isSkillsLoading,
        skillsFilterScope = skillsFilterScope,
        onSetSkillsFilterScope = { pluginsManager.setSkillsFilterScope(it) },
        onRefreshSkills = { pluginsManager.loadAllSkills() },
        installedPlugins = installedPlugins,
        isInstalledPluginsLoading = isInstalledPluginsLoading,
        onRefreshInstalledPlugins = { pluginsManager.loadAllInstalledPlugins() },
        googlePlugins = googlePluginsCatalog,
        isGooglePluginsLoading = isGooglePluginsLoading,
        installingGooglePluginId = installingGooglePluginId,
        deletingPluginId = deletingPluginId,
        onRefreshGooglePlugins = { pluginsManager.loadGooglePluginsCatalog() },
        onInstallGooglePlugin = { id, name -> pluginsManager.installGooglePlugin(id, name) },
        onDeletePlugin = { id, name -> pluginsManager.deleteInstalledPlugin(id, name) },
        statusMessage = pluginActionStatusMessage,
        errorMessage = pluginActionErrorMessage,
        onClearStatus = { pluginsManager.clearPluginActionStatus() },
        cardBg = cardBg,
        cardBorder = cardBorder,
        localImportsAvailable = !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()
    )
    }
}
