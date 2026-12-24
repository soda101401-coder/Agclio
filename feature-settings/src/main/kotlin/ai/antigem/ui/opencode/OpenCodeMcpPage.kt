package ai.antigem.ui.opencode

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsLoadingState
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRefreshStatusBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.LocalDsScrollToTop
import ai.antigem.ui.settings.AgentMcpPresetUi
import ai.antigem.ui.settings.AgentMcpPresets
import ai.antigem.ui.settings.McpDraft
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.SettingsTopBarActions
import ai.antigem.ui.settings.formatMcpCommand
import ai.antigem.ui.settings.parseMcpFieldLines
import ai.antigem.ui.settings.splitMcpCommand

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.data.agent.opencode.OpenCodeAuth
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodeSessionFacade
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.bool
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.str
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

private class OpenCodeMcpPreset(val name: String, val subtitle: String, val icon: ImageVector, val draft: McpDraft?)

private fun lines(map: Map<String, String>) = map.entries.joinToString("\n") { "${it.key}: ${it.value}" }

/**
 * Settings → OpenCode → MCP servers: the app's presets (its own MCP servers: browser, terminal, Android, notes,
 * the servers OpenCode knows with their state, and adding a remote or local server. Servers added here are
 * kept in the bridge's OpenCode config, so they survive restarts; the ones from the user's own OpenCode config are shown
 * but changed there.
 */
