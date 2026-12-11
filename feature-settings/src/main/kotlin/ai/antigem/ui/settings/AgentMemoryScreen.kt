package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsSegmentOption
import androidx.compose.runtime.saveable.rememberSaveable

import ai.antigem.ui.designsystem.DsGroupedCard

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.theme.AntiGemDesign

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsContentSheet
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings → Chat → Agent memory & history: read/manage preserved historical memories and saved chats
 * Native Agents own learning; explicitly distributed shared notes are read on demand.
 */
@Composable
fun AgentMemoryScreen(onOpenHistory: (() -> Unit)? = null, onOpenClaudeMemory: (() -> Unit)? = null, onOpenCodexMemory: (() -> Unit)? = null) {
    val storageScope = ai.antigem.ui.components.observedPersistenceStorageScope()
    key(storageScope) {
        AgentMemoryScopedScreen(storageScope, onOpenHistory, onOpenClaudeMemory, onOpenCodexMemory)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentMemoryScopedScreen(storageScope: String,
    onOpenHistory: (() -> Unit)?, onOpenClaudeMemory: (() -> Unit)?, onOpenCodexMemory: (() -> Unit)?) {
    val changes by AgentMemory.changes.collectAsState()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    var reload by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var memories by remember { mutableStateOf<List<MemoryBridgeClient.Memory>>(emptyList()) }

    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<MemoryBridgeClient.SearchResult?>(null) }

    var publishProject by remember { mutableStateOf<String?>(null) }

    // A memory with a blank id is a new one.
    var editing by remember { mutableStateOf<MemoryBridgeClient.Memory?>(null) }

    LaunchedEffect(changes, reload) {
        loading = true
        val r = MemoryBridgeClient.list(storageScope)
        ensureActive()
        r.onSuccess { (_, list) -> memories = list; loadError = null }
            .onFailure {
                loadError = it.message ?: "连不上桥接服务。"
                // Retain the last display for context, but never treat it as a fresh inventory.
            }
        loading = false
    }

    LaunchedEffect(query, changes) {
        val q = query.trim()
        if (q.isEmpty()) {
            results = null; searchError = null; searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(300)
        val r = MemoryBridgeClient.search(q, scope = storageScope)
        ensureActive()
        r.onSuccess { results = it; searchError = null }
            .onFailure { searchError = it.message ?: "搜索失败。" }
        searching = false
    }

    val activeProject by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState()
    val knownProjects = remember(memories, activeProject?.path) {
        (memories.filter { it.isProject && it.project.isNotBlank() }.map { it.project } +
            listOfNotNull(activeProject?.path?.takeIf { it.startsWith("/") && it != "/" })).distinct()
            .sortedBy { it.trimEnd('/').substringAfterLast('/').lowercase() }
    }

    val publishing = publishProject
    if (publishing != null) {
        if (loading || loadError != null) {
            Column(Modifier.fillMaxSize().padding(AntiGemDesign.spacing.screenHorizontal)) {
                DsSettingsGroup(1) { DsSettingsRow(title = "返回公共记忆", onClick = { publishProject = null }) }
                if (loading) DsLoadingRow("正在读取完整记忆列表…")
                else {
                    DsHintBanner(text = loadError.orEmpty(), tone = DsStatusTone.DANGER)
                    DsButton(text = "重新读取记忆", onClick = { reload++ })
                }
            }
        } else {
            key(publishing, storageScope) {
                ProjectMemoryIndexPanel(publishing, memories, storageScope) { publishProject = null }
            }
        }
        return
    }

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

    val memEnabled by AgentMemory.enabled.collectAsState()
    val memAgents by AgentMemory.agents.collectAsState()
    val memWriteAgents by AgentMemory.writeAgents.collectAsState()
    val memLimit by AgentMemory.listLimit.collectAsState()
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
    var showPermissions by rememberSaveable { mutableStateOf(false) }
    var showPreview by remember { mutableStateOf(false) }
    var previewLoading by remember { mutableStateOf(false) }
    var previewContext by remember { mutableStateOf<MemoryBridgeClient.MemoryContext?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }
    val uiScope = rememberCoroutineScope()

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(AntiGemDesign.spacing.screenHorizontal)) {
        val permissionToggle = { showPermissions = !showPermissions }
        DsSettingsGroup(if (memEnabled) 3 else 1) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.memory_manage_enabled),
                    subtitle = stringResource(R.string.memory_manage_enabled_detail),
                    icon = DsRoundedIcons.Memory,
                    trailing = { DsSwitch(checked = memEnabled, onCheckedChange = AgentMemory::setEnabled) }
                )
                1 -> DsSettingsRow(
                    title = stringResource(R.string.memory_manage_agent_access),
                    subtitle = stringResource(R.string.agent_memory_screen_access_does_not_attach),
                    icon = DsRoundedIcons.Security,
                    expanded = showPermissions,
                    onClick = permissionToggle
                )
                else -> DsSettingsRow(
                    title = stringResource(R.string.agent_memory_screen_preview_title),
                    icon = DsRoundedIcons.Eye,
                    showChevron = true,
                    onClick = {
                        showPreview = true
                        previewLoading = true
                        previewError = null
                        previewContext = null
                        uiScope.launch {
                            MemoryBridgeClient.context(
                                project = null, agent = "preview", message = "",
                                limit = memLimit, scope = storageScope
                            ).onSuccess {
                                previewContext = it
                            }.onFailure {
                                previewError = it.message ?: context.getString(R.string.agent_memory_screen_preview_error)
                            }
                            previewLoading = false
                        }
                    }
                )
            }
        }
        DsExpandableContent(expanded = memEnabled && showPermissions) {
            Spacer(Modifier.height(AntiGemDesign.spacing.sm))
            val options = listOf(
                DsSegmentOption(AgentMemory.Permission.READ_WRITE, stringResource(R.string.memory_manage_allow_read_write)),
                DsSegmentOption(AgentMemory.Permission.READ_ONLY, stringResource(R.string.memory_manage_allow_read)),
                DsSegmentOption(AgentMemory.Permission.OFF, stringResource(R.string.memory_manage_allow_off))
            )
            DsSettingsGroup(AgentKind.entries.size) { index ->
                val kind = AgentKind.entries[index]
                val permission = when {
                    kind !in memAgents -> AgentMemory.Permission.OFF
                    kind in memWriteAgents -> AgentMemory.Permission.READ_WRITE
                    else -> AgentMemory.Permission.READ_ONLY
                }
                DsAnchoredChoiceRow(
                    title = kind.label(),
                    options = options,
                    selected = permission,
                    onSelect = { AgentMemory.setAgentPermission(kind, it) }
                )
            }
        }
        Spacer(Modifier.height(AntiGemDesign.spacing.lg))

        val createMemory = { editing = MemoryBridgeClient.Memory() }
        Row(verticalAlignment = Alignment.CenterVertically) {
            DsSectionHeader(stringResource(R.string.agent_memory_screen_memories), modifier = Modifier.weight(1f))
            DsButton(
                text = stringResource(R.string.browser_screen_add),
                onClick = createMemory,
                kind = DsButtonKind.TEXT,
                leadingIcon = DsRoundedIcons.Add
            )
        }
        if (loading || searching) DsLoadingRow(stringResource(R.string.bridge_ui_checking))
        Spacer(Modifier.height(AntiGemDesign.spacing.sm))
        DsSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.agent_memory_screen_search_memories_and_past_chats),
            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(4.dp))

        if (query.isNotBlank()) {
            searchError?.let { ErrorText(it) }
            results?.let { r ->
                if (r.memories.isEmpty() && !searching) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Memory,
                        title = stringResource(R.string.memory_manage_no_results),
                        kind = DsEmptyStateKind.SEARCH
                    )
                }
                if (r.memories.isNotEmpty()) {
                    DsSettingsGroup(r.memories.size) { index ->
                        val m = r.memories[index]
                        MemoryCard(m, onClick = { editing = m })
                    }
                }
            }
        } else {
            loadError?.let { err ->
                ErrorText(err)
                DsButton(
                    text = stringResource(R.string.checkpoint_restore_sheet_try_again),
                    onClick = { reload++ },
                    kind = DsButtonKind.TEXT,
                    minHeight = 36.dp
                )
            }
            if (memories.isEmpty() && !loading && loadError == null) {
                DsSettingsGroup(1) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Memory,
                        title = stringResource(R.string.agclio_chat_no_memories),
                        subtitle = stringResource(R.string.memory_manage_empty_hint),
                        kind = DsEmptyStateKind.INLINE
                    )
                }
            }

            val always = memories.filter { it.isAlways }.sortedByDescending { it.updated }
            val global = memories.filter { !it.isAlways && !it.isProject }.sortedByDescending { it.updated }
            val projects = memories.filter { !it.isAlways && it.isProject }
                .groupBy { it.projectDir.ifBlank { it.project } }
                .values
                .map { group -> group.sortedByDescending { it.updated } }
                .sortedBy { it.first().projectName.lowercase() }

            if (always.isNotEmpty()) {
                GroupHeader(stringResource(R.string.memory_manage_always), stringResource(R.string.memory_manage_always_detail))
                DsSettingsGroup(always.size) { index ->
                    val m = always[index]
                    MemoryCard(m, onClick = { editing = m })
                }
            }
            if (global.isNotEmpty()) {
                GroupHeader(stringResource(R.string.memory_manage_global), stringResource(R.string.memory_manage_global_detail))
                DsSettingsGroup(global.size) { index ->
                    val m = global[index]
                    MemoryCard(m, onClick = { editing = m })
                }
            }
            projects.forEach { group ->
                val first = group.first()
                val name = first.projectName.ifBlank { stringResource(R.string.memory_manage_unknown_project) }
                GroupHeader(stringResource(R.string.memory_manage_project, name), first.project.ifBlank { null })
                DsSettingsGroup(group.size) { index ->
                    val m = group[index]
                    MemoryCard(m, onClick = { editing = m })
                }
            }
        }

        Spacer(Modifier.height(AntiGemDesign.spacing.lg))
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
            Spacer(Modifier.height(AntiGemDesign.spacing.sm))
            DsGroupedCard {
                Column(Modifier.padding(AntiGemDesign.spacing.cardPadding)) {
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
                        modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.lg),
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = muted
                    )
                    Spacer(Modifier.height(AntiGemDesign.spacing.sm))

                    DsExpandableContent(expanded = extractMode == "off") {
                        Text(
                            text = stringResource(
                                if (remoteEndpoint) R.string.agent_memory_screen_extract_off
                                else R.string.agent_memory_screen_extract_off_local
                            ),
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp)
                        )
                    }

                    DsExpandableContent(expanded = extractMode == "opencode") {
                        Column(Modifier.padding(top = 10.dp)) {
                            Text("免填 API Key，直接复用内置 OpenCode CLI 免费模型", style = AntiGemDesign.typography.rowSubtitle, color = muted)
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
                                    Text("限流时自动切换备选模型", style = AntiGemDesign.typography.rowTitle)
                                    Text("首选繁忙或限流时自动尝试 Big Pickle 等备选免费模型", style = AntiGemDesign.typography.rowSubtitle, color = muted)
                                }
                                Spacer(Modifier.width(8.dp))
                                DsSwitch(checked = opencodeFallback, onCheckedChange = { AgentMemory.setOpencodeFallback(it) })
                            }
                            Spacer(Modifier.height(10.dp))
                            Text("提炼频率", style = AntiGemDesign.typography.rowSubtitle, color = muted)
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
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 4.dp)
                                )
                            }
                        }
                    }

                    DsExpandableContent(expanded = extractMode == "local") {
                        Text(
                            text = "端侧 GPU 本地模型接口已预留（后续可按需接入 LiteRT-LM），当前自动回退至基础记忆模式。",
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp)
                        )
                    }

                    DsExpandableContent(expanded = extractMode == "cloud") {
                        Column(Modifier.padding(top = 10.dp)) {
                            Text("选择一个免费或低价预设，填好 API Key 即可使用", style = AntiGemDesign.typography.rowSubtitle, color = muted)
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
                            Text("提炼频率", style = AntiGemDesign.typography.rowSubtitle, color = muted)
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
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 4.dp)
                                )
                            }
                        }
                    }

                    // --- Index Limit, MCP & Native Memory ---
                    Spacer(Modifier.height(16.dp))
                    Text("新对话索引上限（按需记忆条数）", style = AntiGemDesign.typography.rowSubtitle, color = muted)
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
                            onClick = { publishProject = "" }
                        )
                        knownProjects.forEach { project ->
                            DsSettingsRow(
                                title = "项目分发：$project",
                                icon = DsRoundedIcons.Memory,
                                showChevron = true,
                                onClick = { publishProject = project }
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    if (showPreview) {
        val ctx = previewContext
        val error = previewError
        DsContentSheet(
            title = stringResource(R.string.agent_memory_screen_preview_title),
            closeLabel = stringResource(R.string.accounts_ui_close),
            onDismiss = { showPreview = false }
        ) {
            Text(
                stringResource(R.string.agent_memory_screen_preview_scope),
                style = AntiGemDesign.typography.rowSubtitle,
                color = muted
            )
            when {
                previewLoading -> DsLoadingRow(stringResource(R.string.agent_memory_screen_preview_loading))
                error != null -> ErrorText(error)
                ctx == null || ctx.text.isBlank() -> Text(
                    stringResource(R.string.agent_memory_screen_preview_empty),
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = muted
                )
                else -> {
                    val more = if (ctx.more > 0) {
                        stringResource(R.string.agent_memory_screen_preview_more, ctx.more)
                    } else ""
                    Text(
                        stringResource(R.string.agent_memory_screen_preview_summary, ctx.always, ctx.listed, ctx.text.length, more),
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = muted
                    )
                    DsGroupedCard(containerColor = ai.antigem.ui.designsystem.dsGroupedCanvasColor()) {
                        Text(
                            ctx.text,
                            modifier = Modifier.padding(AntiGemDesign.spacing.md),
                            style = AntiGemDesign.typography.codeBlock
                        )
                    }
                }
            }
        }
    }

    editing?.let { m ->
        MemoryEditor(storageScope = storageScope, 
            memory = m,
            knownProjects = knownProjects,
            onDone = { editing = null },
            onOpenDistribution = if (m.id.isNotBlank() && (!m.isProject || m.project.isNotBlank()) &&
                !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
                !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                { editing = null; publishProject = if (m.isProject) m.project else "" }
            } else null,
            onDismiss = { editing = null }
        )
    }
}

@Composable
private fun GroupHeader(title: String, subtitle: String?) {
    Spacer(Modifier.height(AntiGemDesign.spacing.md))
    DsSectionHeader(title, subtitle = subtitle)
    Spacer(Modifier.height(AntiGemDesign.spacing.sm))
}

@Composable
private fun ErrorText(text: String) {
    DsHintBanner(text = text, tone = DsStatusTone.DANGER, modifier = Modifier.padding(vertical = AntiGemDesign.spacing.sm))
}

@Composable
private fun MemoryCard(m: MemoryBridgeClient.Memory, onClick: () -> Unit) {
    DsSettingsRow(
        title = m.name.ifBlank { stringResource(R.string.agclio_chat_untitled) },
        subtitle = listOfNotNull(m.description.trim().takeIf { it.isNotBlank() },
            m.nativeOrigin?.let { origin -> origin.label + " 原生导入" + if (origin.isEdited(m.text)) " · 已编辑" else "" })
            .joinToString(" · ").takeIf { it.isNotBlank() },
        trailingText = if (m.isAlways) stringResource(R.string.agclio_chat_memory_always) else null,
        showChevron = true,
        onClick = onClick
    )
}

@Composable
private fun HistoryCard(h: MemoryBridgeClient.HistoryHit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(h.title.ifBlank { "无标题聊天" }, style = AntiGemDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val meta = listOfNotNull(
                h.agent.takeIf { it.isNotBlank() }?.let { agentLabel(it) },
                h.project.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() },
                formatDay(h.updated)
            ).joinToString("  ·  ")
            if (meta.isNotEmpty()) Text(meta, style = AntiGemDesign.typography.rowSubtitle, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (h.snippet.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(h.snippet.trim(), style = AntiGemDesign.typography.rowSubtitle, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoryEditor(
    storageScope: String,
    memory: MemoryBridgeClient.Memory,
    knownProjects: List<String>,
    onDone: () -> Unit,
    onOpenDistribution: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val distributor = remember(context) { ai.antigem.data.memory.ProjectMemoryDistributor(context) }
    val isNew = memory.id.isBlank()
    var name by remember { mutableStateOf(memory.name) }
    var description by remember { mutableStateOf(memory.description) }
    var text by remember { mutableStateOf(memory.text) }
    var always by remember { mutableStateOf(memory.isAlways) }
    var oneProject by remember { mutableStateOf(memory.isProject) }
    var project by remember { mutableStateOf(memory.project) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun verifyCurrent(pathChanging: Boolean) {
        if (isNew) return
        val before = MemoryBridgeClient.list(storageScope).getOrThrow().second.singleOrNull { it.id == memory.id }
        check(before == memory) { "记忆已被其他操作修改或删除，请关闭编辑器并重新读取。" }
        if (pathChanging) distributor.requireUnpublished(memory, storageScope)
        val after = MemoryBridgeClient.list(storageScope).getOrThrow().second.singleOrNull { it.id == memory.id }
        check(after == memory) { "核验期间记忆发生变化，请重新读取。" }
    }

    SettingsEditor(
        title = if (isNew) stringResource(R.string.agent_memory_screen_new_memory) else stringResource(R.string.agent_memory_screen_edit_memory),
        onSave = {
            saving = true
            error = null
            scope.launch {
                try {
                    verifyCurrent(!isNew && (name.trim() != memory.name || oneProject != memory.isProject ||
                        (oneProject && project.trim().trimEnd('/') != memory.project.trimEnd('/'))))
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法核验记忆版本及引用。"
                    saving = false
                    return@launch
                }
                MemoryBridgeClient.save(
                    id = memory.id.ifBlank { null },
                    file = name.trim(),
                    scope = if (oneProject) "project" else "global",
                    project = if (oneProject) project.trim() else null,
                    mode = if (always) "always" else "passive",
                    description = description.trim(),
                    text = text.trim(),
                    storageScope = storageScope,
                    expected = memory.takeUnless { isNew }
                ).onSuccess {
                    AgentMemory.changed()
                    onDone()
                }.onFailure {
                    error = it.message ?: "无法保存记忆。"
                    saving = false
                }
            }
        },
        onBack = { if (!saving) onDismiss() },
        canSave = !saving && name.isNotBlank() && text.isNotBlank() && (!oneProject || project.isNotBlank())
    ) {
        Column(Modifier.fillMaxWidth()) {
            memory.nativeOrigin?.let { origin ->
                Text(
                    text = "${origin.label} 原生导入 · ${origin.kind} · " +
                        (if (origin.isEdited(memory.text)) "公共副本已编辑（不覆盖原生来源）" else "与导入片段一致") +
                        " · 版本 ${origin.revision.take(12)}",
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
            }
            DsTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = stringResource(R.string.browser_screen_name),
                placeholder = "短名称",
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            DsTextField(
                value = description,
                onValueChange = { description = it },
                singleLine = true,
                label = stringResource(R.string.agent_memory_screen_description),
                placeholder = stringResource(R.string.agent_memory_screen_one_line_what_it_is_about),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            DsTextField(
                value = text,
                onValueChange = { text = it },
                label = stringResource(R.string.agent_memory_screen_what_the_agents_should_remember),
                singleLine = false,
                minLines = 6,
                maxLines = 14,
                modifier = Modifier.fillMaxWidth(),
                placeholder = "输入希望智能体长期记住的偏好或项目背景…",
                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
            )
            Spacer(Modifier.height(14.dp))
            Text(stringResource(R.string.agent_memory_screen_mode), style = MaterialTheme.typography.titleSmall)
            SettingsSegments(
                listOf(true to stringResource(R.string.agclio_memory_always), false to stringResource(R.string.agclio_memory_passive)),
                always, { always = it }
            )
            Text(stringResource(if (always) R.string.agclio_memory_always_desc else R.string.agclio_memory_passive_desc),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.agent_memory_screen_scope), style = MaterialTheme.typography.titleSmall)
            SettingsSegments(
                listOf(false to stringResource(R.string.agclio_memory_all), true to stringResource(R.string.agclio_memory_project)),
                oneProject, { oneProject = it }
            )
            Text(stringResource(if (oneProject) R.string.agclio_memory_project_desc else R.string.agclio_memory_all_desc),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (oneProject) {
                Spacer(Modifier.height(6.dp))
                DsTextField(
                    value = project,
                    onValueChange = { project = it },
                    singleLine = true,
                    label = stringResource(R.string.agent_memory_screen_project_folder),
                    placeholder = "/path/to/project",
                    modifier = Modifier.fillMaxWidth()
                )
                if (knownProjects.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        knownProjects.forEach { p ->
                            ai.antigem.ui.designsystem.DsPresetChip(
                                label = p.trimEnd('/').substringAfterLast('/').ifBlank { p },
                                selected = p == project.trim(),
                                onClick = { project = p }
                            )
                        }
                    }
                }
            }
            error?.let {
                Spacer(Modifier.height(10.dp))
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }
            if (!isNew) {
                Spacer(Modifier.height(8.dp))
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (onOpenDistribution != null) {
                        DsButton(
                            text = "查看知识分配",
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 36.dp,
                            modifier = Modifier.weight(1f),
                            enabled = !saving,
                            onClick = onOpenDistribution
                        )
                    }
                    DsButton(
                        text = stringResource(R.string.browser_screen_delete),
                        onClick = { confirmDelete = true },
                        kind = DsButtonKind.SECONDARY,
                        enabled = !saving,
                        contentColor = MaterialTheme.colorScheme.error,
                        minHeight = 36.dp,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }

    if (confirmDelete) {
        DsConfirmDialog(
            title = stringResource(R.string.run_screen_delete, (memory.name.ifBlank { "无标题" }).toString()),
            message = if (onOpenDistribution != null) "删除前会核对当前运行环境的 Agclio 原生索引。已分配的记忆必须先撤销；不会修改用户自己的指令文件。"
                else "删除公共记忆，不删除原生来源或已有会话。此操作不能撤销；远程及用户手写引用不在本地索引核验范围内。",
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                confirmDelete = false
                saving = true
                error = null
                scope.launch {
                    try {
                        verifyCurrent(true)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failure.message ?: "无法核验删除条件。"
                        saving = false
                        return@launch
                    }
                    MemoryBridgeClient.delete(memory.id, storageScope, expected = memory).onSuccess {
                        AgentMemory.changed()
                        onDone()
                    }.onFailure {
                        error = it.message ?: "无法删除记忆。"
                        saving = false
                    }
                }
            },
            onDismiss = { confirmDelete = false },
            destructive = true
        )
    }
}

/** "Claude Code" for "claude", "Antigravity" for "agy", …; the raw name for anything else. */
private fun agentLabel(agent: String): String =
    AgentKind.entries.firstOrNull { it.name.equals(agent, ignoreCase = true) }?.label() ?: agent

/** "18 Nov 2026", or null when the bridge sent no time. */
private fun formatDay(ms: Long): String? =
    if (ms <= 0) null else SimpleDateFormat("yyyy年M月d日", Locale.getDefault()).format(Date(ms))

/** Explicit per-project publication; preserve all user-owned instructions. */
@Composable
private fun ProjectMemoryIndexPanel(
    project: String,
    memories: List<MemoryBridgeClient.Memory>,
    storageScope: String,
    onClose: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val distributor = remember(context) { ai.antigem.data.memory.ProjectMemoryDistributor(context) }
    val scope = rememberCoroutineScope()
    val global = project.isEmpty()
    val entries = memories.filter { it.id.isNotBlank() &&
        (if (global) it.scope == "global" else it.isProject && it.project == project) }
    val targets = ai.antigem.data.memory.ProjectMemoryTarget.forScope(project)
    var destination by remember(project, storageScope) { mutableStateOf(targets.first()) }
    var selected by remember(project, storageScope, destination) { mutableStateOf<Set<String>>(emptySet()) }
    var loaded by remember(project, storageScope, destination, memories) { mutableStateOf(false) }
    var missingRefs by remember(project, storageScope, destination, memories) { mutableStateOf(0) }
    var preview by remember(project, storageScope, destination, memories) { mutableStateOf<ai.antigem.data.memory.ProjectMemoryDistributor.Preview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saved by remember(destination) { mutableStateOf<String?>(null) }
    var confirm by remember(destination, memories) { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var inventory by remember(project, storageScope, memories, revision) {
        mutableStateOf<List<ai.antigem.data.memory.ProjectMemoryIndexObservation>?>(null)
    }
    var inventoryError by remember(project, storageScope, memories, revision) { mutableStateOf<String?>(null) }
    LaunchedEffect(project, storageScope, memories, revision, busy) {
        if (!busy && inventory == null && inventoryError == null) {
            try {
                val result = distributor.observe(project, storageScope, memories)
                ensureActive()
                inventory = result
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { inventoryError = failure.message ?: "无法核验知识索引。" }
        }
    }
    LaunchedEffect(project, storageScope, destination, revision, memories) {
        busy = true
        loaded = false
        preview = null
        error = null
        try {
            val snapshot = distributor.inspect(project, storageScope, destination)
            val refs = ai.antigem.data.memory.ProjectMemoryIndex.references(snapshot.text, global)
            ensureActive()
            selected = entries.filter {
                runCatching { ai.antigem.data.memory.ProjectMemoryIndex.reference(it, project) in refs }.getOrDefault(false)
            }.map { it.id }.toSet()
            missingRefs = refs.size - selected.size
            loaded = true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取现有索引。"
        } finally { busy = false }
    }
    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(AntiGemDesign.spacing.screenHorizontal),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DsSettingsGroup(1) {
            DsSettingsRow(title = "返回公共记忆", enabled = !busy, onClick = onClose)
        }
        Text(if (global) "全局知识" else project, style = AntiGemDesign.typography.rowSubtitle)
        var showDistGuide by remember(global, destination) { mutableStateOf(false) }
        DsDisclosureHeader(title = "原生索引路径说明", expanded = showDistGuide, onToggle = { showDistGuide = !showDistGuide }, compact = true)
        DsExpandableContent(expanded = showDistGuide) {
            Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
                Text(
                    text = if (global) "将选中的全局记忆路径写入当前环境的 Agent 全局指令文件，正文按需读取。"
                    else "仅更新目标原生文件的 Agclio 管理区块：公共 AGENTS.md；AGY GEMINI.md；Claude .claude/rules/agclio-project-memory.md；OpenCode 原生 instructions。文件名可能随 Git 公开。",
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!global && destination == ai.antigem.data.memory.ProjectMemoryTarget.CLAUDE) {
                    Text(
                        text = "Claude 专属规则不会替换 CLAUDE.md；旧版可在 CLAUDE.md 中使用 @AGENTS.md 引用。",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (!global && destination == ai.antigem.data.memory.ProjectMemoryTarget.OPENCODE) {
                    Text(
                        text = "追加专属索引路径到官方 instructions，保留用户原有条目。",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        ai.antigem.ui.designsystem.DsSlidingSelector(
            options = targets.map {
                ai.antigem.ui.designsystem.DsSegmentOption(it, it.label, enabled = !busy)
            },
            selected = destination,
            onSelect = { if (!busy) { saved = null; destination = it } },
            enabled = !busy, equalWidth = true,
            modifier = Modifier.fillMaxWidth()
        )
        DsSectionHeader("分配状态")
        val observed = inventory
        if (observed != null) {
            DsSettingsGroup(observed.size) { index ->
                val item = observed[index]
                DsSettingsRow(title = item.target.label,
                    subtitle = item.error ?: if (item.unresolved.isEmpty()) "已分配 ${item.references.size} 条"
                        else "已分配 ${item.references.size} 条 · ${item.unresolved.size} 条未匹配",
                    showChevron = false, enabled = !busy, onClick = { destination = item.target })
            }
        } else if (inventoryError != null) {
            DsHintBanner(text = inventoryError.orEmpty(), tone = DsStatusTone.DANGER)
            DsButton(text = "重试", kind = DsButtonKind.TEXT,
                enabled = !busy, onClick = { loaded = false; preview = null; saved = null; revision++ })
        } else if (!busy) DsLoadingRow("正在核验各目标索引…")
        if (loaded && missingRefs > 0) Text("注：有 $missingRefs 条已发布引用没有匹配现存记忆，再次发布将清除它们。", style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (entries.isNotEmpty()) {
            DsSettingsGroup(entries.size) { index ->
                val memory = entries[index]
                DsSettingsRow(
                    title = memory.name,
                    subtitle = memory.description.take(120),
                    enabled = !busy && loaded,
                    trailing = {
                        DsSwitch(checked = memory.id in selected, enabled = !busy && loaded, onCheckedChange = { enabled ->
                            selected = if (enabled) selected + memory.id else selected - memory.id
                            preview = null
                            saved = null
                        })
                    }
                )
            }
        }
        DsButton(text = "预览选中引用（${selected.size}）", enabled = !busy && loaded, onClick = {
            busy = true
            error = null
            preview = null
            saved = null
            scope.launch {
                try {
                    preview = distributor.preview(project, entries.filter { it.id in selected }, storageScope, destination,
                        expectedInventory = entries)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法预览知识索引。"
                } finally { busy = false }
            }
        })
        preview?.let { p ->
            Text("目标：${p.target.path}", style = AntiGemDesign.typography.rowSubtitle)
            Text("原管理区块", style = AntiGemDesign.typography.rowTitle)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(p.beforeBlock ?: "无", style = AntiGemDesign.typography.codeBlock)
            }
            Text("新的管理区块", style = AntiGemDesign.typography.rowTitle)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(p.afterBlock ?: "移除全部已发布引用", style = AntiGemDesign.typography.codeBlock)
            }
            p.registration?.let {
                Text("追加原生 instructions 注册：${it.path}", style = AntiGemDesign.typography.rowSubtitle)
                Text(".opencode/agclio-project-memory.md", style = AntiGemDesign.typography.codeBlock)
            }
            DsButton(text = "确认发布", enabled = !busy && p.hasChanges, onClick = { confirm = true })
        }
        if (busy) DsLoadingRow("正在核对原生索引及记忆文件…")
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        saved?.let { DsHintBanner(text = it, tone = DsStatusTone.SUCCESS) }
    }
    if (confirm) {
        DsConfirmDialog(
            title = if (global) "更新全局知识索引" else "更新项目知识索引",
            message = "以本次选中的引用替换 Agclio 管理区块。原有用户指令和记忆正文不变。空选择将移除已发布的引用；不会自动提交 Git。",
            confirmLabel = "发布",
            dismissLabel = "取消", confirmEnabled = !busy && loaded && preview?.hasChanges == true,
            onDismiss = { confirm = false },
            onConfirm = {
                confirm = false
                val p = preview
                if (!busy && loaded && p?.hasChanges == true) {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            val result = distributor.publish(p)
                            saved = "已更新 ${result.path}；后续原生会话按 CLI 规则加载。"
                            preview = null
                            missingRefs = 0
                            revision++
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = failure.message ?: "发布失败，请重新预览。"
                            preview = null
                        } finally { busy = false }
                    }
                }
            }
        )
    }
}
