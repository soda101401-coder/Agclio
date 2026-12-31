@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.agent.agy.disabledByAdmin
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.QuotaGreen
import com.agclio.ui.components.bouncyVerticalScroll
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsActivityIndicator
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsKeyValueItem
import com.agclio.ui.designsystem.DsKeyValueCard
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsLoadingState
import com.agclio.ui.designsystem.DsRefreshStatusBanner
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

private data class McpPreset(
    val name: String,
    val icon: ImageVector,
    val accent: Color,
    val spec: com.agclio.domain.model.McpServerSpec?,
    val onClick: (() -> Unit)? = null,
    val added: Boolean = false,
    val subtitle: String? = null
)

@Composable
private fun mcpServerStatusTone(server: com.agclio.domain.model.McpServerState): DsStatusTone = when {
    !server.isEnabled || server.status.removePrefix("MCP_SERVER_STATUS_").uppercase() == "UNKNOWN" -> DsStatusTone.NEUTRAL
    server.status.removePrefix("MCP_SERVER_STATUS_").uppercase() in setOf("READY", "RUNNING", "OK", "CONNECTED") -> DsStatusTone.SUCCESS
    server.status.contains("ERROR", ignoreCase = true) || !server.error.isNullOrBlank() -> DsStatusTone.DANGER
    else -> DsStatusTone.WARNING
}

@Composable
private fun mcpServerStatusLabel(server: com.agclio.domain.model.McpServerState): String = when {
    server.disabledByAdmin -> stringResource(R.string.ordinary_mcp_status_admin_disabled)
    !server.isEnabled -> stringResource(R.string.ordinary_mcp_status_disabled)
    server.status.removePrefix("MCP_SERVER_STATUS_").uppercase() in setOf("READY", "RUNNING", "OK", "CONNECTED") -> stringResource(R.string.ordinary_mcp_status_ready)
    server.status.contains("ERROR", ignoreCase = true) || !server.error.isNullOrBlank() -> stringResource(R.string.ordinary_mcp_status_error)
    else -> when (server.status.removePrefix("MCP_SERVER_STATUS_").uppercase()) {
        "RUNNING" -> stringResource(R.string.ordinary_mcp_status_running)
        "STARTING", "PENDING" -> stringResource(R.string.ordinary_mcp_status_starting)
        "DISABLED_BY_ADMIN" -> stringResource(R.string.ordinary_mcp_status_admin_disabled)
        "STOPPED" -> stringResource(R.string.ordinary_mcp_status_stopped)
        "CONNECTED" -> stringResource(R.string.ordinary_mcp_status_connected)
        "CONNECTING" -> stringResource(R.string.ordinary_mcp_status_connecting)
        "UNKNOWN" -> stringResource(R.string.ordinary_mcp_status_unknown)
        "OK" -> stringResource(R.string.ordinary_mcp_status_ready)
        "ERROR" -> stringResource(R.string.ordinary_mcp_status_error)
        "FAILED" -> stringResource(R.string.ordinary_mcp_status_failed)
        else -> server.status.removePrefix("MCP_SERVER_STATUS_")
    }
}

