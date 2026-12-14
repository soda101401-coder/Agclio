package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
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
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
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
    val context = LocalContext.current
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
            onError(context.getString(R.string.agclio_dsh_models_invalid_key))
            return
        }
        if (trimmedUrl.isNotEmpty() && !isValidHttpUrl(trimmedUrl)) {
            onError(context.getString(R.string.agclio_dsh_models_invalid_url))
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
                    .onFailure { errMsg = it.message ?: context.getString(R.string.agclio_dsh_models_write_failed) }
            }
            if (errMsg == null && trimmedKey.isNotEmpty()) {
                backend.setCredential(keyRef, trimmedKey)
                    .onFailure { errMsg = it.message ?: context.getString(R.string.agclio_dsh_models_save_key_failed) }
            }
            onBusyChange(false)
            if (errMsg != null) onError(errMsg!!)
            else onSuccess(context.getString(R.string.agclio_dsh_models_updated, row.entry.displayName))
        }
    }

    val credentialSummary = when {
        row.credential?.configured == true -> buildString {
            append(row.credential.masked?.takeIf { it.isNotBlank() } ?: stringResource(R.string.agclio_dsh_models_key_ready))
            row.credential.source?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        }
        row.active -> stringResource(R.string.agclio_dsh_models_builtin_auth)
        else -> stringResource(R.string.agclio_dsh_models_key_missing)
    }

    SettingsSubPage(
        title = stringResource(R.string.agclio_dsh_models_edit_provider_title, row.entry.displayName),
        onBack = { if (!busy) onCancel() },
        onSave = { saveChanges() },
        canSave = !busy
    ) {
        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.agclio_dsh_models_close),
                onAction = onDismissFeedback
            )
        }

        SettingsSection(title = stringResource(R.string.agclio_dsh_models_info)) {
            val infoRows = buildList {
                add(SettingsKeyValueItem(stringResource(R.string.agclio_dsh_models_route), row.entry.provider, monospace = true))
                if (row.entry.settingsNs.isNotBlank()) {
                    add(SettingsKeyValueItem(stringResource(R.string.agclio_dsh_models_namespace), row.entry.settingsNs, monospace = true))
                }
                add(SettingsKeyValueItem(stringResource(R.string.agclio_dsh_models_credential_state), credentialSummary))
                row.entry.defaultBaseURL?.takeIf { it.isNotBlank() }?.let { url ->
                    add(SettingsKeyValueItem(stringResource(R.string.agclio_dsh_models_default_endpoint), url, monospace = true))
                }
            }
            SettingsKeyValueCard(rows = infoRows)
        }

        SettingsSection(title = stringResource(R.string.agclio_dsh_models_connection)) {
            SettingsContentCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (row.entry.declared) {
                        DsTextField(
                            value = displayNameDraft,
                            onValueChange = { displayNameDraft = it },
                            label = stringResource(R.string.agclio_dsh_models_display_name_edit),
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                stringResource(R.string.agclio_dsh_models_protocol),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DsAdaptiveSlidingSelector(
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
                        label = if (row.credential?.configured == true) stringResource(R.string.agclio_dsh_models_update_key) else "API Key",
                        showDescription = stringResource(R.string.agclio_dsh_models_show_key),
                        hideDescription = stringResource(R.string.agclio_dsh_models_hide_key),
                        supportingText = if (row.credential?.configured == true) {
                            stringResource(R.string.agclio_dsh_models_keep_key)
                        } else {
                            stringResource(R.string.agclio_dsh_models_key_storage)
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    )

                    DsTextField(
                        value = baseUrlDraft,
                        onValueChange = { baseUrlDraft = it },
                        label = "Base URL",
                        placeholder = row.entry.defaultBaseURL ?: stringResource(R.string.agclio_dsh_models_default_url),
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
                        if (list.isEmpty()) onError(context.getString(R.string.agclio_dsh_models_fetch_empty))
                        else modelsDraft = mergeDiscoveredModels(modelsDraft, list)
                    }.onFailure { err ->
                        onError(err.message ?: context.getString(R.string.agclio_dsh_models_fetch_failed))
                    }
                }
            }
        )

        if (row.credential?.configured == true && row.credential.writable) {
            SettingsSection(title = stringResource(R.string.agclio_dsh_models_danger)) {
                DsDangerRow(
                    label = stringResource(R.string.agclio_dsh_models_clear_key),
                    enabled = !busy,
                    onClick = { confirmClearKey = true },
                )
            }
        }
    }

    if (confirmClearKey) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_dsh_models_clear_key_title),
            message = stringResource(R.string.agclio_dsh_models_clear_warning, row.entry.displayName),
            confirmLabel = stringResource(R.string.agclio_dsh_models_clear),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { confirmClearKey = false },
            onConfirm = {
                confirmClearKey = false
                scope.launch {
                    onBusyChange(true)
                    val keyRef = row.apiKeyEnv ?: deriveKeyRef(row.entry.provider)
                    val res = backend.unsetCredential(keyRef)
                    onBusyChange(false)
                    res.onSuccess { onSuccess(context.getString(R.string.agclio_dsh_models_cleared, row.entry.displayName)) }
                        .onFailure { err -> onError(err.message ?: context.getString(R.string.agclio_dsh_models_clear_failed)) }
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
    SettingsSection(
        title = stringResource(R.string.agclio_dsh_models_models_count, models.size),
        footer = if (models.isEmpty()) stringResource(R.string.agclio_dsh_models_default_catalog) else null
    ) {
        DsSettingsGroup(2) { idx ->
            when (idx) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.agclio_dsh_models_fetch),
                    icon = DsRoundedIcons.Download,
                    showChevron = true,
                    enabled = !busy,
                    onClick = onDiscover
                )
                else -> DsSettingsRow(
                    title = stringResource(R.string.agclio_dsh_models_add_model),
                    icon = DsRoundedIcons.Add,
                    showChevron = true,
                    enabled = !busy,
                    onClick = { onModelsChange(models + ModelRowDraft()) }
                )
            }
        }

        if (models.isNotEmpty()) {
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
                                text = row.name.ifBlank { row.id }.ifBlank { stringResource(R.string.agclio_dsh_models_model_index, idx + 1) },
                                style = AgclioDesign.typography.rowTitle,
                                modifier = Modifier.weight(1f)
                            )
                            DsIconButton(
                                icon = DsRoundedIcons.Delete,
                                label = stringResource(R.string.agclio_dsh_models_delete_model),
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
                            label = stringResource(R.string.agclio_dsh_models_model_id),
                            placeholder = "gpt-4.1",
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsTextField(
                            value = row.name,
                            onValueChange = { next ->
                                onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(name = next) else m })
                            },
                            label = stringResource(R.string.agclio_dsh_models_display_name),
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            DsTextField(
                                value = row.contextWindow,
                                onValueChange = { next ->
                                    onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(contextWindow = next) else m })
                                },
                                label = stringResource(R.string.agclio_dsh_models_context_tokens),
                                placeholder = "128000",
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth()
                            )
                            DsTextField(
                                value = row.maxTokens,
                                onValueChange = { next ->
                                    onModelsChange(models.mapIndexed { i, m -> if (i == idx) m.copy(maxTokens = next) else m })
                                },
                                label = stringResource(R.string.agclio_dsh_models_output_tokens),
                                placeholder = "8192",
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth()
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
                                stringResource(R.string.agclio_dsh_models_images),
                                modifier = Modifier.weight(1f),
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
