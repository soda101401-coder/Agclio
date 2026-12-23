package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun AgyNativeMcpCachePanel(snapshot: AgyNativeConfigSnapshot, server: String, enabled: Boolean) {
    val context = LocalContext.current
    val reader = remember(context) { AgyNativeMcpCache(context) }
    var cache by remember(snapshot, server) { mutableStateOf<AgyCachedMcpDefinitions?>(null) }
    val pageOperation = rememberSettingsOperation(snapshot, server)
    val busy by pageOperation.busy
    var error by remember(snapshot, server) { mutableStateOf<String?>(null) }
    var detail by remember(snapshot, server) { mutableStateOf<AgyCachedMcpTool?>(null) }
    var instructions by remember(snapshot, server) { mutableStateOf(false) }
    LaunchedEffect(snapshot, server) {
        pageOperation.run {
            error = null
            cache = null
            try { cache = reader.read(snapshot, server) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: context.getString(R.string.agclio_agy_native_mcp_cache_read_failed) }
        }
    }
    val cachedCount = cache?.tools?.size?.takeIf { it > 0 }
    DsSectionHeader(if (cachedCount != null) stringResource(R.string.agclio_agy_native_mcp_cache_title_count, cachedCount) else stringResource(R.string.agclio_agy_native_mcp_cache_title))
    if (busy) DsLoadingRow(label = stringResource(R.string.agclio_agy_native_mcp_cache_loading))
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
    cache?.let { result ->
        if (result.tools.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Mcp,
            title = stringResource(R.string.agclio_agy_native_mcp_cache_empty), kind = DsEmptyStateKind.INLINE)
        if (result.invalidCount > 0) DsHintBanner(text = stringResource(R.string.agclio_agy_native_mcp_cache_invalid_count, result.invalidCount), tone = DsStatusTone.WARNING)
        val hasInstructions = result.instructions != null
        val count = result.tools.size + if (hasInstructions) 1 else 0
        if (count > 0) DsSettingsGroup(count) { index ->
            if (hasInstructions && index == 0) {
                DsSettingsRow(title = stringResource(R.string.agclio_agy_native_mcp_server_instructions), showChevron = true, onClick = { instructions = true })
            } else {
                val tool = result.tools[index - if (hasInstructions) 1 else 0]
                DsSettingsRow(title = tool.name, subtitle = tool.description?.take(160) ?: stringResource(R.string.agclio_agy_native_mcp_cache_definition_found),
                    showChevron = true, onClick = { detail = tool })
            }
        }
    }
    AgyNativeMcpUsePanel(snapshot, server)
    detail?.let { tool ->
        AgyMcpReadOnlyDialog(title = tool.name, onDismiss = { detail = null }) {
            SelectionContainer { Text(tool.description ?: stringResource(R.string.agclio_agy_native_mcp_cache_description_missing), style = MaterialTheme.typography.bodyMedium) }
            DsSectionHeader(stringResource(R.string.agclio_agy_native_mcp_cache_schema_title))
            val schema = tool.parameters
            if (schema == null) SettingsSectionFooter(stringResource(R.string.agclio_agy_native_mcp_cache_schema_missing))
            else DsTextField(value = schema.toString(), onValueChange = {}, label = "Schema", readOnly = true,
                singleLine = false, minLines = 1, maxLines = 12)
        }
    }
    if (instructions) AgyMcpReadOnlyDialog(title = stringResource(R.string.agclio_agy_native_mcp_server_instructions),
        onDismiss = { instructions = false }) {
        SelectionContainer { Text(cache?.instructions.orEmpty(), style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun AgyMcpReadOnlyDialog(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    SettingsSheet(title = title, onDismiss = onDismiss, content = content)
}

/** Reuse the native MCP page; these are bounded usage observations, never connection badges. */
@Composable
internal fun AgyNativeMcpUsePanel(snapshot: AgyNativeConfigSnapshot, server: String?,
    configuredServers: Set<String> = emptySet()) {
    val context = LocalContext.current
    val backend = remember(context) { ai.antigem.data.agent.acp.AcpSessionFacade.get(context.applicationContext as android.app.Application) }
    val sessions by backend.sessions.collectAsState()
    val account by backend.agyAcpAccount.collectAsState()
    val records = remember(sessions, account, snapshot, server, configuredServers) {
        backend.mcpUseObservations(snapshot.runtimeId, snapshot.target.workspace).filter {
            if (server == null) it.call.server !in configuredServers || it.call.tool == null
            else it.call.server == server && it.call.tool != null
        }.take(24)
    }
    DsSectionHeader(if (server == null) stringResource(R.string.agclio_agy_native_mcp_observations_other) else stringResource(R.string.agclio_agy_native_mcp_observations_title))
    if (records.isEmpty()) {
        DsEmptyState(icon = DsRoundedIcons.Mcp, title = stringResource(R.string.agclio_agy_native_mcp_observations_empty),
            kind = DsEmptyStateKind.INLINE)
        return
    }
    DsSettingsGroup(records.size) { index ->
        val observation = records[index]
        val call = observation.call
        val status = when (call.status) {
            "pending" -> stringResource(R.string.agclio_agy_native_mcp_call_pending)
            "in_progress" -> if (observation.connected) stringResource(R.string.agclio_agy_native_mcp_call_running) else stringResource(R.string.agclio_agy_native_mcp_call_historical_running)
            "completed" -> stringResource(R.string.agclio_agy_native_mcp_call_completed)
            "failed" -> stringResource(R.string.agclio_agy_native_mcp_call_failed)
            "cancelled", "canceled" -> stringResource(R.string.agclio_agy_native_mcp_call_cancelled)
            else -> stringResource(R.string.agclio_agy_native_mcp_call_unknown)
        }
        key(observation.rootSessionId, call.nativeSessionId, call.toolId, call.stepIdx, call.nativeName,
            call.observedAtMs.takeIf { call.toolId == null }, call.source) {
            var expanded by remember { mutableStateOf(false) }
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(title = if (server == null && call.server != null && call.tool != null)
                    call.server + "/" + call.tool else call.tool ?: call.nativeName,
                    subtitle = listOf(status, call.source).joinToString(" · "),
                    expanded = expanded, onClick = { expanded = !expanded })
                DsExpandableContent(expanded = expanded) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SelectionContainer {
                            Text(listOfNotNull(observation.conversationTitle,
                                stringResource(R.string.agclio_agy_native_mcp_call_session, call.nativeSessionId), call.toolId?.let { stringResource(R.string.agclio_agy_native_history_tool_id, it) },
                                call.stepIdx?.let { stringResource(R.string.agclio_agy_native_mcp_call_step, it) },
                                stringResource(R.string.agclio_agy_native_history_task_time, java.time.Instant.ofEpochMilli(call.observedAtMs).toString()),
                                if (observation.connected) stringResource(R.string.agclio_agy_native_mcp_call_connected) else stringResource(R.string.agclio_agy_native_mcp_call_disconnected))
                                .joinToString("\n"), style = MaterialTheme.typography.bodySmall)
                        }
                        call.diagnostic?.let {
                            DsHintBanner(text = it, tone = if (call.status == "failed") DsStatusTone.DANGER else DsStatusTone.NEUTRAL)
                        }
                    }
                }
            }
        }
    }
}

/** The official CLI list includes plugin-provided MCP servers absent from the editable JSON file. */
@Composable
internal fun AgyNativeMcpCliPanel(snapshot: AgyNativeConfigSnapshot, enabled: Boolean, onChanged: () -> Unit) {
    val context = LocalContext.current
    val manager = remember(context) { AgyNativePluginManager(context) }
    val scope = rememberCoroutineScope()
    var open by remember(snapshot.runtimeId) { mutableStateOf(false) }
    val pageOperation = rememberSettingsOperation(snapshot.runtimeId)
    val loading by pageOperation.busy
    var output by remember(snapshot.runtimeId) { mutableStateOf<String?>(null) }
    var error by remember(snapshot.runtimeId) { mutableStateOf<String?>(null) }
    var server by remember(snapshot.runtimeId) { mutableStateOf("") }
    fun read(change: Boolean? = null) {
        val name = server.trim()
        pageOperation.launch(scope, onStart = { error = null }) {
            try {
                output = if (change == null) manager.inspectMcp(snapshot.runtimeId)
                    else manager.setMcpEnabled(snapshot.runtimeId, name, change)
                if (change != null) onChanged()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                error = failure.message ?: context.getString(R.string.agclio_agy_native_mcp_cli_command_failed)
                if (change != null) onChanged()
            }
        }
    }
    DsSettingsGroup(1) {
        DsSettingsRow(title = stringResource(R.string.agclio_agy_native_mcp_cli_list), subtitle = stringResource(R.string.agclio_agy_native_mcp_cli_list_scope),
            icon = DsRoundedIcons.Mcp, enabled = enabled && !loading, showChevron = true,
            onClick = { open = true; output = null; server = ""; read() })
    }
    if (open) SettingsSubPage(
        title = stringResource(R.string.agclio_agy_native_mcp_cli_page),
        onBack = { if (!loading || output == null) open = false }
    ) {
        if (loading) DsLoadingRow(label = stringResource(R.string.agclio_agy_native_mcp_cli_running))
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        output?.let { raw ->
            DsGroupedCard {
                SelectionContainer {
                    Text(
                        if (raw.isBlank()) stringResource(R.string.agclio_agy_native_mcp_cli_empty) else raw,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth().padding(AgclioDesign.spacing.md)
                    )
                }
            }
            DsTextField(
                value = server,
                onValueChange = { server = it },
                label = stringResource(R.string.agclio_agy_native_mcp_cli_name),
                enabled = !loading,
                singleLine = true,
                placeholder = stringResource(R.string.agclio_agy_native_mcp_cli_name_example),
                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
            )
            val valid = !loading && enabled && AgyNativePluginManager.validName(server.trim())
            DsActionPair(
                secondaryLabel = stringResource(R.string.agclio_agy_native_mcp_cli_disable),
                primaryLabel = stringResource(R.string.agclio_agy_native_mcp_cli_enable),
                onSecondary = { read(false) },
                onPrimary = { read(true) },
                primaryEnabled = valid,
                secondaryEnabled = valid
            )
        }
    }
}
