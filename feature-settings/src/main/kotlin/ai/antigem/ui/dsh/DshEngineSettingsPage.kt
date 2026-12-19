package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsExpandableSettingsRow
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.settings.AgentSettingsDetails
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

private const val NS_WEB = "web"
private const val NS_WEB_DEEPSEEK_API = "web-deepseek-api"
private const val NS_SUBAGENT = "subagent"
private const val NS_SUBAGENT_MODEL_SELECTION = "subagent-model-selection-settings"
private const val NS_BASH_SANDBOX = "bash-sandbox"
private const val NS_PWSH_SANDBOX = "pwsh-sandbox"
private const val NS_AGENT_LOOP = "agent-loop"
private const val NS_SESSION_LOG_DEEPSEEK = "session-log-deepseek"

/**
 * Settings → DeepSeek DSH → 引擎与运行参数.
 *
 * Covers the official DSH engine settings groups:
 * 1. Web search & fetch (`web`, `web-deepseek-api`) — compact row opening a modal bottom sheet
 * 2. Subagent limits & model selection (`subagent`, `subagent-model-selection-settings`) — sub-page
 * 3. Shell executor timeout & output cap (`bash-sandbox` / `pwsh-sandbox`) — inline expandable row
 * 4. Agent loop parallel tool call limit (`agent-loop`) — inline expandable row
 * 5. Data & privacy (`session-log-deepseek`)
 * 6. Collapsed Diagnostics / Advanced block for raw engine namespace internals
 */
