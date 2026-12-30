package com.agclio.ui.settings

import com.agclio.core.resources.R
import androidx.compose.ui.platform.LocalResources
import com.agclio.data.memory.AgentMemory
import com.agclio.data.preferences.AuthPreferences
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsFormGroup
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSelectionSheet
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun AgentMemoryAdvancedSection(
    memEnabled: Boolean,
    memLimit: Int,
    loading: Boolean,
    loadError: String?,
    knownProjects: List<String>,
    onOpenClaudeMemory: (() -> Unit)?,
    onOpenCodexMemory: (() -> Unit)?,
    onPublishProject: (String) -> Unit
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val resources = LocalResources.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val acpPreferences = remember(context) { com.agclio.data.agent.acp.AcpPreferences.get(context) }
    val autoInjectMemoryMcp by acpPreferences.memoryMcpAutoInjectState.collectAsStateWithLifecycle()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remoteMode by remember(auth) { auth.observeRemoteMode() }
        .collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    val bridgeUrl by auth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentBridgeHttpUrl)
    val hubUrl by auth.agyHubUrl.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentHubUrl)
    val remoteEndpoint = AuthPreferences.isRemoteEndpoint(remoteMode, bridgeUrl, hubUrl)
    val mcpEndpoint = bridgeUrl.trimEnd('/') + "/api/mcp/memory"
    var mcpCopied by remember(mcpEndpoint, remoteEndpoint) { mutableStateOf(false) }

    val extractMode by AgentMemory.extractMode.collectAsStateWithLifecycle()
    val opencodeModel by AgentMemory.opencodeModel.collectAsStateWithLifecycle()
    val opencodeFallback by AgentMemory.opencodeFallback.collectAsStateWithLifecycle()
    val extractInterval by AgentMemory.extractIntervalTurns.collectAsStateWithLifecycle()
    val extractFormat by AgentMemory.extractFormat.collectAsStateWithLifecycle()
    val extractBaseUrl by AgentMemory.extractBaseUrl.collectAsStateWithLifecycle()
    val extractApiKey by AgentMemory.extractApiKey.collectAsStateWithLifecycle()
    val extractModel by AgentMemory.extractModel.collectAsStateWithLifecycle()
    val lastExtractStatus by AgentMemory.lastExtractStatus.collectAsStateWithLifecycle()
    var testingExtract by remember { mutableStateOf(false) }
    var testExtractResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var showCustomCloudEndpoint by remember { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    val uiScope = rememberCoroutineScope()
    LaunchedEffect(showAdvanced, extractMode, remoteEndpoint) {
        if (showAdvanced && extractMode == "opencode" && !remoteEndpoint) {
            while (true) {
                com.agclio.data.memory.MemoryAutoExtractor.refreshRustStatus()
                kotlinx.coroutines.delay(3_000)
            }
        }
    }

    val extractModeSummary = when (extractMode) {
        "opencode" -> stringResource(R.string.memory_manage_extract_opencode)
        "cloud" -> stringResource(
            R.string.memory_manage_extract_cloud_model,
            extractModel.ifBlank { stringResource(R.string.memory_manage_not_configured) }
        )
        "local" -> stringResource(R.string.memory_manage_extract_local)
        else -> stringResource(R.string.memory_manage_extract_off)
    }
    DsSettingsGroup(1) {
        DsSettingsRow(
            title = stringResource(R.string.memory_manage_advanced),
            subtitle = extractModeSummary,
            icon = DsRoundedIcons.Settings,
            showChevron = true,
            onClick = { showAdvanced = true }
        )
    }
    if (showAdvanced) {
        SettingsSubPage(
            title = stringResource(R.string.memory_manage_advanced),
            onBack = { showCustomCloudEndpoint = false; showAdvanced = false },
        ) {
                // --- Background Auto-Extraction (OpenCode / Cloud / Local) ---
                val extractModeOrder = listOf("off", "opencode", "cloud", "local")
                DsOptionRow(
                    title = stringResource(R.string.memory_manage_extract_mode),
                    options = listOf(
                        DsSegmentOption("off", stringResource(R.string.memory_manage_extract_off)),
                        DsSegmentOption("opencode", stringResource(R.string.memory_manage_extract_opencode)),
                        DsSegmentOption("cloud", stringResource(R.string.memory_manage_extract_cloud)),
                        DsSegmentOption("local", stringResource(R.string.memory_manage_extract_local))
                    ),
                    selected = extractMode,
                    onSelect = {
                        showCustomCloudEndpoint = false
                        AgentMemory.setExtractMode(it)
                        testExtractResult = null
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                DsSectionFooter(stringResource(R.string.memory_manage_extract_detail))
                Spacer(Modifier.height(AgclioDesign.spacing.sm))

                DsMorphingContent(
                    targetState = extractMode,
                    modifier = Modifier.fillMaxWidth(),
                    direction = { from, to ->
                        extractModeOrder.indexOf(to).compareTo(extractModeOrder.indexOf(from))
                    },
                    label = "memory_extract_mode"
                ) { mode ->
                    when (mode) {
                        "off" -> Text(
                            text = stringResource(
                                if (remoteEndpoint) R.string.agent_memory_screen_extract_off
                                else R.string.agent_memory_screen_extract_off_local
                            ),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp)
                        )

                        "opencode" -> {
                            Column(Modifier.padding(top = 10.dp)) {
                        Text(stringResource(R.string.agclio_memory_advanced_opencode_no_key), style = AgclioDesign.typography.rowSubtitle, color = muted)
                        Spacer(Modifier.height(8.dp))
                        DsOptionRow(
                            title = stringResource(R.string.memory_manage_extract_opencode),
                            options = AgentMemory.OPENCODE_FREE_MODELS.map { (id, label) ->
                                DsSegmentOption(id, label)
                            },
                            selected = opencodeModel,
                            onSelect = { id ->
                                AgentMemory.setOpencodeModel(id)
                                testExtractResult = null
                            }
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { AgentMemory.setOpencodeFallback(!opencodeFallback) },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.agclio_memory_advanced_fallback), style = AgclioDesign.typography.rowTitle)
                                Text(stringResource(R.string.agclio_memory_advanced_fallback_detail), style = AgclioDesign.typography.rowSubtitle, color = muted)
                            }
                            Spacer(Modifier.width(8.dp))
                            DsSwitch(checked = opencodeFallback, onCheckedChange = { AgentMemory.setOpencodeFallback(it) })
                        }
                        Spacer(Modifier.height(10.dp))
                        MemoryExtractIntervalRow(extractInterval = extractInterval)
                        Spacer(Modifier.height(10.dp))
                        MemoryExtractTestSection(
                            testLabel = stringResource(R.string.agclio_memory_advanced_opencode_test),
                            testing = testingExtract,
                            testResult = testExtractResult,
                            lastExtractStatus = lastExtractStatus,
                            onTest = {
                                testingExtract = true
                                testExtractResult = null
                                uiScope.launch {
                                    val r = com.agclio.data.memory.MemoryAutoExtractor.testConnection()
                                    testExtractResult = r.fold(
                                        onSuccess = { true to it },
                                        onFailure = { false to (it.message ?: resources.getString(R.string.agclio_memory_advanced_connection_failed)) }
                                    )
                                    testingExtract = false
                                }
                            }
                        )
                    }
                        }

                        "local" -> Text(
                            text = stringResource(R.string.agclio_memory_advanced_local_gpu),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp)
                        )

                        "cloud" -> {
                            Column(Modifier.padding(top = 10.dp)) {
                        val cloudPresets = listOf(
                            Triple("Gemini 4 Hydrogen", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-4-hydrogen"),
                            Triple("Gemini 3.5 Flash-Lite", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite"),
                            Triple("智谱 GLM-4.7-Flash", "https://open.bigmodel.cn/api/paas/v4", "glm-4.7-flash"),
                            Triple("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
                            Triple(stringResource(R.string.agclio_memory_advanced_groq_free), "https://api.groq.com/openai/v1", "openai/gpt-oss-20b"),
                            Triple(stringResource(R.string.agclio_memory_advanced_openrouter_free), "https://openrouter.ai/api/v1", "google/gemma-4-31b-it:free")
                        )
                        val matchedPreset = cloudPresets.firstOrNull { (_, url, model) ->
                            extractBaseUrl.trimEnd('/') == url && extractModel == model
                        }
                        var showCloudPresets by remember { mutableStateOf(false) }
                        val presetsTitle = stringResource(R.string.agclio_memory_advanced_presets)
                        DsSettingsGroup(1) {
                            DsSettingsRow(
                                title = presetsTitle,
                                trailingText = matchedPreset?.first,
                                showChevron = true,
                                onClick = { showCloudPresets = true },
                            )
                        }
                        if (showCloudPresets) {
                            DsSelectionSheet(
                                title = presetsTitle,
                                items = cloudPresets,
                                selectedItem = matchedPreset,
                                itemLabel = { it.first },
                                onSelect = { (_, url, model) ->
                                    AgentMemory.setExtractFormat("openai")
                                    AgentMemory.setExtractBaseUrl(url)
                                    AgentMemory.setExtractModel(model)
                                    testExtractResult = null
                                },
                                onDismiss = { showCloudPresets = false },
                                searchPlaceholder = stringResource(R.string.agclio_settings_picker_search),
                                clearSearchDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                                emptyTitle = stringResource(R.string.agclio_settings_picker_empty),
                            )
                        }
                        var showApiKeyDialog by remember { mutableStateOf(false) }
                        Spacer(Modifier.height(10.dp))
                        DsSettingsGroup(1) {
                            DsSettingsRow(
                                title = stringResource(R.string.memory_manage_api_key),
                                subtitle = stringResource(R.string.memory_manage_api_key_optional),
                                trailingText = if (extractApiKey.isNotBlank()) "••••••••" else stringResource(R.string.memory_manage_not_configured),
                                showChevron = true,
                                onClick = { showApiKeyDialog = true }
                            )
                        }
                        if (showApiKeyDialog) {
                            DsInputDialog(
                                title = stringResource(R.string.memory_manage_api_key),
                                initialValue = extractApiKey,
                                confirmLabel = stringResource(android.R.string.ok),
                                dismissLabel = stringResource(android.R.string.cancel),
                                label = stringResource(R.string.memory_manage_api_key),
                                showFieldLabel = false,
                                supportingText = stringResource(R.string.memory_manage_api_key_optional),
                                secret = true,
                                showPasswordDescription = stringResource(R.string.memory_manage_api_key_show),
                                hidePasswordDescription = stringResource(R.string.memory_manage_api_key_hide),
                                resetValue = "",
                                resetLabel = stringResource(R.string.codex_fx_reset),
                                onDismiss = { showApiKeyDialog = false },
                                onConfirm = { key ->
                                    AgentMemory.setExtractApiKey(key.trim())
                                    showApiKeyDialog = false
                                }
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        MemoryExtractIntervalRow(extractInterval = extractInterval)
                        Spacer(Modifier.height(8.dp))
                        val customTitle = stringResource(R.string.agclio_memory_advanced_custom_endpoint)
                        DsSettingsGroup(1) {
                            DsSettingsRow(
                                title = customTitle,
                                trailingText = extractModel.ifBlank { null },
                                showChevron = true,
                                onClick = { showCustomCloudEndpoint = true },
                            )
                        }
                        if (showCustomCloudEndpoint) {
                            SettingsSheet(
                                title = customTitle,
                                onDismiss = { showCustomCloudEndpoint = false },
                            ) {
                                DsOptionRow(
                                    title = customTitle,
                                    options = listOf(
                                        DsSegmentOption("openai", stringResource(R.string.agclio_memory_advanced_openai_compatible)),
                                        DsSegmentOption("anthropic", stringResource(R.string.agclio_memory_advanced_anthropic_compatible)),
                                    ),
                                    selected = extractFormat,
                                    onSelect = { AgentMemory.setExtractFormat(it) },
                                )
                                DsFormGroup {
                                    DsFormFieldRow(
                                        label = "API Base URL",
                                        value = extractBaseUrl,
                                        onValueChange = { AgentMemory.setExtractBaseUrl(it) },
                                        placeholder = if (extractFormat == "anthropic") "https://api.anthropic.com/v1" else "https://generativelanguage.googleapis.com/v1beta/openai",
                                        isUrl = true,
                                        imeAction = ImeAction.Next
                                    )
                                    DsFormFieldRow(
                                        label = stringResource(R.string.agclio_memory_advanced_model_name),
                                        value = extractModel,
                                        onValueChange = { AgentMemory.setExtractModel(it) },
                                        placeholder = if (extractFormat == "anthropic") "claude-haiku-4-5" else "gemini-4-hydrogen / glm-4.7-flash",
                                        showDivider = false,
                                        imeAction = ImeAction.Done
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        MemoryExtractTestSection(
                            testLabel = stringResource(R.string.agclio_memory_advanced_test_connection),
                            testing = testingExtract,
                            testResult = testExtractResult,
                            lastExtractStatus = lastExtractStatus,
                            onTest = {
                                testingExtract = true
                                testExtractResult = null
                                uiScope.launch {
                                    val r = com.agclio.data.memory.MemoryAutoExtractor.testConnection()
                                    testExtractResult = r.fold(
                                        onSuccess = { true to it },
                                        onFailure = { false to (it.message ?: resources.getString(R.string.agclio_memory_advanced_connection_failed)) }
                                    )
                                    testingExtract = false
                                }
                            }
                        )
                    }
                        }
                    }
                }

                // --- Index Limit, MCP & Native Memory ---
                Spacer(Modifier.height(16.dp))
                DsOptionRow(
                    title = stringResource(R.string.agclio_memory_advanced_memory_limit),
                    options = listOf(5, 10, 20, 30).map { limit ->
                        DsSegmentOption(limit, stringResource(R.string.agclio_memory_advanced_entries_count, limit))
                    },
                    selected = memLimit,
                    onSelect = { AgentMemory.setListLimit(it) },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                val mcpSwitchEnabled = !remoteEndpoint && memEnabled
                val toggleMcp: ((Boolean) -> Unit)? = if (!mcpSwitchEnabled) null else { checked ->
                    if (!AuthPreferences.isRemoteEndpoint() && AgentMemory.enabled.value) {
                        acpPreferences.memoryMcpAutoInject = checked
                    }
                }
                DsSettingsRow(
                    title = stringResource(R.string.agent_memory_screen_mcp_auto_attach),
                    subtitle = when {
                        remoteEndpoint -> stringResource(R.string.agent_memory_screen_mcp_remote_unavailable)
                        !memEnabled -> stringResource(R.string.agclio_memory_advanced_memory_mcp_paused)
                        else -> stringResource(R.string.agent_memory_screen_mcp_local_description)
                    },
                    icon = DsRoundedIcons.Hub,
                    showChevron = false,
                    trailing = {
                        DsSwitch(
                            checked = mcpSwitchEnabled && autoInjectMemoryMcp,
                            onCheckedChange = toggleMcp,
                            enabled = mcpSwitchEnabled
                        )
                    },
                    onClick = toggleMcp?.let { set -> { set(!autoInjectMemoryMcp) } }
                )
                if (!remoteEndpoint) {
                    DsSettingsRow(
                        title = stringResource(R.string.agent_memory_screen_mcp_address),
                        subtitle = mcpEndpoint,
                        icon = DsRoundedIcons.Copy,
                        trailingText = stringResource(
                            if (mcpCopied) R.string.agent_memory_screen_mcp_copied else R.string.agent_memory_screen_mcp_copy
                        ),
                        showChevron = false,
                        onClick = {
                            if (!AuthPreferences.isRemoteEndpoint() && AuthPreferences.currentBridgeHttpUrl == bridgeUrl) {
                                clipboard.setText(androidx.compose.ui.text.AnnotatedString(mcpEndpoint))
                                mcpCopied = true
                            }
                        }
                    )
                }
                if (onOpenClaudeMemory != null) {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_memory_advanced_claude_native_title),
                        subtitle = stringResource(R.string.agclio_memory_advanced_claude_native_detail),
                        icon = DsRoundedIcons.Memory,
                        showChevron = true,
                        onClick = { showAdvanced = false; onOpenClaudeMemory() }
                    )
                }
                if (onOpenCodexMemory != null) {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_memory_advanced_codex_native_title),
                        subtitle = stringResource(R.string.agclio_memory_advanced_codex_native_detail),
                        icon = DsRoundedIcons.Memory,
                        showChevron = true,
                        onClick = { showAdvanced = false; onOpenCodexMemory() }
                    )
                }
                if (!com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() &&
                    !com.agclio.data.preferences.AuthPreferences.currentRemoteMode && !loading && loadError == null) {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_memory_advanced_global_distribution),
                        subtitle = stringResource(R.string.agclio_memory_advanced_global_distribution_detail),
                        icon = DsRoundedIcons.Memory,
                        showChevron = true,
                        onClick = { onPublishProject("") }
                    )
                    knownProjects.forEach { project ->
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_memory_advanced_project_distribution, project),
                            icon = DsRoundedIcons.Memory,
                            showChevron = true,
                            onClick = { onPublishProject(project) }
                        )
                    }
                }
        }
    }
}

