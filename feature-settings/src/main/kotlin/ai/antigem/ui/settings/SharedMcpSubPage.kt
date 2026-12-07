package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyMcpManager
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.extensions.SharedMcpDefinition
import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.SharedMcpSnapshot
import ai.antigem.data.agent.extensions.SharedMcpState
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.remote.AndroidLocalBridgeServer
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.designsystem.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun agentName(agent: AgentKind) = when (agent) {
    AgentKind.AGY -> "Antigravity"
    AgentKind.CLAUDE -> "Claude Code"
    AgentKind.CODEX -> "Codex"
    AgentKind.OPENCODE -> "OpenCode"
}

private fun pairs(text: String, delimiter: Char): Map<String, String> =
    text.lineSequence().filter { it.isNotBlank() }.associate { line ->
        val split = line.indexOf(delimiter)
        require(split > 0) { "Invalid configuration field" }
        line.substring(0, split).trim() to line.substring(split + 1).trim()
    }

@Composable
internal fun SharedMcpSubPage(
    agy: AgyMcpManager,
    claude: ClaudeConfigManager?,
    codex: CodexChatBackend?,
    openCode: OpenCodeChatBackend?,
    agents: Set<AgentKind>,
    onDismiss: () -> Unit
) {
    SettingsSubPage(title = stringResource(R.string.shared_mcp_title), onBack = onDismiss) {
        SharedMcpContent(agy, claude, codex, openCode, agents)
    }
}

