package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshMcpProbeResult
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.settings.AgentMcpExpandCard
import ai.antigem.ui.settings.McpDraft
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsTopBarActions
import ai.antigem.ui.settings.formatMcpCommand
import ai.antigem.ui.settings.formatMcpFieldLines
import ai.antigem.ui.settings.jsonObjectStringMap
import ai.antigem.ui.settings.parseMcpFieldLines
import ai.antigem.ui.settings.splitMcpCommand
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

private class DshMcpProbeAttempt(val result: Result<DshMcpProbeResult>? = null)

@Composable
internal fun DshMcpPageContent(backend: DshChatBackend) {
    val resources = LocalResources.current
    val connected by backend.connected.collectAsStateWithLifecycle()
    val liveServers by backend.mcpServers.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var configured by remember { mutableStateOf<Map<String, JsonObject>>(emptyMap()) }
    var loading by remember { mutableStateOf(false) }
    var busyServer by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean?>?>(null) }
    var probeResults by remember { mutableStateOf<Map<String, DshMcpProbeAttempt>>(emptyMap()) }
    var showAddCard by remember { mutableStateOf(false) }
    var editServer by remember { mutableStateOf<Pair<String, JsonObject>?>(null) }
    var confirmDelete by remember { mutableStateOf<String?>(null) }

    fun reload() {
        if (!backend.connected.value) return
        scope.launch {
            loading = true
            backend.configuredMcpServers()
                .onSuccess { configured = it }
                .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_read_failed)) to false }
            loading = false
        }
    }

    LaunchedEffect(connected) {
        if (connected) reload()
    }

    val editorExpanded = showAddCard || editServer != null
    val operationBusy = busyServer != null || probeResults.values.any { it.result == null }

    if (connected) {
        SettingsTopBarActions {
            DsTopBarExpandButton(
                expanded = editorExpanded,
                onToggle = {
                    if (editorExpanded) {
                        showAddCard = false
                        editServer = null
                    } else {
                        showAddCard = true
                    }
                },
                contentDescription = resources.getString(R.string.agclio_dsh_mcp_add_action),
                enabled = !operationBusy
            )
        }
    }

    SettingsPageBody {
        if (!connected) {
            DshNotConnectedCard(backend)
            return@SettingsPageBody
        }

        val dshEditorDraft = remember(showAddCard, editServer) {
            val editing = editServer
            when {
                editing != null -> {
                    val (editName, cfg) = editing
                    val initialStdio = when (val t = cfg.dshMcpTransport()) {
                        "stdio" -> true
                        "streamable-http", null -> false
                        else -> t.contains("stdio") || cfg["command"] != null
                    }
                    val cmd = (cfg["command"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val args = (cfg["args"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                    McpDraft(
                        name = editName,
                        remote = !initialStdio,
                        url = (cfg["url"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        headers = formatMcpFieldLines(jsonObjectStringMap(cfg, "headers"), ": "),
                        command = formatMcpCommand(listOf(cmd).filter { it.isNotBlank() } + args),
                        env = formatMcpFieldLines(jsonObjectStringMap(cfg, "env"), "="),
                        isNew = false,
                        disabled = !((cfg["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true)
                    )
                }
                showAddCard -> McpDraft()
                else -> null
            }
        }
        AgentMcpExpandCard(
            expanded = editorExpanded,
            initial = dshEditorDraft,
            serverHint = "",
            cardLabel = "dsh_mcp_add_card",
            transportLabel = "dsh_mcp_transport",
            busy = operationBusy,
            showEnabledToggle = false,
            allowNameEdit = true,
            namePattern = Regex("^[A-Za-z0-9_-]{1,32}$"),
            titleOverride = if (editServer != null) resources.getString(R.string.agclio_dsh_mcp_edit_title)
            else resources.getString(R.string.agclio_dsh_mcp_add_title),
            primaryAddLabel = resources.getString(R.string.agclio_dsh_mcp_save_enable),
            primaryEditLabel = resources.getString(R.string.agclio_dsh_mcp_save),
            onDismiss = {
                showAddCard = false
                editServer = null
            },
            onSave = { saved, done ->
                val editingTarget = editServer?.first
                val initialEnabled = (editServer?.second?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: true
                val trimmedName = saved.name.trim()
                val fields = if (saved.remote) parseMcpFieldLines(saved.headers, ':') else parseMcpFieldLines(saved.env, '=')
                if (fields == null) {
                    feedback = resources.getString(
                        if (saved.remote) R.string.agclio_claude_provider_headers_format else R.string.agclio_claude_provider_env_format
                    ) to false
                    done()
                    return@AgentMcpExpandCard
                }
                val config = if (saved.remote) {
                    buildJsonObject {
                        put("transport", JsonPrimitive("streamable-http"))
                        put("url", JsonPrimitive(saved.url.trim()))
                        put("enabled", JsonPrimitive(initialEnabled))
                        if (fields.isNotEmpty()) {
                            put("headers", buildJsonObject { fields.forEach { (k, v) -> put(k, JsonPrimitive(v)) } })
                        }
                    }
                } else {
                    val parts = splitMcpCommand(saved.command)
                    buildJsonObject {
                        put("transport", JsonPrimitive("stdio"))
                        put("command", JsonPrimitive(parts.firstOrNull().orEmpty()))
                        put("enabled", JsonPrimitive(initialEnabled))
                        if (parts.size > 1) {
                            put("args", buildJsonArray { parts.drop(1).forEach { add(JsonPrimitive(it)) } })
                        }
                        if (fields.isNotEmpty()) {
                            put("env", buildJsonObject { fields.forEach { (k, v) -> put(k, JsonPrimitive(v)) } })
                        }
                    }
                }
                showAddCard = false
                editServer = null
                scope.launch {
                    if (editingTarget == null) {
                        busyServer = trimmedName
                        backend.upsertMcpServer(trimmedName, config)
                            .onSuccess {
                                probeResults = probeResults - trimmedName
                                feedback = resources.getString(R.string.agclio_dsh_mcp_saved_named, trimmedName) to true
                                reload()
                            }
                            .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_save_failed)) to false }
                        busyServer = null
                    } else {
                        busyServer = editingTarget
                        val update = if (trimmedName == editingTarget) {
                            backend.upsertMcpServer(trimmedName, config, replaceExisting = true)
                        } else {
                            backend.renameMcpServer(editingTarget, trimmedName, config)
                        }
                        update.onSuccess {
                            probeResults = probeResults - editingTarget - trimmedName
                            feedback = resources.getString(R.string.agclio_dsh_mcp_updated_named, trimmedName) to true
                            reload()
                        }.onFailure {
                            feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_update_failed)) to false
                            if (trimmedName != editingTarget) reload()
                        }
                        busyServer = null
                    }
                    done()
                }
            }
        )

        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok == true) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = when (ok) {
                    true -> DsStatusTone.SUCCESS
                    false -> DsStatusTone.DANGER
                    null -> DsStatusTone.WARNING
                },
                actionLabel = resources.getString(R.string.agclio_dsh_mcp_close),
                onAction = { feedback = null }
            )
        }

        if (loading && liveServers.isEmpty() && configured.isEmpty()) {
            DsLoadingRow(resources.getString(R.string.agclio_dsh_mcp_loading))
        }

        val liveByName = remember(liveServers) { liveServers.associateBy { it.name } }
        val allNames = remember(configured, liveServers) {
            (configured.keys + liveServers.map { it.name }).distinct()
        }
        val isRemoteBridge = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
        val hasMemoryMcp = "agclio-memory" in allNames
        if (!isRemoteBridge && !hasMemoryMcp) {
            val memoryBusy = busyServer == "agclio-memory"
            SettingsContentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(resources.getString(R.string.agclio_dsh_mcp_memory_title), style = AgclioDesign.typography.rowTitle)
                        Text(
                            resources.getString(R.string.agclio_dsh_mcp_memory_description),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    DsButton(
                        text = if (memoryBusy) resources.getString(R.string.agclio_dsh_mcp_memory_connecting) else resources.getString(R.string.agclio_dsh_mcp_memory_attach),
                        kind = DsButtonKind.PRIMARY,
                        enabled = !memoryBusy && !loading,
                        onClick = {
                            scope.launch {
                                busyServer = "agclio-memory"
                                backend.ensureMemoryMcpAttached(force = true)
                                    .onSuccess { changed ->
                                        val message = if (changed) R.string.agclio_dsh_mcp_memory_saved
                                            else R.string.agclio_dsh_mcp_memory_unchanged
                                        feedback = resources.getString(message) to (if (changed) true else null)
                                        reload()
                                    }
                                    .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_memory_failed)) to false }
                                busyServer = null
                            }
                        }
                    )
                }
            }
        }

        if (!loading && allNames.isEmpty()) {
            DsEmptyState(
                icon = DsRoundedIcons.Mcp,
                title = resources.getString(R.string.agclio_dsh_mcp_empty),
                subtitle = resources.getString(R.string.agclio_dsh_mcp_empty_help),
                actionLabel = resources.getString(R.string.agclio_dsh_mcp_add_action),
                onAction = {
                    editServer = null
                    showAddCard = true
                }
            )
        } else {
            allNames.forEach { name ->
                val cfg = configured[name]
                val live = liveByName[name]
                val isConfigured = cfg != null
                val enabled = (cfg?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: !(live?.isDisabled ?: false)
                val transport = cfg?.dshMcpTransport() ?: "plugin"
                val endpoint = (cfg?.get("url") as? JsonPrimitive)?.contentOrNull?.takeUnless { transport == "stdio" }
                    ?: (cfg?.get("command") as? JsonPrimitive)?.contentOrNull?.let { cmd ->
                        val args = (cfg["args"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                        (listOf(cmd) + args).joinToString(" ")
                    }
                    ?: resources.getString(R.string.agclio_dsh_mcp_registered_by_plugin)
                val attempt = probeResults[name]
                val probe = attempt?.result
                val isBusy = busyServer == name || (attempt != null && probe == null)

                val stateLabel = when {
                    live?.isConnected == true -> live.toolCount?.let { resources.getString(R.string.agclio_dsh_mcp_connected_tools, it) } ?: resources.getString(R.string.agclio_dsh_mcp_connected)
                    live?.isConnecting == true -> resources.getString(R.string.agclio_dsh_mcp_connecting)
                    live?.isFailed == true -> resources.getString(R.string.agclio_dsh_mcp_error)
                    !isConfigured && (!enabled || live?.isDisabled == true) -> resources.getString(R.string.agclio_dsh_mcp_disabled)
                    isConfigured && !enabled -> transport
                    else -> transport
                }
                ai.antigem.ui.designsystem.DsObjectCard(
                    title = name,
                    meta = "$endpoint · $stateLabel",
                    menuLabel = resources.getString(R.string.agclio_dsh_mcp_operations),
                    checked = if (isConfigured) enabled else null,
                    onCheckedChange = if (isConfigured) {
                        { next ->
                            scope.launch {
                                busyServer = name
                                probeResults = probeResults - name
                                backend.setMcpServerEnabled(name, next)
                                    .onSuccess {
                                        feedback = (if (next) resources.getString(R.string.agclio_dsh_mcp_enabled_named, name) else resources.getString(R.string.agclio_dsh_mcp_disabled_named, name)) to true
                                        reload()
                                    }
                                    .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_toggle_failed)) to false }
                                busyServer = null
                            }
                        }
                    } else null,
                    menu = {
                        if (enabled && (live?.isFailed == true || probe?.isFailure == true || probe?.getOrNull()?.ok == false)) {
                            ai.antigem.ui.designsystem.DsActionItem(
                                text = { Text(resources.getString(R.string.agclio_dsh_mcp_restart)) },
                                leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                enabled = !isBusy,
                                onClick = {
                                    scope.launch {
                                        busyServer = name
                                        probeResults = probeResults - name
                                        backend.restartMcpServer(name)
                                            .onSuccess { feedback = resources.getString(R.string.agclio_dsh_mcp_restarted_named, name) to true }
                                            .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_restart_failed)) to false }
                                        busyServer = null
                                    }
                                },
                            )
                        }
                        if (isConfigured) {
                            ai.antigem.ui.designsystem.DsActionItem(
                                text = { Text(resources.getString(R.string.agclio_dsh_mcp_edit)) },
                                leadingIcon = { Icon(DsRoundedIcons.Edit, null) },
                                enabled = !isBusy,
                                onClick = {
                                    showAddCard = false
                                    cfg?.let { editServer = name to it }
                                },
                            )
                            ai.antigem.ui.designsystem.DsActionItem(
                                text = { Text(resources.getString(R.string.agclio_dsh_mcp_remove_action)) },
                                leadingIcon = { Icon(DsRoundedIcons.Delete, null) },
                                destructive = true,
                                enabled = !isBusy,
                                onClick = { confirmDelete = name },
                            )
                        }
                    },
                    footer = {
                        live?.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                            Text(
                                text = err,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = AppColors.danger,
                            )
                        }
                        probe?.let { result ->
                            val p = result.getOrNull()
                            val text = if (p == null) {
                                result.exceptionOrNull()?.message?.takeUnless { it.isBlank() }
                                    ?: resources.getString(R.string.agclio_dsh_mcp_probe_failed)
                            } else if (p.ok) {
                                val title = listOfNotNull(p.serverName, p.serverVersion).joinToString(" ")
                                val toolsText = if (p.toolNames.isNotEmpty()) resources.getString(R.string.agclio_dsh_mcp_tools_found, p.toolNames.size) else resources.getString(R.string.agclio_dsh_mcp_connected_success)
                                if (title.isNotBlank()) resources.getString(R.string.agclio_dsh_mcp_test_passed_title, title, toolsText) else resources.getString(R.string.agclio_dsh_mcp_test_passed, toolsText)
                            } else {
                                resources.getString(R.string.agclio_dsh_mcp_test_failed, p.errorMessage ?: p.stage ?: resources.getString(R.string.agclio_dsh_mcp_unknown_error))
                            }
                            Text(
                                text = text,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = if (p?.ok == true) AppColors.success else AppColors.danger,
                            )
                        }
                    },
                )
            }
        }
    }

    confirmDelete?.let { target ->
        DsConfirmDialog(
            title = resources.getString(R.string.agclio_dsh_mcp_remove_title),
            message = resources.getString(R.string.agclio_dsh_mcp_remove_message, target),
            confirmLabel = resources.getString(R.string.agclio_dsh_mcp_remove_action),
            dismissLabel = resources.getString(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                confirmDelete = null
                scope.launch {
                    busyServer = target
                    backend.removeMcpServer(target)
                        .onSuccess {
                            probeResults = probeResults - target
                            feedback = resources.getString(R.string.agclio_dsh_mcp_removed_named, target) to true
                            reload()
                        }
                        .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_delete_failed)) to false }
                    busyServer = null
                }
            },
            onDismiss = { confirmDelete = null }
        )
    }
}

// DSH resolves both transport schemas into one object; irrelevant fields may be present as empty strings.
private fun JsonObject.dshMcpTransport(): String? =
    (get("transport") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: when {
            (get("url") as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true -> "streamable-http"
            (get("command") as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true -> "stdio"
            else -> null
        }