@Composable
internal fun McpSubScreen(
    mcpServers: List<com.agclio.domain.model.McpServerState>,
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
    onSaveServer: (com.agclio.domain.model.McpServerSpec, String?) -> Unit,
    onDeleteServer: (String) -> Unit,
    availableCascadePlugins: List<com.agclio.data.remote.dto.AvailableCascadePluginDto> = emptyList(),
    isCascadePluginsLoading: Boolean = false,
    cascadePluginsError: String? = null,
    installingCascadePluginId: String? = null,
    onSearchCascadePlugins: (String) -> Unit = {},
    onInstallCascadePlugin: (com.agclio.data.remote.dto.AvailableCascadePluginDto) -> Unit = {}
) {
    var showDialog by remember { mutableStateOf(false) }
    var showCascadeCatalogDialog by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var showPresets by remember { mutableStateOf(false) }
    var showNativeTemplates by remember { mutableStateOf(false) }
    var selectedServerName by remember { mutableStateOf<String?>(null) }
    var serverToEdit by remember { mutableStateOf<com.agclio.domain.model.McpServerSpec?>(null) }
    var serverToDelete by remember { mutableStateOf<String?>(null) }
    val visibleServers = remember(mcpServers) {
        mcpServers.filterNot { server ->
            com.agclio.data.agent.extensions.isAppManagedBuiltinMcp(
                server.name,
                server.spec?.serverUrl.orEmpty(),
                headers = server.spec?.headers.orEmpty(),
            )
        }
    }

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
                .padding(top = LocalPageHeaderHeight.current)
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            nativeStateNotice?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp)) }
            if (!errorMessage.isNullOrBlank() && visibleServers.isNotEmpty()) {
                DsHintBanner(
                    text = errorMessage,
                    icon = DsRoundedIcons.Warning,
                    tone = DsStatusTone.DANGER,
                    actionLabel = stringResource(R.string.browser_screen_dismiss),
                    onAction = onClearStatus
                )
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.settings_dialog_configured_servers, visibleServers.size.toString()),
                    style = AgclioDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsIconButton(icon = DsRoundedIcons.Add,
                    label = stringResource(R.string.settings_dialog_add_server),
                    onClick = { serverToEdit = null; showDialog = true })
            }
            // Empty / Error / Loading state
            if (visibleServers.isEmpty()) {
                if (isLoading) {
                    DsGroupedCard(
                        containerColor = cardBg,
                        contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding)
                    ) {
                        DsLoadingState(label = stringResource(R.string.settings_dialog_loading_mcp_servers))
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
                        title = stringResource(R.string.ordinary_mcp_servers_unconfirmed),
                        subtitle = stringResource(R.string.ordinary_mcp_refresh_to_verify),
                        kind = com.agclio.ui.designsystem.DsEmptyStateKind.INLINE
                    )
                } else {
                    DsGroupedCard(
                        containerColor = cardBg,
                        contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding)
                    ) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Mcp,
                            title = stringResource(R.string.settings_dialog_no_mcp_servers_configured),
                            subtitle = null
                        )
                    }
                }
            } else {
                DsRefreshStatusBanner(
                    visible = isRefreshing,
                    label = stringResource(R.string.settings_dialog_loading_mcp_servers),
                )
                // Slim server list rows: <= 2 lines (name + 1-line transport/status) + 1 right control (Switch).
                // Raw command/URL, errors, OAuth panel, tools, and edit/delete actions live in the detail sheet.
                DsSettingsGroup(visibleServers.size, containerColor = cardBg) { index ->
                    val server = visibleServers[index]
                    val isSse = server.spec?.serverUrl?.isNotBlank() == true
                    val transportLabel = if (isSse) "HTTP" else stringResource(R.string.claude_settings_screen_stdio)
                    val statusLabel = mcpServerStatusLabel(server)
                    val summary = listOfNotNull(
                        transportLabel,
                        statusLabel.takeIf { server.isEnabled || server.disabledByAdmin },
                        server.tools.takeIf { it.isNotEmpty() }?.let {
                            stringResource(R.string.ordinary_mcp_tool_count, it.size)
                        },
                        if (!server.error.isNullOrBlank() && server.isEnabled) {
                            stringResource(R.string.settings_dialog_connection_issue)
                        } else null
                    ).distinct().joinToString(" · ")

                    DsSettingsRow(
                        title = server.name,
                        subtitle = summary,
                        trailing = {
                            DsSwitch(
                                checked = server.isEnabled,
                                onCheckedChange = { onToggleServer(server.name, it) }
                            )
                        },
                        onClick = { selectedServerName = server.name }
                    )
                }
            }

            DsSettingsGroup(3, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
                when (index) {
                    0 -> DsSettingsRow(title = stringResource(R.string.ordinary_mcp_native_templates), icon = DsRoundedIcons.Store,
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
                val bridge = com.agclio.data.remote.AndroidLocalBridgeServer
                val local = "http://127.0.0.1:${bridge.instance.listeningPort() ?: bridge.instance.boundPort}"
                val deviceHeaders = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
                fun localSpec(name: String, path: String) =
                    com.agclio.domain.model.McpServerSpec(serverName = name, serverUrl = "$local$path", headers = deviceHeaders)
                fun existing(spec: com.agclio.domain.model.McpServerSpec) = mcpServers.firstOrNull {
                    it.name == spec.serverName
                }
                val presets = listOf(
                    McpPreset(stringResource(R.string.shared_mcp_terminal), DsRoundedIcons.Terminal, QuotaGreen, localSpec("terminal_mcp", "/terminal")),
                    McpPreset(stringResource(R.string.shared_mcp_theme), DsRoundedIcons.Palette, AppColors.accentAlt, localSpec(bridge.THEME_MCP_NAME, "/theme")),
                    McpPreset("Stitch", DsRoundedIcons.Palette, AppColors.accentPink,
                        com.agclio.domain.model.McpServerSpec(serverName = "stitch", serverUrl = "https://stitch.googleapis.com/mcp", headers = mapOf("X-Goog-Api-Key" to "")))
                )
                if (showPresets) {
                    FeatureGuideDialog(title = stringResource(R.string.agclio_agent_mcp_presets), onDismiss = { showPresets = false }) {
                        DsSettingsGroup(presets.size, dividerStartIndent = 54.dp) { index ->
                            val p = presets[index]
                            val found = p.spec?.let { existing(it) }
                            DsSettingsRow(title = p.name, icon = p.icon, subtitle = p.subtitle,
                                enabled = p.spec != null || p.onClick != null,
                                trailing = {
                                    if (found != null || p.added) com.agclio.ui.designsystem.DsSelectionCheck()
                                    else Icon(DsRoundedIcons.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                },
                                onClick = {
                                    showPresets = false
                                    if (p.onClick != null) p.onClick.invoke()
                                    else if (p.spec != null) {
                                        if (p.spec.serverUrl.startsWith("http://127.0.0.1:")) bridge.instance.start(context)
                                        serverToEdit = found?.spec ?: p.spec
                                        showDialog = true
                                    }
                                })
                        }
                    }
                }
            }

            FeatureGuideRow(
                title = stringResource(R.string.ordinary_mcp_guide),
                subtitle = stringResource(R.string.ordinary_mcp_guide_summary),
                onClick = { showGuide = true }
            )
        }
    }

    val detailServer = selectedServerName?.let { target -> visibleServers.firstOrNull { it.name == target } }
    if (detailServer != null) {
        McpServerDetailSheet(
            server = detailServer,
            isLoading = isLoading,
            isRefreshing = isRefreshing,
            isThisRefreshing = isRefreshing && (refreshingServerName == detailServer.name),
            onRefreshAll = onRefreshAll,
            onRefreshServer = { onRefreshServer(detailServer.name) },
            onEdit = {
                selectedServerName = null
                serverToEdit = detailServer.spec ?: com.agclio.domain.model.McpServerSpec(serverName = detailServer.name)
                showDialog = true
            },
            onDelete = {
                selectedServerName = null
                serverToDelete = detailServer.name
            },
            onDismiss = { selectedServerName = null }
        )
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
        FeatureGuideDialog(title = stringResource(R.string.ordinary_mcp_guide), onDismiss = { showGuide = false }) {
            SettingsSection(title = stringResource(R.string.ordinary_mcp_transport)) {
                DsGroupedCard(
                    contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Hint(stringResource(R.string.ordinary_mcp_stdio_hint))
                    Hint(stringResource(R.string.ordinary_mcp_http_hint))
                }
            }
            SettingsSection(title = stringResource(R.string.ordinary_mcp_config_help)) {
                DsGroupedCard(
                    contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Mono("~/.gemini/antigravity/mcp_config.json")
                    Hint(stringResource(R.string.ordinary_mcp_refresh_hint))
                    Hint(stringResource(R.string.ordinary_mcp_connection_hint))
                }
            }
        }
    }
}

