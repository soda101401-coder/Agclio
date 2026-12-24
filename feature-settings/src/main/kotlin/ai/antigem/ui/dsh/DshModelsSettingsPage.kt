package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsTopBarActions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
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
    val context = LocalContext.current
    val connected by backend.connected.collectAsStateWithLifecycle()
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

    var reloadJob by remember(backend, connected) { mutableStateOf<Job?>(null) }

    fun reload(refreshCatalog: Boolean = false, priorFailure: String? = null) {
        if (!backend.connected.value) return
        reloadJob?.cancel()
        reloadJob = scope.launch {
            fun reportReadFailure(message: String) {
                feedback = (priorFailure?.let { "$it\n$message" } ?: message) to false
            }

            loading = true
            try {
                val providersDef = async { backend.listProviders() }
                val configDef = async { backend.listConfigurableProviders() }
                val settingsDef = async { backend.describeSettings() }
                if (refreshCatalog) {
                    launch { backend.refreshModelCatalog() }
                }

                val registered = providersDef.await().getOrElse { err ->
                    reportReadFailure(err.message ?: context.getString(R.string.agclio_dsh_models_read_failed))
                    return@launch
                }
                val directory = configDef.await().getOrElse { err ->
                    reportReadFailure(err.message ?: context.getString(R.string.agclio_dsh_models_read_failed))
                    return@launch
                }
                val nsMap = settingsDef.await().getOrElse { err ->
                    reportReadFailure(err.message ?: context.getString(R.string.agclio_dsh_models_config_failed))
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
                            reportReadFailure(error.message ?: context.getString(R.string.agclio_dsh_models_config_failed))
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
                    val nativeAuth = entry.nativeAuth
                    val shownCredentialRef = if (envRef != null || nativeAuth == null) effectiveRef
                        else nativeAuth.env.firstOrNull { it !in entry.baseURLEnv && creds[it]?.configured == true }
                    val cred = shownCredentialRef?.let(creds::get)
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
                        clearCredentialRef = shownCredentialRef?.takeIf {
                            // Don't extend deletion to a newly discovered provider alias.
                            it == effectiveRef && cred?.configured == true && cred.writable && cred.source == "file"
                        },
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
                if (isActive) loading = false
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
                        val message = err.message ?: context.getString(R.string.agclio_dsh_models_remove_failed)
                        if (credRef == null) {
                            feedback = message to false
                        } else {
                            editingProvider = null
                            snapshotRows = null
                            namespaces = emptyMap()
                            val partial = context.getString(R.string.agclio_dsh_models_key_cleared_remove_failed, message)
                            feedback = partial to false
                            reload(refreshCatalog = true, priorFailure = partial)
                        }
                    }
                }
            },
            onDismiss = { if (!busy) pendingRemove = null }
        )
    }
}
