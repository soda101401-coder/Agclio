package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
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
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
    val context = LocalContext.current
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
            onError(context.getString(R.string.agclio_dsh_models_invalid_key))
            return
        }
        if (trimmedUrl.isNotEmpty() && !isValidHttpUrl(trimmedUrl)) {
            onError(context.getString(R.string.agclio_dsh_models_invalid_url))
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
                    .onFailure { errMsg = it.message ?: context.getString(R.string.agclio_dsh_models_write_failed) }
            }
            if (errMsg == null && trimmedKey.isNotEmpty()) {
                backend.setCredential(keyRef, trimmedKey)
                    .onFailure { errMsg = it.message ?: context.getString(R.string.agclio_dsh_models_save_key_failed) }
            }
            onBusyChange(false)
            if (errMsg != null) onError(errMsg!!)
            else onSuccess(context.getString(R.string.agclio_dsh_models_provider_enabled, selected.entry.displayName))
        }
    }

    fun submitCustom() {
        val trimmedRoute = routeId.trim()
        val trimmedUrl = customBaseUrl.trim()
        val trimmedKey = customKey.trim()
        val validModels = customModels.filter { it.id.isNotBlank() }
        when {
            !ROUTE_ID_REGEX.matches(trimmedRoute) -> {
                onError(context.getString(R.string.agclio_dsh_models_invalid_route))
                return
            }
            trimmedRoute in takenRoutes -> {
                onError(context.getString(R.string.agclio_dsh_models_route_exists, trimmedRoute))
                return
            }
            !isValidHttpUrl(trimmedUrl) -> {
                onError(context.getString(R.string.agclio_dsh_models_invalid_url))
                return
            }
            protocol == PROTOCOL_GEMINI && trimmedKey.isEmpty() -> {
                onError(context.getString(R.string.agclio_dsh_models_gemini_key))
                return
            }
            trimmedKey.isNotEmpty() && !LEGAL_API_KEY_REGEX.matches(trimmedKey) -> {
                onError(context.getString(R.string.agclio_dsh_models_invalid_key))
                return
            }
            validModels.isEmpty() -> {
                onError(context.getString(R.string.agclio_dsh_models_models_required))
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
            ).onFailure { errMsg = it.message ?: context.getString(R.string.agclio_dsh_models_create_failed) }

            if (errMsg == null && trimmedKey.isNotEmpty()) {
                backend.setCredential(keyRef, trimmedKey)
                    .onFailure { errMsg = it.message ?: context.getString(R.string.agclio_dsh_models_created_key_failed) }
            }
            onBusyChange(false)
            if (errMsg != null) onError(errMsg!!)
            else onSuccess(context.getString(R.string.agclio_dsh_models_created, displayName.trim().ifBlank { trimmedRoute }))
        }
    }

    SettingsSubPage(
        title = stringResource(R.string.agclio_dsh_models_add),
        onBack = { if (!busy) onCancel() },
        onSave = { if (isCatalogMode) submitCatalog() else submitCustom() },
        canSave = !busy && (!isCatalogMode || selectedCatalogNs != null)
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

        if (dormantCatalogRows.isNotEmpty()) {
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(AddProviderMode.CATALOG, stringResource(R.string.agclio_dsh_models_catalog)),
                    DsSegmentOption(AddProviderMode.CUSTOM, stringResource(R.string.agclio_dsh_models_custom_api))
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
            SettingsSection(title = stringResource(R.string.agclio_dsh_models_pick_catalog)) {
                DsGroupedCard {
                    DsSettingsRow(
                        title = selectedCatalog.entry.displayName,
                        subtitle = selectedCatalog.entry.provider,
                        trailingText = stringResource(R.string.agclio_dsh_models_change),
                        icon = DsRoundedIcons.Model,
                        showChevron = true,
                        enabled = !busy,
                        onClick = { showCatalogPicker = true }
                    )
                }
            }

            SettingsSection(title = stringResource(R.string.agclio_dsh_models_connection)) {
                SettingsContentCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        DsPasswordField(
                            value = catalogKey,
                            onValueChange = { catalogKey = it },
                            label = "API Key",
                            showDescription = stringResource(R.string.agclio_dsh_models_show_key),
                            hideDescription = stringResource(R.string.agclio_dsh_models_hide_key),
                            supportingText = stringResource(R.string.agclio_dsh_models_key_storage),
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )

                        DsTextField(
                            value = catalogBaseUrl,
                            onValueChange = { catalogBaseUrl = it },
                            label = stringResource(R.string.agclio_dsh_models_optional_url),
                            placeholder = selectedCatalog.entry.defaultBaseURL ?: stringResource(R.string.agclio_dsh_models_default_url),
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
                            if (list.isEmpty()) onError(context.getString(R.string.agclio_dsh_models_fetch_empty))
                            else catalogModels = mergeDiscoveredModels(catalogModels, list)
                        }.onFailure { err ->
                            onError(err.message ?: context.getString(R.string.agclio_dsh_models_fetch_failed))
                        }
                    }
                }
            )
        } else {
            SettingsSection(
                title = stringResource(R.string.agclio_dsh_models_connection),
                footer = stringResource(R.string.agclio_dsh_models_connect_guide)
            ) {
                SettingsContentCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        DsTextField(
                            value = routeId,
                            onValueChange = { routeId = it.lowercase() },
                            label = stringResource(R.string.agclio_dsh_models_route),
                            placeholder = "my-relay",
                            supportingText = stringResource(R.string.agclio_dsh_models_route_format),
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )

                        DsTextField(
                            value = displayName,
                            onValueChange = { displayName = it },
                            label = stringResource(R.string.agclio_dsh_models_display_name),
                            placeholder = stringResource(R.string.agclio_dsh_models_display_example),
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
                                selected = protocol,
                                onSelect = { protocol = it },
                                style = DsSlidingSelectorStyle.Soft,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        DsTextField(
                            value = customBaseUrl,
                            onValueChange = { customBaseUrl = it },
                            label = stringResource(R.string.agclio_dsh_models_url),
                            placeholder = when (protocol) {
                                PROTOCOL_ANTHROPIC -> "https://api.example.com"
                                PROTOCOL_GEMINI -> "https://generativelanguage.googleapis.com/v1beta"
                                else -> "https://api.example.com/v1"
                            },
                            supportingText = if (protocol == PROTOCOL_ANTHROPIC) stringResource(R.string.agclio_dsh_models_anthropic_path) else null,
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )

                        DsPasswordField(
                            value = customKey,
                            onValueChange = { customKey = it },
                            label = if (protocol == PROTOCOL_GEMINI) stringResource(R.string.agclio_dsh_models_required_key) else stringResource(R.string.agclio_dsh_models_optional_key),
                            showDescription = stringResource(R.string.agclio_dsh_models_show_key),
                            hideDescription = stringResource(R.string.agclio_dsh_models_hide_key),
                            supportingText = if (protocol == PROTOCOL_GEMINI) stringResource(R.string.agclio_dsh_models_gemini_key) else stringResource(R.string.agclio_dsh_models_key_optional_guide),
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
                        onError(context.getString(R.string.agclio_dsh_models_url_before_fetch))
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
                            if (list.isEmpty()) onError(context.getString(R.string.agclio_dsh_models_fetch_empty_manual))
                            else customModels = mergeDiscoveredModels(customModels, list)
                        }.onFailure { err ->
                            onError(err.message ?: context.getString(R.string.agclio_dsh_models_fetch_error))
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
            title = stringResource(R.string.agclio_dsh_models_pick_catalog),
            items = dormantCatalogRows.withIndex().toList(),
            onBack = { showCatalogPicker = false },
            onSelect = { indexed ->
                selectedCatalogIdx = indexed.index
                showCatalogPicker = false
            },
            itemTitle = { it.value.entry.displayName },
            itemSubtitle = { it.value.entry.provider },
            isSelected = { it.index == selectedCatalogIdx },
            searchPlaceholder = stringResource(R.string.agclio_dsh_models_search),
            emptyTitle = stringResource(R.string.agclio_dsh_models_no_matches)
        )
    }
}
