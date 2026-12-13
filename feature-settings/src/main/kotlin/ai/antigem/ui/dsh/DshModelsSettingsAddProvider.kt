package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPickerSubPage
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import ai.antigem.ui.designsystem.DsSegmentedContent

private val ROUTE_ID_REGEX = Regex("^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$")

@Composable
internal fun AddProviderSubPage(
    backend: DshChatBackend,
    mode: AddProviderMode,
    onModeChange: (AddProviderMode) -> Unit,
    dormantCatalogRows: List<ProviderRowState>,
    takenRoutes: List<String>,
    namespaces: Map<String, DshSettingsNamespace>,
    busy: Boolean,
    feedback: Pair<String, Boolean>?,
    onDismissFeedback: () -> Unit,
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

    val isCatalogMode = mode == AddProviderMode.CATALOG && dormantCatalogRows.isNotEmpty()
    val selectedCatalog = if (isCatalogMode) {
        dormantCatalogRows.getOrNull(selectedCatalogIdx) ?: dormantCatalogRows.first()
    } else null
    val selectedCatalogNs = selectedCatalog?.let { namespaces[it.entry.settingsNs] }

    fun submitCatalog() {
        val selected = selectedCatalog ?: return
        val ns = selectedCatalogNs ?: return
        val trimmedKey = catalogKey.trim()
        val trimmedUrl = catalogBaseUrl.trim()
        if (trimmedKey.isNotEmpty() && !LEGAL_API_KEY_REGEX.matches(trimmedKey)) {
            onError("API Key 包含非法字符或引号，请重新粘贴纯密钥")
            return
        }
        if (trimmedUrl.isNotEmpty() && !isValidHttpUrl(trimmedUrl)) {
            onError("Base URL 必须以 http:// 或 https:// 开头")
            return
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
                backend.mutateSettings(selected.entry.settingsNs, ops, ns.revision)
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

    fun submitCustom() {
        val trimmedRoute = routeId.trim()
        val trimmedUrl = customBaseUrl.trim()
        val trimmedKey = customKey.trim()
        val validModels = customModels.filter { it.id.isNotBlank() }
        when {
            !ROUTE_ID_REGEX.matches(trimmedRoute) -> {
                onError("路由 ID 必须以小写字母开头，仅含小写字母、数字和连字符")
                return
            }
            trimmedRoute in takenRoutes -> {
                onError("路由 ID「$trimmedRoute」已存在，请换一个名称")
                return
            }
            !isValidHttpUrl(trimmedUrl) -> {
                onError("请填写以 http:// 或 https:// 开头的 Base URL")
                return
            }
            protocol == PROTOCOL_GEMINI && trimmedKey.isEmpty() -> {
                onError("Google Gemini 协议必须填写 API Key")
                return
            }
            trimmedKey.isNotEmpty() && !LEGAL_API_KEY_REGEX.matches(trimmedKey) -> {
                onError("API Key 包含非法字符或引号，请重新粘贴纯密钥")
                return
            }
            validModels.isEmpty() -> {
                onError("请至少拉取或手动添加一个模型 ID")
                return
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

    SettingsSubPage(
        title = "添加模型提供方",
        onBack = { if (!busy) onCancel() },
        onSave = { if (isCatalogMode) submitCatalog() else submitCustom() },
        canSave = !busy && (!isCatalogMode || selectedCatalogNs != null)
    ) {
        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                actionLabel = "关闭",
                onAction = onDismissFeedback
            )
        }

        if (dormantCatalogRows.isNotEmpty()) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(AddProviderMode.CATALOG, "内置厂商目录"),
                    DsSegmentOption(AddProviderMode.CUSTOM, "自定义兼容 API")
                ),
                selected = mode,
                onSelect = onModeChange,
                style = DsSlidingSelectorStyle.Soft,
                modifier = Modifier.fillMaxWidth()
            )
        }

        DsSegmentedContent(
            selected = isCatalogMode && selectedCatalog != null,
            indexOf = { if (it) 0 else 1 },
            modifier = Modifier.fillMaxWidth(),
            label = "dsh_add_provider_mode"
        ) { catalogActive ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
        if (catalogActive && selectedCatalog != null) {
            SettingsSection(title = "选择内置厂商") {
                DsGroupedCard {
                    DsSettingsRow(
                        title = selectedCatalog.entry.displayName,
                        subtitle = selectedCatalog.entry.provider,
                        trailingText = "切换",
                        icon = DsRoundedIcons.Model,
                        showChevron = true,
                        enabled = !busy,
                        onClick = { showCatalogPicker = true }
                    )
                }
            }

            SettingsSection(title = "连接与鉴权") {
                SettingsContentCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        DsPasswordField(
                            value = catalogKey,
                            onValueChange = { catalogKey = it },
                            label = "API Key",
                            showDescription = "显示密钥",
                            hideDescription = "隐藏密钥",
                            supportingText = "粘贴该厂商的 API Key，将写入本机安全存储",
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )

                        DsTextField(
                            value = catalogBaseUrl,
                            onValueChange = { catalogBaseUrl = it },
                            label = "自定义 Base URL（可选）",
                            placeholder = selectedCatalog.entry.defaultBaseURL ?: "留空使用官方默认地址",
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            ModelListSection(
                models = catalogModels,
                onModelsChange = { catalogModels = it },
                busy = busy,
                onDiscover = {
                    scope.launch {
                        onBusyChange(true)
                        val res = backend.discoverModels(
                            settingsNs = selectedCatalog.entry.settingsNs.ifBlank { NS_PI_AI },
                            provider = selectedCatalog.entry.provider,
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
        } else {
            SettingsSection(
                title = "连接与鉴权",
                footer = "接入中转站、Ollama / vLLM 或任意 OpenAI / Anthropic / Gemini 兼容端点。"
            ) {
                SettingsContentCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                "接口协议",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DsSlidingSelector(
                                options = SUPPORTED_PROTOCOLS.map { (id, label) -> DsSegmentOption(id, label) },
                                selected = protocol,
                                onSelect = { protocol = it },
                                style = DsSlidingSelectorStyle.Soft,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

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

                        DsPasswordField(
                            value = customKey,
                            onValueChange = { customKey = it },
                            label = if (protocol == PROTOCOL_GEMINI) "API Key（必填）" else "API Key（可选）",
                            showDescription = "显示密钥",
                            hideDescription = "隐藏密钥",
                            supportingText = if (protocol == PROTOCOL_GEMINI) "Google Gemini 协议必须填写 API Key" else "本地无鉴权端点可留空",
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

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
        }
            }
        }
    }

    if (showCatalogPicker && dormantCatalogRows.isNotEmpty()) {
        SettingsPickerSubPage(
            title = "选择内置模型厂商",
            items = dormantCatalogRows.withIndex().toList(),
            onBack = { showCatalogPicker = false },
            onSelect = { indexed ->
                selectedCatalogIdx = indexed.index
                showCatalogPicker = false
            },
            itemTitle = { it.value.entry.displayName },
            itemSubtitle = { it.value.entry.provider },
            isSelected = { it.index == selectedCatalogIdx },
            searchPlaceholder = "搜索模型厂商",
            emptyTitle = "没有匹配的模型厂商"
        )
    }
}
