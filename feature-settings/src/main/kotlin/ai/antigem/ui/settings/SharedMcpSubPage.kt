package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyMcpManager
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.agent.extensions.SharedMcpDefinition
import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.SharedMcpSnapshot
import ai.antigem.data.agent.extensions.SharedMcpState
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.remote.AndroidAutomationMcpPreset
import ai.antigem.data.remote.AndroidLocalBridgeServer
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun agentName(agent: AgentKind) = when (agent) {
    AgentKind.AGY -> "Antigravity"
    AgentKind.CLAUDE -> "Claude Code"
    AgentKind.CODEX -> "Codex"
    AgentKind.OPENCODE -> "OpenCode"
    AgentKind.DSH -> "DeepSeek DSH"
}

internal fun SharedMcpState.isSelectedForSharedMcp(): Boolean =
    this == SharedMcpState.ASSIGNED || this == SharedMcpState.PENDING_SESSION

internal fun SharedMcpState.sharedMcpChipAction(oldAddress: Boolean): Boolean? = when (this) {
    SharedMcpState.ASSIGNED, SharedMcpState.PENDING_SESSION -> false
    SharedMcpState.OFF, SharedMcpState.MISSING -> if (oldAddress) null else true
    SharedMcpState.CONFLICT, SharedMcpState.UNAVAILABLE -> null
}

@Composable
private fun sharedMcpAssignmentLabel(agent: AgentKind, state: SharedMcpState): String = when (state) {
    SharedMcpState.MISSING -> stringResource(R.string.shared_mcp_pending_sync, agentName(agent))
    SharedMcpState.PENDING_SESSION -> stringResource(R.string.shared_mcp_next_session, agentName(agent))
    else -> agentName(agent)
}

