package ai.antigem.ui.settings

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPresetChip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyMcpManager
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.extensions.SharedMcpDefinition
import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.SharedMcpSnapshot
import ai.antigem.data.agent.extensions.SharedMcpState
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.remote.AndroidAutomationMcpPreset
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
    AgentKind.DSH -> "DeepSeek DSH"
}

private fun pairs(text: String, delimiter: Char): Map<String, String> =
    text.lineSequence().filter { it.isNotBlank() }.associate { line ->
        val split = line.indexOf(delimiter)
        require(split > 0) { "Invalid configuration field" }
        line.substring(0, split).trim() to line.substring(split + 1).trim()
    }

@Composable
internal fun SharedMcpContent(
    agy: AgyMcpManager,
    claude: ClaudeConfigManager?,
    codex: CodexChatBackend?,
    openCode: OpenCodeChatBackend?,
    agents: Set<AgentKind>,
    dsh: DshChatBackend? = null
) {
    val context = LocalContext.current
    val manager = remember(context, agy, claude, codex, openCode, agents, dsh) {
        SharedMcpManager(context, agy, claude, codex, openCode, agents, dsh)
    }
    val bridge = AndroidLocalBridgeServer.instance
    val phone = bridge.androidAutomationPreset()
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
            SettingsSection(
                footer = if (agyWorkspace == null) "AGY 分配写入官方全局 MCP 文件；其他 Agent 的作用域不变。"
                else "AGY 分配写入当前工作区 .agents/mcp_config.json；其他 Agent 的作用域不变。"
            ) {
                DsSlidingSelector(options = listOf(DsSegmentOption(false, "AGY 全局"),
                    DsSegmentOption(true, "AGY 工作区", enabled = projectPath != null)),
                    selected = workspaceScope, onSelect = { if (!busy && (!it || projectPath != null)) workspaceScope = it },
                    enabled = !busy, equalWidth = true)
            }
        }
        DsSettingsGroup(2) { index ->
            when (index) {
                0 -> DsSettingsRow(title = stringResource(R.string.shared_mcp_add), icon = DsRoundedIcons.Add,
                    enabled = !busy, onClick = { editing = null; draft = McpDraft() })
                else -> Box {
                    DsSettingsRow(title = stringResource(R.string.shared_mcp_presets), icon = DsRoundedIcons.Mcp,
                        enabled = !busy, onClick = { showPresets = true })
                    DsAnchoredPopup(
                        expanded = showPresets,
                        onDismissRequest = { showPresets = false },
                        fitContent = true
                    ) {
                        val presets = listOf(
                            Triple("terminal", "/terminal", R.string.shared_mcp_terminal),
                            Triple("android", "", R.string.shared_mcp_android),
                            Triple("theme", "/theme", R.string.shared_mcp_theme)
                        )
                        presets.forEach { (name, path, label) ->
                            DsActionItem(
                                text = { Text(stringResource(if (name == "android" && phone == null)
                                    R.string.phone_preset_android_unavailable else label)) },
                                leadingIcon = { Icon(DsRoundedIcons.Mcp, null) },
                                enabled = name != "android" || phone != null,
                                onClick = {
                                    showPresets = false
                                    if (name == "android") {
                                        bridge.androidAutomationPreset()?.let { live ->
                                            editing = null
                                            draft = McpDraft(name = name, url = live.url,
                                                headers = live.headers.entries.joinToString("\n") { (key, value) -> "$key: $value" })
                                        }
                                    } else {
                                        val deviceId = android.provider.Settings.Secure.getString(context.contentResolver,
                                            android.provider.Settings.Secure.ANDROID_ID).orEmpty()
                                        editing = null
                                        draft = McpDraft(name = name, url = "http://127.0.0.1:" + bridge.boundPort + path,
                                            headers = if (deviceId.isBlank()) "" else "X-Device-Id: " + deviceId)
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
        if (busy) DsLoadingRow(label = stringResource(R.string.shared_mcp_loading))
        if (failed) DsHintBanner(text = stringResource(R.string.shared_mcp_failure), tone = DsStatusTone.DANGER)
        val list = snapshot?.definitions.orEmpty()
        if (list.isEmpty() && snapshot != null) DsEmptyState(icon = DsRoundedIcons.Mcp,
            title = stringResource(R.string.shared_mcp_empty))
        list.forEach { def ->
            val canEdit = def.id in snapshot?.editable.orEmpty()
            val oldPhoneAddress = def.name.equals("android", ignoreCase = true) &&
                phone?.hasOldAddress(def.url, def.headers) == true
            val canRemove = def.assignments.isEmpty()
            val agyState = snapshot?.states?.get(def.id)?.get(AgentKind.AGY)
            val agyMissing = snapshot?.nativeAgyScope == true && agyState == SharedMcpState.MISSING
            val agyNativeEnabled = if (snapshot?.nativeAgyScope == true && agyState == SharedMcpState.ASSIGNED) {
                snapshot?.nativeAgyEnabled?.get(def.id)
            } else null
            val hasMenu = canEdit || canRemove || agyMissing || agyNativeEnabled != null
            SettingsContentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = def.name,
                            style = AgclioDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (def.nativeName.isNotBlank() && def.nativeName != def.name) {
                            Text(
                                text = if (def.assignments.isEmpty()) stringResource(R.string.shared_mcp_unassigned) else def.nativeName,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (hasMenu) {
                        Box {
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = def.name,
                                enabled = !busy,
                                onClick = { expanded = def.id },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DsAnchoredPopup(
                                expanded = expanded == def.id,
                                onDismissRequest = { if (expanded == def.id) expanded = null },
                                fitContent = true
                            ) {
                                if (agyMissing) {
                                    DsActionItem(
                                        text = { Text("同步到 AGY CLI") },
                                        leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                        enabled = !busy,
                                        onClick = {
                                            expanded = null
                                            perform { manager.assign(def.id, AgentKind.AGY, true, agyWorkspace) }
                                        }
                                    )
                                }
                                if (agyNativeEnabled != null) {
                                    DsActionItem(
                                        text = { Text(if (agyNativeEnabled) "停用 AGY 原生配置" else "启用 AGY 原生配置") },
                                        leadingIcon = { Icon(DsRoundedIcons.Mcp, null) },
                                        enabled = !busy,
                                        onClick = {
                                            expanded = null
                                            perform { manager.setNativeAgyEnabled(def.id, !agyNativeEnabled, agyWorkspace) }
                                        }
                                    )
                                }
                                if (canEdit) {
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.shared_mcp_edit)) },
                                        leadingIcon = { Icon(DsRoundedIcons.Edit, null) },
                                        enabled = !busy,
                                        onClick = {
                                            expanded = null
                                            editing = def
                                            draft = McpDraft(name = def.name, remote = def.remote,
                                                url = if (oldPhoneAddress) phone?.url ?: def.url else def.url,
                                                headers = def.headers.entries.joinToString("\n") { it.key + ": " + it.value },
                                                command = def.command.joinToString(" ") { "'" + it.replace("'", "'\"'\"'") + "'" },
                                                env = def.env.entries.joinToString("\n") { it.key + "=" + it.value }, isNew = false)
                                        }
                                    )
                                }
                                if (canRemove) {
                                    DsHairlineDivider()
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.shared_mcp_remove), color = AppColors.danger) },
                                        leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                        enabled = !busy,
                                        onClick = { expanded = null; removing = def }
                                    )
                                }
                            }
                        }
                    }
                }
                if (oldPhoneAddress) Hint(stringResource(if (canEdit) R.string.phone_preset_old_address
                    else R.string.phone_preset_old_address_assigned))
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(top = AgclioDesign.spacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AgentKind.entries.forEach { agent ->
                        val state = snapshot?.states?.get(def.id)?.get(agent) ?: SharedMcpState.UNAVAILABLE
                        val checked = state == SharedMcpState.ASSIGNED || state == SharedMcpState.PENDING_SESSION || state == SharedMcpState.MISSING
                        val canToggle = !busy && (!oldPhoneAddress || checked) && state in listOf(SharedMcpState.OFF, SharedMcpState.ASSIGNED, SharedMcpState.PENDING_SESSION, SharedMcpState.MISSING)
                        DsPresetChip(
                            label = agentName(agent),
                            selected = checked,
                            enabled = canToggle,
                            onClick = { perform { manager.assign(def.id, agent, !checked, agyWorkspace) } }
                        )
                    }
                    if (snapshot?.acpAvailable == true) {
                        val acpChecked = def.id in snapshot?.acpAssigned.orEmpty()
                        DsPresetChip(
                            label = if (AndroidAutomationMcpPreset.isAppPreset(def.url, def.headers))
                                stringResource(R.string.phone_acp_http_only) else "通用 ACP",
                            selected = acpChecked,
                            enabled = !busy && (!oldPhoneAddress || acpChecked),
                            onClick = { perform { manager.assignGenericAcp(def.id, !acpChecked) } }
                        )
                    }
                }
            }
        }
        SettingsSectionFooter(stringResource(R.string.shared_mcp_scope))


    draft?.let { value ->
        AgentMcpServerEditor(
            value, serverHint = stringResource(R.string.shared_mcp_scope), onDismiss = { draft = null },
            sharedNames = if (editing == null && value == McpDraft()) snapshot?.definitions?.map { it.name } else null
        ) { saved, done ->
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
