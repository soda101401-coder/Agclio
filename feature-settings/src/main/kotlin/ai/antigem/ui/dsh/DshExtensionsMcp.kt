package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalResources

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
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import ai.antigem.ui.designsystem.DsSegmentedContent

@Composable
internal fun DshMcpPageContent(backend: DshChatBackend) {
    val resources = LocalResources.current
    val connected by backend.connected.collectAsState()
    val liveServers by backend.mcpServers.collectAsState()
    val scope = rememberCoroutineScope()

    var configured by remember { mutableStateOf<Map<String, JsonObject>>(emptyMap()) }
    var loading by remember { mutableStateOf(false) }
    var busyServer by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var probeResults by remember { mutableStateOf<Map<String, DshMcpProbeResult>>(emptyMap()) }
    var showAddDialog by remember { mutableStateOf(false) }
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

    SettingsPageBody {
        if (!connected) {
            DshNotConnectedCard(backend)
            return@SettingsPageBody
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DsButton(
                text = resources.getString(R.string.agclio_dsh_mcp_add_action),
                leadingIcon = DsRoundedIcons.Add,
                onClick = { showAddDialog = true },
                modifier = Modifier.weight(1f)
            )

        }

        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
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
                                    .onSuccess {
                                        feedback = resources.getString(R.string.agclio_dsh_mcp_memory_connected) to true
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
                onAction = { showAddDialog = true }
            )
        } else {
            allNames.forEach { name ->
                val cfg = configured[name]
                val live = liveByName[name]
                val isConfigured = cfg != null
                val enabled = (cfg?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: !(live?.isDisabled ?: false)
                val transport = (cfg?.get("transport") as? JsonPrimitive)?.contentOrNull
                    ?: if (cfg?.get("url") != null) "streamable-http" else if (cfg?.get("command") != null) "stdio" else "plugin"
                val endpoint = (cfg?.get("url") as? JsonPrimitive)?.contentOrNull
                    ?: (cfg?.get("command") as? JsonPrimitive)?.contentOrNull?.let { cmd ->
                        val args = (cfg["args"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                        (listOf(cmd) + args).joinToString(" ")
                    }
                    ?: resources.getString(R.string.agclio_dsh_mcp_registered_by_plugin)
                val probe = probeResults[name]
                val isBusy = busyServer == name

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
                        ai.antigem.ui.designsystem.DsActionItem(
                            text = { Text(if (isBusy) resources.getString(R.string.agclio_dsh_mcp_working) else resources.getString(R.string.agclio_dsh_mcp_test_connection)) },
                            leadingIcon = { Icon(DsRoundedIcons.Play, null) },
                            enabled = !isBusy,
                            onClick = {
                                scope.launch {
                                    busyServer = name
                                    backend.probeMcpServer(name)
                                        .onSuccess { res -> probeResults = probeResults + (name to res) }
                                        .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_probe_failed)) to false }
                                    busyServer = null
                                }
                            },
                        )
                        if (enabled) {
                            ai.antigem.ui.designsystem.DsActionItem(
                                text = { Text(resources.getString(R.string.agclio_dsh_mcp_restart)) },
                                leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                enabled = !isBusy,
                                onClick = {
                                    scope.launch {
                                        busyServer = name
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
                                onClick = { cfg?.let { editServer = name to it } },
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
                        probe?.let { p ->
                            val text = if (p.ok) {
                                val title = listOfNotNull(p.serverName, p.serverVersion).joinToString(" ")
                                val toolsText = if (p.toolNames.isNotEmpty()) resources.getString(R.string.agclio_dsh_mcp_tools_found, p.toolNames.size) else resources.getString(R.string.agclio_dsh_mcp_connected_success)
                                if (title.isNotBlank()) resources.getString(R.string.agclio_dsh_mcp_test_passed_title, title, toolsText) else resources.getString(R.string.agclio_dsh_mcp_test_passed, toolsText)
                            } else {
                                resources.getString(R.string.agclio_dsh_mcp_test_failed, p.errorMessage ?: p.stage ?: resources.getString(R.string.agclio_dsh_mcp_unknown_error))
                            }
                            Text(
                                text = text,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = if (p.ok) AppColors.success else AppColors.danger,
                            )
                        }
                    },
                )
            }
        }
    }

    if (showAddDialog) {
        DshAddMcpDialog(
            onDismiss = { showAddDialog = false },
            onSave = { name, config ->
                showAddDialog = false
                scope.launch {
                    busyServer = name
                    backend.upsertMcpServer(name, config)
                        .onSuccess {
                            feedback = resources.getString(R.string.agclio_dsh_mcp_saved_named, name) to true
                            reload()
                        }
                        .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_save_failed)) to false }
                    busyServer = null
                }
            }
        )
    }

    editServer?.let { (originalName, config) ->
        DshAddMcpDialog(
            onDismiss = { editServer = null },
            initialName = originalName,
            initialConfig = config,
            onSave = { name, newConfig ->
                editServer = null
                scope.launch {
                    busyServer = originalName
                    backend.upsertMcpServer(name, newConfig)
                        .onSuccess {
                            var removeError: String? = null
                            if (name != originalName) {
                                backend.removeMcpServer(originalName)
                                    .onFailure { removeError = it.message ?: resources.getString(R.string.agclio_dsh_mcp_rename_remove_failed) }
                            }
                            probeResults = probeResults - originalName - name
                            feedback = if (removeError != null) {
                                removeError!! to false
                            } else {
                                resources.getString(R.string.agclio_dsh_mcp_updated_named, name) to true
                            }
                            reload()
                        }
                        .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_update_failed)) to false }
                    busyServer = null
                }
            }
        )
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

