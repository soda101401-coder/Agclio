package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshCredentialInfo
import ai.antigem.protocol.dsh.DshDiscoveredModel
import ai.antigem.protocol.dsh.DshProviderInfo
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsContentDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

private const val NS_PI_AI = "llm-pi-ai"
private const val PROTOCOL_OPENAI_CHAT = "openai-completions"
private const val PROTOCOL_OPENAI_RESPONSES = "openai-responses"
private const val PROTOCOL_ANTHROPIC = "anthropic-messages"
private const val PROTOCOL_GEMINI = "google-generative-ai"

private val SUPPORTED_PROTOCOLS: List<Pair<String, String>> = listOf(
    PROTOCOL_OPENAI_CHAT to "OpenAI Chat",
    PROTOCOL_OPENAI_RESPONSES to "OpenAI Responses",
    PROTOCOL_ANTHROPIC to "Anthropic",
    PROTOCOL_GEMINI to "Gemini"
)

private val ROUTE_ID_REGEX = Regex("^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$")
private val LEGAL_API_KEY_REGEX = Regex("""^[\x21-\x7E]+$""")

private fun deriveKeyRef(provider: String): String =
    "${provider.uppercase().replace(Regex("[^A-Z0-9]+"), "_")}_API_KEY"

private fun protocolDisplayName(protocol: String): String =
    SUPPORTED_PROTOCOLS.firstOrNull { it.first == protocol }?.second ?: protocol

private fun isValidHttpUrl(value: String): Boolean {
    val trimmed = value.trim()
    return trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)
}

private data class ModelRowDraft(
    val id: String = "",
    val name: String = "",
    val contextWindow: String = "",
    val maxTokens: String = "",
    val supportsImages: Boolean = false
)

private data class ProviderRowState(
    val entry: DshConfigurableProvider,
    val active: Boolean,
    val configured: Boolean,
    val removable: Boolean,
    val apiKeyEnv: String?,
    val credential: DshCredentialInfo?,
    val currentBaseUrl: String?,
    val currentProtocol: String?,
    val currentModels: List<ModelRowDraft>
)

private enum class AddProviderMode { CATALOG, CUSTOM }

/**
 * Settings → DeepSeek DSH → 模型与提供方.
 *
 * Implements official `ui-settings-models` capabilities:
 * - Manage built-in & custom model providers (`llm/listConfigurableProviders`, `llm/listProviders`)
 * - Configure API keys securely via `credentials/set` / `credentials/unset` / `credentials/describe`
 * - Add built-in catalog providers or custom API routes (`llm-pi-ai` → `providers.<route>`)
 *   supporting OpenAI Chat/Responses, Anthropic Messages, and Google Gemini
 * - Discover models directly from provider endpoints via `llm/discoverModels`
 */
