package ai.antigem.ui.codex
import androidx.compose.foundation.layout.Box
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.LocalDsScrollToTop
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsTopBarActions

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsLoadingState
import ai.antigem.ui.designsystem.DsRefreshStatusBanner
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.settings.AgentMcpExpandCard
import ai.antigem.ui.settings.McpDraft
import ai.antigem.ui.settings.formatMcpCommand
import ai.antigem.ui.settings.parseMcpFieldLines
import ai.antigem.ui.settings.splitMcpCommand
import ai.antigem.ui.settings.LocalAgentMcpPresetsSection
import ai.antigem.ui.settings.formatMcpFieldLines
import ai.antigem.ui.settings.jsonObjectStringMap
import ai.antigem.ui.settings.rememberLocalAgentMcpPresets
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsSettingsRow

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.input.ImeAction
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.str
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

/**
 * Settings → Codex → MCP servers: the app's presets (its own MCP servers: browser, terminal, Android, notes,
 * REA…), every server in Codex's config with its state, and adding a remote or local server. Servers are kept in
 * Codex's own config (~/.codex/config.toml on the server), so the Codex CLI and the VSCode extension see them too.
 */
@Composable
fun CodexMcpPage(backend: CodexSessionFacade, threadId: String? = null) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val context = LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsStateWithLifecycle(initialValue = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    val target = remember(runtime.id, remote, endpoint) { backend.mcpSettingsTarget() }
    var servers by remember(target, threadId) { mutableStateOf<List<CodexSessionFacade.McpServer>>(emptyList()) }
    var loading by remember(target, threadId) { mutableStateOf(false) }
    var error by remember(target, threadId) { mutableStateOf<String?>(null) }
    var draft by remember(target, threadId) { mutableStateOf<McpDraft?>(null) }
    var pendingRemoveName by remember(backend, target, threadId) { mutableStateOf<String?>(null) }
    val showAddCard = draft != null

    suspend fun reload() {
        loading = true
        backend.mcpList(threadId = threadId, expectedTarget = target).onSuccess { servers = it; error = null }.onFailure { servers = emptyList(); error = it.message }
        loading = false
    }
    LaunchedEffect(target, threadId) { reload() }
    // Completion is a native event; always query the actual auth/connection
    // state again rather than inferring success from opening a browser.
    LaunchedEffect(backend, target, threadId) {
        backend.mcpAuthEvents.collect { origin ->
            val owner = if (threadId != null && !remote) backend.nativeRuntimeId(threadId) else target
            if (origin == owner) reload()
        }
    }

    val presets = rememberLocalAgentMcpPresets(
        terminalTitle = stringResource(R.string.settings_section_terminal_title),
        themeTitle = stringResource(R.string.settings_section_themes_title)
    )

    SettingsTopBarActions {
        DsTopBarExpandButton(
            expanded = showAddCard,
            onToggle = { draft = if (showAddCard) null else McpDraft() },
            contentDescription = stringResource(R.string.codex_mcp_page_add_an_mcp_server)
        )
    }

    SettingsPageBody {
        AgentMcpExpandCard(
            expanded = showAddCard,
            initial = draft,
            serverHint = stringResource(R.string.codex_mcp_page_it_runs_on_the_server_in_codex),
            cardLabel = "codex_mcp_expand_card",
            transportLabel = "codex_mcp_transport",
            onDismiss = { draft = null },
            onSave = { saved, done ->
                val fields = (if (saved.remote) parseMcpFieldLines(saved.headers, ':') else parseMcpFieldLines(saved.env, '='))
                if (fields == null) {
                    AppToastHelper.showToast(
                        resources.getString(if (saved.remote) R.string.agclio_claude_provider_headers_format else R.string.agclio_claude_provider_env_format),
                        ChatToastType.ERROR
                    )
                    done()
                    return@AgentMcpExpandCard
                }
                scope.launch {
                    val r = if (saved.remote) backend.addRemoteMcp(saved.name.trim(), saved.url.trim(), fields, expectedTarget = target, threadId = threadId, enabled = saved.disabled?.not(), editing = !saved.isNew)
                    else backend.addLocalMcp(saved.name.trim(), splitMcpCommand(saved.command), fields, expectedTarget = target, threadId = threadId, enabled = saved.disabled?.not(), editing = !saved.isNew)
                    r.onSuccess {
                        AppToastHelper.showToast(resources.getString(R.string.codex_mcp_page_saved, saved.name.trim()), ChatToastType.SUCCESS)
                        draft = null
                        reload()
                    }.onFailure { AppToastHelper.showToast(resources.getString(R.string.codex_mcp_page_save_failed, it.message.toString()), ChatToastType.ERROR) }
                    done()
                }
            }
        )

        val targetLabel = if (threadId != null && !remote) backend.nativeRuntimeId(threadId) ?: stringResource(R.string.codex_mcp_page_session_env) else target
        DsSectionHeader(
            title = stringResource(R.string.codex_mcp_page_servers, servers.size.toString()),
            subtitle = if (threadId != null) stringResource(R.string.codex_mcp_page_session_cli, targetLabel) else stringResource(R.string.codex_mcp_page_settings_env, targetLabel)
        )
        DsGroupedCard {
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER, modifier = Modifier.padding(SettingsDesign.PageGutter)) }
            DsRefreshStatusBanner(
                visible = loading && servers.isNotEmpty(),
                label = stringResource(R.string.codex_mcp_page_loading),
                modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter, vertical = AgclioDesign.spacing.xs),
            )
            when {
                servers.isEmpty() && loading -> DsLoadingState(label = stringResource(R.string.codex_mcp_page_loading))
                servers.isEmpty() && error == null -> DsEmptyState(icon = DsRoundedIcons.Mcp, title = stringResource(R.string.codex_mcp_page_empty))
            }
            servers.forEachIndexed { i, srv ->
                if (i > 0) DsHairlineDivider()
                val (label, color) = when (srv.status) {
                    "connected" -> (if (srv.toolCount > 0) pluralStringResource(R.plurals.codex_mcp_page_connected_tools, srv.toolCount, srv.toolCount) else stringResource(R.string.ordinary_mcp_status_connected)) to AppColors.success
                    "failed" -> stringResource(R.string.ordinary_mcp_status_failed) to MaterialTheme.colorScheme.error
                    "disabled" -> stringResource(R.string.ordinary_mcp_status_disabled) to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    "authenticationRequired" -> stringResource(R.string.codex_mcp_page_login_required) to ai.antigem.theme.AppColors.warning
                    "starting" -> stringResource(R.string.codex_mcp_page_connecting) to ai.antigem.theme.AppColors.warning
                    "notStarted" -> stringResource(R.string.codex_mcp_page_not_started) to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    "cancelled" -> stringResource(R.string.codex_mcp_page_cancelled) to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    null -> stringResource(R.string.codex_mcp_page_connection_unknown) to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    else -> srv.status to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                }
                val c = srv.config
                val authLabel = when (srv.authStatus) {
                    "notLoggedIn" -> stringResource(R.string.codex_mcp_page_not_authorized)
                    "oAuth" -> "OAuth"
                    "bearerToken" -> stringResource(R.string.codex_mcp_page_token_auth)
                    "unsupported" -> stringResource(R.string.codex_mcp_page_auth_unsupported)
                    else -> stringResource(R.string.codex_mcp_page_auth_unknown)
                }
                DsSettingsRow(
                    title = srv.name, leading = { Icon(DsRoundedIcons.Mcp, contentDescription = null, tint = color) },
                    subtitle = listOfNotNull(label, authLabel, srv.pluginId?.let { stringResource(R.string.codex_mcp_page_plugin, it) },
                        stringResource(R.string.codex_mcp_page_native).takeIf { !srv.configurable && srv.pluginId == null }).joinToString(" · "),
                    trailing = { if (srv.configurable) {
                        var menuOpen by remember(srv.name) { mutableStateOf(false) }
                        Box {
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = stringResource(R.string.codex_mcp_page_actions),
                                onClick = { menuOpen = true }
                            )
                            DsAnchoredPopup(expanded = menuOpen, onDismissRequest = { menuOpen = false }, fitContent = true) {
                                DsActionItem(
                                    text = { Text(stringResource(R.string.chat_screen_edit)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Edit, contentDescription = null) },
                                    onClick = {
                                        menuOpen = false
                                        draft = if (c.str("url") == null) McpDraft(
                                            name = srv.name, remote = false,
                                            command = formatMcpCommand(listOfNotNull(c.str("command")) + c.a("args").orEmpty().map { (it as? JsonPrimitive)?.content.orEmpty() }),
                                            env = formatMcpFieldLines(jsonObjectStringMap(c, "env"), "="),
                                            isNew = false, disabled = c["enabled"] == JsonPrimitive(false)
                                        ) else McpDraft(
                                            name = srv.name, url = c.str("url").orEmpty(),
                                            headers = formatMcpFieldLines(jsonObjectStringMap(c, "http_headers"), ": "),
                                            isNew = false, disabled = c["enabled"] == JsonPrimitive(false)
                                        )
                                    }
                                )
                                DsHairlineDivider()
                                DsActionItem(
                                    text = { Text(stringResource(R.string.browser_screen_remove)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Delete, contentDescription = null) },
                                    destructive = true,
                                    onClick = {
                                        menuOpen = false
                                        pendingRemoveName = srv.name
                                    }
                                )
                            }
                        }
                    } }
                )
                if ((!c.str("url").isNullOrBlank() || !srv.httpOrigin.isNullOrBlank()) &&
                    (srv.authStatus == "notLoggedIn" || srv.status == "authenticationRequired")) {
                    DsSettingsRow(title = stringResource(R.string.codex_mcp_page_authorize), trailingText = stringResource(R.string.codex_mcp_page_open_browser), showChevron = true, onClick = {
                            scope.launch {
                                backend.startMcpOAuth(srv.name, threadId = threadId, expectedTarget = target).onSuccess { url ->
                                    runCatching {
                                        context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                                            android.net.Uri.parse(url)))
                                    }.onFailure {
                                        AppToastHelper.showToast(resources.getString(R.string.codex_mcp_page_oauth_page_failed), ChatToastType.ERROR)
                                    }
                                }.onFailure {
                                    AppToastHelper.showToast(resources.getString(R.string.codex_mcp_page_oauth_start_failed), ChatToastType.ERROR)
                                }
                            }
                    })
                }
                srv.error?.takeIf { it.isNotBlank() }?.let {
                    DsHintBanner(text = it, tone = DsStatusTone.DANGER)
                }
            }
        }
        LocalAgentMcpPresetsSection(
            presets = presets,
            existingNames = servers.mapTo(mutableSetOf()) { it.name },
            onSelect = { draft = it }
        )
    }

    pendingRemoveName?.let { name ->
        DsConfirmDialog(
            title = stringResource(R.string.codex_mcp_page_remove_title, name),
            message = stringResource(R.string.codex_mcp_page_remove_body),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingRemoveName = null },
            onConfirm = {
                pendingRemoveName = null
                scope.launch {
                    backend.removeMcp(name, expectedTarget = target, threadId = threadId)
                        .onSuccess { AppToastHelper.showToast(resources.getString(R.string.codex_mcp_page_removed, name), ChatToastType.SUCCESS) }
                        .onFailure { AppToastHelper.showToast(resources.getString(R.string.codex_mcp_page_remove_failed, it.message.toString()), ChatToastType.ERROR) }
                    reload()
                }
            }
        )
    }
}

