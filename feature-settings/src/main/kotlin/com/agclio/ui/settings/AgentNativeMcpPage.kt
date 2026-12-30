package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.agent.extensions.SharedMcpDefinition
import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.SharedMcpSnapshot
import com.agclio.data.agent.extensions.SharedMcpState
import com.agclio.data.agent.opencode.OpenCodeSessionFacade
import com.agclio.data.agent.opencode.observeNativeSettingsInventoryChanges
import com.agclio.data.agent.opencode.observedInventoryLocation
import com.agclio.data.session.collectConflatedInventoryChanges
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.BrandLogoBadge
import com.agclio.ui.components.BrandLogoResolver
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsKeyValueCard
import com.agclio.ui.designsystem.DsKeyValueItem
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.data.remote.AndroidAutomationMcpPreset
import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.ui.designsystem.DsTopBarExpandButton
import com.agclio.ui.designsystem.dsPopupMenuTrigger
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.Locale

/** 单智能体专属 MCP 管理页：顶栏「+」锚点菜单 + 独立表单 Sheet + 开关列表。 */
@Composable
internal fun AgentNativeMcpPage(
    agent: AgentKind,
    manager: SharedMcpManager?,
    openCode: OpenCodeSessionFacade? = null,
) {
    if (manager == null) {
        SettingsPageBody {
            DsEmptyState(
                icon = DsRoundedIcons.Mcp,
                title = stringResource(R.string.agent_mcp_empty_title),
                subtitle = stringResource(R.string.shared_mcp_unavailable),
            )
        }
        return
    }

    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    observedSettingsReadEpoch(context)
    val owner = manager.readOwner()
    val readState = settingsReadDisplay(SharedMcpSettingsRead.projection, owner)
    val snapshot = readState?.snapshot
    val prefetched = LocalExtensionRouteRead.current
    var busy by remember(owner, agent) { mutableStateOf(false) }
    var failed by remember(owner, agent) { mutableStateOf(false) }
    var showAddMenu by remember(owner, agent) { mutableStateOf(false) }
    var addDraft by remember(owner, agent) { mutableStateOf<McpDraft?>(null) }
    var addError by remember(owner, agent) { mutableStateOf<String?>(null) }
    var showImportSheet by remember(owner, agent) { mutableStateOf(false) }
    var showMountSheet by remember(owner, agent) { mutableStateOf(false) }
    var importBusy by remember(owner, agent) { mutableStateOf(false) }
    var inspectingId by remember(owner, agent) { mutableStateOf<String?>(null) }

    val inventoryRead = remember(owner,agent) { Mutex() }
    suspend fun refresh(force: Boolean = true) = inventoryRead.withLock {
        SharedMcpSettingsRead.refresh(manager, owner, force).getOrThrow().let { Unit }
    }

    fun runMutation(action: suspend () -> Unit) {
        if (busy || importBusy) return
        busy = true
        failed = false
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                try {
                    refresh()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                } finally {
                    busy = false
                }
            }
        }
    }

    LaunchedEffect(owner, agent) {
        if (!needsExtensionEntryRead(ExtensionRouteRead.Mcp(owner), prefetched)) return@LaunchedEffect
        busy = snapshot == null
        failed = false
        try {
            refresh(false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            busy = false
        }
    }

    LaunchedEffect(owner,agent,openCode) {
        if (openCode==null) return@LaunchedEffect
        openCode.observeNativeSettingsInventoryChanges("openCodeMcpChange").collectConflatedInventoryChanges(
            matches = { manager.readOwner()==owner && openCode.observedInventoryLocation(it)!=null },
            awaitIdle = {
                snapshotFlow { busy || importBusy }.first { !it }
                inventoryRead.withLock { }
            },
        ) { change ->
            // Revalidate the actual running owner after the busy window, then read once.
            if (manager.readOwner()!=owner || openCode.observedInventoryLocation(change)==null)
                return@collectConflatedInventoryChanges
            try { refresh() } catch (cancelled:CancellationException){throw cancelled}
            catch (_:Exception){failed=true}
        }
    }

    val definitions = snapshot?.definitions.orEmpty().filterNot {
        it.isAppManagedBuiltin ||
            AndroidAutomationMcpPreset.isAppPreset(it.url, it.headers) ||
            it.name == AndroidAutomationMcpPreset.SERVER || it.name.equals("android", true)
    }
    val stateOf: (SharedMcpDefinition) -> SharedMcpState = { def ->
        snapshot?.states?.get(def.id)?.get(agent) ?: SharedMcpState.OFF
    }
    val enabledDefs = definitions.filter { stateOf(it).isSelectedForSharedMcp() }
    val availableDefs = definitions.filter { !stateOf(it).isSelectedForSharedMcp() }

    SettingsTopBarActions {
        val addMenuTrigger = rememberDsPopupTriggerState()
        Box {
            DsTopBarExpandButton(
                expanded = showAddMenu,
                onToggle = { showAddMenu = !showAddMenu },
                contentDescription = stringResource(R.string.shared_mcp_add),
                modifier = Modifier.dsPopupMenuTrigger(
                    expanded = showAddMenu,
                    trigger = addMenuTrigger,
                    onOpen = { showAddMenu = true },
                    enabled = !busy && !importBusy,
                ),
                enabled = !busy && !importBusy,
            )
            DsAnchoredPopup(
                expanded = showAddMenu,
                trigger = addMenuTrigger,
                onDismissRequest = { showAddMenu = false },
                fitContent = true,
                belowAnchor = true,
            ) {
                DsActionItem(
                    text = { Text(stringResource(R.string.agent_mcp_add_remote)) },
                    leadingIcon = { Icon(DsRoundedIcons.Link, null) },
                    onClick = {
                        showAddMenu = false
                        addError = null
                        addDraft = McpDraft(remote = true)
                    },
                )
                DsActionItem(
                    text = { Text(stringResource(R.string.agent_mcp_add_local)) },
                    leadingIcon = { Icon(DsRoundedIcons.Terminal, null) },
                    onClick = {
                        showAddMenu = false
                        addError = null
                        addDraft = McpDraft(remote = false)
                    },
                )
                DsActionItem(
                    text = { Text(stringResource(R.string.agent_mcp_import_json)) },
                    leadingIcon = { Icon(DsRoundedIcons.Code, null) },
                    onClick = {
                        showAddMenu = false
                        showImportSheet = true
                    },
                )
                DsActionItem(
                    text = { Text(stringResource(R.string.agent_mcp_mount_shared)) },
                    leadingIcon = { Icon(DsRoundedIcons.Mcp, null) },
                    enabled = availableDefs.isNotEmpty(),
                    onClick = {
                        showAddMenu = false
                        showMountSheet = true
                    },
                )
            }
        }
    }

    addDraft?.let { initial ->
        val failureText = stringResource(R.string.shared_mcp_failure)
        AgentMcpAddSheet(
            initial = initial,
            serverHint = stringResource(R.string.shared_mcp_activation_note),
            error = addError,
            onDismiss = {
                addDraft = null
                addError = null
            },
            onSave = { draft, done ->
                scope.launch {
                    try {
                        val def = draft.toSharedDefinition()
                        val actScope = manager.activationScope(remote = def.remote)
                        val providerKey = agent.name.lowercase(Locale.ROOT)
                        val target = actScope.targets.firstOrNull { it.provider == providerKey }
                        if (target != null) {
                            manager.addAndEnable(def, actScope, listOf(target))
                        } else {
                            manager.add(def)
                        }
                        refresh()
                        addDraft = null
                        addError = null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        addError = failureText
                    } finally {
                        done()
                    }
                }
            },
        )
    }

    if (showImportSheet) {
        SettingsSheet(
            title = stringResource(R.string.agent_mcp_import_json),
            dismissible = !importBusy,
            onDismiss = { if (!importBusy) showImportSheet = false },
        ) {
            SharedMcpAddContent(
                manager = manager,
                onDismiss = { showImportSheet = false },
                onChanged = {
                    scope.launch {
                        try {
                            refresh()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failed = true
                        }
                    }
                },
                onBusyChanged = { importBusy = it },
            )
        }
    }

    if (showMountSheet) {
        SettingsSheet(
            title = stringResource(R.string.agent_mcp_mount_shared),
            dismissible = !busy,
            onDismiss = { if (!busy) showMountSheet = false },
        ) {
            if (availableDefs.isEmpty()) {
                SettingsSectionFooter(stringResource(R.string.agent_mcp_mount_empty))
            } else {
                DsSettingsGroup(availableDefs.size, dividerStartIndent = 64.dp, itemKey = { availableDefs[it].id }) { index ->
                    val def = availableDefs[index]
                    val state = stateOf(def)
                    val canEnable = state != SharedMcpState.CONFLICT && state != SharedMcpState.UNAVAILABLE
                    val logoUrls = remember(def.id, def.name, def.url, def.command) {
                        BrandLogoResolver.resolveUrls(
                            name = def.name,
                            extraUrl = def.url.takeIf { it.isNotBlank() },
                            extraCandidates = def.command.take(2),
                        )
                    }
                    DsSettingsRow(
                        title = def.name,
                        subtitle = agentMcpEndpointSummary(def),
                        leading = {
                            BrandLogoBadge(
                                displayName = def.name,
                                logoUrls = logoUrls,
                                fallbackSeed = def.id,
                                size = 34.dp,
                                cornerRadius = 10.dp,
                            )
                        },
                        enabled = !busy && canEnable,
                        trailing = {
                            DsButton(
                                text = stringResource(R.string.shared_mcp_enable),
                                kind = DsButtonKind.SECONDARY,
                                enabled = !busy && canEnable,
                                onClick = {
                                    runMutation { manager.assign(def.id, agent, enable = true) }
                                    showMountSheet = false
                                },
                            )
                        },
                    )
                }
            }
        }
    }

    val inspecting = inspectingId?.let { id -> definitions.firstOrNull { it.id == id } }
    inspecting?.let { def ->
        val state = stateOf(def)
        val active = state.isSelectedForSharedMcp()
        val canToggle = active || (state != SharedMcpState.CONFLICT && state != SharedMcpState.UNAVAILABLE)
        SettingsSheet(
            title = def.name,
            subtitle = stringResource(if (def.remote) R.string.agent_mcp_source_remote else R.string.agent_mcp_source_local),
            dismissible = !busy,
            onDismiss = { if (!busy) inspectingId = null },
        ) {
            DsKeyValueCard(
                rows = listOf(
                    DsKeyValueItem(
                        label = stringResource(R.string.agent_mcp_detail_status),
                        value = agentMcpStateLabel(state),
                    ),
                    DsKeyValueItem(
                        label = stringResource(if (def.remote) R.string.agent_mcp_detail_endpoint else R.string.agent_mcp_detail_command),
                        value = agentMcpEndpointSummary(def),
                        monospace = !def.remote,
                    ),
                )
            )
            if (canToggle) {
                DsButton(
                    text = stringResource(if (active) R.string.agent_mcp_detail_detach else R.string.agent_mcp_detail_enable),
                    kind = if (active) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        runMutation { manager.assign(def.id, agent, enable = !active) }
                        inspectingId = null
                    },
                )
            }
        }
    }

    SettingsPageBody {
        if ((busy || readState?.refreshing != false) && snapshot == null) {
            DsLoadingRow(label = stringResource(R.string.shared_mcp_loading))
        }
        if (failed || readState?.error != null) {
            DsHintBanner(text = stringResource(R.string.shared_mcp_failure), tone = DsStatusTone.DANGER)
        }
        if (!busy && snapshot != null && definitions.isEmpty()) {
            DsEmptyState(
                icon = DsRoundedIcons.Mcp,
                title = stringResource(R.string.agent_mcp_empty_title),
                subtitle = stringResource(R.string.agent_mcp_empty_subtitle),
                actionLabel = stringResource(R.string.shared_mcp_add),
                onAction = {
                    addError = null
                    addDraft = McpDraft(remote = true)
                },
            )
        }
        if (enabledDefs.isNotEmpty()) {
            DsSectionHeader(title = stringResource(R.string.agent_mcp_section_enabled))
            DsSettingsGroup(enabledDefs.size, dividerStartIndent = 64.dp, itemKey = { enabledDefs[it].id }) { index ->
                val def = enabledDefs[index]
                val state = stateOf(def)
                AgentMcpServerRow(
                    def = def,
                    state = state,
                    enabled = !busy && !importBusy,
                    onToggle = { next -> runMutation { manager.assign(def.id, agent, enable = next) } },
                    onInspect = { inspectingId = def.id },
                )
            }
        }
        if (availableDefs.isNotEmpty()) {
            DsSectionHeader(title = stringResource(R.string.agent_mcp_section_available))
            DsSettingsGroup(availableDefs.size, dividerStartIndent = 64.dp, itemKey = { availableDefs[it].id }) { index ->
                val def = availableDefs[index]
                val state = stateOf(def)
                AgentMcpServerRow(
                    def = def,
                    state = state,
                    enabled = !busy && !importBusy,
                    onToggle = { next -> runMutation { manager.assign(def.id, agent, enable = next) } },
                    onInspect = { inspectingId = def.id },
                )
            }
        }
    }
}

