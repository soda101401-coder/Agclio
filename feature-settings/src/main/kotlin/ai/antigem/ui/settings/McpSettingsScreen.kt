@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import androidx.compose.runtime.CompositionLocalProvider
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * Settings → Antigravity → MCP Servers: self-contained slice backed directly by
 * [ai.antigem.data.agent.agy.AgyMcpManager].
 */
@Composable
internal fun McpSettingsScreen(
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    cardBg: Color,
    useNativeSettings: Boolean? = null,
    targetRuntimeId: String? = null,
    targetWorkspace: String? = null
) {
    if (useNativeSettings ?: usesNativeAgySettings()) {
        val project by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState()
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
                    AgyNativeConfigScreen(ai.antigem.data.agent.agy.AgyNativeConfigKind.MCP,
                        ai.antigem.data.agent.agy.AgyNativeConfigTarget(ai.antigem.data.agent.agy.AgyNativeConfigKind.MCP,
                            workspace = projectPath.takeIf { workspace }), targetRuntimeId = targetRuntimeId)
                }
            }
        }
        return
    }
    val configAndLastFetch by mcpManager.mcpServers.collectAsState()
    val nativeMcpStreamError by mcpManager.nativeMcpStreamError.collectAsState()
    val hubStatus by ai.antigem.data.remote.AgyBridgeService.instance.hubStatus.collectAsState()
    val ownerStatus by ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.collectAsState()
    val account by ai.antigem.data.remote.AgyAccounts.state.collectAsState()
    val accountBusy by ai.antigem.data.remote.AgyAccounts.busy.collectAsState()
    val loadedOrigin by mcpManager.mcpReadOrigin.collectAsState()
    val origin = mcpManager.readOrigin()
    val online = hubStatus.status == "online" && !accountBusy
    var streamRevision by remember { mutableIntStateOf(0) }
    var nativeMcp by remember(origin, online, streamRevision, ownerStatus.accountRevision, account?.current?.email) {
        mutableStateOf<ai.antigem.data.remote.services.AgyMcpService.Snapshot?>(null)
    }
    LaunchedEffect(origin, online) { mcpManager.loadMcpServers() }
    LaunchedEffect(origin, online, streamRevision, ownerStatus.accountRevision, account?.current?.email) {
        if (online) mcpManager.observeNativeMcp { nativeMcp = it }
    }
    val lastFetch = configAndLastFetch.takeIf { loadedOrigin == origin && !accountBusy }.orEmpty()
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
    val isMcpLoading by mcpManager.isMcpLoading.collectAsState()
    val isMcpRefreshing by mcpManager.isMcpRefreshing.collectAsState()
    val refreshingMcpServer by mcpManager.refreshingMcpServer.collectAsState()
    val mcpErrorMessage by mcpManager.mcpErrorMessage.collectAsState()
    val mcpStatusMessage by mcpManager.mcpStatusMessage.collectAsState()
    val availableCascadePlugins by mcpManager.availableCascadePlugins.collectAsState()
    val isCascadePluginsLoading by mcpManager.isCascadePluginsLoading.collectAsState()
    val cascadePluginsError by mcpManager.cascadePluginsError.collectAsState()
    val installingCascadePluginId by mcpManager.installingCascadePluginId.collectAsState()

    if (accountBusy) {
        Box(Modifier.padding(top = LocalPageHeaderHeight.current)) {
            DsLoadingRow(label = stringResource(R.string.agy_mcp_checking_account))
        }
        return
    }
    val nativeNotice = when {
        !online -> stringResource(R.string.agy_mcp_hub_offline)
        nativeMcp == null -> stringResource(
            R.string.agy_mcp_cached_state,
            nativeMcpStreamError ?: stringResource(R.string.agy_mcp_waiting_for_state),
        )
        else -> null
    }
    key(origin, online, account?.current?.email) {
        McpSubScreen(
            mcpServers = mcpServers,
            isLoading = isMcpLoading || nativeMcp?.loading == true,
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
 * [ai.antigem.data.agent.agy.AgyPluginsManager], reusing [SkillsAndPluginsSubScreen].
 */
@Composable
internal fun SkillsAndPluginsSettingsScreen(
    pluginsManager: ai.antigem.data.agent.agy.AgyPluginsManager,
    cardBg: Color,
    cardBorder: BorderStroke?
) {
    if (usesNativeAgySettings()) {
        AgyNativeExtensionsScreen()
        return
    }
    val allSkills by pluginsManager.allSkills.collectAsState()
    val isSkillsLoading by pluginsManager.isSkillsLoading.collectAsState()
    val skillsFilterScope by pluginsManager.skillsFilterScope.collectAsState()
    val installedPlugins by pluginsManager.installedPlugins.collectAsState()
    val isInstalledPluginsLoading by pluginsManager.isInstalledPluginsLoading.collectAsState()
    val googlePluginsCatalog by pluginsManager.googlePluginsCatalog.collectAsState()
    val isGooglePluginsLoading by pluginsManager.isGooglePluginsLoading.collectAsState()
    val installingGooglePluginId by pluginsManager.installingGooglePluginId.collectAsState()
    val deletingPluginId by pluginsManager.deletingPluginId.collectAsState()
    val pluginActionStatusMessage by pluginsManager.pluginActionStatusMessage.collectAsState()
    val pluginActionErrorMessage by pluginsManager.pluginActionErrorMessage.collectAsState()

    val context = LocalContext.current
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val hub by auth.agyHubUrl.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentHubUrl)
    val owner by ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.collectAsState()
    val account by ai.antigem.data.remote.AgyAccounts.state.collectAsState()
    val project by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState()
    val origin = remember(hub, owner.accountRevision, owner.hostGeneration, owner.generation, account?.current?.email) {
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
        localImportsAvailable = !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    )
    }
}