@Composable
fun DshModelsSettingsPage(
    backend: DshChatBackend,
    onBack: () -> Unit = {}
) {
    val connected by backend.connected.collectAsState()
    val scope = rememberCoroutineScope()

    var loading by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    var namespaces by remember { mutableStateOf<Map<String, DshSettingsNamespace>>(emptyMap()) }
    var rows by remember { mutableStateOf<List<ProviderRowState>>(emptyList()) }
    var editingProvider by remember { mutableStateOf<ProviderRowState?>(null) }
    var showAddCard by remember { mutableStateOf(false) }
    var addMode by remember { mutableStateOf(AddProviderMode.CATALOG) }
    var pendingRemove by remember { mutableStateOf<ProviderRowState?>(null) }

    fun reload(refreshCatalog: Boolean = false) {
        if (!backend.connected.value) return
        scope.launch {
            loading = true
            try {
                val providersDef = async { backend.listProviders() }
                val configDef = async { backend.listConfigurableProviders() }
                val settingsDef = async { backend.describeSettings() }
                if (refreshCatalog) {
                    launch { backend.refreshModelCatalog() }
                }

                val registered = providersDef.await().getOrElse { emptyList() }
                val directory = configDef.await().getOrElse { err ->
                    feedback = (err.message ?: "读取模型提供方列表失败") to false
                    emptyList()
                }
                val nsMap = settingsDef.await().getOrElse { err ->
                    feedback = (err.message ?: "读取模型配置命名空间失败") to false
                    emptyList()
                }.associateBy { it.ns }
                namespaces = nsMap

                val activeIds = registered.map { it.id }.toSet()
                val declaredIds = directory.map { it.provider }.toSet()
                val mergedEntries = buildList {
                    addAll(directory)
                    registered.filter { it.id !in declaredIds }.forEach { reg ->
                        add(
                            DshConfigurableProvider(
                                provider = reg.id,
                                displayName = reg.name,
                                settingsNs = "",
                                settingsPath = emptyList()
                            )
                        )
                    }
                }.sortedWith(
                    compareBy {
                        when (it.provider) {
                            "deepseek-account" -> 0
                            "deepseek-official" -> 1
                            else -> 2
                        }
                    }
                )

                // Collect credential refs to describe in one batch.
                val refsToDescribe = LinkedHashSet<String>()
                mergedEntries.forEach { entry ->
                    val ns = nsMap[entry.settingsNs]
                    val profileObj = ns?.value?.jsonObjectAt(entry.settingsPath)
                    val envRef = profileObj?.str("apiKeyEnv")?.takeIf { it.isNotBlank() }
                    if (envRef != null) refsToDescribe += envRef
                    else if (entry.settingsNs.isNotBlank()) refsToDescribe += deriveKeyRef(entry.provider)
                    entry.nativeAuth?.env?.forEach { if (it.isNotBlank()) refsToDescribe += it }
                }
                val creds = if (refsToDescribe.isNotEmpty()) {
                    backend.describeCredentials(refsToDescribe.take(64)).getOrElse { emptyMap() }
                } else {
                    emptyMap()
                }

                rows = mergedEntries.map { entry ->
                    val ns = nsMap[entry.settingsNs]
                    val valueProfile = ns?.value?.jsonObjectAt(entry.settingsPath)
                    val userProfile = ns?.user?.jsonObjectAt(entry.settingsPath)
                    val baseProfile = ns?.base?.jsonObjectAt(entry.settingsPath)
                    val envRef = valueProfile?.str("apiKeyEnv")?.takeIf { it.isNotBlank() }
                    val effectiveRef = envRef ?: deriveKeyRef(entry.provider)
                    val cred = creds[effectiveRef]
                        ?: entry.nativeAuth?.env?.firstNotNullOfOrNull { creds[it] }
                    val configured = (valueProfile != null && valueProfile.isNotEmpty()) ||
                        entry.provider in activeIds ||
                        cred?.configured == true
                    val removable = entry.settingsNs.isNotBlank() &&
                        entry.settingsPath.isNotEmpty() &&
                        userProfile != null && userProfile.isNotEmpty() &&
                        (baseProfile == null || baseProfile.isEmpty()) &&
                        entry.provider != "deepseek-account" &&
                        entry.provider != "deepseek-official"
                    ProviderRowState(
                        entry = entry,
                        active = entry.provider in activeIds,
                        configured = configured,
                        removable = removable,
                        apiKeyEnv = envRef,
                        credential = cred,
                        currentBaseUrl = valueProfile?.str("baseURL"),
                        currentProtocol = valueProfile?.str("api"),
                        currentModels = parseModelRows(valueProfile?.get("models") as? JsonArray)
                    )
                }
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(connected) {
        if (connected) reload()
    }

    val configuredRows = remember(rows) { rows.filter { it.configured || it.active } }
    val dormantCatalogRows = remember(rows) {
        rows.filter { !it.configured && !it.active && it.entry.settingsNs.isNotBlank() }
    }
    val takenRoutes = remember(rows) { rows.map { it.entry.provider } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        if (!connected) {
            DsCard {
                Text("DSH 引擎尚未连接", style = AntiGemDesign.typography.rowTitle)
                Text(
                    "接入和管理第三方模型提供方需要先连接本地或远程 DSH 引擎。",
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                DsButton(
                    text = "连接本地 DSH 引擎",
                    leadingIcon = DsRoundedIcons.Play,
                    onClick = { backend.start(autoInstallIfMissing = false) }
                )
            }
            return@Column
        }

        // Top toolbar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DsStatusPill(
                label = if (loading) "同步中…" else "已接入 ${configuredRows.size} 个提供方",
                tone = when {
                    loading -> DsStatusTone.WARNING
                    configuredRows.isNotEmpty() -> DsStatusTone.SUCCESS
                    else -> DsStatusTone.NEUTRAL
                }
            )
            Spacer(Modifier.weight(1f))
            DsButton(
                text = "刷新",
                kind = DsButtonKind.SECONDARY,
                leadingIcon = DsRoundedIcons.Refresh,
                enabled = !loading && !busy,
                onClick = { reload(refreshCatalog = true) }
            )
            DsButton(
                text = if (showAddCard) "收起" else "添加提供方",
                kind = if (showAddCard) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY,
                leadingIcon = if (showAddCard) DsRoundedIcons.Close else DsRoundedIcons.Add,
                enabled = !busy,
                onClick = {
                    editingProvider = null
                    showAddCard = !showAddCard
                }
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

        if (loading && rows.isEmpty()) {
            DsLoadingRow("正在读取模型提供方与凭证状态…")
            return@Column
        }

        // Add provider card (Catalog or Custom API)
        if (showAddCard) {
            AddProviderCard(
                backend = backend,
                mode = if (dormantCatalogRows.isEmpty()) AddProviderMode.CUSTOM else addMode,
                onModeChange = { addMode = it },
                dormantCatalogRows = dormantCatalogRows,
                takenRoutes = takenRoutes,
                namespaces = namespaces,
                busy = busy,
                onBusyChange = { busy = it },
                onSuccess = { msg ->
                    showAddCard = false
                    feedback = msg to true
                    reload(refreshCatalog = true)
                },
                onError = { err -> feedback = err to false },
                onCancel = { showAddCard = false }
            )
        }

        // Active editor card
        editingProvider?.let { target ->
            val ns = namespaces[target.entry.settingsNs]
            if (ns != null) {
                EditProviderCard(
                    backend = backend,
                    row = target,
                    namespace = ns,
                    busy = busy,
                    onBusyChange = { busy = it },
                    onSuccess = { msg ->
                        editingProvider = null
                        feedback = msg to true
                        reload(refreshCatalog = true)
                    },
                    onError = { err -> feedback = err to false },
                    onCancel = { editingProvider = null }
                )
            }
        }

        // Configured providers list
        DsCard {
            Text("已配置的模型提供方", style = AntiGemDesign.typography.rowTitle)
            Text(
                "接入的厂商和自定义中转 API 会自动同步到聊天页顶部模型选择器，也可在“引擎与运行参数”里分配给子 Agent。",
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (configuredRows.isEmpty()) {
                DsHintBanner(
                    text = "当前还没有已启用的模型提供方，点击右上角「添加提供方」接入 OpenAI、Anthropic、Gemini 或任意兼容中转站。",
                    icon = DsRoundedIcons.Model,
                    tone = DsStatusTone.NEUTRAL
                )
            } else {
                configuredRows.forEachIndexed { idx, row ->
                    if (idx > 0) DsHairlineDivider()
                    ProviderSummaryRow(
                        row = row,
                        canEdit = row.entry.settingsNs.isNotBlank() && namespaces.containsKey(row.entry.settingsNs),
                        busy = busy,
                        onEdit = {
                            showAddCard = false
                            editingProvider = row
                        },
                        onRemove = { pendingRemove = row }
                    )
                }
            }
        }

        // Dormant built-in providers quick overview
        if (dormantCatalogRows.isNotEmpty() && !showAddCard) {
            DsCard {
                Text("可一键接入的内置厂商（${dormantCatalogRows.size}）", style = AntiGemDesign.typography.rowTitle)
                Text(
                    "DSH 内置支持以下主流厂商目录，填入 API Key 即可直接使用，无需手写协议与端点。",
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val preview = dormantCatalogRows.take(8).joinToString(" · ") { it.entry.displayName }
                Text(
                    text = if (dormantCatalogRows.size > 8) "$preview 等" else preview,
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.primary
                )
                DsButton(
                    text = "从内置目录接入",
                    kind = DsButtonKind.SECONDARY,
                    leadingIcon = DsRoundedIcons.Add,
                    enabled = !busy,
                    onClick = {
                        editingProvider = null
                        addMode = AddProviderMode.CATALOG
                        showAddCard = true
                    }
                )
            }
        }
    }

    // Confirm remove dialog
    pendingRemove?.let { target ->
        DsConfirmDialog(
            title = "移除提供方「${target.entry.displayName}」？",
            message = "将清除该提供方的用户配置以及通过设置页保存的 API Key，移除后可随时重新添加。",
            confirmLabel = "确认移除",
            dismissLabel = "取消",
            destructive = true,
            confirmEnabled = !busy,
            onConfirm = {
                scope.launch {
                    busy = true
                    val ns = namespaces[target.entry.settingsNs]
                    val credRef = target.apiKeyEnv ?: deriveKeyRef(target.entry.provider)
                    // Official removal order: unset credential first, then unset settings path.
                    if (target.credential?.configured == true && target.credential.writable) {
                        backend.unsetCredential(credRef)
                    }
                    val res = backend.mutateSettings(
                        ns = target.entry.settingsNs,
                        ops = listOf(DshSettingsOp.Unset(target.entry.settingsPath)),
                        expectedRevision = ns?.revision
                    )
                    busy = false
                    pendingRemove = null
                    res.onSuccess {
                        if (editingProvider?.entry?.provider == target.entry.provider) {
                            editingProvider = null
                        }
                        feedback = "已移除「${target.entry.displayName}」" to true
                        reload(refreshCatalog = true)
                    }.onFailure { err ->
                        feedback = (err.message ?: "移除提供方失败") to false
                    }
                }
            },
            onDismiss = { if (!busy) pendingRemove = null }
        )
    }
}

@Composable
private fun ProviderSummaryRow(
    row: ProviderRowState,
    canEdit: Boolean,
    busy: Boolean,
    onEdit: () -> Unit,
    onRemove: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = row.entry.displayName,
                    style = AntiGemDesign.typography.rowTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(row.entry.provider)
                        row.currentProtocol?.let { append(" · ").append(protocolDisplayName(it)) }
                        if (row.currentModels.isNotEmpty()) append(" · ${row.currentModels.size} 个自定义模型")
                    },
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            val (pillText, pillTone) = when {
                !row.entry.error.isNullOrBlank() -> "配置异常" to DsStatusTone.DANGER
                row.credential?.configured == true -> "已配 Key" to DsStatusTone.SUCCESS
                row.active -> "已就绪" to DsStatusTone.SUCCESS
                else -> "待配 Key" to DsStatusTone.WARNING
            }
            DsStatusPill(label = pillText, tone = pillTone)
        }

        if (!row.currentBaseUrl.isNullOrBlank()) {
            Text(
                text = "Base URL: ${row.currentBaseUrl}",
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        row.credential?.masked?.let { masked ->
            Text(
                text = "凭证: $masked${row.credential.source?.let { " ($it)" }.orEmpty()}",
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        row.entry.error?.let { err ->
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        if (canEdit || row.removable) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canEdit) {
                    DsButton(
                        text = "编辑配置",
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = DsRoundedIcons.Edit,
                        enabled = !busy,
                        onClick = onEdit
                    )
                }
                if (row.removable) {
                    DsButton(
                        text = "移除",
                        kind = DsButtonKind.DANGER,
                        leadingIcon = DsRoundedIcons.Delete,
                        enabled = !busy,
                        onClick = onRemove
                    )
                }
            }
        }
    }
}

@Composable
private fun AddProviderCard(
    backend: DshChatBackend,
    mode: AddProviderMode,
    onModeChange: (AddProviderMode) -> Unit,
    dormantCatalogRows: List<ProviderRowState>,
    takenRoutes: List<String>,
    namespaces: Map<String, DshSettingsNamespace>,
    busy: Boolean,
    onBusyChange: (Boolean) -> Unit,
    onSuccess: (String) -> Unit,
    onError: (String) -> Unit,
    onCancel: () -> Unit
) {
    val scope = rememberCoroutineScope()

    // Catalog mode state
    var selectedCatalogIdx by remember(dormantCatalogRows) { mutableStateOf(0) }
    var catalogKey by remember { mutableStateOf("") }
    var catalogBaseUrl by remember { mutableStateOf("") }
    var catalogModels by remember { mutableStateOf<List<ModelRowDraft>>(emptyList()) }

    // Custom API mode state
    var routeId by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var protocol by remember { mutableStateOf(PROTOCOL_OPENAI_CHAT) }
    var customBaseUrl by remember { mutableStateOf("") }
    var customKey by remember { mutableStateOf("") }
    var customModels by remember { mutableStateOf<List<ModelRowDraft>>(emptyList()) }
    var showCatalogPicker by remember { mutableStateOf(false) }

    DsCard {
        Text("添加模型提供方", style = AntiGemDesign.typography.rowTitle)

        if (dormantCatalogRows.isNotEmpty()) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(AddProviderMode.CATALOG, "内置厂商目录"),
                    DsSegmentOption(AddProviderMode.CUSTOM, "自定义兼容 API")
                ),
                selected = mode,
                onSelect = onModeChange,
                style = DsSlidingSelectorStyle.SUBTLE,
                modifier = Modifier.fillMaxWidth()
            )
        }

        if (mode == AddProviderMode.CATALOG && dormantCatalogRows.isNotEmpty()) {
            val selected = dormantCatalogRows.getOrNull(selectedCatalogIdx) ?: dormantCatalogRows.first()
            val ns = namespaces[selected.entry.settingsNs]

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !busy) { showCatalogPicker = true }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("选择厂商", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        "${selected.entry.displayName} (${selected.entry.provider})",
                        style = AntiGemDesign.typography.rowTitle
                    )
                }
                DsButton(
                    text = "切换厂商",
                    kind = DsButtonKind.SECONDARY,
                    enabled = !busy,
                    onClick = { showCatalogPicker = true }
                )
            }

            DsTextField(
                value = catalogKey,
                onValueChange = { catalogKey = it },
                label = "API Key",
                placeholder = "粘贴该厂商的 API Key",
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            )

            DsTextField(
                value = catalogBaseUrl,
                onValueChange = { catalogBaseUrl = it },
                label = "自定义 Base URL（可选）",
                placeholder = selected.entry.defaultBaseURL ?: "留空使用官方默认地址",
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            )

            ModelListSection(
                models = catalogModels,
                onModelsChange = { catalogModels = it },
                busy = busy,
                onDiscover = {
                    scope.launch {
                        onBusyChange(true)
                        val res = backend.discoverModels(
                            settingsNs = selected.entry.settingsNs.ifBlank { NS_PI_AI },
                            provider = selected.entry.provider,
                            baseURL = catalogBaseUrl.trim().takeIf { it.isNotBlank() },
                            apiKey = catalogKey.trim().takeIf { it.isNotBlank() }
                        )
                        onBusyChange(false)
                        res.onSuccess { list ->
                            if (list.isEmpty()) onError("端点未返回可用模型列表")
                            else catalogModels = mergeDiscoveredModels(catalogModels, list)
                        }.onFailure { err ->
                            onError(err.message ?: "拉取模型列表失败")
                        }
                    }
                }
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsButton(
                    text = if (busy) "保存中…" else "启用该厂商",
                    leadingIcon = DsRoundedIcons.Save,
                    enabled = !busy && ns != null,
                    onClick = {
                        val trimmedKey = catalogKey.trim()
                        val trimmedUrl = catalogBaseUrl.trim()
                        if (trimmedKey.isNotEmpty() && !LEGAL_API_KEY_REGEX.matches(trimmedKey)) {
                            onError("API Key 包含非法字符或引号，请重新粘贴纯密钥")
                            return@DsButton
                        }
                        if (trimmedUrl.isNotEmpty() && !isValidHttpUrl(trimmedUrl)) {
                            onError("Base URL 必须以 http:// 或 https:// 开头")
                            return@DsButton
                        }
                        val validModels = catalogModels.filter { it.id.isNotBlank() }
                        scope.launch {
                            onBusyChange(true)
                            val keyRef = deriveKeyRef(selected.entry.provider)
                            val profile = buildJsonObject {
                                if (trimmedKey.isNotEmpty()) put("apiKeyEnv", JsonPrimitive(keyRef))
                                if (trimmedUrl.isNotEmpty()) put("baseURL", JsonPrimitive(trimmedUrl))
                                if (validModels.isNotEmpty()) put("models", encodeModelRows(validModels))
                            }
                            val ops = if (selected.entry.settingsPath.isEmpty()) {
                                profile.entries.map { (k, v) -> DshSettingsOp.Set(listOf(k), v) }
                            } else {
                                listOf(DshSettingsOp.Set(selected.entry.settingsPath, profile))
                            }
                            var errMsg: String? = null
                            if (ops.isNotEmpty()) {
                                backend.mutateSettings(selected.entry.settingsNs, ops, ns?.revision)
                                    .onFailure { errMsg = it.message ?: "写入厂商配置失败" }
                            }
                            if (errMsg == null && trimmedKey.isNotEmpty()) {
                                backend.setCredential(keyRef, trimmedKey)
                                    .onFailure { errMsg = it.message ?: "保存 API Key 失败" }
                            }
                            onBusyChange(false)
                            if (errMsg != null) onError(errMsg!!)
                            else onSuccess("已启用模型提供方「${selected.entry.displayName}」")
                        }
                    }
                )
                DsButton(
                    text = "取消",
                    kind = DsButtonKind.SECONDARY,
                    enabled = !busy,
                    onClick = onCancel
                )
            }

            if (showCatalogPicker) {
                DsContentDialog(
                    onDismiss = { showCatalogPicker = false },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("选择内置模型厂商", style = MaterialTheme.typography.titleLarge)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 400.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            dormantCatalogRows.forEachIndexed { idx, candidate ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            selectedCatalogIdx = idx
                                            showCatalogPicker = false
                                        }
                                        .padding(vertical = 8.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(candidate.entry.displayName, style = AntiGemDesign.typography.rowTitle)
                                        Text(
                                            candidate.entry.provider,
                                            style = AntiGemDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (idx == selectedCatalogIdx) {
                                        Icon(
                                            imageVector = DsRoundedIcons.Check,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                        DsButton(
                            text = "关闭",
                            kind = DsButtonKind.SECONDARY,
                            onClick = { showCatalogPicker = false },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        } else {
            // Custom API route (`llm-pi-ai` -> `providers.<route>`)
            Text(
                "接入中转站、Ollama / vLLM 或任意 OpenAI / Anthropic / Gemini 兼容端点。",
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            DsTextField(
                value = routeId,
                onValueChange = { routeId = it.lowercase() },
                label = "路由 ID（必填，小写字母/数字/连字符）",
                placeholder = "例如：my-relay、ollama-local",
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            )

            DsTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = "显示名称（可选）",
                placeholder = "例如：自建中转站",
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            )

            Text("接口协议", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            DsSlidingSelector(
                options = SUPPORTED_PROTOCOLS.map { (id, label) -> DsSegmentOption(id, label) },
                selected = protocol,
                onSelect = { protocol = it },
                style = DsSlidingSelectorStyle.SUBTLE,
                modifier = Modifier.fillMaxWidth()
            )

            DsTextField(
                value = customBaseUrl,
                onValueChange = { customBaseUrl = it },
                label = "Base URL（必填）",
                placeholder = when (protocol) {
                    PROTOCOL_ANTHROPIC -> "https://api.example.com（SDK 自动拼接 /v1/messages）"
                    PROTOCOL_GEMINI -> "https://generativelanguage.googleapis.com/v1beta"
                    else -> "https://api.example.com/v1"
                },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            )

            DsTextField(
                value = customKey,
                onValueChange = { customKey = it },
                label = if (protocol == PROTOCOL_GEMINI) "API Key（Gemini 协议必填）" else "API Key（本地无鉴权可留空）",
                placeholder = "sk-...",
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            )

            ModelListSection(
                models = customModels,
                onModelsChange = { customModels = it },
                busy = busy,
                onDiscover = {
                    val trimmedUrl = customBaseUrl.trim()
                    if (!isValidHttpUrl(trimmedUrl)) {
                        onError("请先填写合法的 Base URL 再拉取模型")
                        return@ModelListSection
                    }
                    scope.launch {
                        onBusyChange(true)
                        val res = backend.discoverModels(
                            settingsNs = NS_PI_AI,
                            baseURL = trimmedUrl,
                            api = protocol,
                            apiKey = customKey.trim().takeIf { it.isNotBlank() }
                        )
                        onBusyChange(false)
                        res.onSuccess { list ->
                            if (list.isEmpty()) onError("端点未返回模型列表，可手动添加模型 ID")
                            else customModels = mergeDiscoveredModels(customModels, list)
                        }.onFailure { err ->
                            onError(err.message ?: "拉取模型失败，请检查 Base URL、协议与 Key")
                        }
                    }
                }
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsButton(
                    text = if (busy) "创建中…" else "创建自定义提供方",
                    leadingIcon = DsRoundedIcons.Save,
                    enabled = !busy,
                    onClick = {
                        val trimmedRoute = routeId.trim()
                        val trimmedUrl = customBaseUrl.trim()
                        val trimmedKey = customKey.trim()
                        val validModels = customModels.filter { it.id.isNotBlank() }
                        when {
                            !ROUTE_ID_REGEX.matches(trimmedRoute) -> {
                                onError("路由 ID 必须以小写字母开头，仅含小写字母、数字和连字符")
                                return@DsButton
                            }
                            trimmedRoute in takenRoutes -> {
                                onError("路由 ID「$trimmedRoute」已存在，请换一个名称")
                                return@DsButton
                            }
                            !isValidHttpUrl(trimmedUrl) -> {
                                onError("请填写以 http:// 或 https:// 开头的 Base URL")
                                return@DsButton
                            }
                            protocol == PROTOCOL_GEMINI && trimmedKey.isEmpty() -> {
                                onError("Google Gemini 协议必须填写 API Key")
                                return@DsButton
                            }
                            trimmedKey.isNotEmpty() && !LEGAL_API_KEY_REGEX.matches(trimmedKey) -> {
                                onError("API Key 包含非法字符或引号，请重新粘贴纯密钥")
                                return@DsButton
                            }
                            validModels.isEmpty() -> {
                                onError("请至少拉取或手动添加一个模型 ID")
                                return@DsButton
                            }
                        }
                        scope.launch {
                            onBusyChange(true)
                            val keyRef = deriveKeyRef(trimmedRoute)
                            val profile = buildJsonObject {
                                displayName.trim().takeIf { it.isNotEmpty() }?.let { put("displayName", JsonPrimitive(it)) }
                                if (trimmedKey.isNotEmpty()) put("apiKeyEnv", JsonPrimitive(keyRef))
                                put("api", JsonPrimitive(protocol))
                                put("baseURL", JsonPrimitive(trimmedUrl))
                                put("models", encodeModelRows(validModels))
                            }
                            val piAiNs = namespaces[NS_PI_AI]
                            var errMsg: String? = null
                            backend.mutateSettings(
                                ns = NS_PI_AI,
                                ops = listOf(DshSettingsOp.Set(listOf("providers", trimmedRoute), profile)),
                                expectedRevision = piAiNs?.revision
                            ).onFailure { errMsg = it.message ?: "创建自定义提供方失败" }

                            if (errMsg == null && trimmedKey.isNotEmpty()) {
                                backend.setCredential(keyRef, trimmedKey)
                                    .onFailure { errMsg = it.message ?: "提供方已创建，但保存 API Key 失败" }
                            }
                            onBusyChange(false)
                            if (errMsg != null) onError(errMsg!!)
                            else onSuccess("已创建自定义提供方「${displayName.trim().ifBlank { trimmedRoute }}」")
                        }
                    }
                )
                DsButton(
                    text = "取消",
                    kind = DsButtonKind.SECONDARY,
                    enabled = !busy,
                    onClick = onCancel
                )
            }
        }
    }
}

@Composable
private fun EditProviderCard(
    backend: DshChatBackend,
    row: ProviderRowState,
    namespace: DshSettingsNamespace,
    busy: Boolean,
    onBusyChange: (Boolean) -> Unit,
    onSuccess: (String) -> Unit,
    onError: (String) -> Unit,
    onCancel: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var apiKeyDraft by remember(row.entry.provider) { mutableStateOf("") }
    var baseUrlDraft by remember(row.entry.provider) { mutableStateOf(row.currentBaseUrl.orEmpty()) }
    var displayNameDraft by remember(row.entry.provider) { mutableStateOf(row.entry.displayName) }
    var protocolDraft by remember(row.entry.provider) { mutableStateOf(row.currentProtocol ?: PROTOCOL_OPENAI_CHAT) }
    var modelsDraft by remember(row.entry.provider) { mutableStateOf(row.currentModels) }

    DsCard {
        Text("编辑：${row.entry.displayName}", style = AntiGemDesign.typography.rowTitle)
        Text(
            "路由 ${row.entry.provider} · 命名空间 ${row.entry.settingsNs}",
            style = AntiGemDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        DsTextField(
            value = apiKeyDraft,
            onValueChange = { apiKeyDraft = it },
            label = if (row.credential?.configured == true) "更新 API Key（留空保持当前密钥）" else "API Key",
            placeholder = row.credential?.masked ?: "粘贴新的 API Key",
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )

        if (row.entry.declared) {
            DsTextField(
                value = displayNameDraft,
                onValueChange = { displayNameDraft = it },
                label = "显示名称",
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            )
            Text("接口协议", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            DsSlidingSelector(
                options = SUPPORTED_PROTOCOLS.map { (id, label) -> DsSegmentOption(id, label) },
                selected = protocolDraft,
                onSelect = { protocolDraft = it },
                style = DsSlidingSelectorStyle.SUBTLE,
                modifier = Modifier.fillMaxWidth()
            )
        }

        DsTextField(
            value = baseUrlDraft,
            onValueChange = { baseUrlDraft = it },
            label = "Base URL",
            placeholder = row.entry.defaultBaseURL ?: "留空使用默认端点",
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )

        ModelListSection(
            models = modelsDraft,
            onModelsChange = { modelsDraft = it },
            busy = busy,
            onDiscover = {
                scope.launch {
                    onBusyChange(true)
                    val res = backend.discoverModels(
                        settingsNs = row.entry.settingsNs.ifBlank { NS_PI_AI },
                        provider = row.entry.provider,
                        baseURL = baseUrlDraft.trim().takeIf { it.isNotBlank() },
                        api = if (row.entry.declared) protocolDraft else row.currentProtocol,
                        apiKey = apiKeyDraft.trim().takeIf { it.isNotBlank() }
                    )
                    onBusyChange(false)
                    res.onSuccess { list ->
                        if (list.isEmpty()) onError("端点未返回模型列表")
                        else modelsDraft = mergeDiscoveredModels(modelsDraft, list)
                    }.onFailure { err ->
                        onError(err.message ?: "拉取模型列表失败")
                    }
                }
            }
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsButton(
                text = if (busy) "保存中…" else "保存修改",
                leadingIcon = DsRoundedIcons.Save,
                enabled = !busy,
                onClick = {
                    val trimmedKey = apiKeyDraft.trim()
                    val trimmedUrl = baseUrlDraft.trim()
                    if (trimmedKey.isNotEmpty() && !LEGAL_API_KEY_REGEX.matches(trimmedKey)) {
                        onError("API Key 包含非法字符或引号，请重新粘贴纯密钥")
                        return@DsButton
                    }
                    if (trimmedUrl.isNotEmpty() && !isValidHttpUrl(trimmedUrl)) {
                        onError("Base URL 必须以 http:// 或 https:// 开头")
                        return@DsButton
                    }
                    val keyRef = row.apiKeyEnv ?: deriveKeyRef(row.entry.provider)
                    val basePath = row.entry.settingsPath
                    val ops = buildList {
                        if (trimmedKey.isNotEmpty() && row.apiKeyEnv == null) {
                            add(DshSettingsOp.Set(basePath + "apiKeyEnv", JsonPrimitive(keyRef)))
                        }
                        if (trimmedUrl != row.currentBaseUrl.orEmpty()) {
                            if (trimmedUrl.isEmpty()) add(DshSettingsOp.Unset(basePath + "baseURL"))
                            else add(DshSettingsOp.Set(basePath + "baseURL", JsonPrimitive(trimmedUrl)))
                        }
                        if (row.entry.declared) {
                            val dn = displayNameDraft.trim()
                            if (dn != row.entry.displayName) {
                                if (dn.isEmpty()) add(DshSettingsOp.Unset(basePath + "displayName"))
                                else add(DshSettingsOp.Set(basePath + "displayName", JsonPrimitive(dn)))
                            }
                            if (protocolDraft != row.currentProtocol) {
                                add(DshSettingsOp.Set(basePath + "api", JsonPrimitive(protocolDraft)))
                            }
                        }
                        val validModels = modelsDraft.filter { it.id.isNotBlank() }
                        if (validModels != row.currentModels) {
                            if (validModels.isEmpty()) add(DshSettingsOp.Unset(basePath + "models"))
                            else add(DshSettingsOp.Set(basePath + "models", encodeModelRows(validModels)))
                        }
                    }
                    scope.launch {
                        onBusyChange(true)
                        var errMsg: String? = null
                        if (ops.isNotEmpty()) {
                            backend.mutateSettings(row.entry.settingsNs, ops, namespace.revision)
                                .onFailure { errMsg = it.message ?: "保存提供方配置失败" }
                        }
                        if (errMsg == null && trimmedKey.isNotEmpty()) {
                            backend.setCredential(keyRef, trimmedKey)
                                .onFailure { errMsg = it.message ?: "更新 API Key 失败" }
                        }
                        onBusyChange(false)
                        if (errMsg != null) onError(errMsg!!)
                        else onSuccess("已更新「${row.entry.displayName}」")
                    }
                }
            )
            if (row.credential?.configured == true && row.credential.writable) {
                DsButton(
                    text = "清除 Key",
                    kind = DsButtonKind.DANGER,
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            onBusyChange(true)
                            val keyRef = row.apiKeyEnv ?: deriveKeyRef(row.entry.provider)
                            val res = backend.unsetCredential(keyRef)
                            onBusyChange(false)
                            res.onSuccess { onSuccess("已清除「${row.entry.displayName}」的 API Key") }
                                .onFailure { err -> onError(err.message ?: "清除 API Key 失败") }
                        }
                    }
                )
            }
            DsButton(
                text = "取消",
                kind = DsButtonKind.SECONDARY,
                enabled = !busy,
                onClick = onCancel
            )
        }
    }
}

@Composable
private fun ModelListSection(
    models: List<ModelRowDraft>,
    onModelsChange: (List<ModelRowDraft>) -> Unit,
    busy: Boolean,
    onDiscover: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "模型列表（${models.size}）",
                style = MaterialTheme.typography.labelLarge
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsButton(
                    text = "拉取模型",
                    kind = DsButtonKind.SECONDARY,
                    leadingIcon = DsRoundedIcons.Search,
                    enabled = !busy,
                    onClick = onDiscover
                )
                DsButton(
                    text = "手动添加",
                    kind = DsButtonKind.SECONDARY,
                    leadingIcon = DsRoundedIcons.Add,
                    enabled = !busy,
                    onClick = { onModelsChange(models + ModelRowDraft()) }
                )
            }
        }

        models.forEachIndexed { idx, row ->
            DsHairlineDivider()
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DsTextField(
                        value = row.id,
                        onValueChange = { next ->
                            onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(id = next) else m })
                        },
                        label = "模型 ID",
                        placeholder = "如 gpt-4.1 / claude-sonnet-4-6",
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.weight(1f)
                    )
                    DsButton(
                        text = "删",
                        kind = DsButtonKind.DANGER,
                        enabled = !busy,
                        onClick = { onModelsChange(models.filterIndexed { i, _ -> i != idx }) }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DsTextField(
                        value = row.name,
                        onValueChange = { next ->
                            onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(name = next) else m })
                        },
                        label = "显示名称（可选）",
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.weight(1f)
                    )
                    DsTextField(
                        value = row.contextWindow,
                        onValueChange = { next ->
                            onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(contextWindow = next) else m })
                        },
                        label = "上下文窗口",
                        placeholder = "128000",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        enabled = !busy,
                        modifier = Modifier.width(120.dp)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "支持图片输入（Vision）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    DsSwitch(
                        checked = row.supportsImages,
                        onCheckedChange = { checked ->
                            onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(supportsImages = checked) else m })
                        },
                        enabled = !busy
                    )
                }
            }
        }
    }
}