@Composable
private fun AgentMcpServerRow(
    def: SharedMcpDefinition,
    state: SharedMcpState,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onInspect: () -> Unit,
) {
    val active = state.isSelectedForSharedMcp()
    val canToggle = active || (state != SharedMcpState.CONFLICT && state != SharedMcpState.UNAVAILABLE)
    val pillTone = when (state) {
        SharedMcpState.ASSIGNED -> DsStatusTone.SUCCESS
        SharedMcpState.PENDING_SESSION, SharedMcpState.MISSING -> DsStatusTone.WARNING
        SharedMcpState.CONFLICT -> DsStatusTone.DANGER
        else -> DsStatusTone.NEUTRAL
    }
    val logoUrls = remember(def.id, def.name, def.url, def.command) {
        BrandLogoResolver.resolveUrls(
            name = def.name,
            extraUrl = def.url.takeIf { it.isNotBlank() },
            extraCandidates = def.command.take(2),
        )
    }
    DsSettingsRow(
        title = def.name,
        subtitle = agentMcpEndpointSummary(def),
        leading = {
            BrandLogoBadge(
                displayName = def.name,
                logoUrls = logoUrls,
                fallbackSeed = def.id,
                size = 34.dp,
                cornerRadius = 10.dp,
            )
        },
        subtitleMaxLines = 1,
        onClick = onInspect,
        trailing = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DsStatusPill(
                    label = stringResource(if (def.remote) R.string.agent_mcp_source_remote else R.string.agent_mcp_source_local),
                    tone = pillTone,
                    lifecycleDot = state == SharedMcpState.ASSIGNED,
                )
                DsSwitch(
                    checked = active,
                    enabled = enabled && canToggle,
                    onCheckedChange = onToggle,
                )
            }
        },
    )
}

