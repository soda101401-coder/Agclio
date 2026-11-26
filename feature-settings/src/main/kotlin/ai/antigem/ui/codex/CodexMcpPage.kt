package ai.antigem.ui.codex

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.DeveloperMode
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.str
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.claude.ClaudeCard
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

/** A server being added or edited: remote (URL + headers) or local (a command Codex starts). */
private data class McpDraft(
    val name: String = "",
    val remote: Boolean = true,
    val url: String = "",
    val headers: String = "",
    val command: String = "",
    val env: String = "",
    val isNew: Boolean = true
)

private class CodexMcpPreset(val name: String, val subtitle: String, val icon: ImageVector, val accent: Color, val draft: McpDraft?)

private fun lines(map: Map<String, String>) = map.entries.joinToString("\n") { "${it.key}: ${it.value}" }

/** "Key: value" / "KEY=value" lines → map (blank lines skipped). */
private fun parsePairs(text: String, sep: Char): Map<String, String> =
    text.lines().map { it.trim() }.filter { it.isNotEmpty() && it.contains(sep) }
        .associate { it.substringBefore(sep).trim() to it.substringAfter(sep).trim() }

/** A command line → its words (quotes keep spaces together). */
private fun splitCommand(text: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var quote: Char? = null
    for (c in text.trim()) {
        when {
            quote != null && c == quote -> quote = null
            quote == null && (c == '"' || c == '\'') -> quote = c
            quote == null && c.isWhitespace() -> if (cur.isNotEmpty()) { out.add(cur.toString()); cur.setLength(0) }
            else -> cur.append(c)
        }
    }
    if (cur.isNotEmpty()) out.add(cur.toString())
    return out
}

private fun stringsOf(o: kotlinx.serialization.json.JsonObject?, key: String): Map<String, String> =
    o.o(key)?.mapValues { (it.value as? JsonPrimitive)?.content.orEmpty() }.orEmpty()

/**
 * Settings → Codex → MCP servers: the app's presets (its own MCP servers: browser, terminal, Android, notes,
 * REA…), every server in Codex's config with its state, and adding a remote or local server. Servers are kept in
 * Codex's own config (~/.codex/config.toml on the server), so the Codex CLI and the VSCode extension see them too.
 */
