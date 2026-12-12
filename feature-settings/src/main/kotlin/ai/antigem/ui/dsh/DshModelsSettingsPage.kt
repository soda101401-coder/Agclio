package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray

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

    SettingsPageBody {
        if (!connected) {
            DshNotConnectedCard(
                backend = backend,
                subtitle = "接入和管理第三方模型提供方需要先连接本地或远程 DSH 引擎。"
            )
            return@SettingsPageBody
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
            return@SettingsPageBody
        }

        // Configured providers list
        SettingsSection(title = "已配置的模型提供方") {
            Text(
                "接入的厂商和自定义中转 API 会自动同步到聊天页顶部模型选择器，也可在“引擎与运行参数”里分配给子 Agent。",
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            if (configuredRows.isEmpty()) {
                SettingsContentCard {
                    DsHintBanner(
                        text = "当前还没有已启用的模型提供方，点击上方「添加提供方」接入 OpenAI、Anthropic、Gemini 或任意兼容中转站。",
                        icon = DsRoundedIcons.Model,
                        tone = DsStatusTone.NEUTRAL
                    )
                }
            } else {
                configuredRows.forEach { row ->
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
        if (dormantCatalogRows.isNotEmpty()) {
            SettingsSection(title = "可一键接入的内置厂商（${dormantCatalogRows.size}）") {
                DsGroupedCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            "DSH 内置支持以下主流厂商目录，填入 API Key 即可直接使用，无需手写协议与端点。",
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val preview = dormantCatalogRows.take(8).joinToString(" · ") { it.entry.displayName }
                        Text(
                            text = if (dormantCatalogRows.size > 8) "$preview 等" else preview,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    DsHairlineDivider()
                    DsSettingsRow(
                        title = "从内置目录接入",
                        icon = DsRoundedIcons.Add,
                        showChevron = true,
                        enabled = !busy,
                        onClick = {
                            editingProvider = null
                            addMode = AddProviderMode.CATALOG
                            showAddCard = true
                        },
                    )
                }
            }
        }
    }

    // Add provider dedicated subpage
    if (showAddCard) {
        SettingsSubPage(title = "添加模型提供方", onBack = { showAddCard = false }) {
            feedback?.let { (msg, ok) ->
                DsHintBanner(
                    text = msg,
                    icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                    tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                    actionLabel = "关闭",
                    onAction = { feedback = null }
                )
            }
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
    }

    // Active editor dedicated subpage
    editingProvider?.let { target ->
        val ns = namespaces[target.entry.settingsNs]
        if (ns != null) {
            SettingsSubPage(title = "配置 · ${target.entry.displayName}", onBack = { editingProvider = null }) {
                feedback?.let { (msg, ok) ->
                    DsHintBanner(
                        text = msg,
                        icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                        tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                        actionLabel = "关闭",
                        onAction = { feedback = null }
                    )
                }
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
    val stateLabel = when {
        !row.entry.error.isNullOrBlank() -> "配置异常"
        row.credential?.configured == true -> "已配 Key"
        row.active -> "已就绪"
        else -> "待配 Key"
    }
    val meta = buildString {
        append(row.entry.provider)
        row.currentProtocol?.let { append(" · ").append(protocolDisplayName(it)) }
        if (row.currentModels.isNotEmpty()) append(" · ${row.currentModels.size} 个自定义模型")
        append(" · ").append(stateLabel)
    }
    ai.antigem.ui.designsystem.DsObjectCard(
        title = row.entry.displayName,
        meta = meta,
        menuLabel = "提供方操作",
        menu = if (canEdit || row.removable) {
            {
                if (canEdit) {
                    ai.antigem.ui.designsystem.DsActionItem(
                        text = { Text("编辑配置") },
                        leadingIcon = { Icon(DsRoundedIcons.Edit, null) },
                        enabled = !busy,
                        onClick = onEdit,
                    )
                }
                if (row.removable) {
                    ai.antigem.ui.designsystem.DsActionItem(
                        text = { Text("移除") },
                        leadingIcon = { Icon(DsRoundedIcons.Delete, null) },
                        destructive = true,
                        enabled = !busy,
                        onClick = onRemove,
                    )
                }
            }
        } else null,
        footer = {
            row.currentBaseUrl?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = "Base URL: $it",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            row.credential?.masked?.let { masked ->
                Text(
                    text = "凭证: $masked${row.credential.source?.let { src -> " ($src)" }.orEmpty()}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            row.entry.error?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
    )
}
