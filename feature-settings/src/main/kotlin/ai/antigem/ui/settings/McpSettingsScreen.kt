@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import androidx.compose.foundation.layout.Box

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.material.icons.outlined.Hub
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsIconButton

import ai.antigem.core.resources.R
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import kotlinx.coroutines.CancellationException
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
    cardBorder: BorderStroke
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

private data class McpPreset(
    val name: String,
    val subtitle: String,
    val icon: ImageVector,
    val accent: Color,
    val spec: ai.antigem.domain.model.McpServerSpec?,
    val onClick: (() -> Unit)? = null,
    val added: Boolean = false
)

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
                        style = AntiGemDesign.typography.rowTitle,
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
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun McpSubScreen(
    mcpServers: List<ai.antigem.domain.model.McpServerState>,
    isLoading: Boolean,
    isRefreshing: Boolean = false,
    refreshingServerName: String? = null,
    errorMessage: String? = null,
    statusMessage: String? = null,
    nativeStateNotice: String? = null,
    onClearStatus: () -> Unit = {},
    cardBg: Color,
    onRefreshAll: () -> Unit,
    onRefreshServer: (String) -> Unit,
    onToggleServer: (String, Boolean) -> Unit,
    onSaveServer: (ai.antigem.domain.model.McpServerSpec, String?) -> Unit,
    onDeleteServer: (String) -> Unit,
    availableCascadePlugins: List<ai.antigem.data.remote.dto.AvailableCascadePluginDto> = emptyList(),
    isCascadePluginsLoading: Boolean = false,
    cascadePluginsError: String? = null,
    installingCascadePluginId: String? = null,
    onSearchCascadePlugins: (String) -> Unit = {},
    onInstallCascadePlugin: (ai.antigem.data.remote.dto.AvailableCascadePluginDto) -> Unit = {}
) {
    var showDialog by remember { mutableStateOf(false) }
    var showCascadeCatalogDialog by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var showPresets by remember { mutableStateOf(false) }
    var showNativeTemplates by remember { mutableStateOf(false) }
    var expandedServers by remember { mutableStateOf(setOf<String>()) }
    var serverToEdit by remember { mutableStateOf<ai.antigem.domain.model.McpServerSpec?>(null) }
    var serverToDelete by remember { mutableStateOf<String?>(null) }
    var expandedTools by remember { mutableStateOf(setOf<String>()) }
    var expandedErrors by remember { mutableStateOf(setOf<String>()) }

    // Successful operations are already reflected in server rows and loading state.
    // Do not show a second, floating success card or clear a concurrent error.
    LaunchedEffect(statusMessage, errorMessage) {
        if (!statusMessage.isNullOrBlank() && errorMessage.isNullOrBlank()) onClearStatus()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            nativeStateNotice?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp)) }
            if (!errorMessage.isNullOrBlank() && mcpServers.isNotEmpty()) {
                DsHintBanner(
                    text = errorMessage,
                    icon = DsRoundedIcons.Warning,
                    tone = DsStatusTone.DANGER,
                    actionLabel = stringResource(R.string.browser_screen_dismiss),
                    onAction = onClearStatus
                )
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.settings_dialog_configured_servers, mcpServers.size.toString()),
                    style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsIconButton(icon = DsRoundedIcons.Refresh,
                    label = stringResource(R.string.settings_dialog_test_refresh),
                    enabled = !isRefreshing && !isLoading, onClick = onRefreshAll)
                DsIconButton(icon = DsRoundedIcons.Add,
                    label = stringResource(R.string.settings_dialog_add_server),
                    onClick = { serverToEdit = null; showDialog = true })
            }
            // Empty / Error / Loading state
            if (mcpServers.isEmpty()) {
                if (isLoading) {
                    DsGroupedCard(containerColor = cardBg) {
                        Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                            DsLoadingRow(stringResource(R.string.settings_dialog_loading_mcp_servers))
                        }
                    }
                } else if (!errorMessage.isNullOrBlank()) {
                    DsHintBanner(
                        text = "${stringResource(R.string.settings_dialog_unable_to_load_mcp_servers)}\n$errorMessage",
                        icon = DsRoundedIcons.Disconnected,
                        tone = DsStatusTone.DANGER,
                        actionLabel = stringResource(R.string.settings_dialog_retry_connection),
                        onAction = onRefreshAll
                    )
                } else if (nativeStateNotice != null) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Mcp,
                        title = "尚未确认 MCP 服务器列表",
                        subtitle = "请刷新后核对",
                        kind = ai.antigem.ui.designsystem.DsEmptyStateKind.INLINE
                    )
                } else {
                    DsGroupedCard(containerColor = cardBg) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Mcp,
                            title = stringResource(R.string.settings_dialog_no_mcp_servers_configured),
                            subtitle = null
                        )
                    }
                }
            }

            // Server Cards
            mcpServers.forEach { server ->
                val detailsExpanded = server.name in expandedServers
                val isExpanded = expandedTools.contains(server.name)
                val isErrorExpanded = expandedErrors.contains(server.name)
                val isSse = server.spec?.serverUrl?.isNotBlank() == true

                val statusTone = when {
                    !server.isEnabled || server.status.removePrefix("MCP_SERVER_STATUS_").uppercase() == "UNKNOWN" -> DsStatusTone.NEUTRAL
                    server.status.removePrefix("MCP_SERVER_STATUS_").uppercase() in setOf("READY", "RUNNING", "OK", "CONNECTED") -> DsStatusTone.SUCCESS
                    server.status.contains("ERROR", ignoreCase = true) || !server.error.isNullOrBlank() -> DsStatusTone.DANGER
                    else -> DsStatusTone.WARNING
                }
                val statusLabel = when {
                    !server.isEnabled -> "已停用"
                    server.status.removePrefix("MCP_SERVER_STATUS_").uppercase() in setOf("READY", "RUNNING", "OK", "CONNECTED") -> "就绪"
                    server.status.contains("ERROR", ignoreCase = true) || !server.error.isNullOrBlank() -> "错误"
                    else -> when (server.status.removePrefix("MCP_SERVER_STATUS_").uppercase()) {
                        "RUNNING" -> "运行中"
                        "STARTING", "PENDING" -> "启动中"
                        "DISABLED_BY_ADMIN" -> "管理员停用"
                        "STOPPED" -> "已停止"
                        "CONNECTED" -> "已连接"
                        "CONNECTING" -> "连接中"
                        "UNKNOWN" -> "未知"
                        "OK" -> "就绪"
                        "ERROR" -> "错误"
                        "FAILED" -> "失败"
                        else -> server.status.removePrefix("MCP_SERVER_STATUS_")
                    }
                }

                SettingsContentCard {
                    val isThisRefreshing = isRefreshing && (refreshingServerName == server.name)
                    val transportLabel = if (isSse) "HTTP" else stringResource(R.string.claude_settings_screen_stdio)
                    val cmdText = if (isSse) {
                        server.spec?.serverUrl ?: ""
                    } else {
                        val baseCmd = server.spec?.command ?: ""
                        val argsJoined = server.spec?.args?.joinToString(" ") ?: ""
                        "$baseCmd $argsJoined".trim()
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = server.name,
                                style = AntiGemDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = listOfNotNull(
                                    statusLabel,
                                    transportLabel,
                                    server.serverVersion?.let { "v$it" },
                                    server.tools.takeIf { it.isNotEmpty() }?.let { "${it.size} 个工具" }
                                ).joinToString(" · "),
                                style = AntiGemDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        DsSwitch(server.isEnabled, { onToggleServer(server.name, it) })
                        Box {
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = server.name,
                                onClick = { expandedServers = expandedServers + server.name },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DsAnchoredPopup(
                                expanded = detailsExpanded,
                                onDismissRequest = { expandedServers = expandedServers - server.name },
                                fitContent = true
                            ) {
                                DsActionItem(
                                    text = { Text(if (isThisRefreshing) stringResource(R.string.settings_dialog_testing) else stringResource(R.string.agent_sheet_ui_refresh)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                    enabled = !isRefreshing && !isLoading,
                                    onClick = {
                                        expandedServers = expandedServers - server.name
                                        onRefreshServer(server.name)
                                    }
                                )
                                DsActionItem(
                                    text = { Text(stringResource(R.string.chat_screen_edit)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Edit, null) },
                                    onClick = {
                                        expandedServers = expandedServers - server.name
                                        serverToEdit = server.spec ?: ai.antigem.domain.model.McpServerSpec(serverName = server.name)
                                        showDialog = true
                                    }
                                )
                                DsHairlineDivider()
                                DsActionItem(
                                    text = { Text(stringResource(R.string.browser_screen_remove), color = MaterialTheme.colorScheme.error) },
                                    leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = MaterialTheme.colorScheme.error) },
                                    onClick = {
                                        expandedServers = expandedServers - server.name
                                        serverToDelete = server.name
                                    }
                                )
                            }
                        }
                    }

                    Column(
                        Modifier.fillMaxWidth().padding(top = AntiGemDesign.spacing.xs),
                        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
                    ) {
                        HubMcpOAuthPanel(server, onRefreshAll)
                        if (cmdText.isNotBlank()) {
                            Mono(if (isSse) stringResource(R.string.claude_settings_screen_url, cmdText) else "> $cmdText")
                        }
                        if (server.toolErrors.isNotEmpty()) {
                            Text(
                                text = "部分工具加载失败（${server.toolErrors.size}）",
                                style = AntiGemDesign.typography.rowSubtitle,
                                color = AppColors.warning
                            )
                        }
                        if (!server.error.isNullOrBlank()) {
                            DsDisclosureHeader(
                                title = stringResource(R.string.settings_dialog_connection_issue),
                                expanded = isErrorExpanded,
                                onToggle = {
                                    expandedErrors = if (isErrorExpanded) expandedErrors - server.name else expandedErrors + server.name
                                },
                                compact = true
                            )
                            DsHintBanner(
                                text = if (isErrorExpanded) server.error.orEmpty() else server.error.orEmpty().take(160),
                                icon = DsRoundedIcons.Warning,
                                tone = DsStatusTone.DANGER
                            )
                        }
                        if (server.tools.isNotEmpty()) {
                            DsDisclosureHeader(
                                title = stringResource(R.string.settings_dialog_discovered_tool, server.tools.size.toString(), if (server.tools.size > 1) "s" else ""),
                                expanded = isExpanded,
                                onToggle = {
                                    expandedTools = if (isExpanded) expandedTools - server.name else expandedTools + server.name
                                },
                                compact = true
                            )
                            DsExpandableContent(expanded = isExpanded) {
                                Column(Modifier.padding(horizontal = 4.dp, vertical = 2.dp)) {
                                    DsHairlineDivider(Modifier.padding(vertical = 4.dp))
                                    server.tools.forEach { tool ->
                                        Column(modifier = Modifier.padding(vertical = 3.dp)) {
                                            Text(tool.name, style = AntiGemDesign.typography.codeInline, color = MaterialTheme.colorScheme.onSurface)
                                            if (tool.description.isNotBlank()) {
                                                Text(tool.description, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            DsSettingsGroup(3, containerColor = cardBg) { index ->
                when (index) {
                    0 -> DsSettingsRow(title = "原生 MCP 模板", icon = DsRoundedIcons.Store,
                        showChevron = true, onClick = { showNativeTemplates = true })
                    1 -> DsSettingsRow(title = stringResource(R.string.agclio_agent_mcp_market),
                        icon = DsRoundedIcons.Store, showChevron = true, onClick = { showCascadeCatalogDialog = true })
                    else -> DsSettingsRow(title = stringResource(R.string.agclio_agent_mcp_presets),
                        icon = DsRoundedIcons.Extensions, showChevron = true, onClick = { showPresets = true })
                }
            }
            run {
                val context = LocalContext.current
                val deviceId = remember(context) {
                    try {
                        android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: ""
                    } catch (_: Exception) { "" }
                }
                val bridge = ai.antigem.data.remote.AndroidLocalBridgeServer
                val local = "http://127.0.0.1:${bridge.DEFAULT_PORT}"
                val deviceHeaders = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
                fun localSpec(name: String, path: String) =
                    ai.antigem.domain.model.McpServerSpec(serverName = name, serverUrl = "$local$path", headers = deviceHeaders)
                fun existing(spec: ai.antigem.domain.model.McpServerSpec) = mcpServers.firstOrNull {
                    it.name == spec.serverName
                }
                val presets = listOf(
                    McpPreset("终端", "在终端中运行命令", DsRoundedIcons.Terminal, QuotaGreen, localSpec("terminal_mcp", "/terminal")),
                    McpPreset("Android", "点击、输入并读取这台手机", DsRoundedIcons.Device, AppColors.accentTeal,
                        localSpec(bridge.ANDROID_AUTOMATION_MCP_NAME, "/android")),
                    McpPreset("主题", "创建并切换应用主题", DsRoundedIcons.Palette, AppColors.accentAlt, localSpec(bridge.THEME_MCP_NAME, "/theme")),
                    McpPreset("Stitch", "Google Stitch UI 设计 · API key", DsRoundedIcons.Palette, AppColors.accentPink,
                        ai.antigem.domain.model.McpServerSpec(serverName = "stitch", serverUrl = "https://stitch.googleapis.com/mcp", headers = mapOf("X-Goog-Api-Key" to "")))
                )
                if (showPresets) {
                    FeatureGuideDialog(title = stringResource(R.string.agclio_agent_mcp_presets), onDismiss = { showPresets = false }) {
                        DsSettingsGroup(presets.size) { index ->
                            val p = presets[index]
                            val found = p.spec?.let { existing(it) }
                            DsSettingsRow(title = p.name, icon = p.icon,
                                trailing = {
                                    if (found != null || p.added) ai.antigem.ui.designsystem.DsSelectionCheck()
                                    else Icon(DsRoundedIcons.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                },
                                onClick = {
                                    showPresets = false
                                    if (p.onClick != null) p.onClick.invoke()
                                    else if (p.spec != null) { serverToEdit = found?.spec ?: p.spec; showDialog = true }
                                })
                        }
                    }
                }
            }


            FeatureGuideRow(
                title = "MCP 使用指南",
                subtitle = "Stdio / SSE 协议差异、配置文件路径与连接排查",
                onClick = { showGuide = true }
            )
        }


    }

    if (serverToDelete != null) {
        val targetName = serverToDelete ?: ""
        DsConfirmDialog(
            title = stringResource(R.string.settings_dialog_remove_mcp_server),
            message = stringResource(R.string.settings_dialog_are_you_sure_you_want_to_remove, targetName),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                onDeleteServer(targetName)
                serverToDelete = null
            },
            onDismiss = { serverToDelete = null }
        )
    }

    if (showDialog) {
        AddEditMcpServerDialog(
            initialSpec = serverToEdit,
            onDismiss = {
                showDialog = false
                serverToEdit = null
            },
            onSave = { spec, rawJson ->
                onSaveServer(spec, rawJson)
                showDialog = false
                serverToEdit = null
            }
        )
    }

    if (showNativeTemplates) AgyHubTemplatesDialog { showNativeTemplates = false }

    if (showCascadeCatalogDialog) {
        CascadeMcpCatalogDialog(
            availablePlugins = availableCascadePlugins,
            isLoading = isCascadePluginsLoading,
            errorMessage = cascadePluginsError,
            installingPluginId = installingCascadePluginId,
            existingServers = mcpServers,
            onSearch = onSearchCascadePlugins,
            onInstallPlugin = onInstallCascadePlugin,
            onDismiss = { showCascadeCatalogDialog = false }
        )
    }

    if (showGuide) {
        FeatureGuideDialog(title = "MCP 使用指南", onDismiss = { showGuide = false }) {
            SettingsSection(title = "传输方式") {
                DsGroupedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Hint("• Stdio（本地命令）：在当前运行环境（独立 Linux 或远程服务器）中拉起子进程并通过标准输入输出通信，例如 npx、python3。")
                        Hint("• SSE / HTTP（远程或本机桥接）：通过 URL 与可选 HTTP 请求头（如 API Key、X-Device-Id）连接服务端。")
                    }
                }
            }
            SettingsSection(title = "配置文件与排查") {
                DsGroupedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Mono("~/.gemini/antigravity/mcp_config.json")
                        Hint("• 停用开关可暂时屏蔽某个服务器而保留配置；修改后可点击「测试并刷新」立即重载工具列表。")
                        Hint("• 若提示无法加载或连接失败，请确认本地 IDE 桥接 / AGY Hub 处于在线状态，并检查 Stdio 命令是否在当前运行环境的 PATH 中可用。")
                    }
                }
            }
        }
    }
}

private enum class McpEditMode(val label: String) {
    STDIO("Stdio"),
    SSE("SSE"),
    RAW("Raw")
}

@Composable
private fun AddEditMcpServerDialog(
    initialSpec: ai.antigem.domain.model.McpServerSpec?,
    onDismiss: () -> Unit,
    onSave: (ai.antigem.domain.model.McpServerSpec, String?) -> Unit
) {
    val context = LocalContext.current
    var mode by remember {
        mutableStateOf(
            if (initialSpec?.serverUrl?.isNotBlank() == true) McpEditMode.SSE
            else McpEditMode.STDIO
        )
    }
    var name by remember { mutableStateOf(initialSpec?.serverName ?: "") }
    var command by remember { mutableStateOf(initialSpec?.command ?: "") }
    var argsText by remember { mutableStateOf(initialSpec?.args?.joinToString(" ") ?: "") }
    var cwdText by remember { mutableStateOf(initialSpec?.cwd ?: "") }
    var serverUrl by remember { mutableStateOf(initialSpec?.serverUrl ?: "") }
    var headersText by remember { mutableStateOf(initialSpec?.headers?.map { "${it.key}: ${it.value}" }?.joinToString("\n") ?: "") }
    var envText by remember { mutableStateOf(initialSpec?.env?.map { "${it.key}=${it.value}" }?.joinToString("\n") ?: "") }
    var validationError by remember { mutableStateOf<String?>(null) }

    fun buildJsonFromFields(): String {
        val obj = org.json.JSONObject()
        if (mode == McpEditMode.SSE || serverUrl.isNotBlank()) {
            obj.put("serverUrl", serverUrl.trim())
            val headersMap = mutableMapOf<String, String>()
            headersText.lines().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isNotBlank()) {
                    val delimiter = if (trimmed.contains(':')) ':' else if (trimmed.contains('=')) '=' else null
                    if (delimiter != null) {
                        val parts = trimmed.split(delimiter, limit = 2)
                        val k = parts[0].trim()
                        val v = parts[1].trim()
                        if (k.isNotBlank()) headersMap[k] = v
                    }
                }
            }
            if (headersMap.isNotEmpty()) {
                val hObj = org.json.JSONObject()
                headersMap.forEach { (k, v) -> hObj.put(k, v) }
                obj.put("headers", hObj)
            }
        } else {
            obj.put("command", command.trim())
            val argsList = mutableListOf<String>()
            val regex = """[^\s"']+|"([^"]*)"|'([^']*)'""".toRegex()
            regex.findAll(argsText.trim()).forEach { m ->
                val arg = m.groups[1]?.value ?: m.groups[2]?.value ?: m.value
                if (arg.isNotBlank()) argsList.add(arg)
            }
            if (argsList.isNotEmpty()) {
                val arr = org.json.JSONArray()
                argsList.forEach { arr.put(it) }
                obj.put("args", arr)
            }
            if (cwdText.trim().isNotBlank()) {
                obj.put("cwd", cwdText.trim())
            }
            val envMap = mutableMapOf<String, String>()
            envText.lines().forEach { line ->
                val parts = line.split("=", limit = 2)
                if (parts.size == 2 && parts[0].trim().isNotBlank()) {
                    envMap[parts[0].trim()] = parts[1].trim()
                }
            }
            if (envMap.isNotEmpty()) {
                val envObj = org.json.JSONObject()
                envMap.forEach { (k, v) -> envObj.put(k, v) }
                obj.put("env", envObj)
            }
        }
        if (initialSpec?.disabled == true) {
            obj.put("disabled", true)
        }
        return obj.toString(2)
    }

    fun parseFieldsFromJson(rawJson: String) {
        try {
            val obj = org.json.JSONObject(rawJson)
            val sUrl = obj.optString("serverUrl", "")
            if (sUrl.isNotBlank()) {
                serverUrl = sUrl
                val hObj = obj.optJSONObject("headers")
                if (hObj != null) {
                    val lines = mutableListOf<String>()
                    val keys = hObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        lines.add("$k: ${hObj.optString(k)}")
                    }
                    headersText = lines.joinToString("\n")
                }
            } else {
                val cmd = obj.optString("command", "")
                if (cmd.isNotBlank()) command = cmd
                val argsArr = obj.optJSONArray("args")
                if (argsArr != null) {
                    val list = mutableListOf<String>()
                    for (i in 0 until argsArr.length()) {
                        list.add(argsArr.optString(i))
                    }
                    argsText = list.joinToString(" ")
                }
                val cwd = obj.optString("cwd", "")
                if (cwd.isNotBlank()) cwdText = cwd
                val envObj = obj.optJSONObject("env")
                if (envObj != null) {
                    val lines = mutableListOf<String>()
                    val keys = envObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        lines.add("$k=${envObj.optString(k)}")
                    }
                    envText = lines.joinToString("\n")
                }
            }
        } catch (_: Exception) {}
    }

    var rawJsonText by remember {
        mutableStateOf(
            if (initialSpec != null) {
                val obj = org.json.JSONObject()
                if (initialSpec.serverUrl.isNotBlank()) {
                    obj.put("serverUrl", initialSpec.serverUrl)
                    if (initialSpec.headers.isNotEmpty()) {
                        val h = org.json.JSONObject()
                        initialSpec.headers.forEach { (k, v) -> h.put(k, v) }
                        obj.put("headers", h)
                    }
                } else {
                    obj.put("command", initialSpec.command)
                    if (initialSpec.args.isNotEmpty()) {
                        val arr = org.json.JSONArray()
                        initialSpec.args.forEach { arr.put(it) }
                        obj.put("args", arr)
                    }
                    if (initialSpec.cwd.isNotBlank()) obj.put("cwd", initialSpec.cwd)
                    if (initialSpec.env.isNotEmpty()) {
                        val envObj = org.json.JSONObject()
                        initialSpec.env.forEach { (k, v) -> envObj.put(k, v) }
                        obj.put("env", envObj)
                    }
                }
                if (initialSpec.disabled) obj.put("disabled", true)
                obj.toString(2)
            } else {
                """{
  "command": "npx",
  "args": [
    "-y",
    "@modelcontextprotocol/server-filesystem",
    "."
  ]
}"""
            }
        )
    }

    LaunchedEffect(initialSpec) {
        if (initialSpec != null && initialSpec.serverName.isNotBlank()) {
            try {
                val configRaw = ai.antigem.data.daemon.IdeApiClient.getMcpConfig()
                if (!configRaw.isNullOrBlank()) {
                    val cfgJson = org.json.JSONObject(configRaw)
                    val sObj = cfgJson.optJSONObject("mcpServers")?.optJSONObject(initialSpec.serverName)
                    if (sObj != null) {
                        rawJsonText = sObj.toString(2)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    SettingsEditor(
        title = if (initialSpec != null && initialSpec.serverName.isNotBlank()) stringResource(R.string.settings_dialog_edit_mcp_server) else stringResource(R.string.settings_dialog_add_mcp_server),
        onSave = {
            val cleanName = name.trim()
            if (cleanName.isBlank()) {
                validationError = context.getString(R.string.review_ui_mcp_server_name_required)
                return@SettingsEditor
            }

            if (mode == McpEditMode.RAW) {
                try {
                    val sObj = org.json.JSONObject(rawJsonText)
                    val sUrl = sObj.optString("serverUrl", "").trim()
                    val sCmd = sObj.optString("command", "").trim()
                    if (sUrl.isBlank() && sCmd.isBlank()) {
                        validationError = "JSON 必须指定 'command' 或 'serverUrl'"
                        return@SettingsEditor
                    }
                    val isDis = sObj.optBoolean("disabled", initialSpec?.disabled ?: false)
                    val spec = ai.antigem.domain.model.McpServerSpec(
                        serverName = cleanName,
                        command = sCmd,
                        serverUrl = sUrl,
                        disabled = isDis
                    )
                    onSave(spec, rawJsonText.trim())
                } catch (e: Exception) {
                    validationError = "JSON 无效：${e.message}"
                    return@SettingsEditor
                }
            } else if (mode == McpEditMode.STDIO) {
                val cleanCmd = command.trim()
                if (cleanCmd.isBlank()) {
                    validationError = context.getString(R.string.review_ui_mcp_command_required)
                    return@SettingsEditor
                }
                val argsList = mutableListOf<String>()
                val regex = """[^\s"']+|"([^"]*)"|'([^']*)'""".toRegex()
                regex.findAll(argsText.trim()).forEach { m ->
                    val arg = m.groups[1]?.value ?: m.groups[2]?.value ?: m.value
                    if (arg.isNotBlank()) argsList.add(arg)
                }
                val envMap = mutableMapOf<String, String>()
                envText.lines().forEach { line ->
                    val parts = line.split("=", limit = 2)
                    if (parts.size == 2 && parts[0].trim().isNotBlank()) {
                        envMap[parts[0].trim()] = parts[1].trim()
                    }
                }
                val spec = ai.antigem.domain.model.McpServerSpec(
                    serverName = cleanName,
                    command = cleanCmd,
                    args = argsList,
                    env = envMap,
                    cwd = cwdText.trim(),
                    disabled = initialSpec?.disabled ?: false
                )
                onSave(spec, null)
            } else {
                val cleanUrl = serverUrl.trim()
                if (cleanUrl.isBlank()) {
                    validationError = context.getString(R.string.review_ui_mcp_url_required)
                    return@SettingsEditor
                }
                val headersMap = mutableMapOf<String, String>()
                headersText.lines().forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotBlank()) {
                        val delimiter = if (trimmed.contains(':')) ':' else if (trimmed.contains('=')) '=' else null
                        if (delimiter != null) {
                            val parts = trimmed.split(delimiter, limit = 2)
                            val k = parts[0].trim()
                            val v = parts[1].trim()
                            if (k.isNotBlank()) headersMap[k] = v
                        }
                    }
                }
                val spec = ai.antigem.domain.model.McpServerSpec(
                    serverName = cleanName,
                    serverUrl = cleanUrl,
                    headers = headersMap,
                    disabled = initialSpec?.disabled ?: false
                )
                onSave(spec, null)
            }
        },
        onBack = onDismiss
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            DsSlidingSelector(
                style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                options = remember { McpEditMode.entries.map { DsSegmentOption(it, it.label) } },
                selected = mode,
                onSelect = { m ->
                    if (mode != m) {
                        if (m == McpEditMode.RAW) rawJsonText = buildJsonFromFields()
                        else if (mode == McpEditMode.RAW) parseFieldsFromJson(rawJsonText)
                        mode = m
                        validationError = null
                    }
                },
                equalWidth = true,
                modifier = Modifier.fillMaxWidth()
            )

            DsTextField(
                value = name,
                onValueChange = { name = it; validationError = null },
                label = stringResource(R.string.settings_dialog_server_name),
                placeholder = "例如 stitch、filesystem、github",
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            if (mode == McpEditMode.RAW) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.settings_dialog_server_configuration_json),
                        style = AntiGemDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    DsButton(
                        text = stringResource(R.string.settings_dialog_format),
                        kind = DsButtonKind.TEXT,
                        minHeight = 36.dp,
                        onClick = {
                            try {
                                val parsed = org.json.JSONObject(rawJsonText)
                                rawJsonText = parsed.toString(2)
                                validationError = null
                            } catch (e: Exception) {
                                validationError = "JSON 无效：${e.message}"
                            }
                        }
                    )
                }
                DsTextField(
                    value = rawJsonText,
                    onValueChange = { rawJsonText = it; validationError = null },
                    placeholder = "{\n  \"command\": \"npx\",\n  \"args\": [...]\n}",
                    singleLine = false,
                    minLines = 6,
                    maxLines = 12,
                    modifier = Modifier.fillMaxWidth()
                )
            } else if (mode == McpEditMode.STDIO) {
                DsTextField(
                    value = command,
                    onValueChange = { command = it; validationError = null },
                    label = stringResource(R.string.settings_dialog_command),
                    placeholder = "例如 npx、python3、node、uvx",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                DsTextField(
                    value = argsText,
                    onValueChange = { argsText = it },
                    label = stringResource(R.string.settings_dialog_arguments_space_separated),
                    placeholder = stringResource(R.string.settings_dialog_e_g_y_modelcontextprotocol_server_filesystem),
                    singleLine = false,
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                DsTextField(
                    value = cwdText,
                    onValueChange = { cwdText = it },
                    label = stringResource(R.string.settings_dialog_working_directory_optional),
                    placeholder = stringResource(R.string.settings_dialog_e_g_projects_my_app),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                DsTextField(
                    value = envText,
                    onValueChange = { envText = it },
                    label = stringResource(R.string.settings_dialog_environment_variables_key_value_per_line),
                    placeholder = stringResource(R.string.settings_dialog_api_key_xyz_debug_true),
                    singleLine = false,
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                DsTextField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it; validationError = null },
                    label = stringResource(R.string.settings_dialog_sse_endpoint_url),
                    placeholder = stringResource(R.string.settings_dialog_e_g_https_stitch_googleapis_com_mcp),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                DsTextField(
                    value = headersText,
                    onValueChange = { headersText = it },
                    label = stringResource(R.string.settings_dialog_http_headers_header_value_per_line),
                    placeholder = stringResource(R.string.settings_dialog_x_goog_api_key_aq_ab8rn6_authorization),
                    supportingText = stringResource(R.string.settings_dialog_set_custom_headers_like_api_keys_or),
                    singleLine = false,
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (validationError != null) {
                DsHintBanner(
                    text = validationError.orEmpty(),
                    icon = DsRoundedIcons.Error,
                    tone = DsStatusTone.DANGER
                )
            }
        }
    }
}


/** Official browser + authorization-code flow; credentials stay with AGY. */
@Composable
private fun HubMcpOAuthPanel(server: ai.antigem.domain.model.McpServerState, refresh: () -> Unit) {
    val service = ai.antigem.data.remote.services.AgyMcpService.instance
    val scope = rememberCoroutineScope()
    val browser = androidx.compose.ui.platform.LocalUriHandler.current
    var attempt by remember(server.name) { mutableStateOf<ai.antigem.data.remote.services.AgyMcpService.OAuthAttempt?>(null) }
    var code by remember(server.name) { mutableStateOf("") }
    val pageOperation = rememberSettingsOperation(server.name)
    val busy by pageOperation.busy
    var error by remember(server.name) { mutableStateOf<String?>(null) }
    if (server.hasAuthToken) Text("原生服务报告已授权", style = AntiGemDesign.typography.rowSubtitle)
    if (server.needsPluginSignIn) {
        Text(
            text = "该服务器需要原生插件登录，请通过插件管理或官方终端完成。",
            style = AntiGemDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    if (server.oauthAvailable && !server.needsPluginSignIn && attempt == null) {
        DsButton(text = "浏览器授权", kind = DsButtonKind.SECONDARY, modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
            pageOperation.launch(scope, onStart = { error = null }) {
                try {
                    val challenge = service.prepareOAuth(server.name).getOrThrow()
                    attempt = challenge
                    browser.openUri(challenge.authUrl)
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { attempt = null; error = "无法打开原生授权，请刷新服务器。" }
            }
        })
    }
    attempt?.let { challenge ->
        Text("在官方授权页面复制授权码，粘贴后提交给当前 AGY 服务。", style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        DsTextField(value = code, onValueChange = { code = it.take(4096) }, label = "授权码",
            singleLine = true,
                placeholder = "粘贴 OAuth 授权码",
                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
        DsActionGroup(actions = listOf(
            DsAction("取消", { code = ""; attempt = null }, DsButtonKind.TEXT, enabled = !busy),
            DsAction("提交", {
                if (!busy && code.isNotBlank()) {
                    val submitted = code
                    pageOperation.launch(scope, onStart = { code = ""; attempt = null; error = null }) {
                        try { service.completeOAuth(challenge, submitted).getOrThrow(); refresh() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { error = "授权未获确认，请刷新状态后重新授权。" }
                    }
                }
            }, DsButtonKind.PRIMARY, enabled = !busy && code.isNotBlank())
        ))
    }
    if (busy) DsLoadingRow(label = "等待原生授权结果…")
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
}