@Composable
fun CodexMcpPage(backend: CodexChatBackend, onOpenRea: () -> Unit = {}, onOpenReaGroups: () -> Unit = {}) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var servers by remember { mutableStateOf<List<CodexChatBackend.McpServer>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf<McpDraft?>(null) }
    var choosePlugin by remember { mutableStateOf(false) }
    var showReaDialog by remember { mutableStateOf(false) }

    suspend fun reload() {
        loading = true
        backend.mcpList().onSuccess { servers = it; error = null }.onFailure { error = it.message }
        loading = false
    }
    LaunchedEffect(Unit) { reload() }

    val deviceId = remember(context) {
        runCatching { android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) }.getOrNull().orEmpty()
    }
    val deviceHeaders = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
    val bridge = ai.antigem.data.remote.AndroidLocalBridgeServer
    fun local(name: String, path: String) = McpDraft(name = name, url = "http://127.0.0.1:${bridge.DEFAULT_PORT}$path", headers = lines(deviceHeaders))
    val presets = listOf(
        CodexMcpPreset("自定义插件 MCP", "选一个已安装的插件", Icons.Outlined.Extension, AppColors.primary, null),
        CodexMcpPreset("插件开发", "构建并测试 Agclio 插件", Icons.Outlined.DeveloperMode, AppColors.accentAlt, local(bridge.DEVELOPER_MCP_NAME, "/extension_developer")),
        CodexMcpPreset("小应用开发", "构建、测试并签名小应用", Icons.Outlined.Apps, AppColors.info, local(bridge.MINI_APP_DEVELOPER_MCP_NAME, "/mini_app_developer")),
        CodexMcpPreset("浏览器", "控制应用内浏览器", Icons.Outlined.Language, AppColors.info, local("browser_mcp", "/browser")),
        CodexMcpPreset("终端", "在终端里执行命令", Icons.Outlined.Terminal, QuotaGreen, local("terminal_mcp", "/terminal")),
        CodexMcpPreset("Android", "点按、输入并读取这台手机", Icons.Outlined.PhoneAndroid, ai.antigem.theme.AppColors.accentTeal, local(bridge.ANDROID_AUTOMATION_MCP_NAME, "/android")),
        CodexMcpPreset("笔记与待办", "读取并编辑你的笔记", Icons.Outlined.EditNote, ai.antigem.theme.AppColors.warning, local(bridge.NOTES_MCP_NAME, "/notes")),
        CodexMcpPreset("主题", "创建并切换应用主题", Icons.Outlined.Palette, ai.antigem.theme.AppColors.accentAlt, local(bridge.THEME_MCP_NAME, "/theme")),
        CodexMcpPreset("Stitch", "Google Stitch UI 设计 · API 密钥", Icons.Outlined.Palette, ai.antigem.theme.AppColors.accentPink,
            McpDraft(name = "stitch", url = "https://stitch.googleapis.com/mcp", headers = "X-Goog-Api-Key: ")),
        // REA runs in the terminal's proot-distro Ubuntu; its tile picks the tool groups
        CodexMcpPreset("REA", "逆向工程 · APK 与原生", Icons.Outlined.BugReport, ai.antigem.theme.AppColors.accentPink, null),
        CodexMcpPreset("自定义服务", "任何远程（HTTP）或本地（命令）服务", Icons.Outlined.Add, AppColors.primary, McpDraft())
    ).filterNotNull()
    // REA servers: local servers running the rea-mcp launcher (name → env)
    val reaServers = servers.mapNotNull { srv ->
        val command = srv.config.str("command")
        if (!ai.antigem.data.rea.ReaManager.isReaCommand(command)) return@mapNotNull null
        srv.name to stringsOf(srv.config, "env")
    }.toMap()
    if (showReaDialog) ai.antigem.ui.settings.ReaServerDialog(
        agent = "Codex",
        existing = reaServers,
        takenNames = servers.map { it.name }.toSet(),
        canReplace = true,
        onDismiss = { showReaDialog = false },
        onSave = { name, env ->
            showReaDialog = false
            scope.launch {
                backend.addLocalMcp(name, listOf(ai.antigem.data.rea.ReaManager.LAUNCHER), env)
                    .onSuccess { AppToastHelper.showToast("$name 已保存", ChatToastType.SUCCESS); reload() }
                    .onFailure { AppToastHelper.showToast("无法保存：${it.message}", ChatToastType.ERROR) }
            }
        },
        onOpenRea = { showReaDialog = false; onOpenRea() },
        onOpenGroups = { showReaDialog = false; onOpenReaGroups() }
    )
    if (choosePlugin) ai.antigem.ui.settings.WebViewExtensionMcpPicker(onDismiss = { choosePlugin = false }) { extension ->
        val m = ai.antigem.ui.browser.BrowserExtensionManager.instance
        draft = McpDraft(name = m.mcpServerName(extension.id), url = m.mcpUrl(extension.id), headers = lines(deviceHeaders))
        choosePlugin = false
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.codex_mcp_page_tools_codex_can_call), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(
                        stringResource(R.string.codex_mcp_page_servers_added_here_go_into_codex_s),
                        fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
                if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = AppColors.primary)
                else DsIconButton(icon = Icons.Outlined.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh), onClick = { scope.launch { reload() } })
            }
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.claude_settings_screen_quick_presets), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
            Spacer(Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                presets.chunked(2).forEach { row ->
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { p ->
                            val d = p.draft
                            val name = d?.name.orEmpty()
                            val isRea = p.name == "REA" && d == null
                            val added = if (isRea) reaServers.isNotEmpty()
                                else name.isNotBlank() && servers.any { it.name == name || (bridge.isDeveloperMcpName(name) && bridge.isDeveloperMcpName(it.name)) }
                            ai.antigem.ui.settings.McpPresetTile(
                                name = p.name, subtitle = p.subtitle, icon = p.icon, accent = p.accent,
                                added = added, addedLabel = "已添加",
                                // REA can be added more than once (different tool groups)
                                enabled = isRea || !added,
                                modifier = Modifier.weight(1f).fillMaxHeight()
                            ) {
                                when {
                                    isRea -> showReaDialog = true
                                    d == null -> choosePlugin = true
                                    else -> draft = d
                                }
                            }
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }

        ClaudeCard {
            Text(stringResource(R.string.codex_mcp_page_servers, servers.size.toString()), fontWeight = FontWeight.Bold, fontSize = 14.sp)
            error?.let { Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp)) }
            if (servers.isEmpty() && error == null) {
                Text(stringResource(R.string.codex_mcp_page_none_yet_add_one_from_the_presets), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), modifier = Modifier.padding(top = 4.dp))
            }
            servers.forEachIndexed { i, srv ->
                if (i > 0) DsHairlineDivider(Modifier.padding(vertical = 6.dp))
                val (label, color) = when (srv.status) {
                    "connected" -> (if (srv.toolCount > 0) "已连接 · ${srv.toolCount} 个工具" else "已连接") to AppColors.success
                    "failed" -> "失败" to MaterialTheme.colorScheme.error
                    "disabled" -> "已停用" to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    "authenticationRequired" -> "需要登录" to ai.antigem.theme.AppColors.warning
                    "starting", "notStarted" -> "连接中…" to ai.antigem.theme.AppColors.warning
                    null -> "下次聊天时连接" to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    else -> srv.status to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                }
                val c = srv.config
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Hub, null, tint = AppColors.primary, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(srv.name, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val where = c.str("url") ?: listOfNotNull(c.str("command"))
                            .plus(c.a("args").orEmpty().map { (it as? JsonPrimitive)?.content.orEmpty() }).joinToString(" ").ifBlank { null }
                        where?.let { Text(it, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        Text(label.orEmpty(), fontSize = 11.sp, color = color)
                        srv.error?.let { Text(it, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    }
                    DsButton(
                        text = stringResource(R.string.chat_screen_edit),
                        kind = DsButtonKind.TEXT,
                        onClick = {
                            draft = if (c.str("url") == null) McpDraft(
                                name = srv.name, remote = false,
                                command = (listOfNotNull(c.str("command")) + c.a("args").orEmpty().map { (it as? JsonPrimitive)?.content.orEmpty() })
                                    .joinToString(" ") { if (it.contains(' ')) "\"$it\"" else it },
                                env = stringsOf(c, "env").entries.joinToString("\n") { "${it.key}=${it.value}" },
                                isNew = false
                            ) else McpDraft(
                                name = srv.name, url = c.str("url").orEmpty(),
                                headers = stringsOf(c, "http_headers").entries.joinToString("\n") { "${it.key}: ${it.value}" },
                                isNew = false
                            )
                        }
                    )
                    DsIconButton(
                        icon = Icons.Outlined.Delete,
                        label = stringResource(R.string.browser_screen_remove),
                        tint = MaterialTheme.colorScheme.error,
                        onClick = {
                            scope.launch {
                                backend.removeMcp(srv.name)
                                    .onSuccess { AppToastHelper.showToast("${srv.name} 已移除", ChatToastType.SUCCESS) }
                                    .onFailure { AppToastHelper.showToast("无法移除：${it.message}", ChatToastType.ERROR) }
                                reload()
                            }
                        }
                    )
                }
            }
        }
    }

    draft?.let { d ->
        McpServerDialog(d, onDismiss = { draft = null }) { saved, done ->
            scope.launch {
                val r = if (saved.remote) backend.addRemoteMcp(saved.name.trim(), saved.url.trim(), parsePairs(saved.headers, ':'))
                else backend.addLocalMcp(saved.name.trim(), splitCommand(saved.command), parsePairs(saved.env, '='))
                r.onSuccess {
                    AppToastHelper.showToast("${saved.name.trim()} 已保存", ChatToastType.SUCCESS)
                    draft = null
                    reload()
                }.onFailure { AppToastHelper.showToast("无法保存：${it.message}", ChatToastType.ERROR) }
                done()
            }
        }
    }
}

