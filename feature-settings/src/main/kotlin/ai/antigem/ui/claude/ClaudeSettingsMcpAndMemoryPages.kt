package ai.antigem.ui.claude

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.settings.AgentMcpHeader
import ai.antigem.ui.settings.AgentMcpPresets
import ai.antigem.ui.settings.AgentMcpPresetUi
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.settings.AgentCliPath
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.SettingsInsetBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.core.resources.R
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.ui.settings.AgyPluginLogo
import ai.antigem.ui.settings.CatalogLogoResolver
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.data.agent.claude.ClaudeMcpAddRequest
import ai.antigem.theme.QuotaAmber
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed
import kotlinx.serialization.json.JsonPrimitive
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsSegmentedContent
import androidx.compose.animation.animateContentSize

private fun activeProjectPath(): String? =
    ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf { it.isNotBlank() }

// ======================================================================== MCP servers

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun McpPage(deps: ClaudeSettingsDeps, conversation: ai.antigem.domain.model.Conversation?) {
    val cachedServers by deps.config.mcpServers.collectAsState()
    val cachedLoading by deps.config.mcpLoading.collectAsState()
    val cachedOps by deps.config.mcpOps.collectAsState()
    val cachedAddError by deps.config.mcpAddError.collectAsState()
    val cachedMcpError by deps.config.mcpError.collectAsState()
    val loadedTarget by deps.config.mcpTarget.collectAsState()
    val context = LocalContext.current
    val remote = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    val runtimeId = conversation?.id?.let(deps.backend::nativeRuntimeId)
    if (!remote && conversation?.id?.let(deps.backend::requiresNativeAccount) == true && runtimeId == null) {
        Hint("Claude 会话所属运行环境尚未读取。")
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
    var addDraft by remember(target) { mutableStateOf<ClaudeMcpAddRequest?>(null) }
    var toDelete by remember(target) { mutableStateOf<ai.antigem.data.agent.claude.ClaudeMcpServer?>(null) }
    var expandedTools by remember(target) { mutableStateOf(setOf<String>()) }
    var expandedErrors by remember(target) { mutableStateOf(setOf<String>()) }
    val pluginManager = remember(context) { AgyNativePluginManager(context) }
    var officialLogos by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(pluginManager) {
        officialLogos = runCatching { pluginManager.loadOfficialLogoMap() }.getOrDefault(emptyMap())
    }
    LaunchedEffect(target) { deps.config.loadMcp(cwd, targetRuntimeId) }

    AgentMcpHeader(
        count = servers.size,
        subtitle = listOfNotNull(targetRuntimeId ?: "远程 CLI", cwd ?: "默认工作区").joinToString(" · "),
    ) { addDraft = ClaudeMcpAddRequest(name = "") }
    // quick presets, like the Antigravity MCP screen
    val deviceId = remember(context) {
        runCatching { android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) }.getOrNull().orEmpty()
    }
    val bridge = ai.antigem.data.remote.AndroidLocalBridgeServer
    val deviceHeaders = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
    fun local(name: String, path: String) =
        ClaudeMcpAddRequest(name = name, transport = "http", url = "http://127.0.0.1:${bridge.DEFAULT_PORT}$path", headers = deviceHeaders)
    val androidPreset = bridge.instance.androidAutomationPreset()
    val presets = listOf(
        ClaudeMcpPreset("终端", "在终端里执行命令", DsRoundedIcons.Terminal, local("terminal_mcp", "/terminal")),
        ClaudeMcpPreset("Android", stringResource(if (androidPreset == null) R.string.phone_preset_unavailable
            else R.string.phone_preset_summary), DsRoundedIcons.Device,
            androidPreset?.let { ClaudeMcpAddRequest(name = it.name, transport = "http", url = it.url, headers = it.headers) }),
        ClaudeMcpPreset("主题", "创建并切换应用主题", DsRoundedIcons.Theme, local(bridge.THEME_MCP_NAME, "/theme")),
        ClaudeMcpPreset("Stitch", "Google Stitch UI 设计 · API 密钥", DsRoundedIcons.Palette,
            ClaudeMcpAddRequest(name = "stitch", transport = "http", url = "https://stitch.googleapis.com/mcp", headers = mapOf("X-Goog-Api-Key" to "")))
    )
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
                subtitle = null
            )
        }
    }

    servers.forEach { srv ->
        val op = ops[srv.name]
        val (statusColor, statusLabel) = when {
            op != null -> MaterialTheme.colorScheme.onSurfaceVariant to op
            srv.status == "connected" -> QuotaGreen to "已连接"
            srv.status == "pending" -> QuotaAmber to "启动中"
            srv.status == "failed" -> QuotaRed to "失败"
            srv.status == "needs-auth" -> QuotaAmber to "需要登录"
            srv.status == "disabled" -> MaterialTheme.colorScheme.onSurfaceVariant to "已停用"
            else -> MaterialTheme.colorScheme.onSurfaceVariant to srv.status.ifBlank { "未知" }.replaceFirstChar { it.uppercase() }
        }
        val cfg = srv.config
        fun cfgStr(key: String) = (cfg?.get(key) as? JsonPrimitive)?.content
        val transport = cfgStr("type") ?: if (cfgStr("url") != null) "http" else "stdio"
        val target = cfgStr("url") ?: listOfNotNull(cfgStr("command"),
            (cfg?.get("args") as? kotlinx.serialization.json.JsonArray)?.joinToString(" ") { (it as? JsonPrimitive)?.content.orEmpty() }).joinToString(" ").trim()
        val serverLogoUrl = remember(srv.name, target, officialLogos) {
            CatalogLogoResolver.resolve(
                name = srv.name,
                officialLogos = officialLogos,
                extraUrl = cfgStr("url")
            )
        }
        DsGroupedCard {
            DsSettingsRow(
                title = srv.name,
                leading = {
                    AgyPluginLogo(
                        displayName = srv.name,
                        logoUrl = serverLogoUrl,
                        fallbackSeed = srv.name
                    )
                },
                subtitle = listOfNotNull(transport, statusLabel, (srv.scope ?: srv.source)?.let { scopeLabel(it) }).joinToString(" · "),
                trailing = { when {
                    op != null -> DsActivityIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    srv.scope in setOf("user", "project", "local") -> DsIconButton(
                        icon = DsRoundedIcons.Delete,
                        label = stringResource(R.string.browser_screen_remove),
                        tint = QuotaRed.copy(alpha = 0.8f),
                        onClick = { toDelete = srv }
                    )
                } }
            )
            if (target.isNotBlank() || !srv.error.isNullOrBlank() || srv.tools.isNotEmpty()) {
            Column(Modifier.padding(start = SettingsDesign.PageGutter, end = SettingsDesign.PageGutter, bottom = AgclioDesign.spacing.sm)) {
            if (target.isNotBlank()) {
                SettingsInsetBlock(Modifier.fillMaxWidth()) {
                    Text(if (transport == "stdio") "> $target" else stringResource(R.string.claude_settings_screen_url, target.toString()), style = AgclioDesign.typography.codeInline,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
            srv.error?.takeIf { it.isNotBlank() }?.let { err ->
                val open = srv.name in expandedErrors
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                        .background(QuotaRed.copy(alpha = 0.08f))
                        .animateContentSize(AppMotion.Springs.disclosureSize(AgclioDesign.reducedMotion))
                        .clickable { expandedErrors = if (open) expandedErrors - srv.name else expandedErrors + srv.name }
                ) {
                    Text(err, style = AgclioDesign.typography.rowSubtitle, color = QuotaRed, maxLines = if (open) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
            if (srv.tools.isNotEmpty()) {
                val open = srv.name in expandedTools
                Spacer(Modifier.height(6.dp))
                DsDisclosureHeader(
                    title = stringResource(R.string.claude_settings_screen_tools, srv.tools.size.toString()),
                    expanded = open,
                    onToggle = { expandedTools = if (open) expandedTools - srv.name else expandedTools + srv.name },
                    compact = true
                )
                DsExpandableContent(expanded = open) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        srv.tools.forEach { tool ->
                            SettingsInsetBlock(radius = AgclioDesign.radii.xs) {
                                Text(tool.name, style = AgclioDesign.typography.codeInline, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                            }
                        }
                    }
                }
            }
            }
            }
        }
    }

    AgentMcpPresets(presets.map { p ->
        val req = p.request
        val added = req != null && servers.any { it.name == req.name }
        val busy = req != null && req.name in ops
        AgentMcpPresetUi(p.name, p.subtitle, p.icon, added, req != null && !added && !busy) {
            if (req != null) addDraft = req
        }
    })

    addDraft?.let { draft ->
        AddMcpDialog(
            initial = draft,
            cwd = cwd,
            error = addError?.takeIf { it.first == draft.name }?.second,
            onDismiss = { addDraft = null }
        ) { req ->
            deps.config.addMcp(req, cwd, targetRuntimeId)
            addDraft = null
        }
    }
    toDelete?.let { srv ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_providers_page_remove, srv.name.toString()),
            message = stringResource(R.string.claude_settings_screen_claude_will_no_longer_be_able_to),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                deps.config.removeMcp(srv.name, srv.scope, cwd, targetRuntimeId)
                toDelete = null
            },
            onDismiss = { toDelete = null }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddMcpDialog(
    initial: ClaudeMcpAddRequest,
    cwd: String?,
    error: String?,
    onDismiss: () -> Unit,
    onAdd: (ClaudeMcpAddRequest) -> Unit
) {
    var name by remember { mutableStateOf(initial.name) }
    var transport by remember { mutableStateOf(initial.transport) }
    var scope by remember { mutableStateOf(initial.scope) }
    var command by remember { mutableStateOf((listOf(initial.command) + initial.args).filter { it.isNotBlank() }.joinToString(" ")) }
    var url by remember { mutableStateOf(initial.url) }
    var pairs by remember {
        mutableStateOf(
            if (initial.transport == "stdio") initial.env.entries.joinToString("\n") { "${it.key}=${it.value}" }
            else initial.headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }
        )
    }
    ai.antigem.ui.settings.SettingsEditor(
        title = if (initial.name.isBlank()) stringResource(R.string.claude_settings_screen_add_mcp_server) else stringResource(R.string.claude_providers_page_add, initial.name.toString()),
        canSave = name.isNotBlank() && (if (transport == "stdio") command.isNotBlank() else url.isNotBlank()),
        onBack = onDismiss,
        onSave = {
            val parts = command.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            val sep = if (transport == "stdio") "=" else ":"
            val map = pairs.lines().mapNotNull { line ->
                val i = line.indexOf(sep)
                if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
            }.toMap()
            onAdd(
                ClaudeMcpAddRequest(
                    name = name, scope = scope, transport = transport,
                    command = parts.firstOrNull().orEmpty(), args = parts.drop(1),
                    env = if (transport == "stdio") map else emptyMap(),
                    url = url, headers = if (transport != "stdio") map else emptyMap(),
                    cwd = cwd.orEmpty()
                )
            )
        }
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            DsTextField(value = name, onValueChange = { name = it.trim() }, label = stringResource(R.string.browser_screen_name), modifier = Modifier.fillMaxWidth(), placeholder = "例如 filesystem 或 github", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
            Text(stringResource(R.string.claude_settings_screen_transport), style = AgclioDesign.typography.rowTitle)
            ai.antigem.ui.settings.SettingsSegments(listOf("stdio" to "Stdio", "http" to "HTTP", "sse" to "SSE"), transport, { transport = it })
            Text(stringResource(R.string.claude_settings_screen_available_in), style = AgclioDesign.typography.rowTitle)
            ai.antigem.ui.settings.SettingsSegments(
                listOf("user" to "所有项目", "local" to "本项目（仅我）", "project" to "本项目（.mcp.json）")
                    .filter { it.first == "user" || cwd != null }, scope, { scope = it })
            DsSegmentedContent(
                selected = transport,
                indexOf = { when (it) { "stdio" -> 0; "http" -> 1; else -> 2 } },
                contentKey = { it == "stdio" },
                modifier = Modifier.fillMaxWidth(),
                label = "claude_mcp_transport"
            ) { selectedTransport ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (selectedTransport == "stdio") {
                        DsTextField(
                            value = command,
                            onValueChange = { command = it },
                            label = stringResource(R.string.claude_settings_screen_command_and_arguments),
                            placeholder = "npx -y @modelcontextprotocol/server-filesystem /sdcard",
                            singleLine = false,
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsTextField(
                            value = pairs,
                            onValueChange = { pairs = it },
                            label = stringResource(R.string.claude_settings_screen_environment_key_value_per_line),
                            singleLine = false,
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = "API_KEY=your_value",
                            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                        )
                    } else {
                        DsTextField(
                            value = url,
                            onValueChange = { url = it.trim() },
                            label = "URL",
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = "https://example.com/mcp",
                            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                        )
                        DsTextField(
                            value = pairs,
                            onValueChange = { pairs = it },
                            label = stringResource(R.string.claude_settings_screen_headers_name_value_per_line),
                            singleLine = false,
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = "Authorization: Bearer ...",
                            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                        )
                    }
                }
            }
        }
    }
}

private data class ClaudeMcpPreset(
    val name: String,
    val subtitle: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val request: ClaudeMcpAddRequest?
)

// ======================================================================== Memory

@Composable
internal fun MemoryPage(deps: ClaudeSettingsDeps) {
    val memory by deps.config.memory.collectAsState()
    val memoryError by deps.config.memoryError.collectAsState()
    val auto by deps.config.autoMemory.collectAsState()
    val settings by deps.config.settings.collectAsState()
    val settingsError by deps.config.settingsError.collectAsState()
    // the project Claude chats run in: the open project, otherwise the bridge's default workspace
    val cwd = activeProjectPath()
    val projectName = cwd?.trimEnd('/')?.substringAfterLast('/')?.ifBlank { null } ?: "默认工作区"
    var scope by remember { mutableStateOf("user") }
    var text by remember { mutableStateOf("") }
    var openNote by remember { mutableStateOf<String?>(null) }
    var noteToDelete by remember { mutableStateOf<String?>(null) }
    var noteToShare by remember(cwd) { mutableStateOf<Triple<String, ai.antigem.data.agent.claude.ClaudeAutoMemoryFile, String>?>(null) }
    val storageScope = remember(cwd, auto) { ai.antigem.data.memory.MemoryBridgeClient.storageScope() }
    LaunchedEffect(cwd) { deps.config.loadMemory(scope, if (scope == "project") cwd else null) }
    LaunchedEffect(memory) { memory?.let { text = it.content } }
    LaunchedEffect(cwd) { deps.config.loadAutoMemory(cwd); deps.config.loadSettings() }

    SettingsContentCard {
        SectionTitle("自动记忆配置")
        val native = settings
        val raw = native?.get("autoMemoryEnabled")
        val selected = when (raw) {
            null -> "inherit"
            JsonPrimitive(true) -> "true"
            JsonPrimitive(false) -> "false"
            else -> null
        }
        when {
            native == null -> if (settingsError != null) DsHintBanner(text = settingsError.orEmpty(), tone = DsStatusTone.DANGER)
                else DsLoadingRow("正在读取 Claude 配置…")
            selected == null -> Hint("原生字段格式未知，请在 CLI 配置中检查。")
            else -> ai.antigem.ui.settings.SettingsSegments(
                listOf("inherit" to "继承默认", "true" to "启用", "false" to "停用"),
                selected, { next -> deps.config.setValue("autoMemoryEnabled",
                    if (next == "inherit") null else JsonPrimitive(next == "true")) })
        }
        (native?.get("autoMemoryDirectory") as? JsonPrimitive)?.takeIf { it.isString }?.let {
            Hint("自定义记忆目录：${it.content}。目录管理以 CLI 为准。")
        }
    }

    // ---- auto memory
    SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                SectionTitle(stringResource(R.string.claude_settings_screen_claude_s_memory, projectName.toString()))
            }
        }
        val a = auto
        when {
            a == null -> DsLoadingRow(stringResource(R.string.bridge_ui_checking))
            a.error != null -> DsHintBanner(text = a.error.orEmpty(), tone = DsStatusTone.DANGER)
            a.files.isEmpty() -> Hint(stringResource(R.string.claude_settings_screen_no_notes_yet_ask_claude_to_remember))
            else -> {
                AgentCliPath(a.dir, title = "记忆目录")
                a.files.forEach { f ->
                    val open = openNote == f.name
                    DsHairlineDivider(Modifier.padding(vertical = 6.dp))
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(AgclioDesign.radii.xs)).clickable { openNote = if (open) null else f.name },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(f.name, style = AgclioDesign.typography.codeInline)
                            Hint(java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(f.modified)))
                        }
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = stringResource(R.string.browser_screen_delete),
                            tint = QuotaRed.copy(alpha = 0.8f),
                            onClick = { noteToDelete = f.name }
                        )
                    }
                    DsExpandableContent(expanded = open) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            SettingsInsetBlock(Modifier.fillMaxWidth()) {
                                Text(f.content, style = AgclioDesign.typography.codeBlock, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(AgclioDesign.spacing.sm))
                            }
                            if (cwd != null && cwd.startsWith("/") && cwd != "/" && f.content.isNotBlank() &&
                                !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                                DsButton(
                                    text = "复制到公共项目记忆",
                                    kind = DsButtonKind.SECONDARY,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = { noteToShare = Triple(a.dir, f, storageScope) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // ---- CLAUDE.md
    SettingsContentCard {
        SectionTitle(stringResource(R.string.claude_settings_screen_instructions_claude_md))
        Spacer(Modifier.height(8.dp))
        ai.antigem.ui.settings.SettingsSegments(
            listOf("user" to stringResource(R.string.claude_settings_screen_all_projects), "project" to projectName),
            scope, { next ->
                if (next != scope) {
                    text = ""
                    deps.config.loadMemory(next, if (next == "project") cwd else null)
                    scope = next
                }
            })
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
                    Hint(
                        (if (currentScope == "user") "所有项目都在用 · " else "只在 $projectName 里用 · ") +
                            m.path + if (!m.exists) "（保存时创建）" else ""
                    )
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

    noteToShare?.let { (sourceDir, note, capturedScope) ->
        val origin = remember(sourceDir, note) {
            ai.antigem.data.memory.NativeMemoryOrigin.capture(
                "claude", "auto-memory", sourceDir + "/" + note.name, note.content, note.content)
        }
        val review = ai.antigem.ui.settings.rememberNativeMemoryReview(origin, cwd, note.content, capturedScope)
        DsConfirmDialog(
            title = "共享原生记忆",
            message = "将 ${note.name} 复制为当前项目的公共记忆，保留 Claude 原文。不自动发送给其他 Agent。",
            confirmLabel = "复制",
            dismissLabel = "取消",
            confirmEnabled = review.ready && cwd != null,
            onConfirm = {
                val project = cwd
                if (project != null) deps.config.shareAutoMemory(project, sourceDir, note, capturedScope)
                noteToShare = null
            },
            onDismiss = { noteToShare = null },
            content = { ai.antigem.ui.settings.NativeMemoryReviewContent(review) }
        )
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
                noteToDelete = null
            },
            onDismiss = { noteToDelete = null }
        )
    }
}
