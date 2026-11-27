package ai.antigem.ui.codex

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.settings.McpDraft
import ai.antigem.ui.settings.splitMcpCommand
import ai.antigem.ui.settings.AgentMcpServerEditor

import ai.antigem.ui.settings.AgentMcpHeader
import ai.antigem.ui.settings.AgentMcpPresets
import ai.antigem.ui.settings.AgentMcpPresetUi
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSettingsRow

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
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

private class CodexMcpPreset(val name: String, val subtitle: String, val icon: ImageVector, val accent: Color, val draft: McpDraft?)

private fun lines(map: Map<String, String>) = map.entries.joinToString("\n") { "${it.key}: ${it.value}" }

/** "Key: value" / "KEY=value" lines → map (blank lines skipped). */
private fun parsePairs(text: String, sep: Char): Map<String, String> =
    text.lines().map { it.trim() }.filter { it.isNotEmpty() && it.contains(sep) }
        .associate { it.substringBefore(sep).trim() to it.substringAfter(sep).trim() }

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
        CodexMcpPreset("自定义插件 MCP", "选一个已安装的插件", DsRoundedIcons.Extensions, AppColors.primary, null),
        CodexMcpPreset("插件开发", "构建并测试 Agclio 插件", Icons.Outlined.DeveloperMode, AppColors.accentAlt, local(bridge.DEVELOPER_MCP_NAME, "/extension_developer")),
        CodexMcpPreset("终端", "在终端里执行命令", DsRoundedIcons.Terminal, QuotaGreen, local("terminal_mcp", "/terminal")),
        CodexMcpPreset("Android", "点按、输入并读取这台手机", DsRoundedIcons.Device, ai.antigem.theme.AppColors.accentTeal, local(bridge.ANDROID_AUTOMATION_MCP_NAME, "/android")),
        CodexMcpPreset("笔记与待办", "读取并编辑你的笔记", Icons.Outlined.EditNote, ai.antigem.theme.AppColors.warning, local(bridge.NOTES_MCP_NAME, "/notes")),
        CodexMcpPreset("主题", "创建并切换应用主题", Icons.Outlined.Palette, ai.antigem.theme.AppColors.accentAlt, local(bridge.THEME_MCP_NAME, "/theme")),
        CodexMcpPreset("Stitch", "Google Stitch UI 设计 · API 密钥", Icons.Outlined.Palette, ai.antigem.theme.AppColors.accentPink,
            McpDraft(name = "stitch", url = "https://stitch.googleapis.com/mcp", headers = "X-Goog-Api-Key: ")),
        // REA runs in the terminal's proot-distro Ubuntu; its tile picks the tool groups
        CodexMcpPreset("REA", "逆向工程 · APK 与原生", Icons.Outlined.BugReport, ai.antigem.theme.AppColors.accentPink, null),
        CodexMcpPreset("自定义服务", "任何远程（HTTP）或本地（命令）服务", DsRoundedIcons.Add, AppColors.primary, McpDraft())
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
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        AgentMcpHeader(servers.size, loading, { scope.launch { reload() } }, { draft = McpDraft() })
        DsGroupedCard {
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER, modifier = Modifier.padding(SettingsDesign.PageGutter)) }
            when {
                servers.isEmpty() && loading -> DsLoadingRow(label = "正在加载 MCP 服务器…", modifier = Modifier.padding(SettingsDesign.PageGutter))
                servers.isEmpty() && error == null -> DsEmptyState(icon = DsRoundedIcons.Mcp, title = "暂无 MCP 服务器")
            }
            servers.forEachIndexed { i, srv ->
                if (i > 0) DsHairlineDivider()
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
                DsSettingsRow(
                    title = srv.name, leading = { Icon(DsRoundedIcons.Mcp, contentDescription = null, tint = color) }, subtitle = label.orEmpty(),
                    trailing = { Row(verticalAlignment = Alignment.CenterVertically) {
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
                        icon = DsRoundedIcons.Delete,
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
                    } }
                )
                srv.error?.takeIf { it.isNotBlank() }?.let {
                    DsHintBanner(text = it, tone = DsStatusTone.DANGER)
                }
            }
        }
        AgentMcpPresets(presets.filter { it.name != "自定义服务" }.map { p ->
            val draftValue = p.draft
            val name = draftValue?.name.orEmpty()
            val isRea = p.name == "REA" && draftValue == null
            val added = if (isRea) reaServers.isNotEmpty()
                else name.isNotBlank() && servers.any { it.name == name || (bridge.isDeveloperMcpName(name) && bridge.isDeveloperMcpName(it.name)) }
            AgentMcpPresetUi(p.name, p.subtitle, p.icon, added, isRea || !added) {
                when {
                    isRea -> showReaDialog = true
                    draftValue == null -> choosePlugin = true
                    else -> draft = draftValue
                }
            }
        })
    }

    draft?.let { d ->
        AgentMcpServerEditor(d, serverHint = stringResource(R.string.codex_mcp_page_it_runs_on_the_server_in_codex), onDismiss = { draft = null }) { saved, done ->
            scope.launch {
                val r = if (saved.remote) backend.addRemoteMcp(saved.name.trim(), saved.url.trim(), parsePairs(saved.headers, ':'))
                else backend.addLocalMcp(saved.name.trim(), splitMcpCommand(saved.command), parsePairs(saved.env, '='))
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
