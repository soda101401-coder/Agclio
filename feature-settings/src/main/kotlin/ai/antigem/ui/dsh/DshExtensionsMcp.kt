package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshMcpProbeResult
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.ui.text.input.ImeAction
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.LocalDsScrollToTop
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsTopBarActions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.platform.LocalResources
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

private class DshMcpProbeAttempt(val result: Result<DshMcpProbeResult>? = null)

@Composable
internal fun DshMcpPageContent(backend: DshChatBackend) {
    val resources = LocalResources.current
    val connected by backend.connected.collectAsState()
    val liveServers by backend.mcpServers.collectAsState()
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

        DshMcpEditorExpandCard(
            expanded = editorExpanded,
            initialName = editServer?.first,
            initialConfig = editServer?.second,
            busy = operationBusy,
            onDismiss = {
                showAddCard = false
                editServer = null
            },
            onSave = { name, config ->
                val editingTarget = editServer?.first
                showAddCard = false
                editServer = null
                scope.launch {
                    if (editingTarget == null) {
                        busyServer = name
                        backend.upsertMcpServer(name, config)
                            .onSuccess {
                                probeResults = probeResults - name
                                feedback = resources.getString(R.string.agclio_dsh_mcp_saved_named, name) to true
                                reload()
                            }
                            .onFailure { feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_save_failed)) to false }
                        busyServer = null
                    } else {
                        busyServer = editingTarget
                        val update = if (name == editingTarget) {
                            backend.upsertMcpServer(name, config, replaceExisting = true)
                        } else {
                            backend.renameMcpServer(editingTarget, name, config)
                        }
                        update.onSuccess {
                            probeResults = probeResults - editingTarget - name
                            feedback = resources.getString(R.string.agclio_dsh_mcp_updated_named, name) to true
                            reload()
                        }.onFailure {
                            feedback = (it.message ?: resources.getString(R.string.agclio_dsh_mcp_update_failed)) to false
                            if (name != editingTarget) reload()
                        }
                        busyServer = null
                    }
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
                        ai.antigem.ui.designsystem.DsActionItem(
                            text = { Text(if (isBusy) resources.getString(R.string.agclio_dsh_mcp_working) else resources.getString(R.string.agclio_dsh_mcp_test_connection)) },
                            leadingIcon = { Icon(DsRoundedIcons.Play, null) },
                            enabled = !isBusy,
                            onClick = {
                                scope.launch {
                                    val pending = DshMcpProbeAttempt()
                                    probeResults = probeResults + (name to pending)
                                    try {
                                        val result = backend.probeMcpServer(name)
                                        if (probeResults[name] === pending) {
                                            probeResults = probeResults + (name to DshMcpProbeAttempt(result))
                                        }
                                    } finally {
                                        if (probeResults[name] === pending) probeResults = probeResults - name
                                    }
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

@Composable
private fun DshMcpEditorExpandCard(
    expanded: Boolean,
    initialName: String?,
    initialConfig: JsonObject?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (String, JsonObject) -> Unit
) {
    val resources = LocalResources.current
    val scrollToTop = LocalDsScrollToTop.current
    var lastInitialName by remember { mutableStateOf(initialName) }
    var lastInitialConfig by remember { mutableStateOf(initialConfig) }

    var transportTab by remember { mutableIntStateOf(0) } // 0: streamable-http, 1: stdio
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var headersText by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    var argsText by remember { mutableStateOf("") }
    var envText by remember { mutableStateOf("") }
    var validationError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(expanded, initialName, initialConfig) {
        if (!expanded) return@LaunchedEffect
        val switchedWhileOpen = lastInitialName != initialName && initialConfig != null
        lastInitialName = initialName
        lastInitialConfig = initialConfig
        val initialStdio = when (val transport = initialConfig?.dshMcpTransport()) {
            "stdio" -> true
            "streamable-http", null -> false
            else -> transport.contains("stdio") || initialConfig?.get("command") != null
        }
        transportTab = if (initialStdio) 1 else 0
        name = initialName.orEmpty()
        url = initialConfig?.get("url")?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        headersText = initialConfig?.get("headers")?.let { jsonObjectLines(it, ':') }.orEmpty()
        command = initialConfig?.get("command")?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        argsText = (initialConfig?.get("args") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.joinToString("\n")
            .orEmpty()
        envText = initialConfig?.get("env")?.let { jsonObjectLines(it, '=') }.orEmpty()
        validationError = null
        if (switchedWhileOpen) scrollToTop?.invoke()
    }

    val displayConfig = if (expanded) initialConfig else lastInitialConfig
    val editing = displayConfig != null
    val initialEnabled = displayConfig?.get("enabled")?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: true

    DsTopBarExpandCard(
        expanded = expanded,
        title = if (editing) resources.getString(R.string.agclio_dsh_mcp_edit_title) else resources.getString(R.string.agclio_dsh_mcp_add_title),
        label = "dsh_mcp_add_card"
    ) {
        DsAdaptiveSlidingSelector(
            options = listOf(
                DsSegmentOption(0, resources.getString(R.string.agclio_dsh_mcp_transport_http)),
                DsSegmentOption(1, resources.getString(R.string.agclio_dsh_mcp_transport_local))
            ),
            selected = transportTab,
            onSelect = {
                transportTab = it
                validationError = null
            },
            style = DsSlidingSelectorStyle.HighContrast,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )

        DsSegmentedContent(
            selected = transportTab,
            indexOf = { it },
            modifier = Modifier.fillMaxWidth(),
            label = "dsh_mcp_transport"
        ) { tab ->
            if (tab == 0) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                    DsFormGroup {
                        DsFormFieldRow(
                            label = resources.getString(R.string.agclio_dsh_mcp_name),
                            value = name,
                            onValueChange = { name = it; validationError = null },
                            placeholder = resources.getString(R.string.agclio_dsh_mcp_name_hint),
                            enabled = !busy,
                            required = true,
                            imeAction = ImeAction.Next,
                            showDivider = true,
                        )
                        DsFormFieldRow(
                            label = resources.getString(R.string.agclio_dsh_mcp_server_url),
                            value = url,
                            onValueChange = { url = it; validationError = null },
                            placeholder = "https://example.com/mcp",
                            enabled = !busy,
                            isUrl = true,
                            required = true,
                            showDivider = false,
                        )
                    }
                    DsSettingsGroup(1) {
                        Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                            DsTextField(
                                value = headersText,
                                onValueChange = { headersText = it },
                                label = resources.getString(R.string.agclio_dsh_mcp_headers),
                                placeholder = "Authorization: Bearer \${credential:TOKEN}",
                                singleLine = false,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                    DsFormGroup {
                        DsFormFieldRow(
                            label = resources.getString(R.string.agclio_dsh_mcp_name),
                            value = name,
                            onValueChange = { name = it; validationError = null },
                            placeholder = resources.getString(R.string.agclio_dsh_mcp_name_hint),
                            enabled = !busy,
                            required = true,
                            imeAction = ImeAction.Next,
                            showDivider = true,
                        )
                        DsFormFieldRow(
                            label = resources.getString(R.string.agclio_dsh_mcp_command),
                            value = command,
                            onValueChange = { command = it; validationError = null },
                            placeholder = resources.getString(R.string.agclio_dsh_mcp_command_hint),
                            enabled = !busy,
                            required = true,
                            showDivider = false,
                        )
                    }
                    DsSettingsGroup(2) { index ->
                        Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                            if (index == 0) {
                                DsTextField(
                                    value = argsText,
                                    onValueChange = { argsText = it },
                                    label = resources.getString(R.string.agclio_dsh_mcp_arguments),
                                    placeholder = "-y\n@modelcontextprotocol/server-github",
                                    singleLine = false,
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                DsTextField(
                                    value = envText,
                                    onValueChange = { envText = it },
                                    label = resources.getString(R.string.agclio_dsh_mcp_env),
                                    placeholder = "GITHUB_TOKEN=\${credential:GITHUB_TOKEN}",
                                    singleLine = false,
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }
        }

        validationError?.let {
            Text(it, style = AgclioDesign.typography.rowSubtitle, color = AppColors.danger)
        }

        DsActionPair(
            secondaryLabel = resources.getString(R.string.accounts_ui_cancel),
            primaryLabel = if (editing) resources.getString(R.string.agclio_dsh_mcp_save) else resources.getString(R.string.agclio_dsh_mcp_save_enable),
            onSecondary = onDismiss,
            secondaryEnabled = !busy,
            primaryEnabled = !busy,
            primaryLoading = busy,
            onPrimary = submit@{
                val trimmedName = name.trim()
                if (!trimmedName.matches(Regex("^[A-Za-z0-9_-]{1,32}$"))) {
                    validationError = resources.getString(R.string.agclio_dsh_mcp_name_validation)
                    return@submit
                }
                if (transportTab == 0) {
                    val trimmedUrl = url.trim()
                    if (!trimmedUrl.startsWith("http://") && !trimmedUrl.startsWith("https://")) {
                        validationError = resources.getString(R.string.agclio_dsh_mcp_url_validation)
                        return@submit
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
                        return@submit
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
            }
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
