package com.agclio.ui.settings.marketplace

import com.agclio.core.resources.R
import com.agclio.data.agent.extensions.SharedMcpDefinition
import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.SharedMcpSnapshot
import com.agclio.data.agent.extensions.marketplace.McpPlazaCatalog
import com.agclio.data.agent.extensions.marketplace.McpPlazaClient
import com.agclio.data.agent.extensions.marketplace.McpPlazaPreset
import com.agclio.data.agent.extensions.marketplace.McpRegistryEntry
import com.agclio.data.agent.extensions.marketplace.McpRegistryRemote
import com.agclio.data.agent.extensions.marketplace.SkillsDirectoryItem
import com.agclio.data.agent.extensions.marketplace.SkillsPlazaClient
import com.agclio.data.skills.AgentSkillsClient
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsKeyValueItem
import com.agclio.ui.designsystem.DsLoadingState
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.settings.SharedMcpActivationSheet
import com.agclio.ui.settings.hasUnconfirmedTargets
import com.agclio.ui.settings.receiptSummary
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class McpPlazaSource { CURATED, REGISTRY, MODELSCOPE }
internal enum class McpAttrFilter { ALL, FREE, CN, GLOBAL }
internal enum class SkillsPlazaSource { CURATED, TRENDING }
internal enum class SkillsRegionFilter { ALL, CN, OFFICIAL }

