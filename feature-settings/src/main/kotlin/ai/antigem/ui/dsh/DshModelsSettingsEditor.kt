package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshCredentialInfo
import ai.antigem.protocol.dsh.DshDiscoveredModel
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsSheetHeightCap
import ai.antigem.ui.settings.AgentSettingsDetails
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsKeyValueCard
import ai.antigem.ui.settings.SettingsKeyValueItem
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
    val supportsImages: Boolean = false,
    val nativeConfig: JsonObject? = null,
)

internal data class ProviderRowState(
    val entry: DshConfigurableProvider,
    val active: Boolean,
    val configured: Boolean,
    val removable: Boolean,
    val apiKeyEnv: String?,
    val credential: DshCredentialInfo?,
    val removableCredentialRef: String?,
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
    onCancel: () -> Unit,
    onRemove: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var apiKeyDraft by remember(row.entry.provider) { mutableStateOf("") }
    var baseUrlDraft by remember(row.entry.provider) { mutableStateOf(row.currentBaseUrl.orEmpty()) }
    var displayNameDraft by remember(row.entry.provider) { mutableStateOf(row.entry.displayName) }
    var protocolDraft by remember(row.entry.provider) { mutableStateOf(row.currentProtocol ?: PROTOCOL_OPENAI_CHAT) }
    var modelsDraft by remember(row.entry.provider) { mutableStateOf(row.currentModels) }
    var confirmClearKey by remember(row.entry.provider) { mutableStateOf(false) }
    var checkpoint by remember(row.entry.provider, namespace.revision) {
        mutableStateOf(row to namespace.revision)
    }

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
        val (saved, revision) = checkpoint
        val keyRef = saved.apiKeyEnv ?: deriveKeyRef(row.entry.provider)
        val basePath = row.entry.settingsPath
        val submitted = saved.copy(
            apiKeyEnv = if (trimmedKey.isEmpty()) saved.apiKeyEnv else keyRef,
            currentBaseUrl = trimmedUrl,
            entry = if (row.entry.declared) saved.entry.copy(displayName = displayNameDraft.trim()) else saved.entry,
            currentProtocol = if (row.entry.declared) protocolDraft else saved.currentProtocol,
            currentModels = modelsDraft.filter { it.id.isNotBlank() },
        )
        val ops = buildList {
            if (submitted.apiKeyEnv != saved.apiKeyEnv) {
                add(DshSettingsOp.Set(basePath + "apiKeyEnv", JsonPrimitive(keyRef)))
            }
            if (trimmedUrl != saved.currentBaseUrl.orEmpty()) {
                if (trimmedUrl.isEmpty()) add(DshSettingsOp.Unset(basePath + "baseURL"))
                else add(DshSettingsOp.Set(basePath + "baseURL", JsonPrimitive(trimmedUrl)))
            }
            if (row.entry.declared) {
                val dn = submitted.entry.displayName
                if (dn != saved.entry.displayName) {
                    if (dn.isEmpty()) add(DshSettingsOp.Unset(basePath + "displayName"))
                    else add(DshSettingsOp.Set(basePath + "displayName", JsonPrimitive(dn)))
                }
                if (protocolDraft != saved.currentProtocol) {
                    add(DshSettingsOp.Set(basePath + "api", JsonPrimitive(protocolDraft)))
                }
            }
            val validModels = submitted.currentModels
            if (validModels != saved.currentModels) {
                if (validModels.isEmpty()) add(DshSettingsOp.Unset(basePath + "models"))
                else add(DshSettingsOp.Set(basePath + "models", encodeModelRows(validModels)))
            }
        }
        scope.launch {
            onBusyChange(true)
            var errMsg: String? = null
            if (ops.isNotEmpty()) {
                backend.mutateSettings(row.entry.settingsNs, ops, revision)
                    .onSuccess { accepted ->
                        // Settings and credentials commit independently: do not replay accepted edits.
                        checkpoint = submitted to (accepted.revision ?: revision)
                    }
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

        // Primary user task: Connection & credentials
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
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // Models list (compact rows + modal sheet editor)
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

        // Provider metadata & raw engine namespace collapsed at bottom
        AgentSettingsDetails(
            title = stringResource(R.string.agclio_dsh_models_info),
            subtitle = credentialSummary,
            icon = DsRoundedIcons.Terminal
        ) {
            val infoRows = buildList {
                add(SettingsKeyValueItem(stringResource(R.string.agclio_dsh_models_route), row.entry.provider, monospace = true))
                add(SettingsKeyValueItem(stringResource(R.string.agclio_dsh_models_credential_state), credentialSummary))
                row.entry.defaultBaseURL?.takeIf { it.isNotBlank() }?.let { url ->
                    add(SettingsKeyValueItem(stringResource(R.string.agclio_dsh_models_default_endpoint), url, monospace = true))
                }
                if (row.entry.settingsNs.isNotBlank()) {
                    add(SettingsKeyValueItem(stringResource(R.string.agclio_dsh_models_namespace), row.entry.settingsNs, monospace = true))
                }
            }
            SettingsKeyValueCard(rows = infoRows)
        }

        val canClearKey = row.credential?.configured == true && row.credential.writable
        val canRemoveProvider = row.removable && onRemove != null
        if (canClearKey || canRemoveProvider) {
            SettingsSection(title = stringResource(R.string.agclio_dsh_models_danger)) {
                val dangerCount = (if (canClearKey) 1 else 0) + (if (canRemoveProvider) 1 else 0)
                DsSettingsGroup(dangerCount) { idx ->
                    if (canClearKey && idx == 0) {
                        DsDangerRow(
                            label = stringResource(R.string.agclio_dsh_models_clear_key),
                            enabled = !busy,
                            standalone = false,
                            onClick = { confirmClearKey = true },
                        )
                    } else if (canRemoveProvider) {
                        DsDangerRow(
                            label = stringResource(R.string.agclio_dsh_models_remove),
                            icon = DsRoundedIcons.Delete,
                            enabled = !busy,
                            standalone = false,
                            onClick = { onRemove?.invoke() },
                        )
                    }
                }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelListSection(
    models: List<ModelRowDraft>,
    onModelsChange: (List<ModelRowDraft>) -> Unit,
    busy: Boolean,
    onDiscover: () -> Unit
) {
    // Pair of (index in models, or -1 for new model) and initial draft
    var editingTarget by remember { mutableStateOf<Pair<Int, ModelRowDraft>?>(null) }
    val imageSupportLabel = stringResource(R.string.agclio_dsh_models_images)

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
                    onClick = { editingTarget = -1 to ModelRowDraft() }
                )
            }
        }

        if (models.isNotEmpty()) {
            DsSettingsGroup(models.size) { idx ->
                val row = models[idx]
                val title = row.name.ifBlank { row.id }.ifBlank {
                    stringResource(R.string.agclio_dsh_models_model_index, idx + 1)
                }
                val summary = buildList {
                    if (row.name.isNotBlank() && row.id.isNotBlank() && row.name != row.id) {
                        add(row.id)
                    }
                    row.contextWindow.trim().takeIf { it.isNotEmpty() }?.let { add("${it} ctx") }
                    row.maxTokens.trim().takeIf { it.isNotEmpty() }?.let { add("max $it") }
                    if (row.supportsImages) add(imageSupportLabel)
                }.joinToString(" · ").takeIf { it.isNotBlank() }

                DsSettingsRow(
                    title = title,
                    subtitle = summary,
                    showChevron = true,
                    enabled = !busy,
                    onClick = { editingTarget = idx to row }
                )
            }
        }
    }

    editingTarget?.let { (editIdx, initialDraft) ->
        ModelEditorBottomSheet(
            initial = initialDraft,
            isNew = editIdx < 0,
            busy = busy,
            onDismiss = { editingTarget = null },
            onSave = { updated ->
                val nextList = if (editIdx < 0) {
                    models + updated
                } else {
                    models.mapIndexed { i, m -> if (i == editIdx) updated else m }
                }
                onModelsChange(nextList)
                editingTarget = null
            },
            onDelete = if (editIdx >= 0) {
                {
                    onModelsChange(models.filterIndexed { i, _ -> i != editIdx })
                    editingTarget = null
                }
            } else null
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelEditorBottomSheet(
    initial: ModelRowDraft,
    isNew: Boolean,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (ModelRowDraft) -> Unit,
    onDelete: (() -> Unit)?
) {
    var id by remember(initial) { mutableStateOf(initial.id) }
    var name by remember(initial) { mutableStateOf(initial.name) }
    var contextWindow by remember(initial) { mutableStateOf(initial.contextWindow) }
    var maxTokens by remember(initial) { mutableStateOf(initial.maxTokens) }
    var supportsImages by remember(initial) { mutableStateOf(initial.supportsImages) }

    val sheetTitle = if (isNew) {
        stringResource(R.string.agclio_dsh_models_add_model)
    } else {
        name.ifBlank { id }.ifBlank { stringResource(R.string.agclio_dsh_models_edit) }
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.85f)
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsSheetHeader(title = sheetTitle)

            DsSheetScrollColumn(
                modifier = Modifier.weight(1f, fill = false),
                contentPadding = PaddingValues(vertical = AgclioDesign.spacing.xs),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                DsFormGroup {
                    DsFormFieldRow(
                        label = stringResource(R.string.agclio_dsh_models_model_id),
                        value = id,
                        onValueChange = { id = it },
                        placeholder = "gpt-4.1",
                        enabled = !busy
                    )
                    DsFormFieldRow(
                        label = stringResource(R.string.agclio_dsh_models_display_name),
                        value = name,
                        onValueChange = { name = it },
                        enabled = !busy
                    )
                    DsFormFieldRow(
                        label = stringResource(R.string.agclio_dsh_models_context_tokens),
                        value = contextWindow,
                        onValueChange = { contextWindow = it },
                        placeholder = "128000",
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                    DsFormFieldRow(
                        label = stringResource(R.string.agclio_dsh_models_output_tokens),
                        value = maxTokens,
                        onValueChange = { maxTokens = it },
                        placeholder = "8192",
                        enabled = !busy,
                        showDivider = false,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                }

                DsSettingsGroup(1) {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_dsh_models_images),
                        enabled = !busy,
                        onClick = { supportsImages = !supportsImages },
                        trailing = {
                            DsSwitch(
                                checked = supportsImages,
                                onCheckedChange = { supportsImages = it },
                                enabled = !busy
                            )
                        }
                    )
                }

                if (onDelete != null) {
                    DsDangerRow(
                        label = stringResource(R.string.agclio_dsh_models_delete_model),
                        icon = DsRoundedIcons.Delete,
                        enabled = !busy,
                        onClick = onDelete
                    )
                }
            }

            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = stringResource(R.string.agclio_dsh_engine_save),
                primaryEnabled = !busy && id.trim().isNotEmpty(),
                onSecondary = onDismiss,
                onPrimary = {
                    onSave(
                        initial.copy(
                            id = id.trim(),
                            name = name.trim(),
                            contextWindow = contextWindow.trim(),
                            maxTokens = maxTokens.trim(),
                            supportsImages = supportsImages
                        )
                    )
                },
                modifier = Modifier.fillMaxWidth()
            )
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

internal fun parseModelRows(array: JsonArray?): List<ModelRowDraft> =
    array.orEmpty().mapNotNull { (it as? JsonObject)?.toModelRowDraft()?.takeIf { row -> row.id.isNotBlank() } }

private fun JsonObject.toModelRowDraft() = ModelRowDraft(
    id = str("id").orEmpty(),
    name = str("name").orEmpty(),
    contextWindow = int("contextWindow")?.toString().orEmpty(),
    maxTokens = int("maxTokens")?.toString().orEmpty(),
    supportsImages = (get("input") as? JsonArray).orEmpty().any { it == JsonPrimitive("image") },
    nativeConfig = this,
)

internal fun encodeModelRows(models: List<ModelRowDraft>): JsonArray = buildJsonArray {
    models.filter { it.id.isNotBlank() }.forEach { model ->
        // A settings write replaces the entire array. Preserve native fields the form does not edit.
        val previous = model.nativeConfig?.toModelRowDraft() ?: ModelRowDraft()
        val fields = model.nativeConfig.orEmpty().toMutableMap()
        if (model.id.trim() != previous.id.trim()) fields["id"] = JsonPrimitive(model.id.trim())
        if (model.name.trim() != previous.name.trim()) {
            fields.setModelField("name", model.name.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive))
        }
        if (model.contextWindow.trim() != previous.contextWindow) {
            fields.setModelField("contextWindow", model.contextWindow.trim().toIntOrNull()?.takeIf { it > 0 }?.let(::JsonPrimitive))
        }
        if (model.maxTokens.trim() != previous.maxTokens) {
            fields.setModelField("maxTokens", model.maxTokens.trim().toIntOrNull()?.takeIf { it > 0 }?.let(::JsonPrimitive))
        }
        if (model.supportsImages != previous.supportsImages) {
            fields["input"] = buildJsonArray {
                add(JsonPrimitive("text"))
                if (model.supportsImages) add(JsonPrimitive("image"))
            }
        }
        add(JsonObject(fields))
    }
}

private fun MutableMap<String, JsonElement>.setModelField(key: String, value: JsonElement?) {
    if (value != null) put(key, value) else remove(key)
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
