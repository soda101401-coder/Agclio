package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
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
    val context = LocalContext.current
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
                    feedback = (err.message ?: context.getString(R.string.agclio_dsh_models_read_failed)) to false
                    emptyList()
                }
                val nsMap = settingsDef.await().getOrElse { err ->
                    feedback = (err.message ?: context.getString(R.string.agclio_dsh_models_config_failed)) to false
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
                subtitle = stringResource(R.string.agclio_dsh_models_needs_connection)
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
                label = if (loading) stringResource(R.string.agclio_dsh_models_syncing) else pluralStringResource(R.plurals.agclio_dsh_models_configured_count, configuredRows.size, configuredRows.size),
                tone = when {
                    loading -> DsStatusTone.WARNING
                    configuredRows.isNotEmpty() -> DsStatusTone.SUCCESS
                    else -> DsStatusTone.NEUTRAL
                }
            )
            Spacer(Modifier.weight(1f))
            DsButton(
                text = if (showAddCard) stringResource(R.string.agclio_dsh_models_collapse) else stringResource(R.string.agclio_dsh_models_add),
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
                actionLabel = stringResource(R.string.agclio_dsh_models_close),
                onAction = { feedback = null }
            )
        }

        if (loading && rows.isEmpty()) {
            DsLoadingRow(stringResource(R.string.agclio_dsh_models_loading))
            return@SettingsPageBody
        }

        // Configured providers list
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
                        kind = DsEmptyStateKind.INLINE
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

    // Add provider dedicated subpage
    if (showAddCard) {
        AddProviderSubPage(
            backend = backend,
            mode = if (dormantCatalogRows.isEmpty()) AddProviderMode.CUSTOM else addMode,
            onModeChange = { addMode = it },
            dormantCatalogRows = dormantCatalogRows,
            takenRoutes = takenRoutes,
            namespaces = namespaces,
            busy = busy,
            feedback = feedback,
            onDismissFeedback = { feedback = null },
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
                onCancel = { editingProvider = null }
            )
        }
    }

    // Confirm remove dialog
    pendingRemove?.let { target ->
        DsConfirmDialog(
            title = stringResource(R.string.agclio_dsh_models_remove_title, target.entry.displayName),
            message = stringResource(R.string.agclio_dsh_models_remove_warning),
            confirmLabel = stringResource(R.string.agclio_dsh_models_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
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
private fun ProviderSummaryRow(
    row: ProviderRowState,
    canEdit: Boolean,
    busy: Boolean,
    onEdit: () -> Unit,
    onRemove: () -> Unit
) {
    val stateLabel = when {
        !row.entry.error.isNullOrBlank() -> stringResource(R.string.agclio_dsh_models_config_error)
        row.credential?.configured == true -> stringResource(R.string.agclio_dsh_models_key_ready)
        row.active -> stringResource(R.string.main_ui_ready)
        else -> stringResource(R.string.agclio_dsh_models_key_missing)
    }
    val modelCount = pluralStringResource(R.plurals.agclio_dsh_models_custom_count, row.currentModels.size, row.currentModels.size)
    val meta = buildString {
        append(row.entry.provider)
        row.currentProtocol?.let { append(" · ").append(protocolDisplayName(it)) }
        if (row.currentModels.isNotEmpty()) append(" · " + modelCount)
        append(" · ").append(stateLabel)
    }
    ai.antigem.ui.designsystem.DsObjectCard(
        title = row.entry.displayName,
        menuLabel = stringResource(R.string.agclio_dsh_models_actions),
        onClick = if (canEdit && !busy) onEdit else null,
        menu = if (canEdit || row.removable) {
            {
                if (canEdit) {
                    ai.antigem.ui.designsystem.DsActionItem(
                        text = { Text(stringResource(R.string.agclio_dsh_models_edit)) },
                        leadingIcon = { Icon(DsRoundedIcons.Edit, null) },
                        enabled = !busy,
                        onClick = onEdit,
                    )
                }
                if (row.removable) {
                    ai.antigem.ui.designsystem.DsActionItem(
                        text = { Text(stringResource(R.string.agclio_dsh_models_remove)) },
                        leadingIcon = { Icon(DsRoundedIcons.Delete, null) },
                        destructive = true,
                        enabled = !busy,
                        onClick = onRemove,
                    )
                }
            }
        } else null,
        footer = {
            Text(
                text = meta,
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
                    text = stringResource(R.string.agclio_dsh_models_credential_masked, masked + row.credential.source?.let { src -> " ($src)" }.orEmpty()),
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