/** Dedicated MCP discovery stream hosted inside the MCP settings page. */
@Composable
internal fun McpDiscoveryContent(
    mcpManager: SharedMcpManager,
    skillsTarget: AgentSkillsClient.Target,
    query: String,
    searchTrigger: Int,
    mcpSource: McpPlazaSource,
    mcpAttr: McpAttrFilter,
    mcpCategory: String?,
    onResetFilters: () -> Unit,
    onNavigateToInstalled: () -> Unit,
    onBusyChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var activeDetail by remember { mutableStateOf<PlazaItemDetailSpec?>(null) }
    var pendingMcp by remember(mcpManager, skillsTarget) { mutableStateOf<SharedMcpDefinition?>(null) }
    var mcpSnapshot by remember { mutableStateOf<SharedMcpSnapshot?>(null) }
    val savedKeyGroups = remember { mutableStateMapOf<String, String>() }
    var openKeyCardId by remember { mutableStateOf<String?>(null) }
    val busyKeys = remember { mutableStateMapOf<String, Boolean>() }
    val mutationInFlight = busyKeys.values.any { it }
    SideEffect { onBusyChanged(mutationInFlight) }
    DisposableEffect(Unit) { onDispose { onBusyChanged(false) } }

    val catalogQuery = query.trim()
    var registryEntries by remember(catalogQuery) { mutableStateOf<List<McpRegistryEntry>>(emptyList()) }
    var registryNextCursor by remember(catalogQuery) { mutableStateOf<String?>(null) }
    var registryLoading by remember(catalogQuery) { mutableStateOf(false) }
    var registryError by remember(catalogQuery) { mutableStateOf<String?>(null) }
    var registryLoadedOnce by remember(catalogQuery) { mutableStateOf(false) }

    var modelScopeEntries by remember(catalogQuery) { mutableStateOf<List<McpRegistryEntry>>(emptyList()) }
    var modelScopeLoading by remember(catalogQuery) { mutableStateOf(false) }
    var modelScopeError by remember(catalogQuery) { mutableStateOf<String?>(null) }
    var modelScopeLoadedOnce by remember(catalogQuery) { mutableStateOf(false) }

    suspend fun refreshMcpSnapshot() {
        runCatching { mcpManager.snapshot() }.onSuccess { mcpSnapshot = it }
    }

    LaunchedEffect(mcpManager, skillsTarget) { refreshMcpSnapshot() }

    suspend fun loadRegistry(reset: Boolean) {
        if (registryLoading) return
        val q = query.trim()
        if (q.isNotEmpty() && q.length < 3) {
            registryError = null
            return
        }
        registryLoading = true
        try {
            registryError = null
            McpPlazaClient.searchOfficialRegistry(
                query = q,
                limit = 30,
                cursor = if (reset) null else registryNextCursor,
                remoteOnly = true,
            ).onSuccess { page ->
                registryEntries = if (reset) page.entries else registryEntries + page.entries
                registryNextCursor = page.nextCursor
                registryLoadedOnce = true
            }.onFailure { err ->
                if (err is CancellationException) throw err
                registryError = err.message ?: context.getString(R.string.ext_plaza_empty_results)
            }
        } finally {
            registryLoading = false
        }
    }

    suspend fun loadModelScope() {
        if (modelScopeLoading) return
        modelScopeLoading = true
        try {
            modelScopeError = null
            McpPlazaClient.fetchModelScopeDirectory(page = 1, pageSize = 30, query = query.trim())
                .onSuccess {
                    modelScopeEntries = it
                    modelScopeLoadedOnce = true
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    modelScopeError = err.message ?: context.getString(R.string.ext_plaza_empty_results)
                }
        } finally {
            modelScopeLoading = false
        }
    }

    LaunchedEffect(mcpSource, query) {
        when (mcpSource) {
            McpPlazaSource.REGISTRY -> {
                if (query.isNotBlank()) delay(350)
                if ((query.trim().isEmpty() && !registryLoadedOnce) || query.trim().length >= 3) {
                    loadRegistry(reset = true)
                }
            }
            McpPlazaSource.MODELSCOPE -> {
                if (query.isNotBlank()) delay(350)
                if (!modelScopeLoadedOnce || query.isNotBlank()) loadModelScope()
            }
            McpPlazaSource.CURATED -> Unit
        }
    }

    LaunchedEffect(searchTrigger) {
        if (searchTrigger <= 0) return@LaunchedEffect
        when (mcpSource) {
            McpPlazaSource.REGISTRY -> loadRegistry(reset = true)
            McpPlazaSource.MODELSCOPE -> loadModelScope()
            McpPlazaSource.CURATED -> Unit
        }
    }

    val existingUrls = remember(mcpSnapshot) {
        mcpSnapshot?.definitions?.mapNotNull { it.url.trim().trimEnd('/').takeIf(String::isNotEmpty) }?.toSet().orEmpty()
    }
    val existingNames = remember(mcpSnapshot) {
        mcpSnapshot?.definitions?.map { it.name.lowercase() }?.toSet().orEmpty()
    }

    fun requestMcpActivation(definition: SharedMcpDefinition) {
        activeDetail = null
        pendingMcp = definition
    }

    fun installMcpPreset(preset: McpPlazaPreset, apiKey: String?) {
        if (pendingMcp != null) return
        try {
            checkPlazaOrigin(context, skillsTarget)
            val definition = McpPlazaCatalog.buildDefinition(preset, apiKey)
            if (!apiKey.isNullOrBlank() && preset.sharedKeyGroup.isNotBlank()) {
                savedKeyGroups[preset.sharedKeyGroup] = apiKey.trim()
            }
            requestMcpActivation(definition)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
        }
    }

    fun installRegistryRemote(entry: McpRegistryEntry, urlOverride: String?, headerValues: Map<String, String>) {
        if (pendingMcp != null) return
        try {
            checkPlazaOrigin(context, skillsTarget)
            val baseRemote = entry.preferredRemote
            val finalUrl = (urlOverride ?: baseRemote?.url).orEmpty().trim()
            val remote = baseRemote?.copy(url = finalUrl) ?: McpRegistryRemote("streamable-http", finalUrl)
            requestMcpActivation(McpPlazaCatalog.buildDefinitionFromRemote(entry.name, remote, headerValues))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
        }
    }

    pendingMcp?.let { definition ->
        SharedMcpActivationSheet(
            manager = mcpManager,
            definition = definition,
            onDismiss = { pendingMcp = null },
            onComplete = { result ->
                pendingMcp = null
                openKeyCardId = null
                activeDetail = null
                plazaToast(result.receiptSummary(context), ok = !result.hasUnconfirmedTargets())
                onNavigateToInstalled()
                scope.launch { refreshMcpSnapshot() }
            },
        )
    }

    activeDetail?.let { spec ->
        PlazaItemDetailBottomSheet(
            spec = spec,
            onOpenDocs = { url -> openExternalUrl(context, url) },
            onDismiss = { activeDetail = null },
        )
    }

    val activeFilterParts = buildList {
        if (mcpSource == McpPlazaSource.CURATED) {
            when (mcpAttr) {
                McpAttrFilter.FREE -> add(stringResource(R.string.ext_plaza_filter_free))
                McpAttrFilter.CN -> add(stringResource(R.string.ext_plaza_region_cn))
                McpAttrFilter.GLOBAL -> add(stringResource(R.string.ext_plaza_region_global))
                McpAttrFilter.ALL -> Unit
            }
            mcpCategory?.let { add(it) }
        }
    }

    val q = query.trim().lowercase()

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        if (activeFilterParts.isNotEmpty()) {
            ActiveFilterBanner(activeFilterParts, onResetFilters)
        }

        when (mcpSource) {
            McpPlazaSource.CURATED -> PlazaMcpPresets(
                q = q,
                mcpAttr = mcpAttr,
                mcpCategory = mcpCategory,
                existingUrls = existingUrls,
                existingNames = existingNames,
                busyKeys = busyKeys,
                savedKeyGroups = savedKeyGroups,
                openKeyCardId = openKeyCardId,
                setDrawer = { openKeyCardId = it },
                showDetail = { activeDetail = it },
                installMcpPreset = ::installMcpPreset,
                onNavigateToInstalled = onNavigateToInstalled,
            )

            McpPlazaSource.REGISTRY -> {
                if (query.trim().isNotEmpty() && query.trim().length < 3) {
                    Text(
                        text = stringResource(R.string.ext_plaza_registry_min_chars),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                registryError?.let {
                    DsHintBanner(
                        text = it,
                        tone = DsStatusTone.DANGER,
                        actionLabel = stringResource(R.string.ext_plaza_retry),
                        onAction = { scope.launch { loadRegistry(true) } },
                    )
                }
                if (registryLoading && registryEntries.isEmpty()) {
                    DsLoadingState(label = stringResource(R.string.ext_plaza_filter_registry))
                } else if (registryEntries.isEmpty()) {
                    if (registryLoadedOnce && registryError == null && registryNextCursor == null) {
                        DsEmptyState(DsRoundedIcons.Mcp, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
                    }
                } else {
                    DsGroupedCard(Modifier.fillMaxWidth()) {
                        registryEntries.forEachIndexed { i, entry ->
                            if (i > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            val firstRemote = entry.preferredRemote
                            val rUrl = firstRemote?.url?.trim()?.trimEnd('/')
                            val installed = rUrl != null && rUrl in existingUrls
                            val primaryEnabled = entry.canConfigureOrInstall(installed)
                            val busy = busyKeys["reg:${entry.id}"] == true
                            OnlineRegistryRow(
                                entry = entry,
                                installed = installed,
                                drawerOpen = openKeyCardId == entry.id,
                                busy = busy,
                                onToggleDrawer = { openKeyCardId = if (openKeyCardId == entry.id) null else entry.id },
                                onInstallDirect = { installRegistryRemote(entry, null, emptyMap()) },
                                onInstallWithInputs = { customUrl, headers -> installRegistryRemote(entry, customUrl, headers) },
                                onConfigure = onNavigateToInstalled,
                                onOpenDetail = {
                                    val needsDrawer = entry.isHostedPersonal || firstRemote == null || firstRemote.requiredHeaders.any { it.isRequired }
                                    activeDetail = PlazaItemDetailSpec(
                                        title = entry.title.ifBlank { entry.name },
                                        subtitle = context.getString(R.string.ext_plaza_filter_registry),
                                        description = entry.description,
                                        brandHint = "${entry.source} ${entry.name} ${entry.title}",
                                        fallbackKind = "mcp",
                                        metadata = buildList {
                                            add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_source), context.getString(R.string.ext_plaza_filter_registry)))
                                            if (!rUrl.isNullOrBlank()) {
                                                add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_endpoint), rUrl, monospace = true))
                                            }
                                        },
                                        docsUrl = entry.docsUrl.takeIf { it.isNotBlank() },
                                        primaryLabel = context.getString(when {
                                            installed -> R.string.ext_plaza_installed_configure
                                            primaryEnabled -> R.string.ext_plaza_skills_install_action
                                            else -> R.string.ext_plaza_transport
                                        }),
                                        primaryEnabled = primaryEnabled,
                                        primaryBusy = busy,
                                        onPrimaryClick = {
                                            when {
                                                installed -> {
                                                    activeDetail = null
                                                    onNavigateToInstalled()
                                                }
                                                needsDrawer -> openKeyCardId = entry.id
                                                else -> {
                                                    activeDetail = null
                                                    installRegistryRemote(entry, null, emptyMap())
                                                }
                                            }
                                        },
                                    )
                                },
                            )
                        }
                    }
                }
                if (registryNextCursor != null && (!registryLoading || registryEntries.isNotEmpty())) {
                    DsButton(
                        text = stringResource(R.string.ext_plaza_action_load_more),
                        onClick = { scope.launch { loadRegistry(false) } },
                        kind = DsButtonKind.SECONDARY,
                        loading = registryLoading,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            McpPlazaSource.MODELSCOPE -> {
                Text(
                    text = stringResource(R.string.ext_plaza_modelscope_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                modelScopeError?.let {
                    DsHintBanner(
                        text = it,
                        tone = DsStatusTone.DANGER,
                        actionLabel = stringResource(R.string.ext_plaza_retry),
                        onAction = { scope.launch { loadModelScope() } },
                    )
                }
                if (modelScopeLoading && modelScopeEntries.isEmpty()) {
                    DsLoadingState(label = stringResource(R.string.ext_plaza_filter_modelscope))
                } else if (modelScopeEntries.isEmpty() && !modelScopeLoading) {
                    DsEmptyState(DsRoundedIcons.Mcp, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
                } else {
                    DsGroupedCard(Modifier.fillMaxWidth()) {
                        modelScopeEntries.forEachIndexed { i, entry ->
                            if (i > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            val installed = McpPlazaCatalog.sanitizeSlug(entry.name).lowercase() in existingNames
                            val primaryEnabled = entry.canConfigureOrInstall(installed)
                            val busy = busyKeys["reg:${entry.id}"] == true
                            OnlineRegistryRow(
                                entry = entry,
                                installed = installed,
                                drawerOpen = openKeyCardId == entry.id,
                                busy = busy,
                                onToggleDrawer = { openKeyCardId = if (openKeyCardId == entry.id) null else entry.id },
                                onInstallDirect = { openKeyCardId = entry.id },
                                onInstallWithInputs = { customUrl, headers -> installRegistryRemote(entry, customUrl, headers) },
                                onConfigure = onNavigateToInstalled,
                                onOpenDetail = {
                                    activeDetail = PlazaItemDetailSpec(
                                        title = entry.title.ifBlank { entry.name },
                                        subtitle = context.getString(R.string.ext_plaza_filter_modelscope),
                                        description = entry.description,
                                        brandHint = "modelscope ${entry.name}",
                                        fallbackKind = "mcp",
                                        metadata = listOf(
                                            DsKeyValueItem(context.getString(R.string.ext_plaza_detail_source), context.getString(R.string.ext_plaza_filter_modelscope)),
                                            DsKeyValueItem(context.getString(R.string.ext_plaza_detail_auth), context.getString(R.string.ext_plaza_badge_hosted_personal)),
                                        ),
                                        docsUrl = entry.docsUrl.takeIf { it.isNotBlank() },
                                        primaryLabel = context.getString(when {
                                            installed -> R.string.ext_plaza_installed_configure
                                            primaryEnabled -> R.string.ext_plaza_skills_install_action
                                            else -> R.string.ext_plaza_transport
                                        }),
                                        primaryEnabled = primaryEnabled,
                                        primaryBusy = busy,
                                        onPrimaryClick = {
                                            if (installed) {
                                                activeDetail = null
                                                onNavigateToInstalled()
                                            } else {
                                                openKeyCardId = entry.id
                                            }
                                        },
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Dedicated Skills discovery stream hosted inside the Skills settings page. */
@Composable
internal fun SkillsDiscoveryContent(
    skillsTarget: AgentSkillsClient.Target,
    query: String,
    searchTrigger: Int,
    skillsSource: SkillsPlazaSource,
    skillsRegion: SkillsRegionFilter,
    onResetFilters: () -> Unit,
    onInspectSkillRepo: (SkillsInstallSheetRequest) -> Unit,
    onNavigateToInstalled: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var activeDetail by remember { mutableStateOf<PlazaItemDetailSpec?>(null) }
    var installedSkillIds by remember(skillsTarget) { mutableStateOf<Set<String>>(emptySet()) }

    val catalogQuery = query.trim()
    var trendingSkills by remember(catalogQuery) { mutableStateOf<List<SkillsDirectoryItem>>(emptyList()) }
    var trendingLoading by remember(catalogQuery) { mutableStateOf(false) }
    var trendingError by remember(catalogQuery) { mutableStateOf<String?>(null) }
    var trendingLoadedOnce by remember(catalogQuery) { mutableStateOf(false) }

    LaunchedEffect(skillsTarget) {
        AgentSkillsClient.list(null, skillsTarget).onSuccess { res ->
            installedSkillIds = res.skills.map { it.id.lowercase() }.toSet()
        }
    }

    suspend fun loadTrendingSkills() {
        if (trendingLoading) return
        trendingLoading = true
        try {
            trendingError = null
            val q = query.trim()
            val res = if (q.isNotEmpty()) SkillsPlazaClient.search(q, 30) else SkillsPlazaClient.fetchTrending(0)
            res.onSuccess {
                trendingSkills = it
                if (q.isEmpty()) trendingLoadedOnce = true
            }.onFailure { err ->
                if (err is CancellationException) throw err
                trendingError = err.message ?: context.getString(R.string.ext_plaza_empty_results)
            }
        } finally {
            trendingLoading = false
        }
    }

    LaunchedEffect(skillsSource, query) {
        if (skillsSource == SkillsPlazaSource.TRENDING) {
            if (query.isNotBlank()) delay(350)
            if (!trendingLoadedOnce || query.isNotBlank()) loadTrendingSkills()
        }
    }

    LaunchedEffect(searchTrigger) {
        if (searchTrigger > 0 && skillsSource == SkillsPlazaSource.TRENDING) {
            loadTrendingSkills()
        }
    }

    activeDetail?.let { spec ->
        PlazaItemDetailBottomSheet(
            spec = spec,
            onOpenDocs = { url -> openExternalUrl(context, url) },
            onDismiss = { activeDetail = null },
        )
    }

    val activeFilterParts = buildList {
        if (skillsSource == SkillsPlazaSource.CURATED) {
            when (skillsRegion) {
                SkillsRegionFilter.CN -> add(stringResource(R.string.ext_plaza_skills_filter_cn))
                SkillsRegionFilter.OFFICIAL -> add(stringResource(R.string.ext_plaza_skills_filter_official))
                SkillsRegionFilter.ALL -> Unit
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        if (activeFilterParts.isNotEmpty()) {
            ActiveFilterBanner(activeFilterParts, onResetFilters)
        }
        PlazaSkills(
            q = query.trim().lowercase(),
            skillsSource = skillsSource,
            skillsRegion = skillsRegion,
            installedSkillIds = installedSkillIds,
            trendingSkills = trendingSkills,
            trendingError = trendingError,
            trendingLoading = trendingLoading,
            onRetry = { scope.launch { loadTrendingSkills() } },
            showDetail = { activeDetail = it },
            onInspectSkillRepo = onInspectSkillRepo,
            onNavigateToInstalled = onNavigateToInstalled,
        )
    }
}

@Composable
private fun ActiveFilterBanner(
    activeFilterParts: List<String>,
    onReset: () -> Unit,
) {
    DsGroupedCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
        contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.ext_plaza_active_filter, activeFilterParts.joinToString(" · ")),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            DsButton(
                text = stringResource(R.string.ext_plaza_reset_filter),
                onClick = onReset,
                kind = DsButtonKind.TEXT,
                size = DsButtonSize.COMPACT,
            )
        }
    }
}