private fun pairs(text: String, delimiter: Char): Map<String, String> =
    text.lineSequence().filter { it.isNotBlank() }.associate { line ->
        val split = line.indexOf(delimiter)
        require(split > 0) { "Invalid configuration field" }
        line.substring(0, split).trim() to line.substring(split + 1).trim()
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SharedMcpContent(
    agy: AgyMcpManager,
    claude: ClaudeConfigManager?,
    codex: CodexChatBackend?,
    openCode: OpenCodeChatBackend?,
    agents: Set<AgentKind>,
    dsh: DshChatBackend? = null,
    inventoryRevision: Int = 0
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
    var snapshot by remember(manager, agyWorkspace) { mutableStateOf<SharedMcpSnapshot?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<McpDraft?>(null) }
    var editing by remember { mutableStateOf<SharedMcpDefinition?>(null) }
    var removing by remember { mutableStateOf<SharedMcpDefinition?>(null) }
    var selectedDefId by remember { mutableStateOf<String?>(null) }
    var showPresets by remember { mutableStateOf(false) }

    suspend fun refresh() { snapshot = manager.snapshot(agyWorkspace) }
    fun perform(onSkipped: () -> Unit = {}, action: suspend () -> Unit) {
        if (busy) {
            onSkipped()
            return
        }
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
    LaunchedEffect(manager, agyWorkspace, inventoryRevision) {
        busy = true
        failed = false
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
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(false, "AGY 全局"),
                    DsSegmentOption(true, "AGY 工作区", enabled = projectPath != null)
                ),
                selected = workspaceScope,
                onSelect = { if (!busy && (!it || projectPath != null)) workspaceScope = it },
                enabled = !busy
            )
        }
    }
    val addCardDraft = draft?.takeIf { editing == null }
    AgentMcpAddCard(
        expanded = addCardDraft != null,
        initial = addCardDraft ?: McpDraft(),
        serverHint = stringResource(R.string.shared_mcp_scope),
        sharedNames = if (addCardDraft == McpDraft()) snapshot?.definitions?.map { it.name } else null,
        onDismiss = { draft = null },
        onSave = { saved, done ->
            val def = SharedMcpDefinition(
                name = saved.name.trim(),
                url = if (saved.remote) saved.url.trim() else "",
                headers = if (saved.remote) runCatching { pairs(saved.headers, ':') }.getOrElse {
                    failed = true; done(); return@AgentMcpAddCard
                } else emptyMap(),
                command = if (saved.remote) emptyList() else splitMcpCommand(saved.command),
                env = if (saved.remote) emptyMap() else runCatching { pairs(saved.env, '=') }.getOrElse {
                    failed = true; done(); return@AgentMcpAddCard
                }
            )
            perform(onSkipped = done) {
                try {
                    manager.add(def)
                    draft = null
                } finally { done() }
            }
        }
    )
    DsSettingsGroup(2) { index ->
        when (index) {
            0 -> DsSettingsRow(
                title = stringResource(R.string.shared_mcp_add),
                icon = DsRoundedIcons.Add,
                enabled = !busy,
                expanded = addCardDraft != null,
                onClick = {
                    if (addCardDraft != null) {
                        draft = null
                    } else {
                        editing = null
                        draft = McpDraft()
                    }
                }
            )
            else -> Box {
                DsSettingsRow(
                    title = stringResource(R.string.shared_mcp_presets),
                    icon = DsRoundedIcons.Mcp,
                    enabled = !busy,
                    onClick = { showPresets = true }
                )
                DsAnchoredPopup(
                    expanded = showPresets,
                    onDismissRequest = { showPresets = false },
                    fitContent = true
                ) {
                    val presets = listOf(
                        Triple("terminal", "/terminal", R.string.shared_mcp_terminal),
                        Triple("theme", "/theme", R.string.shared_mcp_theme),
                        Triple(
                            ai.antigem.data.remote.AndroidLocalBridgeServer.WEB_PREVIEW_MCP_NAME,
                            ai.antigem.data.webpreview.WebPreviewMcp.PATH,
                            R.string.shared_mcp_web_preview,
                        ),
                    )
                    presets.forEach { (name, path, label) ->
                        DsActionItem(
                            text = { Text(stringResource(label)) },
                            leadingIcon = { Icon(DsRoundedIcons.Mcp, null) },
                            enabled = true,
                            onClick = {
                                showPresets = false
                                val deviceId = android.provider.Settings.Secure.getString(
                                    context.contentResolver,
                                    android.provider.Settings.Secure.ANDROID_ID
                                ).orEmpty()
                                editing = null
                                draft = McpDraft(
                                    name = name,
                                    url = "http://127.0.0.1:" + bridge.boundPort + path,
                                    headers = if (deviceId.isBlank()) "" else "X-Device-Id: " + deviceId
                                )
                            }
                        )
                    }
                }
            }
        }
    }
    if (busy) DsLoadingRow(label = stringResource(R.string.shared_mcp_loading))
    if (failed) DsHintBanner(text = stringResource(R.string.shared_mcp_failure), tone = DsStatusTone.DANGER)
    val list = snapshot?.definitions.orEmpty().filterNot {
        AndroidAutomationMcpPreset.isAppPreset(it.url, it.headers) ||
            it.name == AndroidAutomationMcpPreset.SERVER || it.name.equals("android", true)
    }
    if (list.isEmpty() && snapshot != null) {
        DsEmptyState(icon = DsRoundedIcons.Mcp, title = stringResource(R.string.shared_mcp_empty))
    }
    if (list.isNotEmpty()) {
        // Slim MCP rows: <= 2 lines (name + 1-line transport/assignment summary) + 1 right control (chevron).
        DsSettingsGroup(list.size) { index ->
            val def = list[index]
            val transport = if (def.remote) "HTTP" else stringResource(R.string.claude_settings_screen_stdio)
            val assignedLabels = buildList {
                AgentKind.entries.forEach { agent ->
                    val state = snapshot?.states?.get(def.id)?.get(agent) ?: SharedMcpState.UNAVAILABLE
                    if (state.isSelectedForSharedMcp() || state == SharedMcpState.MISSING) {
                        add(sharedMcpAssignmentLabel(agent, state))
                    }
                }
                if (snapshot?.acpAvailable == true && def.id in snapshot?.acpAssigned.orEmpty()) {
                    add("ACP")
                }
            }
            val summary = listOfNotNull(
                transport,
                if (assignedLabels.isEmpty()) stringResource(R.string.shared_mcp_unassigned)
                else assignedLabels.joinToString(", ")
            ).joinToString(" · ")

            DsSettingsRow(
                title = def.name,
                subtitle = summary,
                showChevron = true,
                onClick = { selectedDefId = def.id }
            )
        }
    }
    SettingsSectionFooter(stringResource(R.string.shared_mcp_scope))

    val activeDef = selectedDefId?.let { id -> list.firstOrNull { it.id == id } }
    if (activeDef != null) {
        val canEdit = activeDef.id in snapshot?.editable.orEmpty()
        val oldPhoneAddress = activeDef.name.equals("android", ignoreCase = true) &&
            phone?.hasOldAddress(activeDef.url, activeDef.headers) == true
        val canRemove = activeDef.assignments.isEmpty()
        val states = snapshot?.states?.get(activeDef.id).orEmpty()
        val agyState = states[AgentKind.AGY]
        val agyNativeEnabled = if (snapshot?.nativeAgyScope == true && agyState == SharedMcpState.ASSIGNED) {
            snapshot?.nativeAgyEnabled?.get(activeDef.id)
        } else null

        DsBottomSheet(
            onDismiss = { selectedDefId = null },
            skipPartiallyExpanded = true
        ) {
            DsSheetScrollColumn(
                contentPadding = PaddingValues(
                    horizontal = AgclioDesign.spacing.lg,
                    vertical = AgclioDesign.spacing.md
                ),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                Text(
                    text = activeDef.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                val detailRows = buildList {
                    add(
                        DsKeyValueItem(
                            label = stringResource(R.string.ordinary_mcp_transport),
                            value = if (activeDef.remote) "HTTP" else stringResource(R.string.claude_settings_screen_stdio)
                        )
                    )
                    if (activeDef.remote && activeDef.url.isNotBlank()) {
                        add(DsKeyValueItem("URL", activeDef.url, monospace = true))
                    } else if (!activeDef.remote && activeDef.command.isNotEmpty()) {
                        add(
                            DsKeyValueItem(
                                label = stringResource(R.string.agy_cloud_ui_command),
                                value = activeDef.command.joinToString(" "),
                                monospace = true
                            )
                        )
                    }
                    if (activeDef.nativeName.isNotBlank() && activeDef.nativeName != activeDef.name) {
                        add(DsKeyValueItem("ID", activeDef.nativeName, monospace = true))
                    }
                }
                DsKeyValueCard(rows = detailRows)

                if (oldPhoneAddress) {
                    DsHintBanner(
                        text = stringResource(
                            if (canEdit) R.string.phone_preset_old_address
                            else R.string.phone_preset_old_address_assigned
                        ),
                        tone = DsStatusTone.WARNING
                    )
                }

                val assignmentRows = buildList<@Composable () -> Unit> {
                    AgentKind.entries.forEach { agent ->
                        val state = states[agent] ?: SharedMcpState.UNAVAILABLE
                        val action = state.sharedMcpChipAction(oldPhoneAddress)
                        val checked = state.isSelectedForSharedMcp()
                        val rowEnabled = !busy && action != null
                        add {
                            val statusNote = when (state) {
                                SharedMcpState.MISSING -> stringResource(R.string.shared_mcp_pending_sync, agentName(agent))
                                SharedMcpState.PENDING_SESSION -> stringResource(R.string.shared_mcp_next_session, agentName(agent))
                                else -> null
                            }
                            DsSettingsRow(
                                title = agentName(agent),
                                subtitle = statusNote,
                                enabled = rowEnabled,
                                trailing = {
                                    DsSwitch(
                                        checked = checked,
                                        enabled = rowEnabled,
                                        onCheckedChange = {
                                            if (action != null) perform { manager.assign(activeDef.id, agent, action, agyWorkspace) }
                                        }
                                    )
                                },
                                onClick = {
                                    if (action != null) perform { manager.assign(activeDef.id, agent, action, agyWorkspace) }
                                }
                            )
                        }
                    }
                    if (snapshot?.acpAvailable == true) {
                        val acpChecked = activeDef.id in snapshot?.acpAssigned.orEmpty()
                        val acpEnabled = !busy && (!oldPhoneAddress || acpChecked)
                        add {
                            val acpTitle = if (AndroidAutomationMcpPreset.isAppPreset(activeDef.url, activeDef.headers))
                                stringResource(R.string.phone_acp_http_only) else "通用 ACP"
                            DsSettingsRow(
                                title = acpTitle,
                                enabled = acpEnabled,
                                trailing = {
                                    DsSwitch(
                                        checked = acpChecked,
                                        enabled = acpEnabled,
                                        onCheckedChange = { perform { manager.assignGenericAcp(activeDef.id, !acpChecked) } }
                                    )
                                },
                                onClick = { perform { manager.assignGenericAcp(activeDef.id, !acpChecked) } }
                            )
                        }
                    }
                }
                DsSettingsGroup(assignmentRows.size) { index -> assignmentRows[index]() }

                val sheetActions = buildList<@Composable () -> Unit> {
                    AgentKind.entries.filter { states[it] == SharedMcpState.MISSING }.forEach { agent ->
                        add {
                            DsSettingsRow(
                                title = stringResource(R.string.shared_mcp_clear_pending, agentName(agent)),
                                icon = DsRoundedIcons.Delete,
                                enabled = !busy,
                                onClick = { perform { manager.assign(activeDef.id, agent, false, agyWorkspace) } }
                            )
                        }
                    }
                    if (agyNativeEnabled != null) {
                        add {
                            DsSettingsRow(
                                title = if (agyNativeEnabled) "停用 AGY 原生配置" else "启用 AGY 原生配置",
                                icon = DsRoundedIcons.Mcp,
                                enabled = !busy,
                                onClick = { perform { manager.setNativeAgyEnabled(activeDef.id, !agyNativeEnabled, agyWorkspace) } }
                            )
                        }
                    }
                    if (canEdit) {
                        add {
                            DsSettingsRow(
                                title = stringResource(R.string.shared_mcp_edit),
                                icon = DsRoundedIcons.Edit,
                                showChevron = true,
                                enabled = !busy,
                                onClick = {
                                    selectedDefId = null
                                    editing = activeDef
                                    draft = McpDraft(
                                        name = activeDef.name,
                                        remote = activeDef.remote,
                                        url = if (oldPhoneAddress) phone?.url ?: activeDef.url else activeDef.url,
                                        headers = activeDef.headers.entries.joinToString("\n") { it.key + ": " + it.value },
                                        command = formatMcpCommand(activeDef.command),
                                        env = activeDef.env.entries.joinToString("\n") { it.key + "=" + it.value },
                                        isNew = false
                                    )
                                }
                            )
                        }
                    }
                    if (canRemove) {
                        add {
                            DsSettingsRow(
                                title = stringResource(R.string.shared_mcp_remove),
                                icon = DsRoundedIcons.Delete,
                                destructive = true,
                                enabled = !busy,
                                onClick = { selectedDefId = null; removing = activeDef }
                            )
                        }
                    }
                }
                if (sheetActions.isNotEmpty()) {
                    DsSettingsGroup(sheetActions.size) { idx -> sheetActions[idx]() }
                }
            }
        }
    }

    val editingDef = editing
    draft?.takeIf { editingDef != null }?.let { value ->
        AgentMcpServerEditor(
            value,
            serverHint = stringResource(R.string.shared_mcp_scope),
            onDismiss = { draft = null; editing = null },
            sharedNames = null
        ) { saved, done ->
            val old = editing
            val def = SharedMcpDefinition(
                name = saved.name.trim(),
                url = if (saved.remote) saved.url.trim() else "",
                headers = if (saved.remote) runCatching { pairs(saved.headers, ':') }.getOrElse {
                    failed = true; done(); return@AgentMcpServerEditor
                } else emptyMap(),
                command = if (saved.remote) emptyList() else splitMcpCommand(saved.command),
                env = if (saved.remote) emptyMap() else runCatching { pairs(saved.env, '=') }.getOrElse {
                    failed = true; done(); return@AgentMcpServerEditor
                }
            )
            perform(onSkipped = done) {
                try {
                    if (old == null) manager.add(def) else manager.replace(def.copy(id = old.id))
                    draft = null
                    editing = null
                } finally { done() }
            }
        }
    }
    removing?.let { def ->
        DsConfirmDialog(
            title = stringResource(R.string.shared_mcp_remove),
            message = def.name,
            confirmLabel = stringResource(R.string.shared_mcp_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = { removing = null; perform { manager.remove(def.id) } },
            onDismiss = { removing = null }
        )
    }
}
