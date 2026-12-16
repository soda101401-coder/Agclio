@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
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
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import ai.antigem.theme.AppMotion
import androidx.compose.animation.animateContentSize
import ai.antigem.ui.designsystem.DsSpacedColumn

private data class McpPreset(
    val name: String,
    val icon: ImageVector,
    val accent: Color,
    val spec: ai.antigem.domain.model.McpServerSpec?,
    val onClick: (() -> Unit)? = null,
    val added: Boolean = false,
    val subtitle: String? = null
)

@Composable
internal fun McpSubScreen(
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
                .padding(top = LocalPageHeaderHeight.current)
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            nativeStateNotice?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp)) }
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
                    style = AgclioDesign.typography.rowTitle, modifier = Modifier.weight(1f))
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
                        title = stringResource(R.string.ordinary_mcp_servers_unconfirmed),
                        subtitle = stringResource(R.string.ordinary_mcp_refresh_to_verify),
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
                                style = AgclioDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = listOfNotNull(
                                    statusLabel,
                                    transportLabel,
                                    server.serverVersion?.let { "v$it" },
                                    server.tools.takeIf { it.isNotEmpty() }?.let {
                                        stringResource(R.string.ordinary_mcp_tool_count, it.size)
                                    }
                                ).joinToString(" · "),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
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

                    DsSpacedColumn(
                        Modifier.fillMaxWidth().padding(top = AgclioDesign.spacing.xs),
                        verticalSpacing = AgclioDesign.spacing.xs
                    ) {
                        HubMcpOAuthPanel(server, onRefreshAll)
                        if (cmdText.isNotBlank()) {
                            Mono(if (isSse) stringResource(R.string.claude_settings_screen_url, cmdText) else "> $cmdText")
                        }
                        if (server.toolErrors.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.ordinary_mcp_tool_errors, server.toolErrors.size),
                                style = AgclioDesign.typography.rowSubtitle,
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
                                tone = DsStatusTone.DANGER,
                                modifier = Modifier.animateContentSize(AppMotion.Springs.disclosureSize(AgclioDesign.reducedMotion))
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
                                            Text(tool.name, style = AgclioDesign.typography.codeInline, color = MaterialTheme.colorScheme.onSurface)
                                            if (tool.description.isNotBlank()) {
                                                Text(tool.description, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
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
                val bridge = ai.antigem.data.remote.AndroidLocalBridgeServer
                val local = "http://127.0.0.1:${bridge.DEFAULT_PORT}"
                val deviceHeaders = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
                fun localSpec(name: String, path: String) =
                    ai.antigem.domain.model.McpServerSpec(serverName = name, serverUrl = "$local$path", headers = deviceHeaders)
                fun existing(spec: ai.antigem.domain.model.McpServerSpec) = mcpServers.firstOrNull {
                    it.name == spec.serverName
                }
                val androidPreset = bridge.instance.androidAutomationPreset()
                val presets = listOf(
                    McpPreset(stringResource(R.string.shared_mcp_terminal), DsRoundedIcons.Terminal, QuotaGreen, localSpec("terminal_mcp", "/terminal")),
                    McpPreset("Android", DsRoundedIcons.Device, AppColors.accentTeal,
                        androidPreset?.let { ai.antigem.domain.model.McpServerSpec(serverName = it.name, serverUrl = it.url, headers = it.headers) },
                        subtitle = if (androidPreset == null) stringResource(R.string.phone_preset_unavailable) else null),
                    McpPreset(stringResource(R.string.shared_mcp_theme), DsRoundedIcons.Palette, AppColors.accentAlt, localSpec(bridge.THEME_MCP_NAME, "/theme")),
                    McpPreset("Stitch", DsRoundedIcons.Palette, AppColors.accentPink,
                        ai.antigem.domain.model.McpServerSpec(serverName = "stitch", serverUrl = "https://stitch.googleapis.com/mcp", headers = mapOf("X-Goog-Api-Key" to "")))
                )
                if (showPresets) {
                    FeatureGuideDialog(title = stringResource(R.string.agclio_agent_mcp_presets), onDismiss = { showPresets = false }) {
                        DsSettingsGroup(presets.size) { index ->
                            val p = presets[index]
                            val found = p.spec?.let { existing(it) }
                            DsSettingsRow(title = p.name, icon = p.icon, subtitle = p.subtitle,
                                enabled = p.spec != null || p.onClick != null,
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
                title = stringResource(R.string.ordinary_mcp_guide),
                subtitle = stringResource(R.string.ordinary_mcp_guide_summary),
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
        FeatureGuideDialog(title = stringResource(R.string.ordinary_mcp_guide), onDismiss = { showGuide = false }) {
            SettingsSection(title = stringResource(R.string.ordinary_mcp_transport)) {
                DsGroupedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Hint(stringResource(R.string.ordinary_mcp_stdio_hint))
                        Hint(stringResource(R.string.ordinary_mcp_http_hint))
                    }
                }
            }
            SettingsSection(title = stringResource(R.string.ordinary_mcp_config_help)) {
                DsGroupedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Mono("~/.gemini/antigravity/mcp_config.json")
                        Hint(stringResource(R.string.ordinary_mcp_refresh_hint))
                        Hint(stringResource(R.string.ordinary_mcp_connection_hint))
                    }
                }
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
    if (server.hasAuthToken) Text("原生服务报告已授权", style = AgclioDesign.typography.rowSubtitle)
    if (server.needsPluginSignIn) {
        Text(
            text = "该服务器需要原生插件登录，请通过插件管理或官方终端完成。",
            style = AgclioDesign.typography.rowSubtitle,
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
        Text("在官方授权页面复制授权码，粘贴后提交给当前 AGY 服务。", style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        DsTextField(value = code, onValueChange = { code = it.take(4096) }, label = "授权码",
            singleLine = true,
                placeholder = "粘贴 OAuth 授权码",
                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
        DsActionPair(
            secondaryLabel = "取消",
            primaryLabel = "提交",
            onSecondary = { code = ""; attempt = null },
            onPrimary = {
                if (!busy && code.isNotBlank()) {
                    val submitted = code
                    pageOperation.launch(scope, onStart = { code = ""; attempt = null; error = null }) {
                        try { service.completeOAuth(challenge, submitted).getOrThrow(); refresh() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { error = "授权未获确认，请刷新状态后重新授权。" }
                    }
                }
            },
            secondaryEnabled = !busy,
            primaryEnabled = !busy && code.isNotBlank(),
        )
    }
    if (busy) DsLoadingRow(label = "等待原生授权结果…")
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
}