@Composable
private fun MemoryExtractIntervalRow(extractInterval: Int) {
    DsOptionRow(
        title = stringResource(R.string.agclio_memory_advanced_extract_interval),
        options = listOf(
            DsSegmentOption(1, stringResource(R.string.agclio_memory_advanced_every_turn)),
            DsSegmentOption(3, stringResource(R.string.agclio_memory_advanced_three_turns)),
            DsSegmentOption(5, stringResource(R.string.agclio_memory_advanced_five_turns))
        ),
        selected = extractInterval,
        onSelect = { AgentMemory.setExtractIntervalTurns(it) },
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun MemoryExtractTestSection(
    testLabel: String,
    testing: Boolean,
    testResult: Pair<Boolean, String>?,
    lastExtractStatus: String,
    onTest: () -> Unit,
) {
    DsButton(
        text = if (testing) stringResource(R.string.agclio_memory_advanced_testing) else testLabel,
        enabled = !testing,
        kind = DsButtonKind.SECONDARY,
        minHeight = 36.dp,
        onClick = onTest
    )
    testResult?.let { (ok, msg) ->
        Spacer(Modifier.height(8.dp))
        DsHintBanner(text = msg, tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
    }
    if (lastExtractStatus.isNotBlank()) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = lastExtractStatus,
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }
}