@Composable
private fun McpServerDetailSheet(
    server: com.agclio.domain.model.McpServerState,
    isLoading: Boolean,
    isRefreshing: Boolean,
    isThisRefreshing: Boolean,
    onRefreshAll: () -> Unit,
    onRefreshServer: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    val isSse = server.spec?.serverUrl?.isNotBlank() == true
    val transportLabel = if (isSse) "HTTP" else stringResource(R.string.claude_settings_screen_stdio)
    val cmdText = if (isSse) {
        server.spec?.serverUrl.orEmpty()
    } else {
        val baseCmd = server.spec?.command.orEmpty()
        val argsJoined = server.spec?.args?.joinToString(" ").orEmpty()
        "$baseCmd $argsJoined".trim()
    }
    val statusTone = mcpServerStatusTone(server)
    val statusLabel = mcpServerStatusLabel(server)
    var showDiscoveredTools by remember(server.name) { mutableStateOf(false) }
    val oauthContent = hubMcpOAuthContent(server, onRefreshAll)
    val toolsTitle = stringResource(
        R.string.settings_dialog_discovered_tool,
        server.tools.size.toString(),
        if (server.tools.size > 1) "s" else ""
    )

    DsBottomSheet(onDismiss = onDismiss, dismissible = !showDiscoveredTools) {
        BackHandler(enabled = showDiscoveredTools) { showDiscoveredTools = false }
        DsMorphingContent(
            targetState = showDiscoveredTools,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, to -> if (to) 1 else -1 },
            label = "mcp_server_detail_route"
        ) { toolsVisible ->
            Column(
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = SettingsDesign.PageGutter)
                    .padding(bottom = SettingsDesign.PageGutter),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                DsSheetHeader(
                    title = if (toolsVisible) toolsTitle else server.name,
                    leading = if (toolsVisible) {
                        {
                            DsTopBarIconButton(
                                icon = DsRoundedIcons.Back,
                                contentDescription = stringResource(R.string.agent_approval_panel_back),
                                onClick = { showDiscoveredTools = false }
                            )
                        }
                    } else null,
                    actions = if (toolsVisible) null else ({
                        DsStatusPill(label = statusLabel, tone = statusTone)
                    })
                )
                DsSheetScrollColumn(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                ) {
                    if (toolsVisible) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            server.tools.forEachIndexed { index, tool ->
                                if (index > 0) com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(
                                    horizontal = AgclioDesign.spacing.lg,
                                    vertical = AgclioDesign.spacing.sm
                                ),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
                            ) {
                                Text(
                                    text = tool.name,
                                    style = AgclioDesign.typography.codeInline,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                if (tool.description.isNotBlank()) {
                                    Text(
                                        text = tool.description,
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            }
                        }
                    } else {
                        DsRefreshStatusBanner(
                            visible = isThisRefreshing,
                            label = stringResource(R.string.settings_dialog_testing)
                        )
                        val metaRows = buildList {
                            add(DsKeyValueItem(stringResource(R.string.ordinary_mcp_transport), transportLabel))
                            server.serverVersion?.takeIf { it.isNotBlank() }?.let {
                                add(DsKeyValueItem("Version", "v$it"))
                            }
                            if (cmdText.isNotBlank()) {
                                add(
                                    DsKeyValueItem(
                                        label = if (isSse) "URL" else stringResource(R.string.settings_dialog_command),
                                        value = cmdText,
                                        monospace = true
                                    )
                                )
                            }
                            if (server.toolErrors.isNotEmpty()) {
                                add(
                                    DsKeyValueItem(
                                        label = stringResource(R.string.settings_dialog_connection_issue),
                                        value = stringResource(R.string.ordinary_mcp_tool_errors, server.toolErrors.size)
                                    )
                                )
                            }
                        }

                        DsKeyValueCard(metaRows)
                        if (!server.error.isNullOrBlank()) {
                            DsHintBanner(
                                text = server.error.orEmpty(),
                                icon = DsRoundedIcons.Warning,
                                tone = DsStatusTone.DANGER
                            )
                        }
                        if (server.hasAuthToken || server.needsPluginSignIn || server.oauthAvailable) {
                            oauthContent()
                        }
                        val showRefreshRecovery = statusTone == DsStatusTone.DANGER ||
                            statusTone == DsStatusTone.WARNING || !server.error.isNullOrBlank()
                        val availableActions = buildList {
                            if (server.tools.isNotEmpty()) add(-1)
                            if (showRefreshRecovery) add(0)
                            add(1)
                            add(2)
                        }
                        Column(modifier = Modifier.fillMaxWidth()) {
                            availableActions.forEachIndexed { index, actionId ->
                                if (index > 0) com.agclio.ui.designsystem.DsInsetDivider(startIndent = 54.dp)
                                when (actionId) {
                                -1 -> DsSettingsRow(
                                    title = toolsTitle,
                                    icon = DsRoundedIcons.Mcp,
                                    showChevron = true,
                                    onClick = { showDiscoveredTools = true }
                                )
                                0 -> DsSettingsRow(
                                    title = if (isThisRefreshing) stringResource(R.string.settings_dialog_testing) else stringResource(R.string.agent_sheet_ui_refresh),
                                    icon = DsRoundedIcons.Refresh,
                                    trailing = if (isThisRefreshing) {
                                        { DsActivityIndicator(diameter = 16.dp) }
                                    } else null,
                                    enabled = !isRefreshing && !isLoading,
                                    onClick = onRefreshServer
                                )
                                1 -> DsSettingsRow(
                                    title = stringResource(R.string.chat_screen_edit),
                                    icon = DsRoundedIcons.Edit,
                                    showChevron = true,
                                    onClick = onEdit
                                )
                                else -> DsSettingsRow(
                                    title = stringResource(R.string.browser_screen_remove),
                                    icon = DsRoundedIcons.Delete,
                                    destructive = true,
                                    onClick = onDelete
                                )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Official browser + authorization-code flow; credentials stay with AGY. */
@Composable
private fun hubMcpOAuthContent(
    server: com.agclio.domain.model.McpServerState,
    refresh: () -> Unit,
): @Composable () -> Unit {
    val context = LocalContext.current
    val service = com.agclio.data.remote.services.AgyMcpService.instance
    val scope = rememberCoroutineScope()
    val browser = androidx.compose.ui.platform.LocalUriHandler.current
    var attempt by remember(server.name) { mutableStateOf<com.agclio.data.remote.services.AgyMcpService.OAuthAttempt?>(null) }
    var code by remember(server.name) { mutableStateOf("") }
    val pageOperation = rememberSettingsOperation(server.name)
    val busy by pageOperation.busy
    var error by remember(server.name) { mutableStateOf<String?>(null) }
    return {
        if (server.hasAuthToken) Text(stringResource(R.string.agy_mcp_oauth_confirmed), style = AgclioDesign.typography.rowSubtitle)
        if (server.needsPluginSignIn) {
            Text(
                text = stringResource(R.string.agy_mcp_oauth_plugin_signin),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (server.oauthAvailable && !server.needsPluginSignIn && attempt == null) {
            DsSettingsRow(title = stringResource(R.string.agy_mcp_oauth_open_browser), icon = DsRoundedIcons.External, showChevron = true, enabled = !busy, onClick = {
                pageOperation.launch(scope, onStart = { error = null }) {
                    try {
                        val challenge = service.prepareOAuth(server.name).getOrThrow()
                        attempt = challenge
                        browser.openUri(challenge.authUrl)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { attempt = null; error = context.getString(R.string.agy_mcp_oauth_browser_failed) }
                }
            })
        }
        attempt?.let { challenge ->
            Text(stringResource(R.string.agy_mcp_oauth_instructions), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            DsTextField(value = code, onValueChange = { code = it.take(4096) }, label = stringResource(R.string.agy_mcp_oauth_code),
                singleLine = true,
                placeholder = stringResource(R.string.agy_mcp_oauth_paste_code),
                colors = com.agclio.ui.designsystem.dsTextFieldColors(com.agclio.ui.designsystem.dsGroupedCardColor()))
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = stringResource(R.string.agy_mcp_oauth_submit),
                onSecondary = { code = ""; attempt = null },
                onPrimary = {
                    if (!busy && code.isNotBlank()) {
                        val submitted = code
                        pageOperation.launch(scope, onStart = { code = ""; attempt = null; error = null }) {
                            try { service.completeOAuth(challenge, submitted).getOrThrow(); refresh() }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = context.getString(R.string.agy_mcp_oauth_unconfirmed) }
                        }
                    }
                },
                secondaryEnabled = !busy,
                primaryEnabled = !busy && code.isNotBlank(),
            )
        }
        if (busy) DsLoadingRow(label = stringResource(R.string.agy_mcp_oauth_waiting))
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
    }
}
