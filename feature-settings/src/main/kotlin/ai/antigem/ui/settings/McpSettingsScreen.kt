@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * Settings → Antigravity → MCP Servers: self-contained slice backed directly by
 * [ai.antigem.data.agent.agy.AgyMcpManager].
 */
@Composable
internal fun McpSettingsScreen(
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    cardBg: Color,
    cardBorder: BorderStroke,
    onOpenRea: () -> Unit,
    onOpenReaGroups: () -> Unit
) {
    val mcpServers by mcpManager.mcpServers.collectAsState()
    val isMcpLoading by mcpManager.isMcpLoading.collectAsState()
    val isMcpRefreshing by mcpManager.isMcpRefreshing.collectAsState()
    val refreshingMcpServer by mcpManager.refreshingMcpServer.collectAsState()
    val mcpErrorMessage by mcpManager.mcpErrorMessage.collectAsState()
    val mcpStatusMessage by mcpManager.mcpStatusMessage.collectAsState()
    val availableCascadePlugins by mcpManager.availableCascadePlugins.collectAsState()
    val isCascadePluginsLoading by mcpManager.isCascadePluginsLoading.collectAsState()
    val installingCascadePluginId by mcpManager.installingCascadePluginId.collectAsState()

    McpSubScreen(
        mcpServers = mcpServers,
        isLoading = isMcpLoading,
        isRefreshing = isMcpRefreshing,
        refreshingServerName = refreshingMcpServer,
        errorMessage = mcpErrorMessage,
        statusMessage = mcpStatusMessage,
        onClearStatus = { mcpManager.clearMcpStatus() },
        cardBg = cardBg,
        cardBorder = cardBorder,
        onRefreshAll = { mcpManager.refreshMcpServers() },
        onRefreshServer = { name -> mcpManager.refreshMcpServers(name) },
        onToggleServer = { name, enabled -> mcpManager.toggleMcpServer(name, enabled) },
        onSaveServer = { spec, rawJson -> mcpManager.saveMcpServer(spec, rawJson) },
        onDeleteServer = { name -> mcpManager.deleteMcpServer(name) },
        availableCascadePlugins = availableCascadePlugins,
        isCascadePluginsLoading = isCascadePluginsLoading,
        installingCascadePluginId = installingCascadePluginId,
        onSearchCascadePlugins = { q -> mcpManager.loadAvailableCascadePlugins(q) },
        onInstallCascadePlugin = { p -> mcpManager.installCascadeMcpPlugin(p) },
        onOpenRea = onOpenRea,
        onOpenReaGroups = onOpenReaGroups
    )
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
        cardBorder = cardBorder
    )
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
    Surface(
        shape = RoundedCornerShape(AntiGemDesign.radii.md),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, if (added) accent.copy(alpha = 0.45f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        modifier = modifier.clip(RoundedCornerShape(AntiGemDesign.radii.md)).clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(34.dp).clip(RoundedCornerShape(9.dp)).background(accent.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(19.dp))
            }
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        name,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (added) {
                        Spacer(Modifier.width(4.dp))
                        Icon(Icons.Filled.CheckCircle, contentDescription = stringResource(R.string.settings_dialog_added), tint = QuotaGreen, modifier = Modifier.size(13.dp))
                    }
                }
                Text(
                    if (added) addedLabel else subtitle,
                    fontSize = 10.5.sp,
                    lineHeight = 13.sp,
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
    onClearStatus: () -> Unit = {},
    cardBg: Color,
    @Suppress("UNUSED_PARAMETER") cardBorder: BorderStroke,
    onRefreshAll: () -> Unit,
    onRefreshServer: (String) -> Unit,
    onToggleServer: (String, Boolean) -> Unit,
    onSaveServer: (ai.antigem.domain.model.McpServerSpec, String?) -> Unit,
    onDeleteServer: (String) -> Unit,
    availableCascadePlugins: List<ai.antigem.data.remote.dto.AvailableCascadePluginDto> = emptyList(),
    isCascadePluginsLoading: Boolean = false,
    installingCascadePluginId: String? = null,
    onSearchCascadePlugins: (String) -> Unit = {},
    onInstallCascadePlugin: (ai.antigem.data.remote.dto.AvailableCascadePluginDto) -> Unit = {},
    onOpenRea: () -> Unit = {},
    onOpenReaGroups: () -> Unit = {}
) {
    var showDialog by remember { mutableStateOf(false) }
    var chooseWebViewExtension by remember { mutableStateOf(false) }
    var showReaDialog by remember { mutableStateOf(false) }
    var showCascadeCatalogDialog by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var serverToEdit by remember { mutableStateOf<ai.antigem.domain.model.McpServerSpec?>(null) }
    var serverToDelete by remember { mutableStateOf<String?>(null) }
    var expandedTools by remember { mutableStateOf(setOf<String>()) }
    var expandedErrors by remember { mutableStateOf(setOf<String>()) }

    LaunchedEffect(statusMessage) {
        if (!statusMessage.isNullOrBlank()) {
            delay(3500)
            onClearStatus()
        }
    }

    LaunchedEffect(Unit) {
        if (mcpServers.isEmpty()) {
            onRefreshAll()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .bouncyVerticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp)
                .padding(bottom = 68.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!errorMessage.isNullOrBlank() && mcpServers.isNotEmpty()) {
                DsHintBanner(
                    text = errorMessage,
                    icon = Icons.Outlined.WarningAmber,
                    tone = DsStatusTone.DANGER,
                    actionLabel = stringResource(R.string.browser_screen_dismiss),
                    onAction = onClearStatus
                )
            }

            // Summary & actions card
            DsGroupedCard(containerColor = cardBg) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            modifier = Modifier.size(36.dp).clip(RoundedCornerShape(8.dp)).background(AppColors.primary.copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Outlined.Extension, null, tint = AppColors.primary, modifier = Modifier.size(20.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.settings_dialog_model_context_protocol_mcp),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.settings_dialog_global_config_gemini_config_mcp_config_json),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val isRefreshingAll = isRefreshing && refreshingServerName == null
                        DsButton(
                            text = if (isRefreshingAll) stringResource(R.string.settings_dialog_testing_all) else stringResource(R.string.settings_dialog_test_refresh),
                            kind = DsButtonKind.OUTLINE,
                            enabled = !isRefreshing && !isLoading,
                            loading = isRefreshingAll,
                            leadingIcon = Icons.Default.Refresh,
                            modifier = Modifier.weight(1f),
                            minHeight = 40.dp,
                            onClick = onRefreshAll
                        )
                        DsButton(
                            text = stringResource(R.string.settings_dialog_add_server),
                            leadingIcon = Icons.Default.Add,
                            modifier = Modifier.weight(1f),
                            minHeight = 40.dp,
                            onClick = {
                                serverToEdit = null
                                showDialog = true
                            }
                        )
                    }

                    DsButton(
                        text = stringResource(R.string.settings_dialog_browse_mcp_catalog_marketplace_1_click),
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = Icons.Outlined.Storefront,
                        modifier = Modifier.fillMaxWidth(),
                        minHeight = 40.dp,
                        onClick = { showCascadeCatalogDialog = true }
                    )
                }
            }

            // Quick presets
            Text(
                text = stringResource(R.string.settings_dialog_quick_presets_templates),
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            run {
                val context = LocalContext.current
                val deviceId = remember(context) {
                    try {
                        android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: ""
                    } catch (_: Exception) { "" }
                }
                val extensionManager = remember { ai.antigem.ui.browser.BrowserExtensionManager.instance }
                if (chooseWebViewExtension) WebViewExtensionMcpPicker(onDismiss = { chooseWebViewExtension = false }) { extension ->
                    serverToEdit = ai.antigem.domain.model.McpServerSpec(
                        serverName = extensionManager.mcpServerName(extension.id),
                        serverUrl = extensionManager.mcpUrl(extension.id),
                        headers = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
                    )
                    chooseWebViewExtension = false
                    showDialog = true
                }
                val bridge = ai.antigem.data.remote.AndroidLocalBridgeServer
                val local = "http://127.0.0.1:${bridge.DEFAULT_PORT}"
                val deviceHeaders = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
                fun localSpec(name: String, path: String) =
                    ai.antigem.domain.model.McpServerSpec(serverName = name, serverUrl = "$local$path", headers = deviceHeaders)
                fun existing(spec: ai.antigem.domain.model.McpServerSpec) = mcpServers.firstOrNull {
                    it.name == spec.serverName || (bridge.isDeveloperMcpName(spec.serverName) && bridge.isDeveloperMcpName(it.name))
                }
                val presets = listOf(
                    McpPreset("自定义插件 MCP", "选择一个已安装的插件", Icons.Outlined.Extension, AppColors.primary, null),
                    McpPreset("插件开发者", "构建并测试 Agclio 插件", Icons.Outlined.DeveloperMode, AppColors.accentAlt,
                        localSpec(bridge.DEVELOPER_MCP_NAME, "/extension_developer")),
                    McpPreset("小程序开发者", "构建、测试并签名小程序", Icons.Outlined.Apps, AppColors.info,
                        localSpec(bridge.MINI_APP_DEVELOPER_MCP_NAME, "/mini_app_developer")),
                    McpPreset("浏览器", "控制应用内浏览器", Icons.Outlined.Language, AppColors.info, localSpec("browser_mcp", "/browser")),
                    McpPreset("终端", "在终端中运行命令", Icons.Outlined.Terminal, QuotaGreen, localSpec("terminal_mcp", "/terminal")),
                    McpPreset("Android", "点击、输入并读取这台手机", Icons.Outlined.PhoneAndroid, AppColors.accentTeal,
                        localSpec(bridge.ANDROID_AUTOMATION_MCP_NAME, "/android")),
                    McpPreset("笔记与待办", "读取并编辑你的笔记", Icons.Outlined.EditNote, AppColors.warning, localSpec(bridge.NOTES_MCP_NAME, "/notes")),
                    McpPreset("主题", "创建并切换应用主题", Icons.Outlined.Palette, AppColors.accentAlt, localSpec(bridge.THEME_MCP_NAME, "/theme")),
                    McpPreset("Stitch", "Google Stitch UI 设计 · API key", Icons.Outlined.Palette, AppColors.accentPink,
                        ai.antigem.domain.model.McpServerSpec(serverName = "stitch", serverUrl = "https://stitch.googleapis.com/mcp", headers = mapOf("X-Goog-Api-Key" to ""))),
                    McpPreset("REA", "逆向工程 · APK 与原生", Icons.Outlined.BugReport, AppColors.accentPink, null,
                        onClick = { showReaDialog = true },
                        added = mcpServers.any { it.spec?.serverUrl.isNullOrBlank() && ai.antigem.data.rea.ReaManager.isReaCommand(it.spec?.command) })
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    presets.chunked(2).forEach { row ->
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { p ->
                                val found = p.spec?.let { existing(it) }
                                McpPresetTile(p.name, p.subtitle, p.icon, p.accent, added = found != null || p.added, modifier = Modifier.weight(1f).fillMaxHeight()) {
                                    if (p.onClick != null) {
                                        p.onClick.invoke()
                                    } else if (p.spec == null) {
                                        chooseWebViewExtension = true
                                    } else {
                                        serverToEdit = found?.spec ?: p.spec
                                        showDialog = true
                                    }
                                }
                            }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }

            // Server list header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.settings_dialog_configured_servers, mcpServers.size.toString()),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (mcpServers.isNotEmpty()) {
                    val totalTools = mcpServers.sumOf { it.tools.size }
                    Text(
                        text = stringResource(R.string.settings_dialog_tools_available, totalTools.toString()),
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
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
                    DsGroupedCard(containerColor = cardBg) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            DsHintBanner(
                                text = "${stringResource(R.string.settings_dialog_unable_to_load_mcp_servers)}\n$errorMessage",
                                icon = Icons.Outlined.CloudOff,
                                tone = DsStatusTone.DANGER
                            )
                            Hint(stringResource(R.string.settings_dialog_could_not_retrieve_mcp_server_states_ensure))
                            DsButton(
                                text = stringResource(R.string.settings_dialog_retry_connection),
                                kind = DsButtonKind.OUTLINE,
                                leadingIcon = Icons.Default.Refresh,
                                onClick = onRefreshAll
                            )
                        }
                    }
                } else {
                    DsGroupedCard(containerColor = cardBg) {
                        DsEmptyState(
                            icon = Icons.Outlined.Extension,
                            title = stringResource(R.string.settings_dialog_no_mcp_servers_configured),
                            subtitle = stringResource(R.string.settings_dialog_add_an_mcp_server_to_connect_sqlite)
                        )
                    }
                }
            }

            // Server Cards
            mcpServers.forEach { server ->
                val isExpanded = expandedTools.contains(server.name)
                val isErrorExpanded = expandedErrors.contains(server.name)
                val isSse = server.spec?.serverUrl?.isNotBlank() == true

                val statusTone = when {
                    !server.isEnabled -> DsStatusTone.NEUTRAL
                    server.status.contains("RUNNING", ignoreCase = true) || server.status.contains("OK", ignoreCase = true) || server.tools.isNotEmpty() -> DsStatusTone.SUCCESS
                    server.status.contains("ERROR", ignoreCase = true) || !server.error.isNullOrBlank() -> DsStatusTone.DANGER
                    else -> DsStatusTone.WARNING
                }
                val statusLabel = when {
                    !server.isEnabled -> "已停用"
                    server.status.contains("RUNNING", ignoreCase = true) || server.status.contains("OK", ignoreCase = true) || server.tools.isNotEmpty() -> "就绪"
                    server.status.contains("ERROR", ignoreCase = true) || !server.error.isNullOrBlank() -> "错误"
                    else -> when (server.status.removePrefix("MCP_SERVER_STATUS_").uppercase()) {
                        "RUNNING" -> "运行中"
                        "STARTING" -> "启动中"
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

                DsGroupedCard(containerColor = cardBg) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isSse) AppColors.info.copy(alpha = 0.12f) else AppColors.accentAlt.copy(alpha = 0.12f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Extension,
                                    contentDescription = null,
                                    tint = if (isSse) AppColors.info else AppColors.accentAlt,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(server.name, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    DsStatusPill(label = if (isSse) "SSE" else stringResource(R.string.claude_settings_screen_stdio), tone = DsStatusTone.NEUTRAL)
                                    DsStatusPill(label = statusLabel, tone = statusTone)
                                }
                            }
                            DsSwitch(
                                checked = server.isEnabled,
                                onCheckedChange = { onToggleServer(server.name, it) }
                            )
                        }

                        val cmdText = if (isSse) {
                            server.spec?.serverUrl ?: ""
                        } else {
                            val baseCmd = server.spec?.command ?: ""
                            val argsJoined = server.spec?.args?.joinToString(" ") ?: ""
                            "$baseCmd $argsJoined".trim()
                        }
                        if (cmdText.isNotBlank()) {
                            Mono(if (isSse) stringResource(R.string.claude_settings_screen_url, cmdText) else "> $cmdText")
                        }

                        if (isSse && !server.spec?.headers.isNullOrEmpty()) {
                            Text(
                                text = stringResource(R.string.settings_dialog_headers, server.spec!!.headers.keys.joinToString(", ")),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = AppColors.info
                            )
                        } else if (!isSse && !server.spec?.cwd.isNullOrBlank()) {
                            Text(
                                text = stringResource(R.string.settings_dialog_cwd, server.spec!!.cwd),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (!server.error.isNullOrBlank()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
                                    icon = Icons.Outlined.WarningAmber,
                                    tone = DsStatusTone.DANGER
                                )
                            }
                        }

                        if (server.tools.isNotEmpty()) {
                            Column {
                                DsDisclosureHeader(
                                    title = stringResource(R.string.settings_dialog_discovered_tool, server.tools.size.toString(), if (server.tools.size > 1) "s" else ""),
                                    expanded = isExpanded,
                                    onToggle = {
                                        expandedTools = if (isExpanded) expandedTools - server.name else expandedTools + server.name
                                    },
                                    compact = true
                                )
                                DsExpandableContent(expanded = isExpanded) {
                                    Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                                        DsHairlineDivider(Modifier.padding(vertical = 4.dp))
                                        server.tools.forEach { tool ->
                                            Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                                Text(tool.name, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = AppColors.primary)
                                                if (tool.description.isNotBlank()) {
                                                    Text(tool.description, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val isThisRefreshing = isRefreshing && (refreshingServerName == server.name)
                            DsButton(
                                text = if (isThisRefreshing) stringResource(R.string.settings_dialog_testing) else stringResource(R.string.agent_sheet_ui_refresh),
                                kind = DsButtonKind.TEXT,
                                enabled = !isRefreshing && !isLoading,
                                loading = isThisRefreshing,
                                leadingIcon = Icons.Default.Refresh,
                                minHeight = 34.dp,
                                onClick = { onRefreshServer(server.name) }
                            )
                            DsButton(
                                text = stringResource(R.string.chat_screen_edit),
                                kind = DsButtonKind.TEXT,
                                leadingIcon = Icons.Default.Edit,
                                minHeight = 34.dp,
                                onClick = {
                                    serverToEdit = server.spec ?: ai.antigem.domain.model.McpServerSpec(serverName = server.name)
                                    showDialog = true
                                }
                            )
                            DsButton(
                                text = stringResource(R.string.browser_screen_remove),
                                kind = DsButtonKind.TEXT,
                                contentColor = MaterialTheme.colorScheme.error,
                                leadingIcon = Icons.Default.Delete,
                                minHeight = 34.dp,
                                onClick = { serverToDelete = server.name }
                            )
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

        AnimatedVisibility(
            visible = !statusMessage.isNullOrBlank(),
            enter = slideInVertically(initialOffsetY = { it / 2 }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            DsHintBanner(
                text = statusMessage.orEmpty(),
                icon = Icons.Outlined.CheckCircle,
                tone = DsStatusTone.SUCCESS,
                actionLabel = stringResource(R.string.browser_screen_dismiss),
                onAction = onClearStatus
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

    if (showReaDialog) {
        val reaServers = mcpServers.mapNotNull { srv ->
            srv.spec?.takeIf { it.serverUrl.isBlank() && ai.antigem.data.rea.ReaManager.isReaCommand(it.command) }?.let { srv.name to it }
        }.toMap()
        ReaServerDialog(
            agent = "Antigravity",
            existing = reaServers.mapValues { it.value.env },
            takenNames = mcpServers.map { it.name }.toSet(),
            canReplace = true,
            onDismiss = { showReaDialog = false },
            onSave = { name, env ->
                val base = reaServers[name] ?: ai.antigem.domain.model.McpServerSpec(serverName = name)
                onSaveServer(base.copy(serverName = name, command = ai.antigem.data.rea.ReaManager.LAUNCHER, args = emptyList(), env = env), null)
                showReaDialog = false
            },
            onOpenRea = { showReaDialog = false; onOpenRea() },
            onOpenGroups = { showReaDialog = false; onOpenReaGroups() }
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

    if (showCascadeCatalogDialog) {
        CascadeMcpCatalogDialog(
            availablePlugins = availableCascadePlugins,
            isLoading = isCascadePluginsLoading,
            installingPluginId = installingCascadePluginId,
            existingServers = mcpServers,
            onSearch = onSearchCascadePlugins,
            onInstallPlugin = onInstallCascadePlugin,
            onDismiss = { showCascadeCatalogDialog = false }
        )
    }

    if (showGuide) {
        FeatureGuideDialog(title = "MCP 使用指南", onDismiss = { showGuide = false }) {
            DsGroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("传输方式", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Hint("• Stdio（本地命令）：在当前运行环境（内置 Termux、Ubuntu chroot 或远程服务器）中拉起子进程并通过标准输入输出通信，例如 npx、python3、rea-mcp。")
                    Hint("• SSE / HTTP（远程或本机桥接）：通过 URL 与可选 HTTP 请求头（如 API Key、X-Device-Id）连接服务端。")
                }
            }
            DsGroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("配置文件与排查", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Mono("~/.gemini/antigravity/mcp_config.json")
                    Hint("• 停用开关可暂时屏蔽某个服务器而保留配置；修改后可点击「测试并刷新」立即重载工具列表。")
                    Hint("• 若提示无法加载或连接失败，请确认本地 IDE 桥接 / AGY Hub 处于在线状态，并检查 Stdio 命令是否在当前运行环境的 PATH 中可用。")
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

    DsConfirmDialog(
        title = if (initialSpec != null && initialSpec.serverName.isNotBlank()) stringResource(R.string.settings_dialog_edit_mcp_server) else stringResource(R.string.settings_dialog_add_mcp_server),
        confirmLabel = stringResource(R.string.claude_providers_page_save),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = {
            val cleanName = name.trim()
            if (cleanName.isBlank()) {
                validationError = context.getString(R.string.review_ui_mcp_server_name_required)
                return@DsConfirmDialog
            }

            if (mode == McpEditMode.RAW) {
                try {
                    val sObj = org.json.JSONObject(rawJsonText)
                    val sUrl = sObj.optString("serverUrl", "").trim()
                    val sCmd = sObj.optString("command", "").trim()
                    if (sUrl.isBlank() && sCmd.isBlank()) {
                        validationError = "JSON 必须指定 'command' 或 'serverUrl'"
                        return@DsConfirmDialog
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
                    return@DsConfirmDialog
                }
            } else if (mode == McpEditMode.STDIO) {
                val cleanCmd = command.trim()
                if (cleanCmd.isBlank()) {
                    validationError = context.getString(R.string.review_ui_mcp_command_required)
                    return@DsConfirmDialog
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
                    return@DsConfirmDialog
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
        onDismiss = onDismiss
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            DsSlidingSelector(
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
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    DsButton(
                        text = stringResource(R.string.settings_dialog_format),
                        kind = DsButtonKind.TEXT,
                        minHeight = 32.dp,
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
                    icon = Icons.Outlined.ErrorOutline,
                    tone = DsStatusTone.DANGER
                )
            }
        }
    }
}