@Composable
private fun McpServerDialog(initial: McpDraft, onDismiss: () -> Unit, onSave: (McpDraft, () -> Unit) -> Unit) {
    var d by remember { mutableStateOf(initial) }
    var saving by remember { mutableStateOf(false) }
    val nameOk = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$").matches(d.name.trim())
    val ok = nameOk && if (d.remote) d.url.trim().let { it.startsWith("http://") || it.startsWith("https://") } else splitCommand(d.command).isNotEmpty()
    DsConfirmDialog(
        title = if (initial.isNew) stringResource(R.string.codex_mcp_page_add_an_mcp_server) else stringResource(R.string.claude_providers_page_edit, initial.name.toString()),
        confirmLabel = if (saving) stringResource(R.string.claude_providers_page_saving) else stringResource(R.string.claude_providers_page_save),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = ok && !saving,
        onConfirm = { saving = true; onSave(d) { saving = false } },
        onDismiss = onDismiss
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DsTextField(
                value = d.name,
                onValueChange = { d = d.copy(name = it) },
                label = stringResource(R.string.browser_screen_name),
                enabled = initial.isNew,
                isError = d.name.isNotBlank() && !nameOk,
                modifier = Modifier.fillMaxWidth()
            )
            ai.antigem.ui.designsystem.DsSlidingSelector(
                options = listOf(
                    ai.antigem.ui.designsystem.DsSegmentOption(true, stringResource(R.string.codex_mcp_page_remote_http)),
                    ai.antigem.ui.designsystem.DsSegmentOption(false, stringResource(R.string.codex_mcp_page_local_command))
                ),
                selected = d.remote,
                onSelect = { d = d.copy(remote = it) },
                equalWidth = true,
                contentPadding = PaddingValues(3.dp),
                itemSpacing = 4.dp,
                itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                minItemHeight = 36.dp,
                textStyle = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            )
            if (d.remote) {
                DsTextField(
                    value = d.url,
                    onValueChange = { d = d.copy(url = it) },
                    label = "URL",
                    placeholder = "https://example.com/mcp",
                    modifier = Modifier.fillMaxWidth()
                )
                DsTextField(
                    value = d.headers,
                    onValueChange = { d = d.copy(headers = it) },
                    label = stringResource(R.string.codex_mcp_page_headers_one_per_line_name_value),
                    singleLine = false,
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                DsTextField(
                    value = d.command,
                    onValueChange = { d = d.copy(command = it) },
                    label = stringResource(R.string.agy_cloud_ui_command),
                    placeholder = "npx -y @modelcontextprotocol/server-filesystem ~/projects",
                    modifier = Modifier.fillMaxWidth()
                )
                DsTextField(
                    value = d.env,
                    onValueChange = { d = d.copy(env = it) },
                    label = stringResource(R.string.codex_mcp_page_environment_one_per_line_key_value),
                    singleLine = false,
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(stringResource(R.string.codex_mcp_page_it_runs_on_the_server_in_codex), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
            }
        }
    }
}