private fun McpDraft.toSharedDefinition(): SharedMcpDefinition =
    if (remote) {
        SharedMcpDefinition(
            name = name.trim(),
            url = url.trim(),
            headers = requireNotNull(parseMcpFieldLines(headers, ':')),
        )
    } else {
        SharedMcpDefinition(
            name = name.trim(),
            command = splitMcpCommand(command),
            env = requireNotNull(parseMcpFieldLines(env, '=')),
        )
    }

private fun agentMcpEndpointSummary(def: SharedMcpDefinition): String =
    if (def.remote) def.url.substringBefore('?')
    else def.command.joinToString(" ")

@Composable
private fun agentMcpStateLabel(state: SharedMcpState): String = when (state) {
    SharedMcpState.ASSIGNED -> stringResource(R.string.shared_mcp_configured)
    SharedMcpState.PENDING_SESSION -> stringResource(R.string.shared_mcp_wait_session)
    SharedMcpState.MISSING -> stringResource(R.string.shared_mcp_pending)
    SharedMcpState.CONFLICT -> stringResource(R.string.shared_mcp_conflict)
    SharedMcpState.UNAVAILABLE -> stringResource(R.string.shared_mcp_unavailable)
    SharedMcpState.OFF -> stringResource(R.string.shared_mcp_disabled)
}