@Composable
internal fun SharedMcpContent(
    agy: AgyMcpManager,
    claude: ClaudeConfigManager?,
    codex: CodexChatBackend?,
    openCode: OpenCodeChatBackend?,
    agents: Set<AgentKind>
) {
    val context = LocalContext.current
    val manager = remember(context, agy, claude, codex, openCode, agents) {
        SharedMcpManager(context, agy, claude, codex, openCode, agents)
    }
    val scope = rememberCoroutineScope()
    val project by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState()
    val projectPath = project?.path?.takeIf { it.isNotBlank() }
    val nativeAgy = usesNativeAgySettings()
    var workspaceScope by remember(projectPath, nativeAgy) { mutableStateOf(false) }
    val agyWorkspace = projectPath.takeIf { nativeAgy && workspaceScope }
    var snapshot by remember { mutableStateOf<SharedMcpSnapshot?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<McpDraft?>(null) }
    var editing by remember { mutableStateOf<SharedMcpDefinition?>(null) }
    var removing by remember { mutableStateOf<SharedMcpDefinition?>(null) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var showPresets by remember { mutableStateOf(false) }

    suspend fun refresh() { snapshot = manager.snapshot(agyWorkspace) }
    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            finally {
                try { refresh() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed = true }
                finally { busy = false }
            }
        }
    }
    LaunchedEffect(manager, agyWorkspace) {
        snapshot = null
        busy = true
        try { refresh() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
        finally { busy = false }
    }

    if (nativeAgy) {
            DsSlidingSelector(options = listOf(DsSegmentOption(false, "AGY 全局"),
                DsSegmentOption(true, "AGY 工作区", enabled = projectPath != null)),
                selected = workspaceScope, onSelect = { if (!busy && (!it || projectPath != null)) workspaceScope = it },
                enabled = !busy, equalWidth = true)
            DsHintBanner(text = if (agyWorkspace == null) "AGY 分配写入官方全局 MCP 文件；其他 Agent 的作用域不变。"
                else "AGY 分配写入当前工作区 .agents/mcp_config.json；其他 Agent 的作用域不变。")
        }
        DsSettingsGroup(3) { index ->
            when (index) {
                0 -> DsSettingsRow(title = stringResource(R.string.shared_mcp_add), icon = DsRoundedIcons.Add,
                    showChevron = true, enabled = !busy, onClick = { editing = null; draft = McpDraft() })
                1 -> DsSettingsRow(title = stringResource(R.string.shared_mcp_presets), icon = DsRoundedIcons.Mcp,
                    showChevron = true, enabled = !busy, onClick = { showPresets = true })
                else -> DsSettingsRow(title = stringResource(R.string.shared_mcp_refresh), icon = DsRoundedIcons.Refresh,
                    enabled = !busy, onClick = { perform { } })
            }
        }
        if (busy) DsLoadingRow(label = stringResource(R.string.shared_mcp_loading))
        if (failed) DsHintBanner(text = stringResource(R.string.shared_mcp_failure), tone = DsStatusTone.DANGER,
            actionLabel = stringResource(R.string.shared_mcp_refresh), onAction = { perform { } })
        val list = snapshot?.definitions.orEmpty()
        if (list.isEmpty() && snapshot != null) DsEmptyState(icon = DsRoundedIcons.Mcp,
            title = stringResource(R.string.shared_mcp_empty))
        list.forEach { def ->
            val opened = expanded == def.id
            DsGroupedCard {
                DsSettingsRow(title = def.name, subtitle = def.nativeName, icon = DsRoundedIcons.Mcp,
                    expanded = opened, onClick = { expanded = if (opened) null else def.id })
                DsExpandableContent(expanded = opened) {
                    AgentKind.entries.forEach { agent ->
                        DsHairlineDivider()
                        val state = snapshot?.states?.get(def.id)?.get(agent) ?: SharedMcpState.UNAVAILABLE
                        val label = stringResource(when (state) {
                            SharedMcpState.OFF -> R.string.shared_mcp_off
                            SharedMcpState.ASSIGNED -> R.string.shared_mcp_assigned
                            SharedMcpState.PENDING_SESSION -> R.string.shared_mcp_pending_session
                            SharedMcpState.MISSING -> R.string.shared_mcp_missing
                            SharedMcpState.CONFLICT -> R.string.shared_mcp_conflict
                            SharedMcpState.UNAVAILABLE -> R.string.shared_mcp_unavailable
                        })
                        DsSettingsRow(title = agentName(agent), subtitle = label,
                            leading = { ai.antigem.ui.components.AgentBrandLogo(agent, size = 24.dp) }, trailing = {
                            DsSwitch(checked = state == SharedMcpState.ASSIGNED || state == SharedMcpState.PENDING_SESSION || state == SharedMcpState.MISSING,
                                enabled = !busy && state in listOf(SharedMcpState.OFF, SharedMcpState.ASSIGNED, SharedMcpState.PENDING_SESSION, SharedMcpState.MISSING),
                                onCheckedChange = { next -> perform { manager.assign(def.id, agent, next, agyWorkspace) } })
                        })
                        if (agent == AgentKind.AGY && snapshot?.nativeAgyScope == true) {
                            if (state == SharedMcpState.MISSING) DsSettingsRow(title = "同步到 CLI", enabled = !busy,
                                onClick = { perform { manager.assign(def.id, agent, true, agyWorkspace) } })
                            val enabled = snapshot?.nativeAgyEnabled?.get(def.id)
                            if (state == SharedMcpState.ASSIGNED && enabled != null) DsSettingsRow(title = "原生服务器启用", subtitle = "仅配置状态 · 连接未知", trailing = {
                                DsSwitch(checked = enabled, enabled = !busy,
                                    onCheckedChange = { next -> perform { manager.setNativeAgyEnabled(def.id, next, agyWorkspace) } })
                            })
                        }
                    }
                    if (def.id in snapshot?.editable.orEmpty()) {
                        DsHairlineDivider()
                        DsSettingsRow(title = stringResource(R.string.shared_mcp_edit), icon = DsRoundedIcons.Edit, enabled = !busy,
                            onClick = {
                                editing = def
                                draft = McpDraft(name = def.name, remote = def.remote, url = def.url,
                                    headers = def.headers.entries.joinToString("\n") { it.key + ": " + it.value },
                                    command = def.command.joinToString(" ") { "'" + it.replace("'", "'\"'\"'") + "'" },
                                    env = def.env.entries.joinToString("\n") { it.key + "=" + it.value }, isNew = false)
                            })
                    }
                    if (def.assignments.isEmpty()) {
                        DsHairlineDivider()
                        DsSettingsRow(title = stringResource(R.string.shared_mcp_remove), icon = DsRoundedIcons.Delete,
                            destructive = true, enabled = !busy, onClick = { removing = def })
                    }
                }
            }
        }
        SettingsSectionFooter(stringResource(R.string.shared_mcp_scope))

    if (showPresets) {
        DsActionSheet(onDismiss = { showPresets = false }) { launch ->
            val presets = listOf(
                Triple("terminal", "/terminal", R.string.shared_mcp_terminal),
                Triple("android", "/android", R.string.shared_mcp_android),
                Triple("theme", "/theme", R.string.shared_mcp_theme)
            )
            DsSectionHeader(stringResource(R.string.shared_mcp_presets))
            presets.forEach { (name, path, label) ->
                DsActionItem(text = { androidx.compose.material3.Text(stringResource(label)) }, onClick = launch {
                    showPresets = false
                    val deviceId = android.provider.Settings.Secure.getString(context.contentResolver,
                        android.provider.Settings.Secure.ANDROID_ID).orEmpty()
                    editing = null
                    draft = McpDraft(name = name, url = "http://127.0.0.1:" + AndroidLocalBridgeServer.instance.boundPort + path,
                        headers = if (deviceId.isBlank()) "" else "X-Device-Id: " + deviceId)
                })
            }
        }
    }
    draft?.let { value ->
        AgentMcpServerEditor(value, serverHint = stringResource(R.string.shared_mcp_scope), onDismiss = { draft = null }) { saved, done ->
            val old = editing
            val def = SharedMcpDefinition(name = saved.name.trim(),
                url = if (saved.remote) saved.url.trim() else "",
                headers = if (saved.remote) runCatching { pairs(saved.headers, ':') }.getOrElse {
                    failed = true; done(); return@AgentMcpServerEditor
                } else emptyMap(),
                command = if (saved.remote) emptyList() else splitMcpCommand(saved.command),
                env = if (saved.remote) emptyMap() else runCatching { pairs(saved.env, '=') }.getOrElse {
                    failed = true; done(); return@AgentMcpServerEditor
                })
            perform {
                try {
                    if (old == null) manager.add(def) else manager.replace(def.copy(id = old.id))
                    draft = null
                    editing = null
                } finally { done() }
            }
        }
    }
    removing?.let { def ->
        DsConfirmDialog(title = stringResource(R.string.shared_mcp_remove), message = def.name,
            confirmLabel = stringResource(R.string.shared_mcp_remove), dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true, onConfirm = { removing = null; perform { manager.remove(def.id) } },
            onDismiss = { removing = null })
    }
}
