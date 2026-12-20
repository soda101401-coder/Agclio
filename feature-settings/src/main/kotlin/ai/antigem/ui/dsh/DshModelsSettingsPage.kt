package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsPickerSubPage
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsTopBarActions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

private val DSH_ROUTE_ID_REGEX = Regex("^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$")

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
    val context = LocalContext.current
    val connected by backend.connected.collectAsState()
    val scope = rememberCoroutineScope()

    var loading by remember(backend, connected) { mutableStateOf(false) }
    var busy by remember(backend, connected) { mutableStateOf(false) }
    var feedback by remember(backend, connected) { mutableStateOf<Pair<String, Boolean>?>(null) }

    var namespaces by remember(backend, connected) { mutableStateOf<Map<String, DshSettingsNamespace>>(emptyMap()) }
    var snapshotRows by remember(backend, connected) { mutableStateOf<List<ProviderRowState>?>(null) }
    var editingProvider by remember(backend, connected) { mutableStateOf<ProviderRowState?>(null) }
    var showAddCard by remember(backend, connected) { mutableStateOf(false) }
    var addMode by remember { mutableStateOf(AddProviderMode.CATALOG) }
    var pendingRemove by remember(backend, connected) { mutableStateOf<ProviderRowState?>(null) }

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

                val registered = providersDef.await().getOrElse { err ->
                    feedback = (err.message ?: context.getString(R.string.agclio_dsh_models_read_failed)) to false
                    return@launch
                }
                val directory = configDef.await().getOrElse { err ->
                    feedback = (err.message ?: context.getString(R.string.agclio_dsh_models_read_failed)) to false
                    return@launch
                }
                val nsMap = settingsDef.await().getOrElse { err ->
                    feedback = (err.message ?: context.getString(R.string.agclio_dsh_models_config_failed)) to false
                    return@launch
                }.associateBy { it.ns }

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

                // The gateway accepts up to 64 credential references per request.
                val refsToDescribe = LinkedHashSet<String>()
                mergedEntries.forEach { entry ->
                    val ns = nsMap[entry.settingsNs]
                    val profileObj = ns?.value?.jsonObjectAt(entry.settingsPath)
                    val envRef = profileObj?.str("apiKeyEnv")?.takeIf { it.isNotBlank() }
                    if (envRef != null) refsToDescribe += envRef
                    else if (entry.settingsNs.isNotBlank()) refsToDescribe += deriveKeyRef(entry.provider)
                    entry.nativeAuth?.env?.forEach { if (it.isNotBlank()) refsToDescribe += it }
                }
                val creds = buildMap {
                    for (batch in refsToDescribe.chunked(64)) {
                        val result = backend.describeCredentials(batch)
                        val error = result.exceptionOrNull()
                        if (error != null) {
                            feedback = (error.message ?: context.getString(R.string.agclio_dsh_models_config_failed)) to false
                            return@launch
                        }
                        putAll(result.getOrThrow())
                    }
                }

                snapshotRows = mergedEntries.map { entry ->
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
                        removableCredentialRef = envRef?.takeIf { ref ->
                            ref == deriveKeyRef(entry.provider) && creds[ref]?.let { it.configured && it.writable } == true
                        },
                        currentBaseUrl = valueProfile?.str("baseURL"),
                        currentProtocol = valueProfile?.str("api"),
                        currentModels = parseModelRows(valueProfile?.get("models") as? JsonArray)
                    )
                }
                namespaces = nsMap
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(backend, connected) {
        if (connected) reload()
    }

    val rows = snapshotRows.orEmpty()
    val configuredRows = remember(rows) { rows.filter { it.configured || it.active } }
    val dormantCatalogRows = remember(rows) {
        rows.filter { !it.configured && !it.active && it.entry.settingsNs.isNotBlank() }
    }
    val takenRoutes = remember(rows) { rows.map { it.entry.provider } }

    if (connected && snapshotRows != null && editingProvider == null) {
        SettingsTopBarActions {
            DsTopBarExpandButton(
                expanded = showAddCard,
                onToggle = {
                    editingProvider = null
                    showAddCard = !showAddCard
                },
                contentDescription = stringResource(R.string.agclio_dsh_models_add),
                enabled = !busy
            )
        }
    }

    SettingsPageBody {
        if (!connected) {
            DshNotConnectedCard(
                backend = backend,
                subtitle = stringResource(R.string.agclio_dsh_models_needs_connection)
            )
            return@SettingsPageBody
        }

        // Top spring-expanding add provider card
        DshAddProviderExpandCard(
            expanded = showAddCard,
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
            onCancel = { showAddCard = false }
        )

        // Status summary row
        if (snapshotRows != null || loading) Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DsStatusPill(
                label = if (loading) stringResource(R.string.agclio_dsh_models_syncing) else pluralStringResource(R.plurals.agclio_dsh_models_configured_count, configuredRows.size, configuredRows.size),
                tone = when {
                    loading -> DsStatusTone.WARNING
                    configuredRows.isNotEmpty() -> DsStatusTone.SUCCESS
                    else -> DsStatusTone.NEUTRAL
                }
            )
        }

        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                actionLabel = stringResource(if (snapshotRows == null) R.string.browser_screen_reload else R.string.agclio_dsh_models_close),
                onAction = { feedback = null; if (snapshotRows == null) reload() }
            )
        }

        if (snapshotRows == null) {
            if (loading) DsLoadingRow(stringResource(R.string.agclio_dsh_models_loading))
            return@SettingsPageBody
        }

        // Configured providers list (compact DsSettingsGroup + DsSettingsRow)
        SettingsSection(
            title = stringResource(R.string.agclio_dsh_models_configured),
            footer = stringResource(R.string.agclio_dsh_models_guide)
        ) {
            if (configuredRows.isEmpty()) {
                SettingsContentCard {
                    DsEmptyState(
                        icon = DsRoundedIcons.Model,
                        title = stringResource(R.string.agclio_dsh_models_none),
                        subtitle = stringResource(R.string.agclio_dsh_models_none_detail),
                        actionLabel = stringResource(R.string.agclio_dsh_models_add),
                        onAction = {
                            editingProvider = null
                            showAddCard = true
                        },
                        kind = DsEmptyStateKind.INLINE
                    )
                }
            } else {
                DsSettingsGroup(configuredRows.size) { index ->
                    val row = configuredRows[index]
                    val canEdit = row.entry.settingsNs.isNotBlank() && namespaces.containsKey(row.entry.settingsNs)
                    ProviderSummaryRow(
                        row = row,
                        canEdit = canEdit,
                        busy = busy,
                        onEdit = {
                            showAddCard = false
                            editingProvider = row
                        }
                    )
                }
            }
        }

        // Dormant built-in providers quick overview
        if (dormantCatalogRows.isNotEmpty()) {
            val preview = dormantCatalogRows.take(8).joinToString(" · ") { it.entry.displayName }
            SettingsSection(
                title = stringResource(R.string.agclio_dsh_models_catalog_count, dormantCatalogRows.size),
            ) {
                DsGroupedCard {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_dsh_models_add_catalog),
                        subtitle = if (dormantCatalogRows.size > 8) stringResource(R.string.agclio_dsh_models_and_more, preview) else preview,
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

    // Active editor dedicated subpage
    editingProvider?.let { target ->
        val ns = namespaces[target.entry.settingsNs]
        if (ns != null) {
            EditProviderSubPage(
                backend = backend,
                row = target,
                namespace = ns,
                busy = busy,
                feedback = feedback,
                onDismissFeedback = { feedback = null },
                onBusyChange = { busy = it },
                onSuccess = { msg ->
                    editingProvider = null
                    feedback = msg to true
                    reload(refreshCatalog = true)
                },
                onError = { err -> feedback = err to false },
                onCancel = { editingProvider = null },
                onRemove = if (target.removable) { { pendingRemove = target } } else null
            )
        }
    }

    // Confirm remove dialog
    pendingRemove?.let { target ->
        DsConfirmDialog(
            title = stringResource(R.string.agclio_dsh_models_remove_title, target.entry.displayName),
            message = stringResource(
                if (target.removableCredentialRef == null) R.string.agclio_dsh_models_remove_settings_only_warning
                else R.string.agclio_dsh_models_remove_warning
            ),
            confirmLabel = stringResource(R.string.agclio_dsh_models_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            confirmEnabled = !busy,
            onConfirm = {
                scope.launch {
                    busy = true
                    val ns = namespaces[target.entry.settingsNs]
                    val credRef = target.removableCredentialRef
                    if (credRef != null) {
                        backend.unsetCredential(credRef).onFailure { err ->
                            busy = false
                            pendingRemove = null
                            feedback = (err.message ?: context.getString(R.string.agclio_dsh_models_clear_failed)) to false
                            return@launch
                        }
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
                        feedback = context.getString(R.string.agclio_dsh_models_removed, target.entry.displayName) to true
                        reload(refreshCatalog = true)
                    }.onFailure { err ->
                        feedback = (err.message ?: context.getString(R.string.agclio_dsh_models_remove_failed)) to false
                    }
                }
            },
            onDismiss = { if (!busy) pendingRemove = null }
        )
    }
}

@Composable
private fun DshAddProviderExpandCard(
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
                        Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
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
                                2 -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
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
private fun ProviderSummaryRow(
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
