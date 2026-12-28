package com.agclio.ui.settings

import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.ui.designsystem.dsPopupMenuTrigger
import com.agclio.ui.designsystem.DsPopupSourceKind
import com.agclio.core.resources.R
import com.agclio.data.agent.extensions.SharedMcpDefinition
import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.SharedMcpSnapshot
import com.agclio.data.agent.extensions.SharedMcpState
import com.agclio.data.local.SharedMcpOAuthClient
import com.agclio.data.local.SharedMcpOAuthRecord
import com.agclio.data.local.SharedMcpOAuthStatus
import com.agclio.data.local.SharedMcpOAuthStore
import com.agclio.data.remote.AndroidAutomationMcpPreset
import com.agclio.data.remote.AndroidLocalBridgeServer
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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
    requireNotNull(parseMcpFieldLines(text, delimiter)) { "Invalid configuration field" }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SharedMcpContent(
    manager: SharedMcpManager,
    inventoryRevision: Int = 0,
    onBusyChanged: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    val bridge = AndroidLocalBridgeServer.instance
    val phone = bridge.androidAutomationPreset()
    val scope = rememberCoroutineScope()
    val project by com.agclio.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val projectPath = project?.path?.takeIf { it.isNotBlank() }
    val nativeAgy = usesNativeAgySettings()
    var workspaceScope by remember(projectPath, nativeAgy) { mutableStateOf(false) }
    val agyWorkspace = projectPath.takeIf { nativeAgy && workspaceScope }
    observedSettingsReadEpoch(context)
    val owner = manager.readOwner(agyWorkspace)
    val readState = settingsReadDisplay(SharedMcpSettingsRead.projection, owner)
    val snapshot = readState?.snapshot
    var requested by remember { mutableStateOf<Pair<com.agclio.data.agent.extensions.SharedMcpReadOwner, Int>?>(null) }
    var busy by remember(owner) { mutableStateOf(false) }
    var importBusy by remember(owner) { mutableStateOf(false) }
    var mutating by remember(owner) { mutableStateOf(false) }
    var failed by remember(owner) { mutableStateOf(false) }
    var draft by remember(owner) { mutableStateOf<McpDraft?>(null) }
    var editing by remember(owner) { mutableStateOf<SharedMcpDefinition?>(null) }
    var removing by remember(owner) { mutableStateOf<SharedMcpDefinition?>(null) }
    var selectedDefId by remember(owner) { mutableStateOf<String?>(null) }
    var showPresets by remember(owner) { mutableStateOf(false) }
    var showAdvanced by remember(owner, selectedDefId) { mutableStateOf(false) }
    var enableSelection by remember(owner) { mutableStateOf<SharedMcpDefinition?>(null) }
    var lastReceipt by remember(owner) { mutableStateOf<com.agclio.data.agent.extensions.SharedMcpBatchResult?>(null) }
    var oauthRecords by remember(owner) { mutableStateOf<Map<String, SharedMcpOAuthRecord>>(emptyMap()) }
    var oauthBusy by remember(owner) { mutableStateOf(false) }
    var oauthError by remember(owner, selectedDefId) { mutableStateOf<String?>(null) }

    suspend fun refresh(force: Boolean = true) { SharedMcpSettingsRead.refresh(manager, owner, force).getOrThrow() }
    fun perform(onSkipped: () -> Unit = {}, action: suspend () -> Unit) {
        if (busy || importBusy) {
            onSkipped()
            return
        }
        busy = true
        mutating = true
        onBusyChanged(true)
        failed = false
        lastReceipt = null
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            finally {
                try { refresh() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed = true }
                finally { busy = false; mutating = false; onBusyChanged(importBusy) }
            }
        }
    }
    LaunchedEffect(owner, inventoryRevision) {
        val previous = requested
        requested = owner to inventoryRevision
        val force = previous != null && previous.first == owner && previous.second != inventoryRevision
        if (previous == null && SharedMcpSettingsRead.projection.states.value[owner]?.snapshot != null) return@LaunchedEffect
        busy = snapshot == null
        failed = false
        try { refresh(force) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
        finally { busy = false }
    }

    LaunchedEffect(snapshot?.definitions) {
        oauthRecords = runCatching { SharedMcpOAuthStore.readAll(context) }.getOrDefault(emptyMap())
    }
    androidx.compose.runtime.SideEffect { onBusyChanged(mutating || importBusy || oauthBusy) }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { onBusyChanged(false) } }
    val addCardDraft = draft?.takeIf { editing == null }
    addCardDraft?.let { initial ->
        key(initial) {
            DsBottomSheet(
                title = stringResource(R.string.codex_mcp_page_add_an_mcp_server),
                onDismiss = { draft = null },
                dismissible = !importBusy
            ) {
                DsSheetScrollColumn(
                    contentPadding = PaddingValues(
                        start = AgclioDesign.spacing.lg,
                        end = AgclioDesign.spacing.lg,
                        bottom = AgclioDesign.spacing.lg
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                ) {
                    SharedMcpAddContent(
                        manager = manager,
                        initial = initial,
                        workspace = agyWorkspace,
                        onDismiss = { draft = null },
                        onChanged = {
                            scope.launch {
                                try { refresh() }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { failed = true }
                            }
                        },
                        onBusyChanged = { importBusy = it; onBusyChanged(it || mutating) }
                    )
                }
            }
        }
    }
    DsSettingsGroup(2, dividerStartIndent = 54.dp) { index ->
        when (index) {
            0 -> DsSettingsRow(
                title = stringResource(R.string.shared_mcp_add),
                icon = DsRoundedIcons.Add,
                enabled = !busy&&!importBusy,
                showChevron = true,
                onClick = {
                    editing = null
                    draft = McpDraft()
                }
            )
            else -> Box {
                val popupTrigger = rememberDsPopupTriggerState()
                DsSettingsRow(
                    title = stringResource(R.string.shared_mcp_presets),
                    modifier = Modifier.dsPopupMenuTrigger(expanded = showPresets, trigger = popupTrigger, onOpen = { showPresets = true }, enabled = !busy && !importBusy, kind = DsPopupSourceKind.BARE),
                    icon = DsRoundedIcons.Mcp,
                    enabled = !busy&&!importBusy,
                    onClick = { showPresets = true }
                )
                DsAnchoredPopup(
                    expanded = showPresets,
                    trigger = popupTrigger,
                    onDismissRequest = { showPresets = false },
                    fitContent = true
                ) {
                    val presets = listOf(
                        Triple("terminal", "/terminal", R.string.shared_mcp_terminal),
                        Triple("theme", "/theme", R.string.shared_mcp_theme),
                        Triple(
                            com.agclio.data.remote.AndroidLocalBridgeServer.WEB_PREVIEW_MCP_NAME,
                            com.agclio.data.webpreview.WebPreviewMcp.PATH,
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
    if ((busy || readState?.refreshing != false) && snapshot == null) DsLoadingRow(label = stringResource(R.string.shared_mcp_loading))
    if (failed || readState?.error != null) DsHintBanner(text = stringResource(R.string.shared_mcp_failure), tone = DsStatusTone.DANGER)
    lastReceipt?.let { receipt ->
        val text=receipt.receiptSummary(context)
        if(text.isNotBlank())DsHintBanner(text, tone=if(receipt.hasUnconfirmedTargets())DsStatusTone.WARNING else DsStatusTone.NEUTRAL)
    }
    val list = snapshot?.definitions.orEmpty().filterNot {
        AndroidAutomationMcpPreset.isAppPreset(it.url, it.headers) ||
            it.name == AndroidAutomationMcpPreset.SERVER || it.name.equals("android", true)
    }
    if (list.isEmpty() && snapshot != null) {
        DsEmptyState(icon = DsRoundedIcons.Mcp, title = stringResource(R.string.shared_mcp_empty))
    }
    if (list.isNotEmpty()) {
        // Slim MCP rows: <= 2 lines (name + 1-line transport/assignment summary) + 1 right control (chevron).
        DsSettingsGroup(list.size, dividerStartIndent = 54.dp) { index ->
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
                    add(stringResource(R.string.shared_mcp_next_session,"ACP"))
                }
            }
            val summary = listOfNotNull(
                transport,
                if (assignedLabels.isEmpty()) stringResource(R.string.shared_mcp_unassigned)
                else assignedLabels.joinToString(", ")
            ).joinToString(" · ")

            val currentScope=runCatching{manager.activationScope(agyWorkspace,def.remote)}.getOrNull()
            val active=currentScope?.let{manager.activeTargets(def,it)}.orEmpty()
            val remembered=currentScope?.let{manager.ownedTargets(def,it)}.orEmpty()
            val on=active.isNotEmpty()
            DsSettingsRow(
                title = def.name,
                subtitle = summary,
                icon = DsRoundedIcons.Mcp,
                trailing={DsSwitch(checked=on,enabled=!busy&&currentScope!=null,onCheckedChange={checked->
                    val captured=currentScope?:return@DsSwitch
                    if(checked&&(remembered.isEmpty()||remembered.any{it !in captured.targets})) enableSelection=def
                    else{
                        val targets=if(checked)remembered else active
                        if(targets.isNotEmpty())perform{lastReceipt=manager.setEnabledForScope(def.id,captured,checked,targets)}
                    }
                })},
                onClick = { selectedDefId = def.id }
            )
        }
    }
    SettingsSectionFooter(stringResource(R.string.shared_mcp_scope))
    enableSelection?.let{definition -> SharedMcpActivationSheet(manager,definition,agyWorkspace,existing=true,
        onDismiss={enableSelection=null},onComplete={result->
            enableSelection=null
            lastReceipt=result
            scope.launch{try{refresh()}catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){failed=true}}
        })}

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

        fun setAdvancedTarget(provider:String, enabled:Boolean){
            val targetScope=runCatching{manager.activationScope(agyWorkspace,activeDef.remote)}.getOrNull()?:return
            val candidates=(targetScope.targets+manager.ownedTargets(activeDef,targetScope)).distinct()
            val target=candidates.firstOrNull{it.provider==provider && (provider!="agy"||it.workspace==agyWorkspace)}?:return
            perform{lastReceipt=manager.setEnabledForScope(activeDef.id,targetScope,enabled,listOf(target))}
        }
        DsBottomSheet(
            onDismiss = { selectedDefId = null },
            dismissible = !showAdvanced
        ) {
            BackHandler(enabled = showAdvanced) { showAdvanced = false }
            DsMorphingContent(
                targetState = showAdvanced,
                modifier = Modifier.fillMaxWidth(),
                direction = { _, to -> if (to) 1 else -1 },
                label = "shared_mcp_detail_route"
            ) { advanced ->
                Column(
                    modifier = Modifier.fillMaxWidth()
                        .padding(horizontal = SettingsDesign.PageGutter)
                        .padding(bottom = SettingsDesign.PageGutter),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                ) {
                    DsSheetHeader(
                        title = if (advanced) stringResource(R.string.shared_mcp_advanced) else activeDef.name,
                        leading = if (advanced) {
                            {
                                DsTopBarIconButton(
                                    icon = DsRoundedIcons.Back,
                                    contentDescription = stringResource(R.string.agent_approval_panel_back),
                                    onClick = { showAdvanced = false }
                                )
                            }
                        } else null
                    )
                    DsSheetScrollColumn(
                        modifier = Modifier.weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                    ) {
                        if (advanced) {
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
                                                        if (action != null) setAdvancedTarget(agent.name.lowercase(java.util.Locale.ROOT), action)
                                                    }
                                                )
                                            },
                                            onClick = {
                                                if (action != null) setAdvancedTarget(agent.name.lowercase(java.util.Locale.ROOT), action)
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
                                                    onCheckedChange = { setAdvancedTarget("acp", !acpChecked) }
                                                )
                                            },
                                            onClick = { setAdvancedTarget("acp", !acpChecked) }
                                        )
                                    }
                                }
                            }
                            DsSettingsGroup(assignmentRows.size) { index ->
                                assignmentRows[index]()
                            }
                        } else {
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
                                val isOAuthCandidate = activeDef.remote && activeDef.url.isNotBlank() &&
                                    !AndroidAutomationMcpPreset.isAppPreset(activeDef.url, activeDef.headers)
                                if (isOAuthCandidate) {
                                    val oauthRecord = oauthRecords[activeDef.id]?.takeIf { it.serverUrl == activeDef.url.trim() }
                                    val oauthStatus = oauthRecord?.statusAt(System.currentTimeMillis() / 1000L)
                                        ?: SharedMcpOAuthStatus.NONE
                                    val oauthLabel = when (oauthStatus) {
                                        SharedMcpOAuthStatus.AUTHORIZED -> "已授权"
                                        SharedMcpOAuthStatus.EXPIRING_SOON -> "即将过期"
                                        SharedMcpOAuthStatus.EXPIRED -> "已过期"
                                        SharedMcpOAuthStatus.NONE -> "未授权"
                                    }
                                    add(DsKeyValueItem("OAuth", oauthLabel))
                                }
                                if (activeDef.nativeName.isNotBlank() && activeDef.nativeName != activeDef.name) {
                                    add(DsKeyValueItem("ID", activeDef.nativeName, monospace = true))
                                }
                            }

                            DsKeyValueCard(detailRows)
                            oauthError?.let { message ->
                                DsHintBanner(
                                    text = message,
                                    tone = DsStatusTone.DANGER
                                )
                            }
                            if (oldPhoneAddress) {
                                DsHintBanner(
                                    text = stringResource(
                                        if (canEdit) R.string.phone_preset_old_address
                                        else R.string.phone_preset_old_address_assigned
                                    ),
                                    tone = DsStatusTone.WARNING
                                )
                            }
                            val isOAuthCandidate = activeDef.remote && activeDef.url.isNotBlank() &&
                                !AndroidAutomationMcpPreset.isAppPreset(activeDef.url, activeDef.headers)
                            val oauthRecord = if (isOAuthCandidate) {
                                oauthRecords[activeDef.id]?.takeIf { it.serverUrl == activeDef.url.trim() }
                            } else {
                                null
                            }
                            val sheetActions = buildList<@Composable () -> Unit> {
                                if (isOAuthCandidate) {
                                    add {
                                        DsSettingsRow(
                                            title = if (oauthRecord == null) "OAuth 授权" else "重新授权 OAuth",
                                            subtitle = if (oauthBusy) "等待浏览器完成授权…" else null,
                                            icon = DsRoundedIcons.Key,
                                            showChevron = true,
                                            enabled = !busy && !oauthBusy,
                                            onClick = {
                                                oauthBusy = true
                                                oauthError = null
                                                scope.launch {
                                                    var activeSessionId: String? = null
                                                    try {
                                                        val session = SharedMcpOAuthClient.startAuthorization(context, activeDef.url)
                                                        activeSessionId = session.sessionId
                                                        SharedMcpOAuthClient.openAuthorizationInBrowser(context, session.authorizationUrl)
                                                        val record = SharedMcpOAuthClient.awaitAndSave(context, activeDef.id, activeDef.url, session)
                                                        activeSessionId = null
                                                        manager.updateAuthorizationHeader(activeDef.id, record.authorizationHeaderValue())
                                                        oauthRecords = runCatching { SharedMcpOAuthStore.readAll(context) }.getOrDefault(oauthRecords)
                                                        refresh(true)
                                                    } catch (cancelled: CancellationException) {
                                                        activeSessionId?.let { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { SharedMcpOAuthClient.cancelAuthorization(context, it) } }
                                                        throw cancelled
                                                    } catch (e: Exception) {
                                                        activeSessionId?.let { SharedMcpOAuthClient.cancelAuthorization(context, it) }
                                                        oauthError = e.message?.takeIf { it.isNotBlank() } ?: "OAuth 授权失败"
                                                    } finally {
                                                        oauthBusy = false
                                                    }
                                                }
                                            }
                                        )
                                    }
                                    if (oauthRecord?.refreshToken != null) {
                                        add {
                                            DsSettingsRow(
                                                title = "刷新 OAuth Token",
                                                icon = DsRoundedIcons.Refresh,
                                                enabled = !busy && !oauthBusy,
                                                onClick = {
                                                    oauthBusy = true
                                                    oauthError = null
                                                    scope.launch {
                                                        try {
                                                            val refreshed = SharedMcpOAuthClient.refreshAndSave(context, activeDef.id, activeDef.url)
                                                            manager.updateAuthorizationHeader(activeDef.id, refreshed.authorizationHeaderValue())
                                                            oauthRecords = runCatching { SharedMcpOAuthStore.readAll(context) }.getOrDefault(oauthRecords)
                                                            refresh(true)
                                                        } catch (cancelled: CancellationException) {
                                                            throw cancelled
                                                        } catch (e: Exception) {
                                                            oauthError = e.message?.takeIf { it.isNotBlank() } ?: "刷新 Token 失败"
                                                        } finally {
                                                            oauthBusy = false
                                                        }
                                                    }
                                                }
                                            )
                                        }
                                    }
                                    if (oauthRecord != null) {
                                        add {
                                            DsSettingsRow(
                                                title = "断开 OAuth 授权",
                                                icon = DsRoundedIcons.Logout,
                                                destructive = true,
                                                enabled = !busy && !oauthBusy,
                                                onClick = {
                                                    oauthBusy = true
                                                    oauthError = null
                                                    scope.launch {
                                                        try {
                                                            SharedMcpOAuthStore.remove(context, activeDef.id)
                                                            manager.updateAuthorizationHeader(activeDef.id, null)
                                                            oauthRecords = runCatching { SharedMcpOAuthStore.readAll(context) }.getOrDefault(emptyMap())
                                                            refresh(true)
                                                        } catch (cancelled: CancellationException) {
                                                            throw cancelled
                                                        } catch (e: Exception) {
                                                            oauthError = e.message?.takeIf { it.isNotBlank() } ?: "清除 OAuth 授权失败"
                                                        } finally {
                                                            oauthBusy = false
                                                        }
                                                    }
                                                }
                                            )
                                        }
                                    }
                                }
                                add {
                                    DsSettingsRow(
                                        title = stringResource(R.string.shared_mcp_advanced),
                                        icon = DsRoundedIcons.Settings,
                                        showChevron = true,
                                        onClick = { showAdvanced = true }
                                    )
                                }
                                AgentKind.entries.filter { states[it] == SharedMcpState.MISSING }.forEach { agent ->
                                    add {
                                        DsSettingsRow(
                                            title = stringResource(R.string.shared_mcp_clear_pending, agentName(agent)),
                                            icon = DsRoundedIcons.Delete,
                                            enabled = !busy,
                                            onClick = { setAdvancedTarget(agent.name.lowercase(java.util.Locale.ROOT), false) }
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
                            DsSettingsGroup(sheetActions.size, dividerStartIndent = 54.dp) { index ->
                                sheetActions[index]()
                            }
                        }
                    }
                }
            }
        }
    }

    val editingDef = editing
    draft?.takeIf { editingDef != null }?.let { value ->
        AgentMcpServerEditor(
            value,
            serverHint = stringResource(R.string.shared_mcp_scope),
            onDismiss = { draft = null; editing = null }
        ) { saved, done ->
            val old = editing ?: run{done();return@AgentMcpServerEditor}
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
                    manager.replace(def.copy(id = old.id,targetScopes=old.targetScopes))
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
