package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshCredentialInfo
import ai.antigem.protocol.dsh.DshDiscoveredModel
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsKeyValueCard
import ai.antigem.ui.settings.SettingsKeyValueItem
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSubPage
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

internal const val NS_PI_AI = "llm-pi-ai"
internal const val PROTOCOL_OPENAI_CHAT = "openai-completions"
private const val PROTOCOL_OPENAI_RESPONSES = "openai-responses"
internal const val PROTOCOL_ANTHROPIC = "anthropic-messages"
internal const val PROTOCOL_GEMINI = "google-generative-ai"

internal val SUPPORTED_PROTOCOLS: List<Pair<String, String>> = listOf(
    PROTOCOL_OPENAI_CHAT to "OpenAI Chat",
    PROTOCOL_OPENAI_RESPONSES to "OpenAI Responses",
    PROTOCOL_ANTHROPIC to "Anthropic",
    PROTOCOL_GEMINI to "Gemini"
)

internal val LEGAL_API_KEY_REGEX = Regex("""^[\x21-\x7E]+$""")

internal fun deriveKeyRef(provider: String): String =
    "${provider.uppercase().replace(Regex("[^A-Z0-9]+"), "_")}_API_KEY"

internal fun protocolDisplayName(protocol: String): String =
    SUPPORTED_PROTOCOLS.firstOrNull { it.first == protocol }?.second ?: protocol

internal fun isValidHttpUrl(value: String): Boolean {
    val trimmed = value.trim()
    return trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)
}

internal data class ModelRowDraft(
    val id: String = "",
    val name: String = "",
    val contextWindow: String = "",
    val maxTokens: String = "",
    val supportsImages: Boolean = false
)

