package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.data.agent.claude.ClaudeMcpAddRequest
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.QuotaAmber
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.settings.AgentCliPath
import ai.antigem.ui.settings.AgentMcpExpandCard
import ai.antigem.ui.settings.LocalAgentMcpPresetsSection
import ai.antigem.ui.settings.McpDraft
import ai.antigem.ui.settings.parseMcpFieldLines
import ai.antigem.ui.settings.rememberLocalAgentMcpPresets
import ai.antigem.ui.settings.splitMcpCommand
import ai.antigem.ui.settings.AgyPluginLogo
import ai.antigem.ui.settings.CatalogLogoResolver
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSheet
import ai.antigem.ui.settings.NativeMemorySourceDialog
import ai.antigem.ui.settings.SettingsTopBarActions
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonPrimitive

private fun activeProjectPath(): String? =
    ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf { it.isNotBlank() }

// ======================================================================== MCP servers

@Composable
internal fun McpPage(deps: ClaudeSettingsDeps, conversation: ai.antigem.domain.model.Conversation?) {
    val cachedServers by deps.config.mcpServers.collectAsStateWithLifecycle()
    val cachedLoading by deps.config.mcpLoading.collectAsStateWithLifecycle()
    val cachedOps by deps.config.mcpOps.collectAsStateWithLifecycle()
    val cachedAddError by deps.config.mcpAddError.collectAsStateWithLifecycle()
    val cachedMcpError by deps.config.mcpError.collectAsStateWithLifecycle()
    val loadedTarget by deps.config.mcpTarget.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val remote = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    val runtimeId = conversation?.id?.let(deps.backend::nativeRuntimeId)
    if (!remote && conversation?.id?.let(deps.backend::requiresNativeAccount) == true && runtimeId == null) {
        Hint(stringResource(R.string.claude_mcp_runtime_not_loaded))
        return
    }
    val targetRuntimeId = if (remote) null else runtimeId ?: ai.antigem.data.local.RuntimeEnvironments.current(context).id
    val cwd = if (conversation == null) activeProjectPath() else conversation.workingDirectory?.takeIf { it.isNotBlank() }
        ?: conversation.workspaceUri?.removePrefix("file://")?.takeIf { it.isNotBlank() }
    val target = deps.config.mcpTargetKey(cwd, targetRuntimeId)
    val current = loadedTarget == target
    val servers = if (current) cachedServers else emptyList()
    val loading = !current || cachedLoading
    val ops = if (current) cachedOps else emptyMap()
    val addError = cachedAddError.takeIf { current }
    val mcpError = cachedMcpError.takeIf { current }
    var addDraft by remember(target) { mutableStateOf<McpDraft?>(null) }
    val showAddCard = addDraft != null
    var toDelete by remember(target) { mutableStateOf<ai.antigem.data.agent.claude.ClaudeMcpServer?>(null) }
    var diagnosticServer by remember(target) { mutableStateOf<Triple<String, String?, String?>?>(null) }
    val pluginManager = remember(context) { AgyNativePluginManager(context) }
    var officialLogos by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(pluginManager) {
        officialLogos = runCatching { pluginManager.loadOfficialLogoMap() }.getOrDefault(emptyMap())
    }
    LaunchedEffect(target) { deps.config.loadMcp(cwd, targetRuntimeId) }

    val transportOptions = remember {
        listOf(
            DsSegmentOption("stdio", "Stdio"),
            DsSegmentOption("http", "HTTP"),
            DsSegmentOption("sse", "SSE")
        )
    }
    val userScopeLabel = stringResource(R.string.claude_mcp_scope_user)
    val localScopeLabel = stringResource(R.string.claude_mcp_scope_local)
    val projectScopeLabel = stringResource(R.string.claude_mcp_scope_project)
    val scopeOptions = remember(cwd, userScopeLabel, localScopeLabel, projectScopeLabel) {
        listOf(
            DsSegmentOption("user", userScopeLabel),
            DsSegmentOption("local", localScopeLabel),
            DsSegmentOption("project", projectScopeLabel)
        ).filter { it.value == "user" || cwd != null }
    }

    SettingsTopBarActions {
        DsTopBarExpandButton(
            expanded = showAddCard,
            onToggle = {
                addDraft = if (showAddCard) null else McpDraft(remote = false, transport = "stdio")
            },
            contentDescription = stringResource(R.string.claude_settings_screen_add_mcp_server)
        )
    }

    AgentMcpExpandCard(
        expanded = showAddCard,
        initial = addDraft,
        serverHint = "",
        cardLabel = "claude_mcp_add_card",
        transportLabel = "claude_mcp_transport",
        error = addError?.takeIf { it.first == addDraft?.name }?.second,
        showEnabledToggle = false,
        transportOptions = transportOptions,
        scopeOptions = scopeOptions,
        titleOverride = addDraft?.name?.takeIf { it.isNotBlank() }?.let {
            stringResource(R.string.claude_providers_page_add, it)
        } ?: stringResource(R.string.claude_settings_screen_add_mcp_server),
        primaryAddLabel = stringResource(R.string.browser_screen_add),
        commandPlaceholder = "npx -y @modelcontextprotocol/server-filesystem /sdcard",
        onDismiss = { addDraft = null },
        onSave = { saved, done ->
            val transport = saved.transport.ifBlank { if (saved.remote) "http" else "stdio" }
            val parts = if (transport == "stdio") splitMcpCommand(saved.command) else emptyList()
            val fields = if (transport == "stdio") {
                parseMcpFieldLines(saved.env, '=')
            } else {
                parseMcpFieldLines(saved.headers, ':')
            } ?: emptyMap()
            val req = ClaudeMcpAddRequest(
                name = saved.name.trim(),
                scope = saved.scope,
                transport = transport,
                command = parts.firstOrNull().orEmpty(),
                args = parts.drop(1),
                env = if (transport == "stdio") fields else emptyMap(),
                url = saved.url.trim(),
                headers = if (transport != "stdio") fields else emptyMap(),
                cwd = cwd.orEmpty()
            )
            deps.config.addMcp(
                req, cwd, targetRuntimeId,
                unconfirmedMessage = context.getString(R.string.claude_mcp_add_unconfirmed, req.name),
            )
            addDraft = null
            done()
        }
    )

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            stringResource(R.string.codex_mcp_page_servers, servers.size.toString()),
            style = AgclioDesign.typography.rowTitle
        )
        Text(
            listOfNotNull(targetRuntimeId ?: stringResource(R.string.claude_mcp_remote_cli), cwd ?: stringResource(R.string.claude_memory_settings_default_workspace)).joinToString(" · "),
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    val presets = rememberLocalAgentMcpPresets()
    // servers being added show up right away with their progress
    ops.filterKeys { name -> servers.none { it.name == name } }.forEach { (name, op) ->
        SettingsContentCard {
            Text(name, style = AgclioDesign.typography.rowTitle)
            DsLoadingRow(label = if (op == "正在连接…" || op.startsWith("Connecting"))
                stringResource(R.string.claude_settings_screen_added_checking_that_it_starts_and_listing) else op)
        }
    }

    if (!loading && mcpError != null) {
        DsHintBanner(text = mcpError, tone = DsStatusTone.DANGER)
    }

    when {
        servers.isEmpty() && loading && ops.isEmpty() -> SettingsContentCard {
            DsLoadingRow(stringResource(R.string.claude_settings_screen_checking_mcp_servers))
        }
        servers.isEmpty() && ops.isEmpty() && mcpError == null -> SettingsContentCard {
            DsEmptyState(
                icon = DsRoundedIcons.Mcp,
                title = stringResource(R.string.claude_settings_screen_no_mcp_servers_yet),
                subtitle = null,
                actionLabel = stringResource(R.string.claude_settings_screen_add_mcp_server),
                onAction = {
                    addDraft = McpDraft(remote = false, transport = "stdio")
                }
            )
        }
    }

    if (servers.isNotEmpty()) {
        val cardSurface = dsGroupedCardColor()
        DsSettingsGroup(servers.size) { idx ->
            val srv = servers[idx]
            val op = ops[srv.name]
            val (statusColor, statusLabel) = when {
                op != null -> MaterialTheme.colorScheme.onSurfaceVariant to op
                srv.status == "connected" -> QuotaGreen to stringResource(R.string.ordinary_mcp_status_connected)
                srv.status == "pending" -> QuotaAmber to stringResource(R.string.ordinary_mcp_status_starting)
                srv.status == "failed" -> QuotaRed to stringResource(R.string.ordinary_mcp_status_failed)
                srv.status == "needs-auth" -> QuotaAmber to stringResource(R.string.codex_mcp_page_login_required)
                srv.status == "disabled" -> MaterialTheme.colorScheme.onSurfaceVariant to stringResource(R.string.ordinary_mcp_status_disabled)
                else -> MaterialTheme.colorScheme.onSurfaceVariant to (srv.status.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() }
                        ?: stringResource(R.string.ordinary_mcp_status_unknown))
            }
            val cfg = srv.config
            fun cfgStr(key: String) = (cfg?.get(key) as? JsonPrimitive)?.content
            val transport = cfgStr("type") ?: if (cfgStr("url") != null) "http" else "stdio"
            val serverTarget = cfgStr("url") ?: listOfNotNull(
                cfgStr("command"),
                (cfg?.get("args") as? kotlinx.serialization.json.JsonArray)?.joinToString(" ") { (it as? JsonPrimitive)?.content.orEmpty() }
            ).joinToString(" ").trim()
            val serverLogoUrl = remember(srv.name, serverTarget, officialLogos) {
                CatalogLogoResolver.resolve(
                    name = srv.name,
                    officialLogos = officialLogos,
                    extraUrl = cfgStr("url")
                )
            }
            val canRemove = srv.scope in setOf("user", "project", "local")
            val hasDetails = serverTarget.isNotBlank() || !srv.error.isNullOrBlank() || srv.tools.isNotEmpty()
            val serverIdentity = Triple(srv.name, srv.scope, srv.source)

            DsSettingsRow(
                title = srv.name,
                leading = {
                    Box(contentAlignment = Alignment.BottomEnd) {
                        AgyPluginLogo(
                            displayName = srv.name,
                            logoUrl = serverLogoUrl,
                            fallbackSeed = srv.name
                        )
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                                .border(1.5.dp, cardSurface, CircleShape)
                        )
                    }
                },
                subtitle = listOfNotNull(
                    statusLabel,
                    transport,
                    (srv.scope ?: srv.source)?.let { scopeLabel(it) }
                ).joinToString(" · "),
                trailing = when {
                    op != null -> {
                        { DsActivityIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) }
                    }
                    !hasDetails && canRemove -> {
                        {
                            DsIconButton(
                                icon = DsRoundedIcons.Delete,
                                label = stringResource(R.string.browser_screen_remove),
                                tint = QuotaRed.copy(alpha = 0.8f),
                                onClick = { toDelete = srv }
                            )
                        }
                    }
                    else -> null
                },
                showChevron = op == null && hasDetails,
                onClick = if (op == null && hasDetails) {
                    { diagnosticServer = serverIdentity }
                } else null,
            )

            if (diagnosticServer == serverIdentity) {
                val targetLabel = serverTarget.takeIf { it.isNotBlank() }?.let {
                    if (transport == "stdio") "> $it" else stringResource(R.string.claude_settings_screen_url, it)
                }
                ClaudeMcpDiagnostics(
                    name = srv.name,
                    status = statusLabel,
                    endpoint = targetLabel,
                    error = srv.error?.takeIf { it.isNotBlank() },
                    tools = srv.tools,
                    onDismiss = { diagnosticServer = null },
                    onRemove = if (canRemove && op == null) {
                        {
                            diagnosticServer = null
                            toDelete = srv
                        }
                    } else null,
                )
            }
        }
    }

    LocalAgentMcpPresetsSection(
        presets = presets,
        existingNames = servers.mapTo(mutableSetOf()) { it.name },
        busyNames = ops.keys,
        onSelect = { addDraft = it }
    )

    toDelete?.let { srv ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_providers_page_remove, srv.name.toString()),
            message = stringResource(R.string.claude_settings_screen_claude_will_no_longer_be_able_to),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                deps.config.removeMcp(
                    srv.name, srv.scope, cwd, targetRuntimeId,
                    removedMessage = context.getString(R.string.codex_mcp_page_removed, srv.name),
                    removedFromScopeMessage = context.getString(R.string.claude_mcp_removed_from_scope, srv.name),
                    unconfirmedMessage = context.getString(R.string.claude_mcp_remove_unconfirmed, srv.name),
                )
                toDelete = null
            },
            onDismiss = { toDelete = null }
        )
    }
}

@Composable
private fun ClaudeMcpDiagnostics(
    name: String,
    status: String,
    endpoint: String?,
    error: String?,
    tools: List<ai.antigem.data.agent.claude.ClaudeMcpTool>,
    onDismiss: () -> Unit,
    onRemove: (() -> Unit)?,
) {
    val context = LocalContext.current
    val copyLabel = stringResource(R.string.markdown_content_copy_error_details)
    DsFullScreenDialog(onDismissRequest = onDismiss) {
        DsPageFrame(
            overlayHeader = true,
            header = {
                DsTopBar(
                    title = name,
                    navigationIcon = DsRoundedIcons.Back,
                    navigationDescription = stringResource(R.string.agent_approval_panel_back),
                    onNavigateBack = onDismiss,
                    actions = {
                        if (error != null) {
                            DsTopBarIconButton(
                                icon = DsRoundedIcons.Copy,
                                contentDescription = copyLabel,
                                onClick = {
                                    val clip = ClipData.newPlainText(copyLabel, error)
                                    clip.description.extras = PersistableBundle().apply {
                                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                                    }
                                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
                                },
                            )
                        }
                    },
                )
            },
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = AgclioDesign.spacing.lg,
                    top = LocalPageHeaderHeight.current + AgclioDesign.spacing.sm,
                    end = AgclioDesign.spacing.lg,
                    bottom = AgclioDesign.spacing.lg,
                ),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                item {
                    Text(text = status, style = AgclioDesign.typography.rowSubtitle)
                }
                if (endpoint != null) {
                    item {
                        SelectionContainer {
                            Text(text = endpoint, style = AgclioDesign.typography.codeBlock)
                        }
                    }
                }
                if (error != null) {
                    item {
                        Text(text = error, style = AgclioDesign.typography.codeBlock, color = QuotaRed)
                    }
                }
                if (tools.isNotEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.claude_settings_screen_tools, tools.size.toString()),
                            style = AgclioDesign.typography.rowTitle,
                        )
                    }
                    items(tools) { tool ->
                        SelectionContainer {
                            Text(text = tool.name, style = AgclioDesign.typography.codeInline)
                        }
                    }
                }
                if (onRemove != null) {
                    item {
                        DsDangerRow(label = stringResource(R.string.browser_screen_remove), onClick = onRemove)
                    }
                }
            }
        }
    }
}