private fun mergeDiscoveredModels(
    existing: List<ModelRowDraft>,
    discovered: List<DshDiscoveredModel>
): List<ModelRowDraft> {
    val byId = LinkedHashMap<String, ModelRowDraft>()
    existing.filter { it.id.isNotBlank() }.forEach { byId[it.id] = it }
    discovered.forEach { m ->
        if (m.id !in byId) {
            byId[m.id] = ModelRowDraft(
                id = m.id,
                name = m.name.orEmpty(),
                contextWindow = m.contextWindow?.toString().orEmpty(),
                maxTokens = m.maxTokens?.toString().orEmpty(),
                supportsImages = "image" in m.inputModalities
            )
        }
    }
    return byId.values.toList()
}

private fun parseModelRows(array: JsonArray?): List<ModelRowDraft> {
    if (array == null) return emptyList()
    return array.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val inputArr = (obj["input"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        ModelRowDraft(
            id = id,
            name = obj.str("name").orEmpty(),
            contextWindow = obj.int("contextWindow")?.toString().orEmpty(),
            maxTokens = obj.int("maxTokens")?.toString().orEmpty(),
            supportsImages = "image" in inputArr
        )
    }
}

private fun encodeModelRows(models: List<ModelRowDraft>): JsonArray = buildJsonArray {
    models.filter { it.id.isNotBlank() }.forEach { m ->
        add(
            buildJsonObject {
                put("id", JsonPrimitive(m.id.trim()))
                m.name.trim().takeIf { it.isNotEmpty() }?.let { put("name", JsonPrimitive(it)) }
                m.contextWindow.trim().toIntOrNull()?.takeIf { it > 0 }?.let { put("contextWindow", JsonPrimitive(it)) }
                m.maxTokens.trim().toIntOrNull()?.takeIf { it > 0 }?.let { put("maxTokens", JsonPrimitive(it)) }
                if (m.supportsImages) {
                    put("input", buildJsonArray {
                        add(JsonPrimitive("text"))
                        add(JsonPrimitive("image"))
                    })
                }
            }
        )
    }
}

private fun JsonObject.jsonObjectAt(path: List<String>): JsonObject? {
    var cur: JsonElement = this
    for (segment in path) {
        cur = (cur as? JsonObject)?.get(segment) ?: return null
    }
    return cur as? JsonObject
}

private fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull
