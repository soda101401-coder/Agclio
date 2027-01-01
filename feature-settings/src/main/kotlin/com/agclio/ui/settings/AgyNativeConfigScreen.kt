package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.agy.AgyNativeConfigKind
import com.agclio.data.agent.agy.AgyNativeConfigManager
import com.agclio.data.agent.agy.AgyNativeConfigSnapshot
import com.agclio.data.agent.agy.AgyNativeConfigTarget
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun usesNativeAgySettings(): Boolean {
    val context = LocalContext.current
    return !AuthPreferences.currentRemoteMode && AcpPreferences.get(context).selection(AgentKind.AGY) == "acp"
}

@Composable
internal fun AgyNativeConfigScreen(
    kind: AgyNativeConfigKind,
    target: AgyNativeConfigTarget = AgyNativeConfigTarget(kind),
    showAcpControls: Boolean = true,
    targetRuntimeId: String? = null
) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val historical = targetRuntimeId != null && targetRuntimeId != runtime.id
    key(targetRuntimeId ?: runtime.id, target) {
        val scope = rememberCoroutineScope()
        var snapshot by remember { mutableStateOf<AgyNativeConfigSnapshot?>(null) }
        var draft by remember { mutableStateOf("") }
        val pageOperation = rememberSettingsOperation()
        val busy by pageOperation.busy
        var error by remember { mutableStateOf<String?>(null) }
        var saved by remember { mutableStateOf(false) }
        var confirmSave by remember { mutableStateOf(false) }
        var confirmReload by remember { mutableStateOf(false) }
        val importer = remember(context) { com.agclio.data.memory.AgyLearningImporter(context) }
        var importSnapshot by remember { mutableStateOf<AgyNativeConfigSnapshot?>(null) }
        var importExcerpt by remember { mutableStateOf("") }
        var importScope by remember { mutableStateOf("") }
        var importNotice by remember { mutableStateOf<String?>(null) }
        var showEditor by remember { mutableStateOf(false) }
        var selectedField by remember(snapshot) { mutableStateOf<com.agclio.data.agent.agy.AgyNativeField?>(null) }
        var selectedServer by remember(snapshot) { mutableStateOf<String?>(null) }
        var showAddMcp by remember(snapshot) { mutableStateOf(false) }

        fun perform(save: Boolean) {
            val before = snapshot
            val text = draft
            pageOperation.launch(scope, onStart = { error = null; saved = false }) {
                try {
                    val result = if (save) manager.save(checkNotNull(before), text, targetRuntimeId)
                        else if (targetRuntimeId != null) manager.inspectForRuntime(target, targetRuntimeId)
                        else manager.inspect(target)
                    snapshot = result
                    draft = result.text
                    saved = save
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: context.getString(R.string.agclio_agy_native_config_failed)
                }
            }
        }
        LaunchedEffect(Unit) { perform(false) }
        val configFeedback: @Composable () -> Unit = {
            if (busy) DsLoadingRow(label = stringResource(R.string.agclio_agy_native_working))
            if (!showAddMcp) error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            if (saved) DsHintBanner(
                text = stringResource(if (kind.markdown) R.string.agclio_agy_native_saved_markdown
                    else R.string.agclio_agy_native_saved_native),
                tone = DsStatusTone.SUCCESS
            )
        }
        val editorFields: @Composable (AgyNativeConfigSnapshot) -> Unit = { state ->
            DsSectionFooter(text = "${state.runtimeId} · ${state.path}")
            val guidance = when {
                kind.skill && !state.exists -> R.string.agclio_agy_native_skill_format
                kind.agentDefinition && !state.exists -> R.string.agclio_agy_native_agent_format
                kind.named && kind.markdown && !state.exists -> R.string.agclio_agy_native_rule_format
                !kind.markdown -> R.string.agclio_agy_native_sensitive
                else -> null
            }
            if (guidance != null) DsSectionFooter(text = stringResource(guidance))
            DsTextField(
                value = draft,
                onValueChange = { draft = it; saved = false },
                enabled = !busy,
                singleLine = false,
                minLines = 8,
                maxLines = 22,
                placeholder = if (kind.markdown) "Markdown" else "{}"
            )
        }
        if (!showEditor && kind == AgyNativeConfigKind.MCP && !historical && selectedServer == null) {
            SettingsTopBarActions {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Add,
                    onClick = { error = null; showAddMcp = true },
                    contentDescription = stringResource(R.string.agclio_agy_native_add_mcp),
                    enabled = !busy && snapshot != null && draft == snapshot?.text
                )
            }
        }
        if (!showEditor) SettingsPageBody {
            if (kind == AgyNativeConfigKind.SETTINGS && showAcpControls && !historical) {
                val backend = remember(context) {
                    com.agclio.data.agent.acp.AcpSessionFacade.get(context.applicationContext as android.app.Application)
                }
                DsGroupedCard {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        com.agclio.ui.agents.AgyAcpPermissionControl()
                    }
                }
            }
            snapshot?.let { state ->
                if (kind == AgyNativeConfigKind.MCP && !historical && showAddMcp) {
                    AgentMcpAddSheet(
                        error = error,
                        initial = McpDraft(),
                        subtitle = if (target.workspace == null) stringResource(R.string.agclio_agy_native_write_global)
                            else stringResource(R.string.agclio_agy_native_write_project),
                        serverHint = if (target.workspace == null) stringResource(R.string.agclio_agy_native_global_path)
                            else stringResource(R.string.agclio_agy_native_write_project),
                        onDismiss = { showAddMcp = false },
                        onSave = { savedDraft, done ->
                            val currentSnap = snapshot
                            if (currentSnap == null) {
                                done()
                                showAddMcp = false
                                return@AgentMcpAddSheet
                            }
                            pageOperation.launch(scope, onStart = { error = null; saved = false }) {
                                try {
                                    val updatedJson = mergeNativeAgyMcpServer(context, currentSnap.text, savedDraft)
                                    val result = manager.save(currentSnap, updatedJson, targetRuntimeId)
                                    snapshot = result
                                    draft = result.text
                                    saved = true
                                    showAddMcp = false
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    error = failure.message ?: context.getString(R.string.agclio_agy_native_add_failed)
                                } finally {
                                    done()
                                }
                            }
                        }
                    )
                }
                if (kind == AgyNativeConfigKind.MCP && target.workspace == null && !historical) {
                    AgyNativeMcpCliPanel(state, enabled = !busy && draft == state.text, onChanged = { perform(false) })
                }
                val entries = remember(state) {
                    if (kind.markdown) emptyList()
                    else com.agclio.data.agent.agy.nativeAgyConfigEntries(kind, state.text)
                }
                if (entries == null) {
                    DsHintBanner(text = stringResource(R.string.agclio_agy_native_parse_failed), tone = DsStatusTone.DANGER)
                } else if (entries.isNotEmpty() && kind != AgyNativeConfigKind.SETTINGS) {
                    DsSectionHeader(when (kind) {
                        AgyNativeConfigKind.MCP -> stringResource(R.string.agclio_agy_native_servers)
                        AgyNativeConfigKind.HOOKS -> stringResource(R.string.agclio_agy_native_hooks)
                        else -> stringResource(R.string.agclio_agy_native_config)
                    })
                    DsSettingsGroup(entries.size) { index ->
                        val entry = entries[index]
                        if (kind == AgyNativeConfigKind.MCP) {
                            DsSettingsRow(
                                title = entry.name,
                                subtitle = entry.detail,
                                icon = DsRoundedIcons.Mcp,
                                onClick = { selectedServer = entry.name },
                            )
                        } else DsSettingsRow(title = entry.name, subtitle = entry.detail)
                    }
                } else if (kind == AgyNativeConfigKind.MCP) {
                    DsEmptyState(icon = DsRoundedIcons.Mcp, title = stringResource(R.string.agclio_agy_native_no_mcp),
                        kind = DsEmptyStateKind.INLINE)
                }
                if (kind == AgyNativeConfigKind.SETTINGS && entries != null) {
                    val acpFullAccess by remember(context) { AcpPreferences.get(context).agyFullAccessState }.collectAsStateWithLifecycle()
                    val fields = remember(state) { runCatching {
                        com.agclio.data.agent.agy.nativeAgyPermissionFields(state.text)
                    }.getOrDefault(emptyList()) }
                    if (fields.isEmpty()) DsHintBanner(text = stringResource(R.string.agclio_agy_native_permissions_unreadable), tone = DsStatusTone.WARNING)
                    else AgyNativePermissionsPanel(
                        fields = fields,
                        enabled = !busy && draft == state.text,
                        acpFullAccess = showAcpControls && !historical && acpFullAccess,
                        onPatch = { path, value ->
                            val before = snapshot
                            if (!busy && before != null && draft == before.text) {
                                pageOperation.launch(scope, onStart = { saved = false; error = null }) {
                                    try {
                                        val after = manager.patch(before, path, value, targetRuntimeId)
                                        snapshot = after; draft = after.text; saved = true
                                    } catch (cancelled: CancellationException) { throw cancelled }
                                    catch (failure: Exception) { error = failure.message ?: context.getString(R.string.agclio_agy_native_field_failed) }
                                }
                            }
                        }
                    )
                }
                if (kind.markdown) {
                    editorFields(state)
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.agclio_agy_native_reload),
                        primaryLabel = stringResource(R.string.agclio_agy_native_save),
                        onSecondary = { if (draft != state.text) confirmReload = true else perform(false) },
                        onPrimary = { confirmSave = true },
                        primaryEnabled = !busy && draft != state.text,
                        secondaryEnabled = !busy
                    )
                } else {
                    DsSettingsGroup(1) {
                        DsSettingsRow(
                            title = stringResource(
                                R.string.agclio_agy_native_advanced,
                                state.path.substringAfterLast('/').ifBlank { "settings.json" }
                            ),
                            subtitle = stringResource(
                                when {
                                    draft != state.text -> R.string.ide_screen_unsaved_changes
                                    state.exists -> R.string.agclio_agy_native_loaded
                                    else -> R.string.agclio_agy_native_create_on_save
                                }
                            ),
                            showChevron = true,
                            onClick = { showEditor = true }
                        )
                    }
                }
            }
            snapshot?.let { state ->
                if (com.agclio.data.memory.AgyLearningExcerpt.eligible(state) &&
                    !historical && !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint() && draft == state.text) {
                    DsSettingsGroup(1) {
                        DsSettingsRow(title = if (state.target.workspace == null) stringResource(R.string.agclio_agy_native_extract_global) else stringResource(R.string.agclio_agy_native_extract_project),
                            subtitle = stringResource(R.string.agclio_agy_native_keep_original),
                            icon = DsRoundedIcons.Memory, enabled = !busy, onClick = {
                                importScope = com.agclio.data.memory.MemoryBridgeClient.storageScope()
                                importSnapshot = state
                                importExcerpt = ""
                                importNotice = null
                            })
                    }
                }
            }
            importNotice?.let { DsHintBanner(text = it) }
            configFeedback()
            DsSettingsGroup(1) {
                DsSettingsRow(title = stringResource(R.string.agclio_agy_native_official_docs), icon = DsRoundedIcons.External,
                    onClick = { uri.openUri(when {
                        kind == AgyNativeConfigKind.MCP -> "https://antigravity.google/docs/mcp?tab=cli"
                        kind == AgyNativeConfigKind.SETTINGS -> "https://antigravity.google/docs/settings?tab=cli"
                        kind == AgyNativeConfigKind.HOOKS -> "https://antigravity.google/docs/hooks?tab=cli"
                        kind.skill -> "https://antigravity.google/docs/skills"
                        kind.markdown -> "https://antigravity.google/docs/rules/"
                        else -> "https://antigravity.google/docs/customization-discovery?tab=cli"
                    }) })
            }
        }
        val activeServer = selectedServer
        val currentSnap = snapshot
        if (showEditor && currentSnap != null) {
            SettingsSubPage(
                title = currentSnap.path.substringAfterLast('/').ifBlank { "settings.json" },
                onBack = { showEditor = false },
                actions = {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Refresh,
                        contentDescription = stringResource(R.string.agclio_agy_native_reload),
                        enabled = !busy,
                        onClick = { if (draft != currentSnap.text) confirmReload = true else perform(false) }
                    )
                },
                onSave = { confirmSave = true },
                canSave = !busy && draft != currentSnap.text
            ) {
                configFeedback()
                editorFields(currentSnap)
            }
        }
        if (!showEditor && kind == AgyNativeConfigKind.MCP && activeServer != null && currentSnap != null) {
            SettingsSubPage(title = activeServer, onBack = { selectedServer = null }) {
                AgyNativeMcpFieldRows(currentSnap, activeServer, !busy && draft == currentSnap.text) { selectedField = it }
                if (!historical) AgyNativeMcpCachePanel(currentSnap, activeServer, !busy)
            }
        }
        selectedField?.let { field ->
            AgyNativeFieldDialog(field, onDismiss = { selectedField = null }, onSave = { value ->
                val before = snapshot
                selectedField = null
                if (!busy && before != null && draft == before.text) {
                    pageOperation.launch(scope, onStart = { saved = false; error = null }) {
                        try {
                            val after = manager.patch(before, field.path, value, targetRuntimeId)
                            snapshot = after; draft = after.text; saved = true
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = failure.message ?: context.getString(R.string.agclio_agy_native_field_failed) }
                    }
                }
            })
        }
        importSnapshot?.let { original ->
            val reviewOrigin = remember(original) { com.agclio.data.memory.AgyLearningExcerpt.origin(original, "") }
            val review = rememberNativeMemoryReview(reviewOrigin, original.target.workspace, original.text, importScope)
            val valid = remember(original, importExcerpt) {
                runCatching { com.agclio.data.memory.AgyLearningExcerpt.validate(original.text, importExcerpt) }.isSuccess
            }
            SettingsSheet(
                title = stringResource(R.string.agclio_agy_native_extract_title),
                onDismiss = { importSnapshot = null },
                leading = {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Close,
                        contentDescription = stringResource(R.string.accounts_ui_cancel),
                        onClick = { importSnapshot = null }
                    )
                },
                headerActions = {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Check,
                        contentDescription = stringResource(R.string.agclio_agy_native_save_excerpt),
                        enabled = valid && review.ready && !busy,
                        onClick = {
                            val excerpt = importExcerpt
                            val capturedScope = importScope
                            importSnapshot = null
                            pageOperation.launch(scope, onStart = { error = null }) {
                                try {
                                    val created = importer.importExcerpt(original, excerpt, capturedScope)
                                    importNotice = context.getString(when {
                                        !created -> R.string.agclio_agy_native_import_unchanged
                                        original.target.workspace == null -> R.string.agclio_agy_native_global_saved
                                        else -> R.string.agclio_agy_native_project_saved
                                    })
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Exception) { error = failure.message ?: context.getString(R.string.agclio_agy_native_import_failed) }
                            }
                        }
                    )
                }
            ) {
                DsSectionFooter(
                    text = stringResource(
                        if (original.target.workspace == null) R.string.agclio_agy_native_extract_global_warning
                        else R.string.agclio_agy_native_extract_project_warning,
                        original.path
                    )
                )
                NativeMemoryReviewContent(review)
                DsTextField(
                    value = importExcerpt,
                    onValueChange = { importExcerpt = it },
                    singleLine = false,
                    minLines = 4,
                    maxLines = 12,
                    label = stringResource(R.string.agclio_agy_native_excerpt),
                    isError = importExcerpt.isNotBlank() && !valid,
                    supportingText = if (importExcerpt.isNotBlank() && !valid)
                        stringResource(R.string.agclio_agy_native_excerpt_invalid) else null
                )
            }
        }
        if (confirmSave) DsConfirmDialog(title = stringResource(R.string.agclio_agy_native_confirm_save),
            message = stringResource(R.string.agclio_agy_native_save_warning),
            confirmLabel = stringResource(R.string.agclio_agy_native_save), dismissLabel = stringResource(R.string.accounts_ui_cancel), confirmEnabled = !busy, onDismiss = { confirmSave = false },
            onConfirm = { confirmSave = false; perform(true) })
        if (confirmReload) DsConfirmDialog(title = stringResource(R.string.agclio_agy_native_discard_title),
            message = stringResource(R.string.agclio_agy_native_discard_message), confirmLabel = stringResource(R.string.agclio_agy_native_reload), dismissLabel = stringResource(R.string.accounts_ui_cancel), confirmEnabled = !busy,
            onDismiss = { confirmReload = false }, onConfirm = { confirmReload = false; perform(false) })
    }
}


private fun mergeNativeAgyMcpServer(context: android.content.Context, existingText: String, draft: McpDraft): String {
    val root = if (existingText.isBlank()) org.json.JSONObject() else org.json.JSONObject(existingText)
    val servers = root.optJSONObject("mcpServers") ?: org.json.JSONObject().also { root.put("mcpServers", it) }
    val name = draft.name.trim()
    val entry = org.json.JSONObject()
    if (draft.remote) {
        entry.put("serverUrl", draft.url.trim())
        val headers = draft.headers.lineSequence().filter { it.isNotBlank() }.map { line ->
            val idx = line.indexOf(':')
            require(idx > 0) { context.getString(R.string.agclio_agy_native_header_format) }
            line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }.toMap()
        if (headers.isNotEmpty()) {
            val hObj = org.json.JSONObject()
            headers.forEach { (k, v) -> hObj.put(k, v) }
            entry.put("headers", hObj)
        }
    } else {
        val parts = splitMcpCommand(draft.command)
        require(parts.isNotEmpty()) { context.getString(R.string.agclio_agy_native_command_required) }
        entry.put("command", parts.first())
        val args = org.json.JSONArray()
        parts.drop(1).forEach { args.put(it) }
        entry.put("args", args)
        val env = draft.env.lineSequence().filter { it.isNotBlank() }.map { line ->
            val idx = line.indexOf('=')
            require(idx > 0) { context.getString(R.string.agclio_agy_native_env_format) }
            line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }.toMap()
        if (env.isNotEmpty()) {
            val envObj = org.json.JSONObject()
            env.forEach { (k, v) -> envObj.put(k, v) }
            entry.put("env", envObj)
        }
    }
    servers.put(name, entry)
    return root.toString(2)
}
