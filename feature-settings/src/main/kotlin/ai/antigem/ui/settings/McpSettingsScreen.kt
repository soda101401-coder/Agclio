@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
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
        Column(Modifier.fillMaxSize()) {
            DsSlidingSelector(options = listOf(DsSegmentOption(false, "全局"),
                DsSegmentOption(true, "当前工作区", enabled = projectPath != null)),
                selected = workspace, onSelect = { if (!it || projectPath != null) workspace = it },
                equalWidth = true, modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter, vertical = 8.dp))
            Box(Modifier.weight(1f)) {
                AgyNativeConfigScreen(ai.antigem.data.agent.agy.AgyNativeConfigKind.MCP,
                    ai.antigem.data.agent.agy.AgyNativeConfigTarget(ai.antigem.data.agent.agy.AgyNativeConfigKind.MCP,
                        workspace = projectPath.takeIf { workspace }), targetRuntimeId = targetRuntimeId)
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
    val nativeNotice = when {
        accountBusy -> "正在切换账户，原生 MCP 状态待核验。"
        !online -> "Hub 未连接；已读取的配置及工具仅供历史参考，连接状态未知。"
        nativeMcp == null -> (nativeMcpStreamError ?: "等待原生 MCP 状态。") +
            " 当前展示上次查询结果，并非实时状态。"
        else -> null
    }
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
        DsLoadingRow(label = "正在核对 AGY 账户…")
        return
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

/** One preset in the MCP screens' grid (also used by the Claude CLI MCP settings). */
@Composable
internal fun McpPresetTile(
    name: String,
    subtitle: String,
    icon: ImageVector,
    accent: Color,
    added: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    addedLabel: String = "已添加 · 点按编辑",
    onClick: () -> Unit
) {
    SettingsGroupCard {
        Row(
            modifier = modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null, tint = DsRoundedIcons.foreground(), modifier = Modifier.size(DsRoundedIcons.settingsSize))
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        name,
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (added) {
                        Spacer(Modifier.width(4.dp))
                        Icon(DsRoundedIcons.Success, contentDescription = stringResource(R.string.settings_dialog_added), tint = QuotaGreen, modifier = Modifier.size(13.dp))
                    }
                }
                Text(
                    if (added) addedLabel else subtitle,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
