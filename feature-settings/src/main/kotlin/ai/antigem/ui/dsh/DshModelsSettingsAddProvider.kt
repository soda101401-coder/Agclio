package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPickerSubPage
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

private val ROUTE_ID_REGEX = Regex("^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$")

@Composable
internal fun AddProviderCard(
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

    SettingsContentCard {
        Text("添加模型提供方", style = AgclioDesign.typography.rowTitle)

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
                        style = AgclioDesign.typography.rowTitle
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
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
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

            DsActionPair(
                secondaryLabel = "取消",
                primaryLabel = if (busy) "保存中…" else "启用该厂商",
                onSecondary = onCancel,
                secondaryEnabled = !busy,
                primaryEnabled = !busy && ns != null,
                primaryLoading = busy,
                onPrimary = {
                    val trimmedKey = catalogKey.trim()
                    val trimmedUrl = catalogBaseUrl.trim()
                    if (trimmedKey.isNotEmpty() && !LEGAL_API_KEY_REGEX.matches(trimmedKey)) {
                        onError("API Key 包含非法字符或引号，请重新粘贴纯密钥")
                        return@DsActionPair
                    }
                    if (trimmedUrl.isNotEmpty() && !isValidHttpUrl(trimmedUrl)) {
                        onError("Base URL 必须以 http:// 或 https:// 开头")
                        return@DsActionPair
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
                },
            )

            if (showCatalogPicker) {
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
        } else {
            // Custom API route (`llm-pi-ai` -> `providers.<route>`)
            Text(
                "接入中转站、Ollama / vLLM 或任意 OpenAI / Anthropic / Gemini 兼容端点。",
                style = AgclioDesign.typography.rowSubtitle,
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
                style = DsSlidingSelectorStyle.Soft,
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
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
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

            DsActionPair(
                secondaryLabel = "取消",
                primaryLabel = if (busy) "创建中…" else "创建自定义提供方",
                onSecondary = onCancel,
                secondaryEnabled = !busy,
                primaryEnabled = !busy,
                primaryLoading = busy,
                onPrimary = {
                    val trimmedRoute = routeId.trim()
                    val trimmedUrl = customBaseUrl.trim()
                    val trimmedKey = customKey.trim()
                    val validModels = customModels.filter { it.id.isNotBlank() }
                    when {
                        !ROUTE_ID_REGEX.matches(trimmedRoute) -> {
                            onError("路由 ID 必须以小写字母开头，仅含小写字母、数字和连字符")
                            return@DsActionPair
                        }
                        trimmedRoute in takenRoutes -> {
                            onError("路由 ID「$trimmedRoute」已存在，请换一个名称")
                            return@DsActionPair
                        }
                        !isValidHttpUrl(trimmedUrl) -> {
                            onError("请填写以 http:// 或 https:// 开头的 Base URL")
                            return@DsActionPair
                        }
                        protocol == PROTOCOL_GEMINI && trimmedKey.isEmpty() -> {
                            onError("Google Gemini 协议必须填写 API Key")
                            return@DsActionPair
                        }
                        trimmedKey.isNotEmpty() && !LEGAL_API_KEY_REGEX.matches(trimmedKey) -> {
                            onError("API Key 包含非法字符或引号，请重新粘贴纯密钥")
                            return@DsActionPair
                        }
                        validModels.isEmpty() -> {
                            onError("请至少拉取或手动添加一个模型 ID")
                            return@DsActionPair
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
                },
            )
        }
    }
}