@Composable
fun DshEngineSettingsPage(
    backend: DshChatBackend,
    onBack: () -> Unit = {}
) {
    val connected by backend.connected.collectAsState()
    val modelCatalog by backend.modelCatalog.collectAsState()
    val defaultPermissionPreset by backend.defaultPermissionPreset.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var namespaces by remember { mutableStateOf<Map<String, DshSettingsNamespace>>(emptyMap()) }
    var loading by remember { mutableStateOf(false) }
    var savingSection by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var webSaveError by remember(backend, connected) { mutableStateOf<String?>(null) }

    fun reload() {
        if (!backend.connected.value) return
        scope.launch {
            loading = true
            backend.describeSettings()
                .onSuccess { list ->
                    namespaces = list.associateBy { it.ns }
                }
                .onFailure { err ->
                    feedback = (err.message ?: context.getString(R.string.agclio_dsh_engine_read_failed)) to false
                }
            loading = false
        }
    }

    LaunchedEffect(connected) {
        if (connected) reload()
    }

    suspend fun applyMutation(
        ns: String,
        ops: List<DshSettingsOp>,
        expectedRevision: Int?
    ): Result<DshSettingsNamespace> {
        val result = backend.mutateSettings(ns = ns, ops = ops, expectedRevision = expectedRevision)
        result.onSuccess { updated ->
            namespaces = namespaces + (updated.ns to updated)
        }
        return result
    }

    SettingsPageBody {
        // 0. Permanent default permission preset (saved locally + synced to DSH host & live session)
        DefaultPermissionPresetCard(
            selectedPreset = defaultPermissionPreset,
            saving = savingSection != null,
            onSelect = { preset, label ->
                scope.launch {
                    savingSection = "permission_default"
                    feedback = null
                    backend.setDefaultPermissionPreset(preset)
                        .onSuccess {
                            val message = if (preset.isBlank()) {
                                context.getString(R.string.dsh_preset_override_cleared)
                            } else {
                                context.getString(R.string.dsh_preset_saved, label)
                            }
                            feedback = message to true
                        }
                        .onFailure { err ->
                            feedback = context.getString(
                                R.string.dsh_preset_sync_failed,
                                err.localizedMessage ?: context.getString(R.string.dsh_preset_unknown_error)
                            ) to false
                        }
                    savingSection = null
                }
            }
        )

        if (!connected) {
            feedback?.let { (msg, ok) ->
                DsHintBanner(
                    text = msg,
                    icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                    tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                    actionLabel = stringResource(R.string.dsh_preset_dismiss),
                    onAction = { feedback = null }
                )
            }
            DshNotConnectedCard(
                backend = backend,
                subtitle = stringResource(R.string.dsh_preset_other_settings_offline)
            )
            return@SettingsPageBody
        }

        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.dsh_preset_dismiss),
                onAction = { feedback = null }
            )
        }

        if (loading && namespaces.isEmpty()) {
            DsLoadingRow(stringResource(R.string.agclio_dsh_engine_loading))
            return@SettingsPageBody
        }

        var expandedSection by remember { mutableStateOf<String?>(null) }
        var showWebSearchSheet by remember { mutableStateOf(false) }
        var showSubagentSubPage by remember { mutableStateOf(false) }

        val webNs = namespaces[NS_WEB]
        val webSearchSummary = formatWebSearchSummary(webNs)
        val limitsNs = namespaces[NS_SUBAGENT]
        val subagentSummary = listOfNotNull(
            limitsNs?.value.intField("maxDepth")?.let { stringResource(R.string.agclio_dsh_engine_depth_value, it) },
            limitsNs?.value.intField("maxActiveSubagents")?.let { stringResource(R.string.agclio_dsh_engine_parallel_value, it) }
        ).joinToString(" · ").ifBlank { stringResource(R.string.agclio_dsh_engine_subagents_default) }
        val shellNs = namespaces[NS_BASH_SANDBOX] ?: namespaces[NS_PWSH_SANDBOX]
        val shellSummary = listOfNotNull(
            shellNs?.value.longField("timeoutMs")?.let { stringResource(R.string.agclio_dsh_engine_timeout_value, it / 1000) },
            shellNs?.value.longField("maxOutputBytes")?.let { stringResource(R.string.agclio_dsh_engine_output_value, it / 1024) }
        ).joinToString(" · ").ifBlank { stringResource(R.string.agclio_dsh_engine_shell_default) }
        val loopNs = namespaces[NS_AGENT_LOOP]
        val loopSummary = loopNs?.value.intField("maxParallelToolCalls")?.let { stringResource(R.string.agclio_dsh_engine_per_step, it) } ?: stringResource(R.string.agclio_dsh_engine_loop_default)

        SettingsSection(title = stringResource(R.string.agclio_dsh_engine_runtime)) {
            DsSettingsGroup(4) { idx ->
                when (idx) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.agclio_dsh_engine_web),
                        subtitle = webSearchSummary,
                        icon = DsRoundedIcons.Search,
                        showChevron = true,
                        onClick = {
                    webSaveError = null
                    showWebSearchSheet = true
                }
                    )
                    1 -> DsSettingsRow(
                        title = stringResource(R.string.agclio_dsh_engine_subagents),
                        subtitle = subagentSummary,
                        icon = DsRoundedIcons.Agent,
                        showChevron = true,
                        onClick = { showSubagentSubPage = true }
                    )
                    2 -> DsExpandableSettingsRow(
                        title = stringResource(R.string.agclio_dsh_engine_shell),
                        subtitle = shellSummary,
                        icon = DsRoundedIcons.Terminal,
                        expanded = expandedSection == "shell",
                        onToggle = { expandedSection = if (expandedSection == "shell") null else "shell" }
                    ) {
                        ShellSettingsEditor(
                            shellNs = shellNs,
                            saving = savingSection == "shell",
                            anySaving = savingSection != null,
                            onSave = { targetNs, ops ->
                                scope.launch {
                                    savingSection = "shell"
                                    feedback = null
                                    applyMutation(targetNs.ns, ops, targetNs.revision)
                                        .onSuccess {
                                            feedback = context.getString(R.string.agclio_dsh_engine_shell_saved) to true
                                            expandedSection = null
                                        }
                                        .onFailure { feedback = (it.message ?: context.getString(R.string.agclio_dsh_engine_shell_failed)) to false }
                                    savingSection = null
                                }
                            }
                        )
                    }
                    else -> DsExpandableSettingsRow(
                        title = stringResource(R.string.agclio_dsh_engine_loop),
                        subtitle = loopSummary,
                        icon = DsRoundedIcons.Runtime,
                        expanded = expandedSection == "agent-loop",
                        onToggle = { expandedSection = if (expandedSection == "agent-loop") null else "agent-loop" }
                    ) {
                        AgentLoopSettingsEditor(
                            loopNs = loopNs,
                            saving = savingSection == "agent-loop",
                            anySaving = savingSection != null,
                            onSave = { targetNs, ops ->
                                scope.launch {
                                    savingSection = "agent-loop"
                                    feedback = null
                                    applyMutation(targetNs.ns, ops, targetNs.revision)
                                        .onSuccess {
                                            feedback = context.getString(R.string.agclio_dsh_engine_loop_saved) to true
                                            expandedSection = null
                                        }
                                        .onFailure { feedback = (it.message ?: context.getString(R.string.agclio_dsh_engine_loop_failed)) to false }
                                    savingSection = null
                                }
                            }
                        )
                    }
                }
            }
        }

        // Data & privacy (single toggle directly on hub)
        namespaces[NS_SESSION_LOG_DEEPSEEK]?.let { sessionLogNs ->
            val logEnabled = sessionLogNs.value.booleanField("enabled") == true
            val logDisabled = !sessionLogNs.writable || savingSection != null
            fun toggleSessionLog(next: Boolean) {
                scope.launch {
                    savingSection = NS_SESSION_LOG_DEEPSEEK
                    feedback = null
                    applyMutation(
                        ns = NS_SESSION_LOG_DEEPSEEK,
                        ops = listOf(DshSettingsOp.Set(listOf("enabled"), JsonPrimitive(next))),
                        expectedRevision = sessionLogNs.revision
                    )
                        .onSuccess {
                            feedback = (if (next) context.getString(R.string.agclio_dsh_engine_logs_on) else context.getString(R.string.agclio_dsh_engine_logs_off)) to true
                        }
                        .onFailure { err ->
                            feedback = (err.message ?: context.getString(R.string.agclio_dsh_engine_logs_failed)) to false
                        }
                    savingSection = null
                }
            }
            SettingsSection(title = stringResource(R.string.agclio_dsh_engine_privacy)) {
                DsSettingsGroup(1) {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_dsh_engine_upload_logs),
                        subtitle = if (!sessionLogNs.writable) stringResource(R.string.agclio_dsh_engine_upload_readonly) else stringResource(R.string.agclio_dsh_engine_upload_detail),
                        icon = DsRoundedIcons.Security,
                        enabled = !logDisabled,
                        onClick = { if (!logDisabled) toggleSessionLog(!logEnabled) },
                        trailing = {
                            DsSwitch(
                                checked = logEnabled,
                                enabled = !logDisabled,
                                onCheckedChange = { next -> toggleSessionLog(next) }
                            )
                        }
                    )
                }
            }
        }

        // Raw engine internals demoted to a collapsible Advanced/Diagnostics block at bottom
        val diagnosticLines = buildList {
            add(
                when {
                    loading -> stringResource(R.string.agclio_dsh_engine_syncing)
                    namespaces.isEmpty() -> stringResource(R.string.agclio_dsh_engine_not_loaded)
                    else -> stringResource(R.string.agclio_dsh_engine_namespaces_count, namespaces.size)
                }
            )
            shellNs?.ns?.let { add("shell: $it") }
            if (namespaces.isNotEmpty()) {
                add(namespaces.keys.sorted().joinToString(", "))
            }
        }
        AgentSettingsDetails(
            title = stringResource(R.string.agent_secondary_advanced),
            icon = DsRoundedIcons.Terminal
        ) {
            SelectionContainer {
                Text(
                    text = diagnosticLines.joinToString("\n"),
                    style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (showWebSearchSheet) {
            WebSearchSettingsSheet(
                webNs = webNs,
                apiNs = namespaces[NS_WEB_DEEPSEEK_API],
                saving = savingSection == "web",
                anySaving = savingSection != null,
                saveError = webSaveError,
                onDismissSaveError = { webSaveError = null },
                onDismiss = { showWebSearchSheet = false },
                onSave = { apiOps, webOps ->
                    scope.launch {
                        savingSection = "web"
                        feedback = null
                        webSaveError = null
                        var failedMsg: String? = null
                        // Official save order: provider-specific namespaces first, then selection (`web`).
                        if (apiOps.isNotEmpty()) {
                            val ns = namespaces[NS_WEB_DEEPSEEK_API]
                            applyMutation(NS_WEB_DEEPSEEK_API, apiOps, ns?.revision)
                                .onFailure { failedMsg = it.message ?: context.getString(R.string.agclio_dsh_engine_search_api_failed) }
                        }
                        if (failedMsg == null && webOps.isNotEmpty()) {
                            val ns = namespaces[NS_WEB]
                            applyMutation(NS_WEB, webOps, ns?.revision)
                                .onFailure { failedMsg = it.message ?: context.getString(R.string.agclio_dsh_engine_web_providers_failed) }
                        }
                        if (failedMsg == null) {
                            feedback = context.getString(R.string.agclio_dsh_engine_web_saved) to true
                            showWebSearchSheet = false
                        } else {
                            webSaveError = failedMsg
                        }
                        savingSection = null
                    }
                }
            )
        }

        if (showSubagentSubPage) {
            SettingsSubPage(
                title = stringResource(R.string.agclio_dsh_engine_subagents),
                onBack = { showSubagentSubPage = false }
            ) {
                feedback?.let { (msg, ok) ->
                    DsHintBanner(
                        text = msg,
                        icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                        tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                        actionLabel = stringResource(R.string.dsh_preset_dismiss),
                        onAction = { feedback = null }
                    )
                }
                SubagentSettingsCard(
                    limitsNs = namespaces[NS_SUBAGENT],
                    modelNs = namespaces[NS_SUBAGENT_MODEL_SELECTION],
                    modelCatalog = modelCatalog,
                    saving = savingSection == "subagent",
                    anySaving = savingSection != null,
                    onSave = { limitOps, modelOps ->
                        scope.launch {
                            savingSection = "subagent"
                            feedback = null
                            var failedMsg: String? = null
                            if (limitOps.isNotEmpty()) {
                                val ns = namespaces[NS_SUBAGENT]
                                applyMutation(NS_SUBAGENT, limitOps, ns?.revision)
                                    .onFailure { failedMsg = it.message ?: context.getString(R.string.agclio_dsh_engine_sub_limits_failed) }
                            }
                            if (failedMsg == null && modelOps.isNotEmpty()) {
                                val ns = namespaces[NS_SUBAGENT_MODEL_SELECTION]
                                applyMutation(NS_SUBAGENT_MODEL_SELECTION, modelOps, ns?.revision)
                                    .onFailure { failedMsg = it.message ?: context.getString(R.string.agclio_dsh_engine_sub_models_failed) }
                            }
                            feedback = if (failedMsg == null) context.getString(R.string.agclio_dsh_engine_sub_saved) to true else failedMsg!! to false
                            savingSection = null
                        }
                    }
                )
            }
        }
    }
}