@Composable
private fun DshAddMcpDialog(
    onDismiss: () -> Unit,
    onSave: (String, JsonObject) -> Unit,
    initialName: String? = null,
    initialConfig: JsonObject? = null
) {
    val resources = LocalResources.current
    val initialStdio = initialConfig?.let { cfg ->
        cfg["transport"]?.toString()?.contains("stdio") == true || cfg["command"] != null
    } ?: false
    val initialEnabled = initialConfig?.get("enabled")?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: true
    var transportTab by remember { mutableIntStateOf(if (initialStdio) 1 else 0) } // 0: streamable-http, 1: stdio
    var name by remember { mutableStateOf(initialName.orEmpty()) }
    var url by remember { mutableStateOf(initialConfig?.get("url")?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()) }
    var headersText by remember {
        mutableStateOf(initialConfig?.get("headers")?.let { jsonObjectLines(it, ':') }.orEmpty())
    }
    var command by remember { mutableStateOf(initialConfig?.get("command")?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()) }
    var argsText by remember {
        mutableStateOf(
            (initialConfig?.get("args") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.joinToString("\n")
                .orEmpty()
        )
    }
    var envText by remember {
        mutableStateOf(initialConfig?.get("env")?.let { jsonObjectLines(it, '=') }.orEmpty())
    }
    var validationError by remember { mutableStateOf<String?>(null) }
    val editing = initialConfig != null

    DsConfirmDialog(
        title = if (editing) resources.getString(R.string.agclio_dsh_mcp_edit_title) else resources.getString(R.string.agclio_dsh_mcp_add_title),
        confirmLabel = if (editing) resources.getString(R.string.agclio_dsh_mcp_save) else resources.getString(R.string.agclio_dsh_mcp_save_enable),
        dismissLabel = resources.getString(R.string.accounts_ui_cancel),
        onConfirm = {
            val trimmedName = name.trim()
            if (!trimmedName.matches(Regex("^[A-Za-z0-9_-]{1,32}$"))) {
                validationError = resources.getString(R.string.agclio_dsh_mcp_name_validation)
                return@DsConfirmDialog
            }
            if (transportTab == 0) {
                val trimmedUrl = url.trim()
                if (!trimmedUrl.startsWith("http://") && !trimmedUrl.startsWith("https://")) {
                    validationError = resources.getString(R.string.agclio_dsh_mcp_url_validation)
                    return@DsConfirmDialog
                }
                val headers = parseKeyValueLines(headersText, ':')
                val cfg = buildJsonObject {
                    put("transport", JsonPrimitive("streamable-http"))
                    put("url", JsonPrimitive(trimmedUrl))
                    put("enabled", JsonPrimitive(initialEnabled))
                    if (headers.isNotEmpty()) {
                        put("headers", buildJsonObject { headers.forEach { (k, v) -> put(k, JsonPrimitive(v)) } })
                    }
                }
                onSave(trimmedName, cfg)
            } else {
                val trimmedCmd = command.trim()
                if (trimmedCmd.isBlank()) {
                    validationError = resources.getString(R.string.agclio_dsh_mcp_command_validation)
                    return@DsConfirmDialog
                }
                val args = argsText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                val env = parseKeyValueLines(envText, '=')
                val cfg = buildJsonObject {
                    put("transport", JsonPrimitive("stdio"))
                    put("command", JsonPrimitive(trimmedCmd))
                    put("enabled", JsonPrimitive(initialEnabled))
                    if (args.isNotEmpty()) {
                        put("args", buildJsonArray { args.forEach { add(JsonPrimitive(it)) } })
                    }
                    if (env.isNotEmpty()) {
                        put("env", buildJsonObject { env.forEach { (k, v) -> put(k, JsonPrimitive(v)) } })
                    }
                }
                onSave(trimmedName, cfg)
            }
        },
        onDismiss = onDismiss
    ) {
                DsAdaptiveSlidingSelector(
                    options = listOf(
                        DsSegmentOption(0, resources.getString(R.string.agclio_dsh_mcp_transport_http)),
                        DsSegmentOption(1, resources.getString(R.string.agclio_dsh_mcp_transport_local))
                    ),
                    selected = transportTab,
                    onSelect = { transportTab = it },
                    style = DsSlidingSelectorStyle.HighContrast
                )
                DsTextField(
                    value = name,
                    onValueChange = { name = it; validationError = null },
                    label = resources.getString(R.string.agclio_dsh_mcp_name),
                    placeholder = resources.getString(R.string.agclio_dsh_mcp_name_hint)
                )
                DsSegmentedContent(
                    selected = transportTab,
                    indexOf = { it },
                    modifier = Modifier.fillMaxWidth(),
                    label = "dsh_mcp_transport"
                ) { tab ->
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (tab == 0) {
                            DsTextField(
                                value = url,
                                onValueChange = { url = it; validationError = null },
                                label = resources.getString(R.string.agclio_dsh_mcp_server_url),
                                placeholder = "https://example.com/mcp"
                            )
                            DsTextField(
                                value = headersText,
                                onValueChange = { headersText = it },
                                label = resources.getString(R.string.agclio_dsh_mcp_headers),
                                placeholder = "Authorization: Bearer \${credential:TOKEN}",
                                singleLine = false
                            )
                        } else {
                            DsTextField(
                                value = command,
                                onValueChange = { command = it; validationError = null },
                                label = resources.getString(R.string.agclio_dsh_mcp_command),
                                placeholder = resources.getString(R.string.agclio_dsh_mcp_command_hint)
                            )
                            DsTextField(
                                value = argsText,
                                onValueChange = { argsText = it },
                                label = resources.getString(R.string.agclio_dsh_mcp_arguments),
                                placeholder = "-y\n@modelcontextprotocol/server-github",
                                singleLine = false
                            )
                            DsTextField(
                                value = envText,
                                onValueChange = { envText = it },
                                label = resources.getString(R.string.agclio_dsh_mcp_env),
                                placeholder = "GITHUB_TOKEN=\${credential:GITHUB_TOKEN}",
                                singleLine = false
                            )
                        }
                    }
                }
                validationError?.let {
                    Text(it, style = AgclioDesign.typography.rowSubtitle, color = AppColors.danger)
                }
    }
}

private fun jsonObjectLines(element: JsonElement, delimiter: Char): String {
    val entries = (element as? JsonObject)?.entries ?: return ""
    return entries.mapNotNull { (key, value) ->
        (value as? JsonPrimitive)?.contentOrNull?.let { "$key$delimiter$it" }
    }.joinToString("\n")
}

private fun parseKeyValueLines(text: String, delimiter: Char): Map<String, String> =
    text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && it.contains(delimiter) }
        .associate { line ->
            val idx = line.indexOf(delimiter)
            line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }
        .filterKeys { it.isNotEmpty() }