// ======================================================================== Memory

@Composable
internal fun MemoryPage(deps: ClaudeSettingsDeps) {
    val memory by deps.config.memory.collectAsStateWithLifecycle()
    val memoryError by deps.config.memoryError.collectAsStateWithLifecycle()
    val auto by deps.config.autoMemory.collectAsStateWithLifecycle()
    val settings by deps.config.settings.collectAsStateWithLifecycle()
    val settingsError by deps.config.settingsError.collectAsStateWithLifecycle()
    // the project Claude chats run in: the open project, otherwise the bridge's default workspace
    val cwd = activeProjectPath()
    val projectName = cwd?.trimEnd('/')?.substringAfterLast('/')?.ifBlank { null } ?: stringResource(R.string.claude_memory_settings_default_workspace)
    var scope by remember { mutableStateOf("user") }
    var text by remember { mutableStateOf("") }
    var openNote by remember(cwd) { mutableStateOf<String?>(null) }
    var noteToDelete by remember(cwd) { mutableStateOf<String?>(null) }
    var noteToShare by remember(cwd) { mutableStateOf<Triple<String, ai.antigem.data.agent.claude.ClaudeAutoMemoryFile, String>?>(null) }
    val storageScope = remember(cwd, auto) { ai.antigem.data.memory.MemoryBridgeClient.storageScope() }
    LaunchedEffect(cwd) { deps.config.loadMemory(scope, if (scope == "project") cwd else null) }
    LaunchedEffect(memory) { memory?.let { text = it.content } }
    LaunchedEffect(cwd) { deps.config.loadAutoMemory(cwd); deps.config.loadSettings() }

    val native = settings
    val customDirHint = (native?.get("autoMemoryDirectory") as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.let { stringResource(R.string.claude_memory_settings_custom_dir, it.content) }
    SettingsSection(
        title = stringResource(R.string.claude_memory_settings_auto_config),
        footer = customDirHint,
    ) {
        SettingsContentCard {
            val raw = native?.get("autoMemoryEnabled")
            val selected = when (raw) {
                null -> "inherit"
                JsonPrimitive(true) -> "true"
                JsonPrimitive(false) -> "false"
                else -> null
            }
            when {
                native == null -> if (settingsError != null) DsHintBanner(text = settingsError.orEmpty(), tone = DsStatusTone.DANGER)
                    else DsLoadingRow(stringResource(R.string.claude_memory_settings_reading_config))
                selected == null -> Hint(stringResource(R.string.claude_memory_settings_unknown_field_format))
                else -> DsOptionRow(
                    title = stringResource(R.string.claude_memory_settings_auto),
                    options = listOf(
                        DsSegmentOption("inherit", stringResource(R.string.claude_memory_settings_inherit_default)),
                        DsSegmentOption("true", stringResource(R.string.claude_memory_settings_enable)),
                        DsSegmentOption("false", stringResource(R.string.claude_memory_settings_disable))
                    ),
                    selected = selected,
                    onSelect = { next ->
                        deps.config.setValue(
                            "autoMemoryEnabled",
                            if (next == "inherit") null else JsonPrimitive(next == "true")
                        )
                    }
                )
            }
        }
    }

    // ---- auto memory
    SettingsSection(
        title = stringResource(R.string.claude_settings_screen_claude_s_memory, projectName),
    ) {
        val a = auto
        when {
            a == null -> SettingsContentCard { DsLoadingRow(stringResource(R.string.bridge_ui_checking)) }
            a.error != null -> DsHintBanner(text = a.error.orEmpty(), tone = DsStatusTone.DANGER)
            a.files.isEmpty() -> SettingsContentCard { Hint(stringResource(R.string.claude_settings_screen_no_notes_yet_ask_claude_to_remember)) }
            else -> {
                DsSettingsGroup(a.files.size) { idx ->
                    val f = a.files[idx]
                    val modifiedLabel = remember(f.modified) {
                        java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(f.modified))
                    }
                    DsSettingsRow(
                        title = f.name,
                        subtitle = modifiedLabel,
                        showChevron = true,
                        onClick = { openNote = f.name },
                    )
                }
                AgentCliPath(a.dir, title = stringResource(R.string.claude_memory_settings_directory))
            }
        }
    }

    // ---- CLAUDE.md
    SettingsSection(
        title = stringResource(R.string.claude_settings_screen_instructions_claude_md),
    ) {
        SettingsContentCard {
            DsOptionRow(
                title = stringResource(R.string.claude_memory_settings_scope),
                options = listOf(
                    DsSegmentOption("user", stringResource(R.string.claude_settings_screen_all_projects)),
                    DsSegmentOption("project", projectName)
                ),
                selected = scope,
                onSelect = { next ->
                    if (next != scope) {
                        text = ""
                        deps.config.loadMemory(next, if (next == "project") cwd else null)
                        scope = next
                    }
                }
            )
            Spacer(Modifier.height(8.dp))
            val m = memory
            val memoryEditorState = Triple(scope, m == null, memoryError != null)
            DsMorphingContent(
                targetState = memoryEditorState,
                modifier = Modifier.fillMaxWidth(),
                direction = { from, to ->
                    val fromIdx = if (from.first == "user") 0 else 1
                    val toIdx = if (to.first == "user") 0 else 1
                    toIdx.compareTo(fromIdx)
                },
                label = "claude_memory_editor"
            ) { (currentScope, isNull, hasError) ->
                Column(Modifier.fillMaxWidth()) {
                    if (isNull || m == null) {
                        if (hasError) {
                            DsHintBanner(text = memoryError.orEmpty(), tone = DsStatusTone.DANGER)
                        } else {
                            DsLoadingRow(stringResource(R.string.bridge_ui_checking))
                        }
                    } else {
                        val pathLabel = if (currentScope == "user") {
                            stringResource(R.string.claude_memory_settings_user_path, m.path)
                        } else {
                            stringResource(R.string.claude_memory_settings_project_path, projectName, m.path)
                        }
                        Hint(pathLabel + if (!m.exists) stringResource(R.string.claude_memory_settings_created_on_save) else "")
                        Spacer(Modifier.height(6.dp))
                        DsTextField(
                            value = text,
                            onValueChange = { text = it },
                            placeholder = stringResource(R.string.claude_settings_screen_instructions_claude_follows_in_every_chat_prefer),
                            singleLine = false,
                            minLines = 8,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp)
                        )
                        Spacer(Modifier.height(8.dp))
                        DsButton(
                            text = stringResource(R.string.claude_providers_page_save),
                            onClick = { deps.config.saveMemory(currentScope, if (currentScope == "project") cwd else null, text) },
                            kind = DsButtonKind.PRIMARY,
                            enabled = text != m.content
                        )
                    }
                }
            }
        }
    }

    val a = auto
    if (a != null && a.error == null && noteToShare == null) {
        a.files.firstOrNull { it.name == openNote }?.let { f ->
            val canShare = cwd != null && cwd.startsWith("/") && cwd != "/" && f.content.isNotBlank() &&
                !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
            NativeMemorySourceDialog(
                title = f.name,
                sourceText = f.content,
                onDismiss = { openNote = null },
                actions = {
                    if (canShare) {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Copy,
                            contentDescription = stringResource(R.string.claude_memory_settings_copy_public),
                            onClick = { noteToShare = Triple(a.dir, f, storageScope) },
                        )
                    }
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Delete,
                        contentDescription = stringResource(R.string.browser_screen_delete),
                        onClick = { noteToDelete = f.name },
                    )
                },
            )
        }
    }

    noteToShare?.let { (sourceDir, note, capturedScope) ->
        val origin = remember(sourceDir, note) {
            ai.antigem.data.memory.NativeMemoryOrigin.capture(
                "claude", "auto-memory", sourceDir + "/" + note.name, note.content, note.content)
        }
        val review = ai.antigem.ui.settings.rememberNativeMemoryReview(origin, cwd, note.content, capturedScope)
        SettingsSheet(
            title = stringResource(R.string.claude_memory_settings_share_native),
            onDismiss = { noteToShare = null },
            leading = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.accounts_ui_cancel),
                    onClick = { noteToShare = null },
                )
            },
            headerActions = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Copy,
                    contentDescription = stringResource(R.string.copy_text),
                    enabled = review.ready && cwd != null,
                    onClick = {
                        val project = cwd
                        if (project != null) deps.config.shareAutoMemory(project, sourceDir, note, capturedScope)
                        noteToShare = null
                    },
                )
            },
        ) {
            DsSectionFooter(text = stringResource(R.string.claude_memory_settings_share_native_message, note.name))
            ai.antigem.ui.settings.NativeMemoryReviewContent(review)
        }
    }

    noteToDelete?.let { name ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_settings_screen_delete, name.toString()),
            message = stringResource(R.string.claude_settings_screen_claude_forgets_what_this_note_says),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                deps.config.deleteAutoMemory(cwd, name)
                if (openNote == name) openNote = null
                noteToDelete = null
            },
            onDismiss = { noteToDelete = null }
        )
    }
}