@Composable
fun OpenCodeMcpPage(backend: OpenCodeSessionFacade, conversation: ai.antigem.domain.model.Conversation? = null,
    globalDirectory: String? = null) {
    val context = LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsStateWithLifecycle(initialValue = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    val direct = conversation?.takeIf { it.agent == ai.antigem.domain.model.AgentKind.OPENCODE && !it.paseo && it.acpProvider == null }
    key(backend, direct?.id, direct?.workspaceUri, direct?.workingDirectory, globalDirectory, runtime.id, remote, endpoint) {
        OpenCodeMcpPageContent(backend, direct, globalDirectory, runtime.id, endpoint, remote)
    }
}

@Composable
private fun OpenCodeMcpPageContent(backend: OpenCodeSessionFacade, conversation: ai.antigem.domain.model.Conversation?,
    globalDirectory: String?, selectedRuntimeId: String, endpoint: String, remote: Boolean) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var servers by remember { mutableStateOf<List<OpenCodeBridgeClient.McpServer>>(emptyList()) }
    var resourceCatalog by remember { mutableStateOf<OpenCodeBridgeClient.OpenCodeMcpResourceCatalog?>(null) }
    var resourceLoading by remember { mutableStateOf(false) }
    var resourceError by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf<McpDraft?>(null) }
    var pendingRemoveMcp by remember { mutableStateOf<Pair<String, OpenCodeBridgeClient.McpLocation>?>(null) }
    val revision by backend.mcpRevision.collectAsStateWithLifecycle()
    var location by remember { mutableStateOf<OpenCodeBridgeClient.McpLocation?>(null) }
    val directory = location?.directory
    var busyName by remember { mutableStateOf<String?>(null) }
    var signingIn by remember(directory) {
        mutableStateOf<Pair<OpenCodeAuth.Integration, OpenCodeBridgeClient.McpLocation>?>(null)
    }
    val showAddCard = draft != null && location != null

    suspend fun reload() {
        loading = true
        resourceLoading = true
        try {
            val current = backend.mcpSettingsLocation(conversation, globalDirectory)
            val result = backend.client.mcpList(current).getOrThrow()
            location = current
            servers = result
            error = null
            if (current.isNative && !current.isNativeConnected) {
                resourceCatalog = null
                resourceError = context.getString(R.string.open_code_mcp_catalog_not_connected)
            } else {
                backend.client.mcpResourceCatalog(current)
                    .onSuccess {
                        resourceCatalog = it
                        resourceError = null
                    }
                    .onFailure {
                        resourceCatalog = null
                        resourceError = it.message ?: context.getString(R.string.open_code_mcp_catalog_failed)
                    }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            location = null
            servers = emptyList()
            resourceCatalog = null
            resourceError = failure.message
            error = failure.message
        } finally {
            loading = false
            resourceLoading = false
        }
    }
    LaunchedEffect(revision, busyName) {
        delay(200)
        if (busyName == null) reload()
    }

    suspend fun control(srv: OpenCodeBridgeClient.McpServer, current: OpenCodeBridgeClient.McpLocation) {
        busyName = srv.name
        try {
            val integrationId = srv.integrationId
            if (srv.status == "needs_auth" && integrationId != null) {
                signingIn = backend.client.mcpIntegration(integrationId, current).getOrThrow() to current
            } else {
                val enable = srv.status != "connected"
                backend.client.setMcpConnected(srv.name, enable, current).getOrThrow()
                val after = backend.client.mcpList(current).getOrThrow()
                servers = after
                error = null
                val actual = after.firstOrNull { it.name == srv.name }
                val actualIntegrationId = actual?.integrationId
                if (enable && actual?.status == "needs_auth" && actualIntegrationId != null) {
                    signingIn = backend.client.mcpIntegration(actualIntegrationId, current).getOrThrow() to current
                } else if (actual?.status == "failed") {
                    error = actual.error ?: context.getString(R.string.open_code_mcp_page_connection_failed)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppToastHelper.showToast(failure.message ?: context.getString(R.string.open_code_mcp_page_operation_failed), ChatToastType.ERROR)
        } finally {
            busyName = null
        }
    }

    val deviceId = remember(context) {
        runCatching { android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) }.getOrNull().orEmpty()
    }
    val deviceHeaders = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
    val bridge = ai.antigem.data.remote.AndroidLocalBridgeServer
    fun local(name: String, path: String): McpDraft {
        val port = bridge.instance.listeningPort() ?: bridge.instance.boundPort
        return McpDraft(name = name, url = "http://127.0.0.1:$port$path", headers = lines(deviceHeaders))
    }
    val presets = listOf(
        OpenCodeMcpPreset(stringResource(R.string.shared_mcp_terminal), stringResource(R.string.codex_mcp_page_terminal_desc), DsRoundedIcons.Terminal, local("terminal_mcp", "/terminal")),
        OpenCodeMcpPreset(stringResource(R.string.shared_mcp_theme), stringResource(R.string.codex_mcp_page_themes_desc), DsRoundedIcons.Theme, local(bridge.THEME_MCP_NAME, "/theme")),
        OpenCodeMcpPreset(stringResource(R.string.shared_mcp_web_preview), stringResource(R.string.codex_mcp_page_web_preview_desc), DsRoundedIcons.Globe, local(bridge.WEB_PREVIEW_MCP_NAME, "/web-preview")),
        OpenCodeMcpPreset("Stitch", stringResource(R.string.codex_mcp_page_stitch_desc), DsRoundedIcons.Palette,
            McpDraft(name = "stitch", url = "https://stitch.googleapis.com/mcp", headers = "X-Goog-Api-Key: "))
    )

    SettingsTopBarActions {
        DsTopBarExpandButton(
            expanded = showAddCard,
            onToggle = {
                if (showAddCard) {
                    draft = null
                } else if (location != null && !loading) {
                    draft = McpDraft()
                } else {
                    AppToastHelper.showToast(context.getString(R.string.open_code_mcp_page_load_config_first), ChatToastType.INFO)
                }
            },
            contentDescription = stringResource(R.string.codex_mcp_page_add_an_mcp_server)
        )
    }

    OpenCodeMcpExpandCard(
        expanded = showAddCard,
        initial = draft,
        serverHint = stringResource(R.string.open_code_mcp_page_it_runs_on_the_server_in_opencode),
        onDismiss = { draft = null },
        onSave = { saved, done ->
            val fields = (if (saved.remote) parseMcpFieldLines(saved.headers, ':') else parseMcpFieldLines(saved.env, '='))
            if (fields == null) {
                AppToastHelper.showToast(
                    context.getString(if (saved.remote) R.string.agclio_claude_provider_headers_format else R.string.agclio_claude_provider_env_format),
                    ChatToastType.ERROR
                )
                done()
                return@OpenCodeMcpExpandCard
            }
            val target = location
            if (target == null) {
                done()
                return@OpenCodeMcpExpandCard
            }
            scope.launch {
                val r = if (saved.remote) backend.client.addRemoteMcp(saved.name.trim(), saved.url.trim(), fields, target, disabled = saved.disabled)
                else backend.client.addLocalMcp(saved.name.trim(), splitMcpCommand(saved.command), fields, target, disabled = saved.disabled)
                r.onSuccess {
                    AppToastHelper.showToast(context.getString(R.string.codex_mcp_page_saved, saved.name.trim()), ChatToastType.SUCCESS)
                    draft = null
                    reload()
                }.onFailure { failure ->
                    val message = failure.message?.takeIf(String::isNotBlank)?.let {
                        context.getString(R.string.codex_mcp_page_save_failed, it)
                    } ?: context.getString(R.string.open_code_mcp_page_save_failed)
                    AppToastHelper.showToast(message, ChatToastType.ERROR)
                }
                done()
            }
        }
    )

    val targetLabel = if (remote) endpoint else location?.runtimeId ?: conversation?.id?.let(backend::nativeRuntimeId) ?: selectedRuntimeId
    DsSectionHeader(
        title = stringResource(R.string.codex_mcp_page_servers, servers.size.toString()),
        subtitle = listOf(targetLabel, directory ?: stringResource(R.string.open_code_registered_skills_default_workspace)).joinToString(" · ")
    )
    DsGroupedCard {
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER, modifier = Modifier.padding(SettingsDesign.PageGutter)) }
        DsRefreshStatusBanner(
            visible = loading && servers.isNotEmpty(),
            label = stringResource(R.string.open_code_mcp_page_refreshing),
            modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter, vertical = AgclioDesign.spacing.xs),
        )
        when {
            servers.isEmpty() && loading -> DsLoadingState(label = stringResource(R.string.codex_mcp_page_loading))
            servers.isEmpty() && error == null -> DsEmptyState(icon = DsRoundedIcons.Mcp, title = stringResource(R.string.codex_mcp_page_empty))
        }
        servers.forEachIndexed { i, srv ->
            if (i > 0) DsHairlineDivider()
            val (label, color) = when (srv.status) {
                "connected" -> stringResource(R.string.ordinary_mcp_status_connected) to AppColors.success
                "failed" -> stringResource(R.string.ordinary_mcp_status_failed) to MaterialTheme.colorScheme.error
                "disabled" -> stringResource(R.string.agclio_connection_disconnected) to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                "needs_auth" -> stringResource(R.string.codex_mcp_page_login_required) to ai.antigem.theme.AppColors.warning
                "needs_client_registration" -> stringResource(R.string.open_code_mcp_page_client_id_required) to ai.antigem.theme.AppColors.warning
                "pending" -> stringResource(R.string.codex_mcp_page_connecting) to ai.antigem.theme.AppColors.warning
                null -> stringResource(R.string.codex_mcp_page_connection_unknown) to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                else -> srv.status to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            }
            val configuration = when {
                !srv.saved -> stringResource(R.string.open_code_mcp_page_native_config)
                srv.config.bool("disabled") == true -> stringResource(R.string.open_code_mcp_page_config_disabled)
                else -> stringResource(R.string.codex_mcp_page_config_enabled)
            }
            DsSettingsRow(
                title = srv.name, leading = { Icon(DsRoundedIcons.Mcp, contentDescription = null, tint = color) }, subtitle = "$label · $configuration",
                trailing = { Row(verticalAlignment = Alignment.CenterVertically) {
                    val current = location
                    if (current != null && current.directory == directory && srv.status in setOf("connected", "disabled", "failed", "needs_auth") &&
                        (srv.status != "needs_auth" || srv.integrationId != null)) {
                        DsButton(
                            text = when (srv.status) { "connected" -> stringResource(R.string.agy_cloud_ui_disconnect); "needs_auth" -> stringResource(R.string.agclio_opencode_auth_sign_in); else -> stringResource(R.string.agy_cloud_ui_connect) },
                            kind = DsButtonKind.TEXT,
                            enabled = busyName == null && !loading,
                            loading = busyName == srv.name,
                            onClick = { scope.launch { control(srv, current) } }
                        )
                    }
                    if (srv.saved) {
                        var srvMenuOpen by remember(srv.name) { mutableStateOf(false) }
                        Box {
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = stringResource(R.string.open_code_saved_rules_more),
                                onClick = { srvMenuOpen = true }
                            )
                            DsAnchoredPopup(
                                expanded = srvMenuOpen,
                                onDismissRequest = { srvMenuOpen = false },
                                fitContent = true
                            ) {
                                DsActionItem(
                                    text = { Text(stringResource(R.string.chat_screen_edit)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Edit, contentDescription = null) },
                                    onClick = {
                                        srvMenuOpen = false
                                        val c = srv.config
                                        draft = if (c?.str("type") == "local") McpDraft(
                                            name = srv.name, remote = false,
                                            command = formatMcpCommand(c.a("command").orEmpty().map { (it as? JsonPrimitive)?.content.orEmpty() }),
                                            env = c.o("environment")?.entries?.joinToString("\n") { "${it.key}=${(it.value as? JsonPrimitive)?.content.orEmpty()}" }.orEmpty(),
                                            isNew = false, disabled = c.bool("disabled") == true
                                        ) else McpDraft(
                                            name = srv.name, url = c.str("url").orEmpty(),
                                            headers = c.o("headers")?.entries?.joinToString("\n") { "${it.key}: ${(it.value as? JsonPrimitive)?.content.orEmpty()}" }.orEmpty(),
                                            isNew = false, disabled = c.bool("disabled") == true
                                        )
                                    }
                                )
                                DsActionItem(
                                    text = { Text(stringResource(R.string.browser_screen_remove)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Delete, contentDescription = null) },
                                    destructive = true,
                                    onClick = {
                                        srvMenuOpen = false
                                        pendingRemoveMcp = current?.let { srv.name to it }
                                    }
                                )
                            }
                        }
                    }
                } }
            )
            srv.error?.takeIf { it.isNotBlank() }?.let {
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }
        }
    }

    fun copyResourceUri(uri: String) {
        context.getSystemService(android.content.ClipboardManager::class.java)
            ?.setPrimaryClip(android.content.ClipData.newPlainText("MCP resource URI", uri))
        AppToastHelper.showToast(context.getString(R.string.open_code_mcp_catalog_uri_copied), ChatToastType.SUCCESS)
    }

    DsGroupedCard {
        Column(Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter, vertical = 10.dp)) {
            Text(stringResource(R.string.open_code_mcp_catalog_title), style = MaterialTheme.typography.titleSmall)
            Text(
                resourceCatalog?.let { stringResource(R.string.open_code_mcp_catalog_count, it.resources.size, it.templates.size) }
                    ?: stringResource(R.string.open_code_mcp_catalog_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        when {
            resourceLoading -> DsLoadingRow(label = stringResource(R.string.open_code_mcp_catalog_loading), modifier = Modifier.padding(SettingsDesign.PageGutter))
            resourceError != null -> DsHintBanner(
                text = resourceError.orEmpty(),
                tone = DsStatusTone.WARNING,
                modifier = Modifier.padding(SettingsDesign.PageGutter)
            )
            resourceCatalog == null || (resourceCatalog!!.resources.isEmpty() && resourceCatalog!!.templates.isEmpty()) ->
                DsEmptyState(icon = DsRoundedIcons.Mcp, title = stringResource(R.string.open_code_mcp_catalog_empty))
            else -> Column(
                Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState())
            ) {
                resourceCatalog!!.resources.forEachIndexed { index, resource ->
                    if (index > 0) DsHairlineDivider()
                    Column(Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(resource.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    listOfNotNull(resource.server, resource.mimeType).filter { it.isNotBlank() }.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            DsButton(text = stringResource(R.string.open_code_mcp_catalog_copy_uri), kind = DsButtonKind.TEXT, onClick = { copyResourceUri(resource.uri) })
                        }
                        Text(resource.uri, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        resource.description?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                resourceCatalog!!.templates.forEachIndexed { index, template ->
                    if (index > 0 || resourceCatalog!!.resources.isNotEmpty()) DsHairlineDivider()
                    Column(Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(template.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    listOfNotNull(template.server, template.mimeType, stringResource(R.string.open_code_mcp_catalog_template)).filter { it.isNotBlank() }.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            DsButton(text = stringResource(R.string.open_code_mcp_catalog_copy_template), kind = DsButtonKind.TEXT, onClick = { copyResourceUri(template.uriTemplate) })
                        }
                        Text(template.uriTemplate, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        template.description?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        DsHairlineDivider()
        Column(Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter, vertical = 10.dp)) {
            Text(stringResource(R.string.open_code_mcp_catalog_tools_title), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(R.string.open_code_mcp_catalog_tools_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    signingIn?.let { (integration, current) ->
        ProviderSignInSheet(backend, integration, location = current, onDismiss = { signingIn = null }) {
            signingIn = null
            scope.launch { reload() }
        }
    }

    AgentMcpPresets(presets.map { p ->
        val draftValue = p.draft
        val name = draftValue?.name.orEmpty()
        val added = name.isNotBlank() && servers.any { it.name == name }
        AgentMcpPresetUi(p.name, p.subtitle, p.icon, added, draftValue != null && !added && location != null && !loading) {
            if (draftValue != null && location != null && !loading) {
                if (draftValue.url.startsWith("http://127.0.0.1:")) bridge.instance.start(context)
                draft = draftValue
            }
        }
    })

    pendingRemoveMcp?.let { (name, target) ->
        DsConfirmDialog(
            title = stringResource(R.string.codex_mcp_page_remove_title, name),
            message = stringResource(R.string.open_code_mcp_page_remove_body),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingRemoveMcp = null },
            onConfirm = {
                pendingRemoveMcp = null
                scope.launch {
                    backend.client.removeMcp(name, location = target)
                        .onSuccess { AppToastHelper.showToast(context.getString(R.string.codex_mcp_page_removed, name), ChatToastType.SUCCESS) }
                        .onFailure { failure ->
                            val message = failure.message?.takeIf(String::isNotBlank)?.let {
                                context.getString(R.string.codex_mcp_page_remove_failed, it)
                            } ?: context.getString(R.string.open_code_mcp_page_remove_failed)
                            AppToastHelper.showToast(message, ChatToastType.ERROR)
                        }
                    reload()
                }
            }
        )
    }
}

@Composable
private fun OpenCodeMcpExpandCard(
    expanded: Boolean,
    initial: McpDraft?,
    serverHint: String,
    onDismiss: () -> Unit,
    onSave: (McpDraft, () -> Unit) -> Unit
) {
    var lastInitial by remember { mutableStateOf(initial ?: McpDraft()) }
    var d by remember { mutableStateOf((initial ?: McpDraft()).copy(disabled = initial?.disabled ?: false)) }
    var saving by remember { mutableStateOf(false) }
    val scrollToTop = LocalDsScrollToTop.current

    LaunchedEffect(expanded, initial) {
        if (!expanded || initial == null) return@LaunchedEffect
        val switchedWhileOpen = lastInitial != initial
        lastInitial = initial
        d = initial.copy(disabled = initial.disabled ?: false)
        saving = false
        if (switchedWhileOpen) scrollToTop?.invoke()
    }

    val displayInitial = if (expanded && initial != null) initial else lastInitial
    val nameOk = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$").matches(d.name.trim())
    val candidate = if (d.remote) {
        d.takeIf { nameOk && (it.url.trim().startsWith("http://") || it.url.trim().startsWith("https://")) }
    } else {
        d.takeIf { nameOk && !splitMcpCommand(it.command).firstOrNull().isNullOrBlank() }
    }

    DsTopBarExpandCard(
        expanded = expanded,
        title = if (displayInitial.isNew) stringResource(R.string.codex_mcp_page_add_an_mcp_server)
        else stringResource(R.string.claude_providers_page_edit, displayInitial.name),
        label = "opencode_mcp_expand_card"
    ) {
        DsSettingsGroup(3) { index ->
            when (index) {
                0 -> DsOptionRow(
                    title = stringResource(R.string.ordinary_mcp_transport),
                    options = listOf(
                        DsSegmentOption(true, stringResource(R.string.codex_mcp_page_remote_http)),
                        DsSegmentOption(false, stringResource(R.string.codex_mcp_page_local_command))
                    ),
                    selected = d.remote,
                    onSelect = { next -> if (!saving) d = d.copy(remote = next) },
                    enabled = !saving
                )
                1 -> DsFormFieldRow(
                    label = stringResource(R.string.browser_screen_name),
                    value = d.name,
                    onValueChange = { d = d.copy(name = it) },
                    placeholder = stringResource(R.string.codex_mcp_page_name_example),
                    enabled = displayInitial.isNew && !saving,
                    isError = d.name.isNotBlank() && !nameOk,
                    isValid = d.name.isNotBlank() && nameOk,
                    required = true,
                    imeAction = ImeAction.Next,
                    showDivider = false
                )
                else -> {
                    val disabled = d.disabled ?: false
                    DsSettingsRow(
                        title = stringResource(R.string.codex_mcp_page_config_enabled),
                        subtitle = stringResource(R.string.codex_mcp_page_config_enabled_desc),
                        trailing = {
                            DsSwitch(
                                checked = !disabled,
                                enabled = !saving,
                                onCheckedChange = { d = d.copy(disabled = !it) }
                            )
                        }
                    )
                }
            }
        }
        DsSegmentedContent(
            selected = d.remote,
            indexOf = { if (it) 0 else 1 },
            modifier = Modifier.fillMaxWidth(),
            label = "opencode_mcp_transport"
        ) { isRemote ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                if (isRemote) {
                    DsFormGroup {
                        DsFormFieldRow(
                            label = "URL",
                            value = d.url,
                            onValueChange = { d = d.copy(url = it) },
                            placeholder = "https://example.com/mcp",
                            enabled = !saving,
                            isUrl = true,
                            imeAction = ImeAction.Next,
                            required = true,
                            showDivider = false
                        )
                    }
                    val redactedHeaderCount = countRedactedLines(d.headers, ':')
                    DsSettingsGroup(1) {
                        Column(
                            modifier = Modifier.padding(AgclioDesign.spacing.cardPadding),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            DsTextField(
                                value = d.headers,
                                onValueChange = { d = d.copy(headers = it) },
                                label = stringResource(R.string.codex_mcp_page_headers_one_per_line_name_value),
                                singleLine = false,
                                minLines = 2,
                                enabled = !saving,
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = "Authorization: Bearer ..."
                            )
                            if (redactedHeaderCount > 0) {
                                DsHintBanner(
                                    text = stringResource(
                                        R.string.open_code_mcp_redacted_headers_hint,
                                        redactedHeaderCount
                                    ),
                                    tone = DsStatusTone.NEUTRAL
                                )
                            }
                        }
                    }
                } else {
                    DsFormGroup {
                        DsFormFieldRow(
                            label = stringResource(R.string.agy_cloud_ui_command),
                            value = d.command,
                            onValueChange = { d = d.copy(command = it) },
                            placeholder = "npx -y @modelcontextprotocol/server-filesystem ~/projects",
                            enabled = !saving,
                            imeAction = ImeAction.Next,
                            required = true,
                            showDivider = false
                        )
                    }
                    DsSettingsGroup(1) {
                        Column(
                            modifier = Modifier.padding(AgclioDesign.spacing.cardPadding),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            val redactedEnvCount = countRedactedLines(d.env, '=')
                            DsTextField(
                                value = d.env,
                                onValueChange = { d = d.copy(env = it) },
                                label = stringResource(R.string.codex_mcp_page_environment_one_per_line_key_value),
                                singleLine = false,
                                minLines = 2,
                                enabled = !saving,
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = "API_KEY=your_value"
                            )
                            if (redactedEnvCount > 0) {
                                DsHintBanner(
                                    text = stringResource(
                                        R.string.open_code_mcp_redacted_env_hint,
                                        redactedEnvCount
                                    ),
                                    tone = DsStatusTone.NEUTRAL
                                )
                            }
                            Text(
                                text = serverHint,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = stringResource(if (displayInitial.isNew) R.string.browser_screen_add else R.string.claude_hooks_dialog_confirm),
            onSecondary = { if (!saving) onDismiss() },
            secondaryEnabled = !saving,
            primaryEnabled = candidate != null && !saving,
            primaryLoading = saving,
            onPrimary = {
                if (candidate != null && !saving) {
                    saving = true
                    onSave(candidate) { saving = false }
                }
            }
        )
    }
}

private fun countRedactedLines(raw: String, separator: Char): Int =
    raw.lineSequence().count { line ->
        val idx = line.indexOf(separator)
        idx > 0 && line.substring(idx + 1).trim() == "[REDACTED]"
    }
