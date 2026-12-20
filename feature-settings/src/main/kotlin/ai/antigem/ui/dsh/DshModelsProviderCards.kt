package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.settings.SettingsPickerSubPage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

private val DSH_ROUTE_ID_REGEX = Regex("^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$")

@Composable
internal fun DshAddProviderExpandCard(
    expanded: Boolean,
    backend: DshChatBackend,
    mode: AddProviderMode,
    onModeChange: (AddProviderMode) -> Unit,
    dormantCatalogRows: List<ProviderRowState>,
    takenRoutes: List<String>,
    namespaces: Map<String, DshSettingsNamespace>,
    busy: Boolean,
    onBusyChange: (Boolean) -> Unit,
    onSuccess: (String) -> Unit,
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedCatalogIdx by remember(dormantCatalogRows) { mutableStateOf(0) }
    var catalogKey by remember { mutableStateOf("") }
    var catalogBaseUrl by remember { mutableStateOf("") }
    var catalogModels by remember { mutableStateOf<List<ModelRowDraft>>(emptyList()) }

    var routeId by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var protocol by remember { mutableStateOf(PROTOCOL_OPENAI_CHAT) }
    var customBaseUrl by remember { mutableStateOf("") }
    var customKey by remember { mutableStateOf("") }
    var customModels by remember { mutableStateOf<List<ModelRowDraft>>(emptyList()) }
    var showCatalogPicker by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }

    val isCatalogMode = mode == AddProviderMode.CATALOG && dormantCatalogRows.isNotEmpty()
    val selectedCatalog = if (isCatalogMode) {
        dormantCatalogRows.getOrNull(selectedCatalogIdx) ?: dormantCatalogRows.first()
    } else null
    val selectedCatalogNs = selectedCatalog?.let { namespaces[it.entry.settingsNs] }

    LaunchedEffect(expanded) {
        if (!expanded) {
            validationError = null
        }
    }

    fun submitCatalog() {
        val selected = selectedCatalog ?: return
        val ns = selectedCatalogNs ?: return
        val trimmedKey = catalogKey.trim()
        val trimmedUrl = catalogBaseUrl.trim()
        if (trimmedKey.isNotEmpty() && !LEGAL_API_KEY_REGEX.matches(trimmedKey)) {
            validationError = context.getString(R.string.agclio_dsh_models_invalid_key)
            return
        }
        if (trimmedUrl.isNotEmpty() && !isValidHttpUrl(trimmedUrl)) {
            validationError = context.getString(R.string.agclio_dsh_models_invalid_url)
            return
        }
        val validModels = catalogModels.filter { it.id.isNotBlank() }
        validationError = null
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
            if (errMsg != null) {
                validationError = errMsg
            } else {
                catalogKey = ""
                catalogBaseUrl = ""
                catalogModels = emptyList()
                onSuccess(context.getString(R.string.agclio_dsh_models_provider_enabled, selected.entry.displayName))
            }
        }
    }

    fun submitCustom() {
        val trimmedRoute = routeId.trim()
        val trimmedUrl = customBaseUrl.trim()
        val trimmedKey = customKey.trim()
        val validModels = customModels.filter { it.id.isNotBlank() }
        when {
            !DSH_ROUTE_ID_REGEX.matches(trimmedRoute) -> {
                validationError = context.getString(R.string.agclio_dsh_models_invalid_route)
                return
            }
            trimmedRoute in takenRoutes -> {
                validationError = context.getString(R.string.agclio_dsh_models_route_exists, trimmedRoute)
                return
            }
            !isValidHttpUrl(trimmedUrl) -> {
                validationError = context.getString(R.string.agclio_dsh_models_invalid_url)
                return
            }
            protocol == PROTOCOL_GEMINI && trimmedKey.isEmpty() -> {
                validationError = context.getString(R.string.agclio_dsh_models_gemini_key)
                return
            }
            trimmedKey.isNotEmpty() && !LEGAL_API_KEY_REGEX.matches(trimmedKey) -> {
                validationError = context.getString(R.string.agclio_dsh_models_invalid_key)
                return
            }
            validModels.isEmpty() -> {
                validationError = context.getString(R.string.agclio_dsh_models_models_required)
                return
            }
        }
        validationError = null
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
            if (errMsg != null) {
                validationError = errMsg
            } else {
                val createdLabel = displayName.trim().ifBlank { trimmedRoute }
                routeId = ""
                displayName = ""
                customBaseUrl = ""
                customKey = ""
                customModels = emptyList()
                onSuccess(context.getString(R.string.agclio_dsh_models_created, createdLabel))
            }
        }
    }

    DsTopBarExpandCard(
        expanded = expanded,
        title = stringResource(R.string.agclio_dsh_models_add),
        label = "dsh_models_add_card"
    ) {
        validationError?.let { msg ->
            DsHintBanner(
                text = msg,
                icon = DsRoundedIcons.Warning,
                tone = DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.agclio_dsh_models_close),
                onAction = { validationError = null }
            )
        }

        if (dormantCatalogRows.isNotEmpty()) {
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(AddProviderMode.CATALOG, stringResource(R.string.agclio_dsh_models_catalog)),
                    DsSegmentOption(AddProviderMode.CUSTOM, stringResource(R.string.agclio_dsh_models_custom_api))
                ),
                selected = mode,
                onSelect = {
                    validationError = null
                    onModeChange(it)
                },
                style = DsSlidingSelectorStyle.HighContrast,
                enabled = !busy,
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
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                if (catalogActive && selectedCatalog != null) {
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

                    DsSettingsGroup(2) { index ->
                        Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                            if (index == 0) {
                                DsPasswordField(
                                    value = catalogKey,
                                    onValueChange = {
                                        catalogKey = it
                                        validationError = null
                                    },
                                    label = "API Key",
                                    showDescription = stringResource(R.string.agclio_dsh_models_show_key),
                                    hideDescription = stringResource(R.string.agclio_dsh_models_hide_key),
                                    supportingText = stringResource(R.string.agclio_dsh_models_key_storage),
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                DsTextField(
                                    value = catalogBaseUrl,
                                    onValueChange = {
                                        catalogBaseUrl = it
                                        validationError = null
                                    },
                                    label = stringResource(R.string.agclio_dsh_models_optional_url),
                                    placeholder = selectedCatalog.entry.defaultBaseURL ?: stringResource(R.string.agclio_dsh_models_default_url),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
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
                                    if (list.isEmpty()) validationError = context.getString(R.string.agclio_dsh_models_fetch_empty)
                                    else catalogModels = mergeDiscoveredModels(catalogModels, list)
                                }.onFailure { err ->
                                    validationError = err.message ?: context.getString(R.string.agclio_dsh_models_fetch_failed)
                                }
                            }
                        }
                    )
                } else {
                    DsSettingsGroup(5) { index ->
                        when (index) {
                            2 -> DsOptionRow(
                                title = stringResource(R.string.agclio_dsh_models_protocol),
                                options = SUPPORTED_PROTOCOLS.map { (id, label) -> DsSegmentOption(id, label) },
                                selected = protocol,
                                onSelect = { protocol = it },
                                enabled = !busy
                            )
                            else -> Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                                when (index) {
                                    0 -> DsTextField(
                                        value = routeId,
                                        onValueChange = {
                                            routeId = it.lowercase()
                                            validationError = null
                                        },
                                        label = stringResource(R.string.agclio_dsh_models_route),
                                        placeholder = "my-relay",
                                        supportingText = stringResource(R.string.agclio_dsh_models_route_format),
                                        singleLine = true,
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    1 -> DsTextField(
                                        value = displayName,
                                        onValueChange = { displayName = it },
                                        label = stringResource(R.string.agclio_dsh_models_display_name),
                                        placeholder = stringResource(R.string.agclio_dsh_models_display_example),
                                        singleLine = true,
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    3 -> DsTextField(
                                        value = customBaseUrl,
                                        onValueChange = {
                                            customBaseUrl = it
                                            validationError = null
                                        },
                                        label = stringResource(R.string.agclio_dsh_models_url),
                                        placeholder = when (protocol) {
                                            PROTOCOL_ANTHROPIC -> "https://api.example.com"
                                            PROTOCOL_GEMINI -> "https://generativelanguage.googleapis.com/v1beta"
                                            else -> "https://api.example.com/v1"
                                        },
                                        supportingText = if (protocol == PROTOCOL_ANTHROPIC) stringResource(R.string.agclio_dsh_models_anthropic_path) else null,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                        singleLine = true,
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    else -> DsPasswordField(
                                        value = customKey,
                                        onValueChange = {
                                            customKey = it
                                            validationError = null
                                        },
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
                    }

                    ModelListSection(
                        models = customModels,
                        onModelsChange = { customModels = it },
                        busy = busy,
                        onDiscover = {
                            val trimmedUrl = customBaseUrl.trim()
                            if (!isValidHttpUrl(trimmedUrl)) {
                                validationError = context.getString(R.string.agclio_dsh_models_url_before_fetch)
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
                                    if (list.isEmpty()) validationError = context.getString(R.string.agclio_dsh_models_fetch_empty_manual)
                                    else customModels = mergeDiscoveredModels(customModels, list)
                                }.onFailure { err ->
                                    validationError = err.message ?: context.getString(R.string.agclio_dsh_models_fetch_error)
                                }
                            }
                        }
                    )
                }
            }
        }

        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = stringResource(R.string.claude_providers_page_save),
            onSecondary = { if (!busy) onCancel() },
            secondaryEnabled = !busy,
            primaryEnabled = !busy && (!isCatalogMode || selectedCatalogNs != null),
            primaryLoading = busy,
            onPrimary = { if (isCatalogMode) submitCatalog() else submitCustom() }
        )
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

@Composable
internal fun ProviderSummaryRow(
    row: ProviderRowState,
    canEdit: Boolean,
    busy: Boolean,
    onEdit: () -> Unit
) {
    val stateLabel = when {
        !row.entry.error.isNullOrBlank() -> stringResource(R.string.agclio_dsh_models_config_error)
        row.credential?.configured == true -> stringResource(R.string.agclio_dsh_models_key_ready)
        row.active -> stringResource(R.string.main_ui_ready)
        else -> stringResource(R.string.agclio_dsh_models_key_missing)
    }
    val modelCount = if (row.currentModels.isNotEmpty()) {
        pluralStringResource(R.plurals.agclio_dsh_models_custom_count, row.currentModels.size, row.currentModels.size)
    } else null
    val subtitle = row.entry.error?.takeIf { it.isNotBlank() } ?: buildList {
        add(row.entry.provider)
        row.currentProtocol?.let { add(protocolDisplayName(it)) }
        modelCount?.let { add(it) }
    }.joinToString(" · ")

    DsSettingsRow(
        title = row.entry.displayName,
        subtitle = subtitle,
        trailingText = stateLabel,
        showChevron = canEdit,
        destructive = !row.entry.error.isNullOrBlank(),
        enabled = !busy,
        onClick = if (canEdit && !busy) onEdit else null
    )
}