internal data class ProviderRowState(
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

internal enum class AddProviderMode { CATALOG, CUSTOM }

@Composable
internal fun EditProviderSubPage(
    backend: DshChatBackend,
    row: ProviderRowState,
    namespace: DshSettingsNamespace,
    busy: Boolean,
    feedback: Pair<String, Boolean>?,
    onDismissFeedback: () -> Unit,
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
    var confirmClearKey by remember(row.entry.provider) { mutableStateOf(false) }

    fun saveChanges() {
        val trimmedKey = apiKeyDraft.trim()
        val trimmedUrl = baseUrlDraft.trim()
        if (trimmedKey.isNotEmpty() && !LEGAL_API_KEY_REGEX.matches(trimmedKey)) {
            onError("API Key 包含非法字符或引号，请重新粘贴纯密钥")
            return
        }
        if (trimmedUrl.isNotEmpty() && !isValidHttpUrl(trimmedUrl)) {
            onError("Base URL 必须以 http:// 或 https:// 开头")
            return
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

    val credentialSummary = when {
        row.credential?.configured == true -> buildString {
            append(row.credential.masked?.takeIf { it.isNotBlank() } ?: "已配置")
            row.credential.source?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        }
        row.active -> "已就绪（内置/登录鉴权）"
        else -> "未配置"
    }

    SettingsSubPage(
        title = "配置 · ${row.entry.displayName}",
        onBack = { if (!busy) onCancel() },
        onSave = { saveChanges() },
        canSave = !busy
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

        SettingsSection(title = "提供方信息") {
            val infoRows = buildList {
                add(SettingsKeyValueItem("路由 ID", row.entry.provider, monospace = true))
                if (row.entry.settingsNs.isNotBlank()) {
                    add(SettingsKeyValueItem("配置命名空间", row.entry.settingsNs, monospace = true))
                }
                add(SettingsKeyValueItem("凭证状态", credentialSummary))
                row.entry.defaultBaseURL?.takeIf { it.isNotBlank() }?.let { url ->
                    add(SettingsKeyValueItem("默认端点", url, monospace = true))
                }
            }
            SettingsKeyValueCard(rows = infoRows)
        }

        SettingsSection(title = "连接与鉴权") {
            SettingsContentCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (row.entry.declared) {
                        DsTextField(
                            value = displayNameDraft,
                            onValueChange = { displayNameDraft = it },
                            label = "显示名称",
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
                                selected = protocolDraft,
                                onSelect = { protocolDraft = it },
                                style = DsSlidingSelectorStyle.Soft,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    DsPasswordField(
                        value = apiKeyDraft,
                        onValueChange = { apiKeyDraft = it },
                        label = if (row.credential?.configured == true) "更新 API Key" else "API Key",
                        showDescription = "显示密钥",
                        hideDescription = "隐藏密钥",
                        supportingText = if (row.credential?.configured == true) {
                            "留空保持当前密钥（${row.credential.masked ?: "已保存"}）"
                        } else {
                            "粘贴新的 API Key，将写入本机安全存储"
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    )

                    DsTextField(
                        value = baseUrlDraft,
                        onValueChange = { baseUrlDraft = it },
                        label = "Base URL",
                        placeholder = row.entry.defaultBaseURL ?: "留空使用默认端点",
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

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

        if (row.credential?.configured == true && row.credential.writable) {
            SettingsSection(title = "危险操作") {
                DsDangerRow(
                    label = "清除 API Key",
                    detail = "需确认",
                    enabled = !busy,
                    onClick = { confirmClearKey = true },
                )
            }
        }
    }

    if (confirmClearKey) {
        DsConfirmDialog(
            title = "清除 API Key？",
            message = "将从本机安全存储中移除「${row.entry.displayName}」的 API Key。",
            confirmLabel = "清除",
            dismissLabel = "取消",
            destructive = true,
            onDismiss = { confirmClearKey = false },
            onConfirm = {
                confirmClearKey = false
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
}

@Composable
internal fun ModelListSection(
    models: List<ModelRowDraft>,
    onModelsChange: (List<ModelRowDraft>) -> Unit,
    busy: Boolean,
    onDiscover: () -> Unit
) {
    SettingsSection(title = "模型列表（${models.size}）") {
        DsSettingsGroup(2) { idx ->
            when (idx) {
                0 -> DsSettingsRow(
                    title = "拉取模型列表",
                    subtitle = "从当前端点自动探测可用模型",
                    icon = DsRoundedIcons.Download,
                    showChevron = true,
                    enabled = !busy,
                    onClick = onDiscover
                )
                else -> DsSettingsRow(
                    title = "手动添加模型",
                    subtitle = "新增自定义模型 ID、上下文窗口与输出上限",
                    icon = DsRoundedIcons.Add,
                    showChevron = true,
                    enabled = !busy,
                    onClick = { onModelsChange(models + ModelRowDraft()) }
                )
            }
        }

        if (models.isEmpty()) {
            Text(
                text = "暂未添加自定义模型；留空时将使用该提供方的默认模型目录。",
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        } else {
            models.forEachIndexed { idx, row ->
                SettingsContentCard {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = row.name.ifBlank { row.id }.ifBlank { "模型 #${idx + 1}" },
                                style = AgclioDesign.typography.rowTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            DsIconButton(
                                icon = DsRoundedIcons.Delete,
                                label = "删除模型",
                                tint = MaterialTheme.colorScheme.error,
                                enabled = !busy,
                                onClick = { onModelsChange(models.filterIndexed { i, _ -> i != idx }) },
                            )
                        }
                        DsTextField(
                            value = row.id,
                            onValueChange = { next ->
                                onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(id = next) else m })
                            },
                            label = "模型 ID",
                            placeholder = "如 gpt-4.1 / claude-sonnet-4-6",
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsTextField(
                            value = row.name,
                            onValueChange = { next ->
                                onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(name = next) else m })
                            },
                            label = "显示名称（可选）",
                            placeholder = "在模型选择器中展示的名称",
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            DsTextField(
                                value = row.contextWindow,
                                onValueChange = { next ->
                                    onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(contextWindow = next) else m })
                                },
                                label = "上下文窗口",
                                placeholder = "如 128000",
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                enabled = !busy,
                                modifier = Modifier.weight(1f)
                            )
                            DsTextField(
                                value = row.maxTokens,
                                onValueChange = { next ->
                                    onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(maxTokens = next) else m })
                                },
                                label = "最大输出 Tokens",
                                placeholder = "可选，如 8192",
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                enabled = !busy,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        DsHairlineDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !busy) {
                                    onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(supportsImages = !row.supportsImages) else m })
                                }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "支持图片输入（Vision）",
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurface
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
    }
}

internal fun mergeDiscoveredModels(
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

internal fun parseModelRows(array: JsonArray?): List<ModelRowDraft> {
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

internal fun encodeModelRows(models: List<ModelRowDraft>): JsonArray = buildJsonArray {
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

internal fun JsonObject.jsonObjectAt(path: List<String>): JsonObject? {
    var cur: JsonElement = this
    for (segment in path) {
        cur = (cur as? JsonObject)?.get(segment) ?: return null
    }
    return cur as? JsonObject
}

internal fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull
