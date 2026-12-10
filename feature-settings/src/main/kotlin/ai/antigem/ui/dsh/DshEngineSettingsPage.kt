package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsContentDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

private const val NS_WEB = "web"
private const val NS_WEB_DEEPSEEK_API = "web-deepseek-api"
private const val NS_WEB_SEARCH_DEEPSEEK = "web-search-deepseek"
private const val NS_SUBAGENT = "subagent"
private const val NS_SUBAGENT_MODEL_SELECTION = "subagent-model-selection-settings"
private const val NS_BASH_SANDBOX = "bash-sandbox"
private const val NS_PWSH_SANDBOX = "pwsh-sandbox"
private const val NS_AGENT_LOOP = "agent-loop"
private const val NS_SESSION_LOG_DEEPSEEK = "session-log-deepseek"

private const val PROVIDER_API_SEARCH = "deepseek-search-api"
private const val PROVIDER_LEGACY_SEARCH = "deepseek-official"
private const val PROVIDER_LOCAL_FETCH = "http"
private const val PROVIDER_API_FETCH = "deepseek-fetch-api"

private data class SubagentModelRoute(
    val provider: String,
    val model: String
) {
    val key: String get() = "$provider\u0000$model"
}

private data class SubagentModelChoice(
    val route: SubagentModelRoute,
    val providerName: String,
    val modelName: String,
    val available: Boolean
)

/**
 * Settings → DeepSeek DSH → 引擎与运行参数.
 *
 * Covers the official DSH engine settings groups:
 * 1. Web search & fetch (`web`, `web-deepseek-api`, `web-search-deepseek`)
 * 2. Subagent limits & model selection (`subagent`, `subagent-model-selection-settings`)
 * 3. Shell executor timeout & output cap (`bash-sandbox` / `pwsh-sandbox`)
 * 4. Agent loop parallel tool call limit (`agent-loop`)
 * 5. Data & privacy (`session-log-deepseek`)
 */
@Composable
fun DshEngineSettingsPage(
    backend: DshChatBackend,
    onBack: () -> Unit = {}
) {
    val connected by backend.connected.collectAsState()
    val modelCatalog by backend.modelCatalog.collectAsState()
    val defaultPermissionPreset by backend.defaultPermissionPreset.collectAsState()
    val scope = rememberCoroutineScope()

    var namespaces by remember { mutableStateOf<Map<String, DshSettingsNamespace>>(emptyMap()) }
    var loading by remember { mutableStateOf(false) }
    var savingSection by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    fun reload() {
        if (!backend.connected.value) return
        scope.launch {
            loading = true
            backend.describeSettings()
                .onSuccess { list ->
                    namespaces = list.associateBy { it.ns }
                }
                .onFailure { err ->
                    feedback = (err.message ?: "读取引擎运行参数失败") to false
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        // 0. Permanent default permission preset (saved locally + synced to DSH host & live session)
        DefaultPermissionPresetCard(
            selectedPreset = defaultPermissionPreset,
            connected = connected,
            saving = savingSection == "permission_default",
            onSelect = { preset, label ->
                scope.launch {
                    savingSection = "permission_default"
                    feedback = null
                    backend.setDefaultPermissionPreset(preset)
                        .onSuccess {
                            feedback = (if (preset.isBlank()) {
                                "已恢复跟随 DSH 宿主默认权限"
                            } else if (connected) {
                                "已永久设为「$label」，当前及后续新建会话将自动生效"
                            } else {
                                "已保存默认权限「$label」，连接并新建会话后将自动生效"
                            }) to true
                        }
                        .onFailure { err ->
                            feedback = ("本地已保存，但同步到当前会话失败：${err.message ?: "未知错误"}") to false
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
                    actionLabel = "关闭",
                    onAction = { feedback = null }
                )
            }
            DshNotConnectedCard(
                backend = backend,
                subtitle = "其余引擎运行参数需要连接到本地或远程 DSH 引擎后才能读取和修改。"
            )
            return@Column
        }

        // Top refresh & status strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DsStatusPill(
                label = when {
                    loading -> "同步中…"
                    namespaces.isEmpty() -> "未加载配置"
                    else -> "已加载 ${namespaces.size} 个命名空间"
                },
                tone = when {
                    loading -> DsStatusTone.WARNING
                    namespaces.isNotEmpty() -> DsStatusTone.SUCCESS
                    else -> DsStatusTone.NEUTRAL
                }
            )
            Spacer(Modifier.weight(1f))
            DsButton(
                text = if (loading) "刷新中…" else "刷新配置",
                kind = DsButtonKind.SECONDARY,
                leadingIcon = DsRoundedIcons.Refresh,
                enabled = !loading && savingSection == null,
                onClick = { reload() }
            )
        }

        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                actionLabel = "关闭",
                onAction = { feedback = null }
            )
        }

        if (loading && namespaces.isEmpty()) {
            DsLoadingRow("正在读取 DSH 引擎运行参数…")
            return@Column
        }

        // 1. Web search & fetch
        WebSearchSettingsCard(
            webNs = namespaces[NS_WEB],
            apiNs = namespaces[NS_WEB_DEEPSEEK_API],
            legacyNs = namespaces[NS_WEB_SEARCH_DEEPSEEK],
            saving = savingSection == "web",
            anySaving = savingSection != null,
            onSave = { apiOps, legacyOps, webOps ->
                scope.launch {
                    savingSection = "web"
                    feedback = null
                    var failedMsg: String? = null
                    // Official save order: provider-specific namespaces first, then selection (`web`).
                    if (apiOps.isNotEmpty()) {
                        val ns = namespaces[NS_WEB_DEEPSEEK_API]
                        applyMutation(NS_WEB_DEEPSEEK_API, apiOps, ns?.revision)
                            .onFailure { failedMsg = it.message ?: "保存 DeepSeek Search/Fetch API 设置失败" }
                    }
                    if (failedMsg == null && legacyOps.isNotEmpty()) {
                        val ns = namespaces[NS_WEB_SEARCH_DEEPSEEK]
                        applyMutation(NS_WEB_SEARCH_DEEPSEEK, legacyOps, ns?.revision)
                            .onFailure { failedMsg = it.message ?: "保存 DeepSeek 服务端搜索设置失败" }
                    }
                    if (failedMsg == null && webOps.isNotEmpty()) {
                        val ns = namespaces[NS_WEB]
                        applyMutation(NS_WEB, webOps, ns?.revision)
                            .onFailure { failedMsg = it.message ?: "保存网页搜索与获取提供方失败" }
                    }
                    feedback = if (failedMsg == null) {
                        "已保存联网搜索与网页抓取设置" to true
                    } else {
                        failedMsg!! to false
                    }
                    savingSection = null
                }
            }
        )

        // 2. Subagent limits & model selection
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
                            .onFailure { failedMsg = it.message ?: "保存子智能体运行限制失败" }
                    }
                    if (failedMsg == null && modelOps.isNotEmpty()) {
                        val ns = namespaces[NS_SUBAGENT_MODEL_SELECTION]
                        applyMutation(NS_SUBAGENT_MODEL_SELECTION, modelOps, ns?.revision)
                            .onFailure { failedMsg = it.message ?: "保存子智能体模型选择失败" }
                    }
                    feedback = if (failedMsg == null) {
                        "已保存子 Agent 模型与并发设置" to true
                    } else {
                        failedMsg!! to false
                    }
                    savingSection = null
                }
            }
        )

        // 3. Shell executor timeout & output cap
        val shellNs = namespaces[NS_BASH_SANDBOX] ?: namespaces[NS_PWSH_SANDBOX]
        ShellSettingsCard(
            shellNs = shellNs,
            saving = savingSection == "shell",
            anySaving = savingSection != null,
            onSave = { targetNs, ops ->
                scope.launch {
                    savingSection = "shell"
                    feedback = null
                    applyMutation(targetNs.ns, ops, targetNs.revision)
                        .onSuccess { feedback = "已保存终端执行器设置" to true }
                        .onFailure { feedback = (it.message ?: "保存终端执行器设置失败") to false }
                    savingSection = null
                }
            }
        )

        // 4. Agent loop parallel tool calls
        AgentLoopSettingsCard(
            loopNs = namespaces[NS_AGENT_LOOP],
            saving = savingSection == "agent-loop",
            anySaving = savingSection != null,
            onSave = { targetNs, ops ->
                scope.launch {
                    savingSection = "agent-loop"
                    feedback = null
                    applyMutation(targetNs.ns, ops, targetNs.revision)
                        .onSuccess { feedback = "已保存 Agent 循环并发设置" to true }
                        .onFailure { feedback = (it.message ?: "保存 Agent 循环设置失败") to false }
                    savingSection = null
                }
            }
        )

        // 5. Data & privacy (official model API session log upload)
        namespaces[NS_SESSION_LOG_DEEPSEEK]?.let { sessionLogNs ->
            DataPrivacySettingsCard(
                sessionLogNs = sessionLogNs,
                anySaving = savingSection != null,
                onToggleSessionLog = { next ->
                    scope.launch {
                        savingSection = NS_SESSION_LOG_DEEPSEEK
                        feedback = null
                        applyMutation(
                            ns = NS_SESSION_LOG_DEEPSEEK,
                            ops = listOf(DshSettingsOp.Set(listOf("enabled"), JsonPrimitive(next))),
                            expectedRevision = sessionLogNs.revision
                        )
                            .onSuccess {
                                feedback = (if (next) "已开启使用官方模型 API 时上传会话日志" else "已关闭使用官方模型 API 时上传会话日志") to true
                            }
                            .onFailure { err ->
                                feedback = (err.message ?: "保存会话日志上传设置失败") to false
                            }
                        savingSection = null
                    }
                }
            )
        }
    }
}

// ── 1. Web Search & Fetch ───────────────────────────────────────────────────

@Composable
private fun WebSearchSettingsCard(
    webNs: DshSettingsNamespace?,
    apiNs: DshSettingsNamespace?,
    legacyNs: DshSettingsNamespace?,
    saving: Boolean,
    anySaving: Boolean,
    onSave: (apiOps: List<DshSettingsOp>, legacyOps: List<DshSettingsOp>, webOps: List<DshSettingsOp>) -> Unit
) {
    val available = webNs != null
    val writable = listOfNotNull(webNs, apiNs, legacyNs).all { it.writable }
    val disabled = !available || !writable || anySaving

    val savedSearchProvider = webNs?.value.stringField("searchProvider").orEmpty()
    val savedFetchProvider = webNs?.value.stringField("fetchProvider").orEmpty()
    val baseSearchProvider = webNs?.base.stringField("searchProvider")
    val baseFetchProvider = webNs?.base.stringField("fetchProvider")

    val savedCount = apiNs?.value.intField("count")?.toString().orEmpty()
    val savedSearchBilling = apiNs?.value.stringField("searchBilling")?.takeIf { it in BILLING_VALUES } ?: "auto"
    val savedFetchBilling = apiNs?.value.stringField("fetchBilling")?.takeIf { it in BILLING_VALUES } ?: "auto"
    val baseSearchBilling = apiNs?.base.stringField("searchBilling")?.takeIf { it in BILLING_VALUES } ?: "auto"
    val baseFetchBilling = apiNs?.base.stringField("fetchBilling")?.takeIf { it in BILLING_VALUES } ?: "auto"

    val searchAdvancedOverrides = remember(apiNs) {
        listOf("searchBaseURL", "searchApiKeyEnv").filter { !apiNs?.value.stringField(it).isNullOrEmpty() }
    }
    val fetchAdvancedOverrides = remember(apiNs) {
        listOf("fetchBaseURL", "fetchApiKeyEnv").filter { !apiNs?.value.stringField(it).isNullOrEmpty() }
    }

    val savedLegacyBaseUrl = legacyNs?.value.stringField("baseURL").orEmpty()
    val savedLegacyMaxUses = legacyNs?.value.intField("maxUses")?.toString().orEmpty()
    val legacyApiKeyRef = legacyNs?.value.stringField("apiKeyEnv")?.takeIf { it.isNotBlank() } ?: "DEEPSEEK_API_KEY"

    var searchProvider by remember(webNs?.revision, savedSearchProvider) { mutableStateOf(savedSearchProvider) }
    var fetchProvider by remember(webNs?.revision, savedFetchProvider) { mutableStateOf(savedFetchProvider) }
    var countText by remember(apiNs?.revision, savedCount) { mutableStateOf(savedCount) }
    var searchBilling by remember(apiNs?.revision, savedSearchBilling) { mutableStateOf(savedSearchBilling) }
    var fetchBilling by remember(apiNs?.revision, savedFetchBilling) { mutableStateOf(savedFetchBilling) }
    var legacyBaseUrl by remember(legacyNs?.revision, savedLegacyBaseUrl) { mutableStateOf(savedLegacyBaseUrl) }
    var legacyMaxUsesText by remember(legacyNs?.revision, savedLegacyMaxUses) { mutableStateOf(savedLegacyMaxUses) }

    val countTrimmed = countText.trim()
    val parsedCount = countTrimmed.toIntOrNull()
    val countInvalid = countTrimmed.isNotEmpty() && (parsedCount == null || parsedCount !in 1..50)

    val maxUsesTrimmed = legacyMaxUsesText.trim()
    val parsedMaxUses = maxUsesTrimmed.toIntOrNull()
    val maxUsesInvalid = maxUsesTrimmed.isNotEmpty() && (parsedMaxUses == null || parsedMaxUses < 1)

    val isDirty = searchProvider != savedSearchProvider ||
        fetchProvider != savedFetchProvider ||
        countTrimmed != savedCount ||
        searchBilling != savedSearchBilling ||
        fetchBilling != savedFetchBilling ||
        legacyBaseUrl.trim() != savedLegacyBaseUrl ||
        maxUsesTrimmed != savedLegacyMaxUses

    val isInvalid = countInvalid || maxUsesInvalid

    DsCard {
        SectionHeader(
            icon = DsRoundedIcons.Search,
            title = "联网搜索与网页抓取",
            subtitle = "选择网页搜索与网页获取的提供方，并配置 DeepSeek 提供方的计费方式、结果数与上限。",
            badge = when {
                !available -> "未加载" to DsStatusTone.NEUTRAL
                !writable -> "只读" to DsStatusTone.WARNING
                isDirty -> "未保存" to DsStatusTone.WARNING
                else -> null
            }
        )

        if (!available) {
            Text(
                "当前引擎未加载 `web` 命名空间，暂时无法配置。",
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@DsCard
        }

        DsHairlineDivider()

        // Search provider
        Text("网页搜索提供方", style = MaterialTheme.typography.labelLarge)
        val searchOptions = remember(searchProvider) {
            buildList {
                add(DsSegmentOption("", "自动选择"))
                add(DsSegmentOption(PROVIDER_API_SEARCH, "Search API"))
                add(DsSegmentOption(PROVIDER_LEGACY_SEARCH, "服务端搜索"))
                if (searchProvider.isNotEmpty() &&
                    searchProvider != PROVIDER_API_SEARCH &&
                    searchProvider != PROVIDER_LEGACY_SEARCH
                ) {
                    add(DsSegmentOption(searchProvider, searchProvider))
                }
            }
        }
        DsSlidingSelector(
            options = searchOptions,
            selected = searchProvider,
            onSelect = { if (!disabled) searchProvider = it },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast
        )
        Text(
            text = when (searchProvider) {
                "" -> "跟随当前会话的模型：DeepSeek 模型使用 DeepSeek 服务端搜索（不按次收费）；其他模型使用 DeepSeek Search API。"
                PROVIDER_API_SEARCH -> "使用 DeepSeek Search API 执行独立网页搜索。"
                PROVIDER_LEGACY_SEARCH -> "使用 DeepSeek Messages 服务端内置搜索。"
                else -> "当前使用第三方插件提供方：$searchProvider。"
            },
            style = AntiGemDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // DeepSeek Search API sub-panel
        if (searchProvider == PROVIDER_API_SEARCH && apiNs != null) {
            DsTextField(
                value = countText,
                onValueChange = { countText = it },
                label = "每次搜索结果数（count）",
                placeholder = "留空使用默认（10）",
                supportingText = if (countInvalid) "请填 1–50 的整数；留空表示使用默认值。" else "每次搜索返回的结果条数，范围 1–50，默认 10。",
                isError = countInvalid,
                enabled = !disabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )

            BillingSelector(
                label = "搜索计费方式（searchBilling）",
                selected = searchBilling,
                advancedOverrides = searchAdvancedOverrides,
                enabled = !disabled && searchAdvancedOverrides.isEmpty(),
                onSelect = { searchBilling = it }
            )
        }

        // Legacy Messages Search sub-panel
        if (searchProvider == PROVIDER_LEGACY_SEARCH && legacyNs != null) {
            DsTextField(
                value = legacyBaseUrl,
                onValueChange = { legacyBaseUrl = it },
                label = "Base URL（baseURL）",
                placeholder = "留空使用官方地址",
                supportingText = "填写含 API 前缀的地址；留空时使用官方地址；程序自动追加 /messages。密钥引用：$legacyApiKeyRef（可在「账号与登录」中配置）。",
                enabled = !disabled
            )
            DsTextField(
                value = legacyMaxUsesText,
                onValueChange = { legacyMaxUsesText = it },
                label = "单次请求最多搜索次数（maxUses）",
                placeholder = "留空使用默认（5）",
                supportingText = if (maxUsesInvalid) "请填正整数；留空表示使用默认值。" else "每次 Messages 请求允许的服务端搜索次数上限，须为正整数，默认 5。",
                isError = maxUsesInvalid,
                enabled = !disabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
        }

        DsHairlineDivider()

        // Fetch provider
        Text("网页获取提供方", style = MaterialTheme.typography.labelLarge)
        val fetchOptions = remember(fetchProvider) {
            buildList {
                add(DsSegmentOption("", "自动选择"))
                add(DsSegmentOption(PROVIDER_LOCAL_FETCH, "本机直连"))
                add(DsSegmentOption(PROVIDER_API_FETCH, "Fetch API"))
                if (fetchProvider.isNotEmpty() &&
                    fetchProvider != PROVIDER_LOCAL_FETCH &&
                    fetchProvider != PROVIDER_API_FETCH
                ) {
                    add(DsSegmentOption(fetchProvider, fetchProvider))
                }
            }
        }
        DsSlidingSelector(
            options = fetchOptions,
            selected = fetchProvider,
            onSelect = { if (!disabled) fetchProvider = it },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast
        )
        Text(
            text = when (fetchProvider) {
                "" -> "由引擎自动选择网页抓取提供方。"
                PROVIDER_LOCAL_FETCH -> "由本机直接发起 HTTP 请求抓取网页内容。"
                PROVIDER_API_FETCH -> "通过 DeepSeek Fetch API 抓取并提取网页内容。"
                else -> "当前使用第三方插件提供方：$fetchProvider。"
            },
            style = AntiGemDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (fetchProvider == PROVIDER_API_FETCH && apiNs != null) {
            BillingSelector(
                label = "获取计费方式（fetchBilling）",
                selected = fetchBilling,
                advancedOverrides = fetchAdvancedOverrides,
                enabled = !disabled && fetchAdvancedOverrides.isEmpty(),
                onSelect = { fetchBilling = it }
            )
        }

        SectionActionRow(
            saving = saving,
            canSave = !disabled && isDirty && !isInvalid,
            canDiscard = !anySaving && isDirty,
            onDiscard = {
                searchProvider = savedSearchProvider
                fetchProvider = savedFetchProvider
                countText = savedCount
                searchBilling = savedSearchBilling
                fetchBilling = savedFetchBilling
                legacyBaseUrl = savedLegacyBaseUrl
                legacyMaxUsesText = savedLegacyMaxUses
            },
            onSave = {
                val webOps = buildList {
                    if (searchProvider != savedSearchProvider) {
                        if (searchProvider.isEmpty() || searchProvider == baseSearchProvider) {
                            add(DshSettingsOp.Unset(listOf("searchProvider")))
                        } else {
                            add(DshSettingsOp.Set(listOf("searchProvider"), JsonPrimitive(searchProvider)))
                        }
                    }
                    if (fetchProvider != savedFetchProvider) {
                        if (fetchProvider.isEmpty() || fetchProvider == baseFetchProvider) {
                            add(DshSettingsOp.Unset(listOf("fetchProvider")))
                        } else {
                            add(DshSettingsOp.Set(listOf("fetchProvider"), JsonPrimitive(fetchProvider)))
                        }
                    }
                }
                val apiOps = buildList {
                    if (apiNs != null) {
                        if (countTrimmed != savedCount) {
                            if (countTrimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("count")))
                            else parsedCount?.let { add(DshSettingsOp.Set(listOf("count"), JsonPrimitive(it))) }
                        }
                        if (searchBilling != savedSearchBilling) {
                            if (searchBilling == baseSearchBilling) add(DshSettingsOp.Unset(listOf("searchBilling")))
                            else add(DshSettingsOp.Set(listOf("searchBilling"), JsonPrimitive(searchBilling)))
                        }
                        if (fetchBilling != savedFetchBilling) {
                            if (fetchBilling == baseFetchBilling) add(DshSettingsOp.Unset(listOf("fetchBilling")))
                            else add(DshSettingsOp.Set(listOf("fetchBilling"), JsonPrimitive(fetchBilling)))
                        }
                    }
                }
                val legacyOps = buildList {
                    if (legacyNs != null) {
                        val trimmedUrl = legacyBaseUrl.trim()
                        if (trimmedUrl != savedLegacyBaseUrl) {
                            if (trimmedUrl.isEmpty()) add(DshSettingsOp.Unset(listOf("baseURL")))
                            else add(DshSettingsOp.Set(listOf("baseURL"), JsonPrimitive(trimmedUrl)))
                        }
                        if (maxUsesTrimmed != savedLegacyMaxUses) {
                            if (maxUsesTrimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("maxUses")))
                            else parsedMaxUses?.let { add(DshSettingsOp.Set(listOf("maxUses"), JsonPrimitive(it))) }
                        }
                    }
                }
                onSave(apiOps, legacyOps, webOps)
            }
        )
    }
}

private val BILLING_VALUES = setOf("auto", "account", "api-key")

@Composable
private fun BillingSelector(
    label: String,
    selected: String,
    advancedOverrides: List<String>,
    enabled: Boolean,
    onSelect: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            if (advancedOverrides.isNotEmpty()) {
                DsStatusPill(
                    label = "已被 ${advancedOverrides.joinToString("、")} 覆盖",
                    tone = DsStatusTone.NEUTRAL
                )
            }
        }
        DsSlidingSelector(
            options = listOf(
                DsSegmentOption("auto", "自动"),
                DsSegmentOption("account", "DeepSeek 账号"),
                DsSegmentOption("api-key", "API Key")
            ),
            selected = selected,
            onSelect = { if (enabled) onSelect(it) },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast
        )
        Text(
            text = when (selected) {
                "account" -> "使用已登录的 DeepSeek 账号计费（需先登录）。"
                "api-key" -> "使用配置的 DeepSeek API Key 计费。"
                else -> "跟随当前会话的 DeepSeek 账号或 API Key；使用其他模型时优先 API Key，其次已登录账号。"
            },
            style = AntiGemDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ── 2. Subagent Limits & Model Selection ────────────────────────────────────

@Composable
private fun SubagentSettingsCard(
    limitsNs: DshSettingsNamespace?,
    modelNs: DshSettingsNamespace?,
    modelCatalog: DshModelCatalog,
    saving: Boolean,
    anySaving: Boolean,
    onSave: (limitOps: List<DshSettingsOp>, modelOps: List<DshSettingsOp>) -> Unit
) {
    val available = limitsNs != null || modelNs != null
    val writable = listOfNotNull(limitsNs, modelNs).all { it.writable }
    val disabled = !available || !writable || anySaving

    val savedMaxDepth = limitsNs?.value.intField("maxDepth")?.toString().orEmpty()
    val savedMaxActive = limitsNs?.value.intField("maxActiveSubagents")?.toString().orEmpty()

    val savedModelEnabled = modelNs?.value.booleanField("enabled") ?: false
    val savedAllowedModels = remember(modelNs?.revision, modelNs?.value) {
        modelNs?.value.routeListField("allowedModels")
    }
    val savedDefaultModel = remember(modelNs?.revision, modelNs?.value) {
        modelNs?.value.routeField("defaultModel")
    }

    var maxDepthText by remember(limitsNs?.revision, savedMaxDepth) { mutableStateOf(savedMaxDepth) }
    var maxActiveText by remember(limitsNs?.revision, savedMaxActive) { mutableStateOf(savedMaxActive) }
    var modelEnabled by remember(modelNs?.revision, savedModelEnabled) { mutableStateOf(savedModelEnabled) }
    var allowedKeys by remember(modelNs?.revision, savedAllowedModels) {
        mutableStateOf(savedAllowedModels.map { it.key }.toSet())
    }
    var defaultModel by remember(modelNs?.revision, savedDefaultModel) { mutableStateOf(savedDefaultModel) }
    var showDefaultPicker by remember { mutableStateOf(false) }

    // Join live catalog with stored routes so unavailable saved routes remain removable.
    val allChoices = remember(modelCatalog, savedAllowedModels, savedDefaultModel) {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<SubagentModelChoice>()
        modelCatalog.providers.forEach { provider ->
            provider.models.forEach { model ->
                val route = SubagentModelRoute(provider = model.providerId, model = model.modelId)
                if (seen.add(route.key)) {
                    result += SubagentModelChoice(
                        route = route,
                        providerName = model.providerName.ifBlank { provider.name },
                        modelName = model.displayName.ifBlank { model.modelId },
                        available = provider.available
                    )
                }
            }
        }
        (savedAllowedModels + listOfNotNull(savedDefaultModel)).forEach { route ->
            if (seen.add(route.key)) {
                result += SubagentModelChoice(
                    route = route,
                    providerName = route.provider,
                    modelName = route.model,
                    available = false
                )
            }
        }
        result
    }
    val choiceByKey = remember(allChoices) { allChoices.associateBy { it.route.key } }

    val maxDepthTrimmed = maxDepthText.trim()
    val parsedMaxDepth = maxDepthTrimmed.toIntOrNull()
    val maxDepthInvalid = maxDepthTrimmed.isNotEmpty() && (parsedMaxDepth == null || parsedMaxDepth < 0)

    val maxActiveTrimmed = maxActiveText.trim()
    val parsedMaxActive = maxActiveTrimmed.toIntOrNull()
    val maxActiveInvalid = maxActiveTrimmed.isNotEmpty() && (parsedMaxActive == null || parsedMaxActive < 1)

    val allowedRequiredError = modelNs != null && modelEnabled && allowedKeys.isEmpty()

    val limitsDirty = limitsNs != null && (maxDepthTrimmed != savedMaxDepth || maxActiveTrimmed != savedMaxActive)
    val savedAllowedKeySet = remember(savedAllowedModels) { savedAllowedModels.map { it.key }.toSet() }
    val modelsDirty = modelNs != null && (
        modelEnabled != savedModelEnabled ||
            allowedKeys != savedAllowedKeySet ||
            defaultModel != savedDefaultModel
        )
    val isDirty = limitsDirty || modelsDirty
    val isInvalid = maxDepthInvalid || maxActiveInvalid || allowedRequiredError

    DsCard {
        SectionHeader(
            icon = DsRoundedIcons.Agent,
            title = "子 Agent 模型与并发",
            subtitle = "配置子智能体的最大递归深度、同时存活并发上限，以及默认模型与可选模型白名单。",
            badge = when {
                !available -> "未加载" to DsStatusTone.NEUTRAL
                !writable -> "只读" to DsStatusTone.WARNING
                isDirty -> "未保存" to DsStatusTone.WARNING
                else -> null
            }
        )

        if (!available) {
            Text(
                "当前引擎未加载 `subagent` 相关命名空间，暂时无法配置。",
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@DsCard
        }

        if (limitsNs != null) {
            DsHairlineDivider()
            DsTextField(
                value = maxDepthText,
                onValueChange = { maxDepthText = it },
                label = "最大递归深度（maxDepth）",
                placeholder = limitsNs.base.intField("maxDepth")?.let { "默认 $it" } ?: "留空使用默认值",
                supportingText = if (maxDepthInvalid) "请输入不小于 0 的整数。" else "0 = 禁用子智能体；1 = 仅允许主 Agent 创建子智能体。",
                isError = maxDepthInvalid,
                enabled = !disabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
            DsTextField(
                value = maxActiveText,
                onValueChange = { maxActiveText = it },
                label = "子智能体并行数量上限（maxActiveSubagents）",
                placeholder = limitsNs.base.intField("maxActiveSubagents")?.let { "默认 $it" } ?: "留空使用默认值",
                supportingText = if (maxActiveInvalid) "请输入不小于 1 的整数。" else "同一主 Agent 下所有递归层级同时存活的子智能体总数（不含主 Agent）。",
                isError = maxActiveInvalid,
                enabled = !disabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
        }

        if (modelNs != null) {
            DsHairlineDivider()

            // Default model selector row
            val defaultChoice = defaultModel?.let { choiceByKey[it.key] }
            val defaultLabel = when {
                defaultModel == null -> "与父 Agent 相同"
                defaultChoice != null -> "${defaultChoice.providerName} / ${defaultChoice.modelName}"
                else -> "${defaultModel!!.provider} / ${defaultModel!!.model}"
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !disabled) { showDefaultPicker = true }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("子智能体默认模型（defaultModel）", style = AntiGemDesign.typography.rowTitle)
                    Text(
                        defaultLabel,
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = AppColors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "父智能体未指定模型时使用此项；点击可切换。",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DsButton(
                    text = "选择",
                    kind = DsButtonKind.SECONDARY,
                    enabled = !disabled,
                    onClick = { showDefaultPicker = true }
                )
            }

            DsHairlineDivider()

            // Allow agents to choose models toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("允许 Agent 为子智能体选择模型", style = AntiGemDesign.typography.rowTitle)
                    Text(
                        if (modelEnabled) {
                            "开启后，Agent 可从下方授权模型中为每个子智能体选择提供方、模型和推理强度。"
                        } else {
                            "关闭后，子智能体使用配置的默认模型或继承父 Agent 的模型。"
                        },
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DsSwitch(
                    checked = modelEnabled,
                    enabled = !disabled,
                    onCheckedChange = { modelEnabled = it }
                )
            }

            if (modelEnabled) {
                Text("Agent 可选择的模型（allowedModels）", style = MaterialTheme.typography.labelLarge)
                if (allChoices.isEmpty()) {
                    Text(
                        "当前模型目录为空。请先登录 DeepSeek 账号或配置模型提供方后再刷新。",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        allChoices.forEach { choice ->
                            val checked = choice.route.key in allowedKeys
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !disabled) {
                                        allowedKeys = if (checked) allowedKeys - choice.route.key
                                        else allowedKeys + choice.route.key
                                    }
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                DsCheckbox(
                                    checked = checked,
                                    enabled = !disabled,
                                    onCheckedChange = { next ->
                                        allowedKeys = if (next) allowedKeys + choice.route.key
                                        else allowedKeys - choice.route.key
                                    }
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        choice.modelName,
                                        style = AntiGemDesign.typography.rowTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        "${choice.providerName} · ${choice.route.model}",
                                        style = AntiGemDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (!choice.available) {
                                    DsStatusPill(label = "当前不可用", tone = DsStatusTone.WARNING)
                                }
                            }
                        }
                    }
                }
                if (allowedRequiredError) {
                    Text(
                        "保存前请至少选择一个模型。",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = AppColors.danger
                    )
                }
            }
        }

        SectionActionRow(
            saving = saving,
            canSave = !disabled && isDirty && !isInvalid,
            canDiscard = !anySaving && isDirty,
            onDiscard = {
                maxDepthText = savedMaxDepth
                maxActiveText = savedMaxActive
                modelEnabled = savedModelEnabled
                allowedKeys = savedAllowedKeySet
                defaultModel = savedDefaultModel
            },
            onSave = {
                val limitOps = buildList {
                    if (limitsNs != null) {
                        if (maxDepthTrimmed != savedMaxDepth) {
                            if (maxDepthTrimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("maxDepth")))
                            else parsedMaxDepth?.let { add(DshSettingsOp.Set(listOf("maxDepth"), JsonPrimitive(it))) }
                        }
                        if (maxActiveTrimmed != savedMaxActive) {
                            if (maxActiveTrimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("maxActiveSubagents")))
                            else parsedMaxActive?.let {
                                add(DshSettingsOp.Set(listOf("maxActiveSubagents"), JsonPrimitive(it)))
                            }
                        }
                    }
                }
                val modelOps = buildList {
                    if (modelNs != null && modelsDirty) {
                        add(DshSettingsOp.Set(listOf("enabled"), JsonPrimitive(modelEnabled)))
                        val selectedRoutes = allowedKeys.mapNotNull { key -> choiceByKey[key]?.route }
                        add(
                            DshSettingsOp.Set(
                                path = listOf("allowedModels"),
                                value = buildJsonArray {
                                    selectedRoutes.forEach { route ->
                                        add(
                                            buildJsonObject {
                                                put("provider", JsonPrimitive(route.provider))
                                                put("model", JsonPrimitive(route.model))
                                            }
                                        )
                                    }
                                }
                            )
                        )
                        if (defaultModel != savedDefaultModel) {
                            val chosen = defaultModel
                            if (chosen == null) {
                                add(DshSettingsOp.Unset(listOf("defaultModel")))
                            } else {
                                add(
                                    DshSettingsOp.Set(
                                        path = listOf("defaultModel"),
                                        value = buildJsonObject {
                                            put("provider", JsonPrimitive(chosen.provider))
                                            put("model", JsonPrimitive(chosen.model))
                                        }
                                    )
                                )
                            }
                        }
                    }
                }
                onSave(limitOps, modelOps)
            }
        )
    }

    if (showDefaultPicker) {
        DsContentDialog(
            onDismiss = { showDefaultPicker = false },
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("选择子智能体默认模型", style = MaterialTheme.typography.titleLarge)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 400.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                defaultModel = null
                                showDefaultPicker = false
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        DsRadioButton(
                            selected = defaultModel == null,
                            onClick = {
                                defaultModel = null
                                showDefaultPicker = false
                            }
                        )
                        Column(Modifier.weight(1f)) {
                            Text("与父 Agent 相同", style = AntiGemDesign.typography.rowTitle)
                            Text(
                                "不覆盖默认模型，直接继承父会话",
                                style = AntiGemDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    allChoices.forEach { choice ->
                        val selected = defaultModel?.key == choice.route.key
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    defaultModel = choice.route
                                    showDefaultPicker = false
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            DsRadioButton(
                                selected = selected,
                                onClick = {
                                    defaultModel = choice.route
                                    showDefaultPicker = false
                                }
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    choice.modelName,
                                    style = AntiGemDesign.typography.rowTitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "${choice.providerName} · ${choice.route.model}",
                                    style = AntiGemDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (!choice.available) {
                                DsStatusPill(label = "不可用", tone = DsStatusTone.WARNING)
                            }
                        }
                    }
                }
                DsButton(
                    text = "关闭",
                    kind = DsButtonKind.SECONDARY,
                    onClick = { showDefaultPicker = false },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

// ── 3. Shell Executor Timeout & Output Cap ──────────────────────────────────

@Composable
private fun ShellSettingsCard(
    shellNs: DshSettingsNamespace?,
    saving: Boolean,
    anySaving: Boolean,
    onSave: (targetNs: DshSettingsNamespace, ops: List<DshSettingsOp>) -> Unit
) {
    val available = shellNs != null
    val writable = shellNs?.writable ?: false
    val disabled = !available || !writable || anySaving

    val savedTimeout = shellNs?.value.longField("timeoutMs")?.toString().orEmpty()
    val savedMaxOutput = shellNs?.value.longField("maxOutputBytes")?.toString().orEmpty()

    var timeoutText by remember(shellNs?.revision, savedTimeout) { mutableStateOf(savedTimeout) }
    var maxOutputText by remember(shellNs?.revision, savedMaxOutput) { mutableStateOf(savedMaxOutput) }

    val timeoutTrimmed = timeoutText.trim()
    val parsedTimeout = timeoutTrimmed.toLongOrNull()
    val timeoutInvalid = timeoutTrimmed.isNotEmpty() && (parsedTimeout == null || parsedTimeout <= 0L)

    val maxOutputTrimmed = maxOutputText.trim()
    val parsedMaxOutput = maxOutputTrimmed.toLongOrNull()
    val maxOutputInvalid = maxOutputTrimmed.isNotEmpty() && (parsedMaxOutput == null || parsedMaxOutput <= 0L)

    val isDirty = available && (timeoutTrimmed != savedTimeout || maxOutputTrimmed != savedMaxOutput)
    val isInvalid = timeoutInvalid || maxOutputInvalid

    DsCard {
        SectionHeader(
            icon = DsRoundedIcons.Terminal,
            title = "终端执行器",
            subtitle = "限制每条命令最多能运行多久以及单流输出长度上限。",
            badge = when {
                !available -> "未加载" to DsStatusTone.NEUTRAL
                !writable -> "只读" to DsStatusTone.WARNING
                isDirty -> "未保存" to DsStatusTone.WARNING
                else -> shellNs!!.ns to DsStatusTone.NEUTRAL
            }
        )

        if (!available) {
            Text(
                "当前引擎未加载 `bash-sandbox` 或 `pwsh-sandbox` 命名空间，暂时无法配置。",
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@DsCard
        }

        DsHairlineDivider()

        DsTextField(
            value = timeoutText,
            onValueChange = { timeoutText = it },
            label = "命令超时（毫秒，timeoutMs）",
            placeholder = shellNs!!.base.longField("timeoutMs")?.let { "默认 $it" } ?: "留空使用默认值",
            supportingText = if (timeoutInvalid) "请填正整数；留空表示使用默认值。" else "单条命令允许运行的最长时间，超时即终止。",
            isError = timeoutInvalid,
            enabled = !disabled,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )

        DsTextField(
            value = maxOutputText,
            onValueChange = { maxOutputText = it },
            label = "单流输出上限（字节，maxOutputBytes）",
            placeholder = shellNs.base.longField("maxOutputBytes")?.let { "默认 $it" } ?: "留空使用默认值",
            supportingText = if (maxOutputInvalid) "请填正整数；留空表示使用默认值。" else "超出部分会转存到临时文件，而不是被丢弃。",
            isError = maxOutputInvalid,
            enabled = !disabled,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )

        SectionActionRow(
            saving = saving,
            canSave = !disabled && isDirty && !isInvalid,
            canDiscard = !anySaving && isDirty,
            onDiscard = {
                timeoutText = savedTimeout
                maxOutputText = savedMaxOutput
            },
            onSave = {
                val ops = buildList {
                    if (timeoutTrimmed != savedTimeout) {
                        if (timeoutTrimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("timeoutMs")))
                        else parsedTimeout?.let { add(DshSettingsOp.Set(listOf("timeoutMs"), JsonPrimitive(it))) }
                    }
                    if (maxOutputTrimmed != savedMaxOutput) {
                        if (maxOutputTrimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("maxOutputBytes")))
                        else parsedMaxOutput?.let {
                            add(DshSettingsOp.Set(listOf("maxOutputBytes"), JsonPrimitive(it)))
                        }
                    }
                }
                if (ops.isNotEmpty()) onSave(shellNs, ops)
            }
        )
    }
}

// ── 4. Agent Loop Parallel Tool Calls ───────────────────────────────────────

@Composable
private fun AgentLoopSettingsCard(
    loopNs: DshSettingsNamespace?,
    saving: Boolean,
    anySaving: Boolean,
    onSave: (targetNs: DshSettingsNamespace, ops: List<DshSettingsOp>) -> Unit
) {
    val available = loopNs != null
    val writable = loopNs?.writable ?: false
    val disabled = !available || !writable || anySaving

    val savedMaxParallel = loopNs?.value.intField("maxParallelToolCalls")?.toString().orEmpty()
    var maxParallelText by remember(loopNs?.revision, savedMaxParallel) { mutableStateOf(savedMaxParallel) }

    val trimmed = maxParallelText.trim()
    val parsed = trimmed.toIntOrNull()
    val invalid = trimmed.isNotEmpty() && (parsed == null || parsed < 1)
    val isDirty = available && trimmed != savedMaxParallel

    DsCard {
        SectionHeader(
            icon = DsRoundedIcons.Runtime,
            title = "Agent 循环并行上限",
            subtitle = "控制 Agent 在单步内同时派发工具调用的并行数量上限。",
            badge = when {
                !available -> "未加载" to DsStatusTone.NEUTRAL
                !writable -> "只读" to DsStatusTone.WARNING
                isDirty -> "未保存" to DsStatusTone.WARNING
                else -> null
            }
        )

        if (!available) {
            Text(
                "当前引擎未加载 `agent-loop` 命名空间，暂时无法配置。",
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@DsCard
        }

        DsHairlineDivider()

        DsTextField(
            value = maxParallelText,
            onValueChange = { maxParallelText = it },
            label = "并行工具调用数（maxParallelToolCalls）",
            placeholder = loopNs!!.base.intField("maxParallelToolCalls")?.let { "默认 $it" } ?: "留空使用默认值",
            supportingText = if (invalid) "请填正整数；留空表示使用默认值。" else "同一步内最多同时运行多少个可并行的工具调用。",
            isError = invalid,
            enabled = !disabled,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )

        SectionActionRow(
            saving = saving,
            canSave = !disabled && isDirty && !invalid,
            canDiscard = !anySaving && isDirty,
            onDiscard = { maxParallelText = savedMaxParallel },
            onSave = {
                val ops = buildList {
                    if (trimmed != savedMaxParallel) {
                        if (trimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("maxParallelToolCalls")))
                        else parsed?.let {
                            add(DshSettingsOp.Set(listOf("maxParallelToolCalls"), JsonPrimitive(it)))
                        }
                    }
                }
                if (ops.isNotEmpty()) onSave(loopNs, ops)
            }
        )
    }
}

// ── 5. Data & Privacy ───────────────────────────────────────────────────────

@Composable
private fun DataPrivacySettingsCard(
    sessionLogNs: DshSettingsNamespace,
    anySaving: Boolean,
    onToggleSessionLog: (Boolean) -> Unit
) {
    val enabled = sessionLogNs.value.booleanField("enabled") == true
    val disabled = !sessionLogNs.writable || anySaving

    DsCard {
        SectionHeader(
            icon = DsRoundedIcons.Security,
            title = "数据与隐私",
            subtitle = "管理使用 DeepSeek 官方模型 API 时的会话日志上传偏好。",
            badge = if (!sessionLogNs.writable) ("只读" to DsStatusTone.WARNING) else null
        )

        DsHairlineDivider()

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("使用官方模型 API 时上传会话日志", style = AntiGemDesign.typography.rowTitle)
                Text(
                    "帮助改进 DeepSeek 模型与产品。",
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            DsSwitch(
                checked = enabled,
                enabled = !disabled,
                onCheckedChange = onToggleSessionLog
            )
        }
    }
}

// ── Shared UI & JSON Helpers ────────────────────────────────────────────────

@Composable
private fun SectionHeader(
    icon: ImageVector,
    title: String,
    subtitle: String,
    badge: Pair<String, DsStatusTone>? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = AppColors.primary,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp)
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    title,
                    style = AntiGemDesign.typography.rowTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                badge?.let { (label, tone) ->
                    DsStatusPill(label = label, tone = tone)
                }
            }
            Text(
                subtitle,
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SectionActionRow(
    saving: Boolean,
    canSave: Boolean,
    canDiscard: Boolean,
    onDiscard: () -> Unit,
    onSave: () -> Unit
) {
    Spacer(Modifier.height(4.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        DsButton(
            text = if (saving) "保存中…" else "保存",
            kind = DsButtonKind.PRIMARY,
            leadingIcon = DsRoundedIcons.Save,
            enabled = canSave,
            loading = saving,
            onClick = onSave,
            modifier = Modifier.weight(1f)
        )
        if (canDiscard) {
            DsButton(
                text = "放弃修改",
                kind = DsButtonKind.SECONDARY,
                leadingIcon = DsRoundedIcons.Undo,
                onClick = onDiscard
            )
        }
    }
}

private fun JsonObject?.stringField(key: String): String? =
    (this?.get(key) as? JsonPrimitive)?.contentOrNull

private fun JsonObject?.intField(key: String): Int? =
    (this?.get(key) as? JsonPrimitive)?.intOrNull

private fun JsonObject?.longField(key: String): Long? =
    (this?.get(key) as? JsonPrimitive)?.longOrNull

private fun JsonObject?.booleanField(key: String): Boolean? =
    (this?.get(key) as? JsonPrimitive)?.booleanOrNull

private fun JsonObject?.routeField(key: String): SubagentModelRoute? {
    val obj = this?.get(key) as? JsonObject ?: return null
    val provider = obj.stringField("provider")?.takeIf { it.isNotBlank() } ?: return null
    val model = obj.stringField("model")?.takeIf { it.isNotBlank() } ?: return null
    return SubagentModelRoute(provider = provider, model = model)
}

private fun JsonObject?.routeListField(key: String): List<SubagentModelRoute> {
    val arr = this?.get(key) as? JsonArray ?: return emptyList()
    return arr.mapNotNull { elem ->
        val obj = elem as? JsonObject ?: return@mapNotNull null
        val provider = obj.stringField("provider")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val model = obj.stringField("model")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        SubagentModelRoute(provider = provider, model = model)
    }
}


@Composable
private fun DefaultPermissionPresetCard(
    selectedPreset: String,
    connected: Boolean,
    saving: Boolean,
    onSelect: (preset: String, label: String) -> Unit
) {
    val options = listOf(
        Triple("danger-full-access", "完全访问（永久免审批）", "放开沙箱且执行命令与改文件不再弹窗确认，适合免打扰使用"),
        Triple("workspace-write", "工作区可写", "工作区内允许写入，越界或提权命令仍需确认"),
        Triple("read-only", "只读", "仅允许读取文件，所有修改与命令都需要确认"),
        Triple("", "跟随 DSH 默认", "不覆盖 DSH 宿主自身配置的默认权限")
    )
    DsCard {
        SectionHeader(
            icon = DsRoundedIcons.Security,
            title = "默认权限模式",
            subtitle = if (connected) "一次性配置，自动同步到当前会话及后续所有新建 DSH 会话。"
            else "本地永久保存，连接并新建 DSH 会话时自动应用。",
            badge = when (selectedPreset.lowercase()) {
                "danger-full-access" -> "免审批" to DsStatusTone.WARNING
                "workspace-write" -> "工作区可写" to DsStatusTone.NEUTRAL
                "read-only" -> "只读" to DsStatusTone.NEUTRAL
                else -> null
            }
        )

        DsHairlineDivider()

        options.forEachIndexed { idx, (presetId, title, desc) ->
            if (idx > 0) DsHairlineDivider()
            val selected = selectedPreset.equals(presetId, ignoreCase = true)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !saving) { onSelect(presetId, title) }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                DsRadioButton(
                    selected = selected,
                    onClick = { if (!saving) onSelect(presetId, title) }
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = title,
                        style = AntiGemDesign.typography.rowTitle
                    )
                    Text(
                        text = desc,
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
