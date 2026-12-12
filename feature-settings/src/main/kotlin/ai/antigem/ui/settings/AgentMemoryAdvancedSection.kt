package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AgentMemoryAdvancedSection(
    memEnabled: Boolean,
    memLimit: Int,
    loading: Boolean,
    loadError: String?,
    knownProjects: List<String>,
    onOpenHistory: (() -> Unit)?,
    onOpenClaudeMemory: (() -> Unit)?,
    onOpenCodexMemory: (() -> Unit)?,
    onPublishProject: (String) -> Unit
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val context = androidx.compose.ui.platform.LocalContext.current
    val acpPreferences = remember(context) { ai.antigem.data.agent.acp.AcpPreferences.get(context) }
    val autoInjectMemoryMcp by acpPreferences.memoryMcpAutoInjectState.collectAsState()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remoteMode by remember(auth) { auth.observeRemoteMode() }
        .collectAsState(initial = AuthPreferences.currentRemoteMode)
    val bridgeUrl by auth.agyBridgeHttpUrl.collectAsState(initial = AuthPreferences.currentBridgeHttpUrl)
    val hubUrl by auth.agyHubUrl.collectAsState(initial = AuthPreferences.currentHubUrl)
    val remoteEndpoint = AuthPreferences.isRemoteEndpoint(remoteMode, bridgeUrl, hubUrl)
    val mcpEndpoint = bridgeUrl.trimEnd('/') + "/api/mcp/memory"
    var mcpCopied by remember(mcpEndpoint, remoteEndpoint) { mutableStateOf(false) }

    val extractMode by AgentMemory.extractMode.collectAsState()
    val opencodeModel by AgentMemory.opencodeModel.collectAsState()
    val opencodeFallback by AgentMemory.opencodeFallback.collectAsState()
    val extractInterval by AgentMemory.extractIntervalTurns.collectAsState()
    val extractFormat by AgentMemory.extractFormat.collectAsState()
    val extractBaseUrl by AgentMemory.extractBaseUrl.collectAsState()
    val extractApiKey by AgentMemory.extractApiKey.collectAsState()
    val extractModel by AgentMemory.extractModel.collectAsState()
    val lastExtractStatus by AgentMemory.lastExtractStatus.collectAsState()
    var testingExtract by remember { mutableStateOf(false) }
    var testExtractResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var showCustomCloudEndpoint by remember { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    val uiScope = rememberCoroutineScope()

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
            subtitle = if (showAdvanced) null else extractModeSummary,
            icon = DsRoundedIcons.Settings,
            expanded = showAdvanced,
            onClick = { showAdvanced = !showAdvanced }
        )
    }
    DsExpandableContent(expanded = showAdvanced) {
        Spacer(Modifier.height(AgclioDesign.spacing.sm))
        DsGroupedCard {
            Column(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                // --- Background Auto-Extraction (OpenCode / Cloud / Local) ---
                DsAnchoredChoiceRow(
                    title = stringResource(R.string.memory_manage_extract_mode),
                    options = listOf(
                        DsSegmentOption("off", stringResource(R.string.memory_manage_extract_off)),
                        DsSegmentOption("opencode", stringResource(R.string.memory_manage_extract_opencode)),
                        DsSegmentOption("cloud", stringResource(R.string.memory_manage_extract_cloud)),
                        DsSegmentOption("local", stringResource(R.string.memory_manage_extract_local))
                    ),
                    selected = extractMode,
                    onSelect = { AgentMemory.setExtractMode(it); testExtractResult = null }
                )
                Text(
                    stringResource(R.string.memory_manage_extract_detail),
                    modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = muted
                )
                Spacer(Modifier.height(AgclioDesign.spacing.sm))

                DsExpandableContent(expanded = extractMode == "off") {
                    Text(
                        text = stringResource(
                            if (remoteEndpoint) R.string.agent_memory_screen_extract_off
                            else R.string.agent_memory_screen_extract_off_local
                        ),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp)
                    )
                }

                DsExpandableContent(expanded = extractMode == "opencode") {
                    Column(Modifier.padding(top = 10.dp)) {
                        Text("免填 API Key，直接复用内置 OpenCode CLI 免费模型", style = AgclioDesign.typography.rowSubtitle, color = muted)
                        Spacer(Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            AgentMemory.OPENCODE_FREE_MODELS.forEach { (id, label) ->
                                ai.antigem.ui.designsystem.DsPresetChip(
                                    label = label,
                                    selected = opencodeModel == id,
                                    onClick = { AgentMemory.setOpencodeModel(id); testExtractResult = null }
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { AgentMemory.setOpencodeFallback(!opencodeFallback) },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("限流时自动切换备选模型", style = AgclioDesign.typography.rowTitle)
                                Text("首选繁忙或限流时自动尝试 Big Pickle 等备选免费模型", style = AgclioDesign.typography.rowSubtitle, color = muted)
                            }
                            Spacer(Modifier.width(8.dp))
                            DsSwitch(checked = opencodeFallback, onCheckedChange = { AgentMemory.setOpencodeFallback(it) })
                        }
                        Spacer(Modifier.height(10.dp))
                        Text("提炼频率", style = AgclioDesign.typography.rowSubtitle, color = muted)
                        Spacer(Modifier.height(6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(1 to "每轮", 3 to "每 3 轮", 5 to "每 5 轮").forEach { (n, label) ->
                                ai.antigem.ui.designsystem.DsPresetChip(
                                    label = label,
                                    selected = extractInterval == n,
                                    onClick = { AgentMemory.setExtractIntervalTurns(n) }
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        DsButton(
                            text = if (testingExtract) "测试中…" else "测试 OpenCode 连接",
                            enabled = !testingExtract,
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 36.dp,
                            onClick = {
                                testingExtract = true
                                testExtractResult = null
                                uiScope.launch {
                                    val r = ai.antigem.data.memory.MemoryAutoExtractor.testConnection()
                                    testExtractResult = r.fold(
                                        onSuccess = { true to it },
                                        onFailure = { false to (it.message ?: "连接失败") }
                                    )
                                    testingExtract = false
                                }
                            }
                        )
                        testExtractResult?.let { (ok, msg) ->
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
                }

                DsExpandableContent(expanded = extractMode == "local") {
                    Text(
                        text = "端侧 GPU 本地模型接口已预留（后续可按需接入 LiteRT-LM），当前自动回退至基础记忆模式。",
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp)
                    )
                }

                DsExpandableContent(expanded = extractMode == "cloud") {
                    Column(Modifier.padding(top = 10.dp)) {
                        Text("选择一个免费或低价预设，填好 API Key 即可使用", style = AgclioDesign.typography.rowSubtitle, color = muted)
                        Spacer(Modifier.height(6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(
                                Triple("Gemini 4 Hydrogen", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-4-hydrogen"),
                                Triple("Gemini 3.5 Flash-Lite", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite"),
                                Triple("智谱 GLM-4.7-Flash", "https://open.bigmodel.cn/api/paas/v4", "glm-4.7-flash"),
                                Triple("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
                                Triple("Groq 免费", "https://api.groq.com/openai/v1", "openai/gpt-oss-20b"),
                                Triple("OpenRouter 免费", "https://openrouter.ai/api/v1", "google/gemma-4-31b-it:free")
                            ).forEach { (title, url, model) ->
                                ai.antigem.ui.designsystem.DsPresetChip(
                                    label = title,
                                    selected = extractBaseUrl.trimEnd('/') == url && extractModel == model,
                                    onClick = {
                                        AgentMemory.setExtractFormat("openai")
                                        AgentMemory.setExtractBaseUrl(url)
                                        AgentMemory.setExtractModel(model)
                                        testExtractResult = null
                                    }
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        DsPasswordField(
                            value = extractApiKey,
                            onValueChange = { AgentMemory.setExtractApiKey(it) },
                            label = stringResource(R.string.memory_manage_api_key),
                            supportingText = stringResource(R.string.memory_manage_api_key_optional),
                            showDescription = stringResource(R.string.memory_manage_api_key_show),
                            hideDescription = stringResource(R.string.memory_manage_api_key_hide),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(10.dp))
                        Text("提炼频率", style = AgclioDesign.typography.rowSubtitle, color = muted)
                        Spacer(Modifier.height(6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(1 to "每轮", 3 to "每 3 轮", 5 to "每 5 轮").forEach { (n, label) ->
                                ai.antigem.ui.designsystem.DsPresetChip(
                                    label = label,
                                    selected = extractInterval == n,
                                    onClick = { AgentMemory.setExtractIntervalTurns(n) }
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        DsDisclosureHeader(
                            title = "自定义接口地址与模型名",
                            summary = extractModel.ifBlank { null },
                            expanded = showCustomCloudEndpoint,
                            onToggle = { showCustomCloudEndpoint = !showCustomCloudEndpoint },
                            compact = true
                        )
                        DsExpandableContent(expanded = showCustomCloudEndpoint) {
                            Column(Modifier.padding(top = 6.dp)) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    ai.antigem.ui.designsystem.DsPresetChip(
                                        label = "OpenAI 兼容",
                                        selected = extractFormat == "openai",
                                        onClick = { AgentMemory.setExtractFormat("openai") }
                                    )
                                    ai.antigem.ui.designsystem.DsPresetChip(
                                        label = "Anthropic 兼容",
                                        selected = extractFormat == "anthropic",
                                        onClick = { AgentMemory.setExtractFormat("anthropic") }
                                    )
                                }
                                Spacer(Modifier.height(8.dp))
                                DsTextField(
                                    value = extractBaseUrl,
                                    onValueChange = { AgentMemory.setExtractBaseUrl(it) },
                                    singleLine = true,
                                    label = "API Base URL",
                                    placeholder = if (extractFormat == "anthropic") "https://api.anthropic.com/v1" else "https://generativelanguage.googleapis.com/v1beta/openai",
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(8.dp))
                                DsTextField(
                                    value = extractModel,
                                    onValueChange = { AgentMemory.setExtractModel(it) },
                                    singleLine = true,
                                    label = "模型名称",
                                    placeholder = if (extractFormat == "anthropic") "claude-haiku-4-5" else "gemini-4-hydrogen / glm-4.7-flash",
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        DsButton(
                            text = if (testingExtract) "测试中…" else "测试连接",
                            enabled = !testingExtract,
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 36.dp,
                            onClick = {
                                testingExtract = true
                                testExtractResult = null
                                uiScope.launch {
                                    val r = ai.antigem.data.memory.MemoryAutoExtractor.testConnection()
                                    testExtractResult = r.fold(
                                        onSuccess = { true to it },
                                        onFailure = { false to (it.message ?: "连接失败") }
                                    )
                                    testingExtract = false
                                }
                            }
                        )
                        testExtractResult?.let { (ok, msg) ->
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
                }

                // --- Index Limit, MCP & Native Memory ---
                Spacer(Modifier.height(16.dp))
                Text("新对话索引上限（按需记忆条数）", style = AgclioDesign.typography.rowSubtitle, color = muted)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(5, 10, 20, 30).forEach { limit ->
                        ai.antigem.ui.designsystem.DsPresetChip(
                            label = "${limit} 条",
                            selected = memLimit == limit,
                            onClick = { AgentMemory.setListLimit(limit) }
                        )
                    }
                }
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
                        !memEnabled -> "总开关已关闭，所有模型已暂停自动挂载共享记忆 MCP。"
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
                if (onOpenHistory != null) {
                    DsSettingsRow(
                        title = stringResource(R.string.agent_memory_screen_saved_chats),
                        icon = DsRoundedIcons.History,
                        showChevron = true,
                        onClick = onOpenHistory
                    )
                }
                if (onOpenClaudeMemory != null) {
                    DsSettingsRow(
                        title = "Claude Code 原生记忆",
                        subtitle = "查看原生指令、自动记忆及复制到公共项目记忆",
                        icon = DsRoundedIcons.Memory,
                        showChevron = true,
                        onClick = onOpenClaudeMemory
                    )
                }
                if (onOpenCodexMemory != null) {
                    DsSettingsRow(
                        title = "Codex 原生记忆",
                        subtitle = "原生记忆状态与当前会话摘要",
                        icon = DsRoundedIcons.Memory,
                        showChevron = true,
                        onClick = onOpenCodexMemory
                    )
                }
                if (!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
                    !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode && !loading && loadError == null) {
                    DsSettingsRow(
                        title = "全局知识分发",
                        subtitle = "选择记忆，按 Agent 发布原生索引",
                        icon = DsRoundedIcons.Memory,
                        showChevron = true,
                        onClick = { onPublishProject("") }
                    )
                    knownProjects.forEach { project ->
                        DsSettingsRow(
                            title = "项目分发：$project",
                            icon = DsRoundedIcons.Memory,
                            showChevron = true,
                            onClick = { onPublishProject(project) }
                        )
                    }
                }
            }
        }
    }
}
