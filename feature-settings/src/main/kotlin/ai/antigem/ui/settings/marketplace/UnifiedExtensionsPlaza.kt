package ai.antigem.ui.settings.marketplace

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.data.agent.agy.AgyPluginMarketplace
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.claude.ClaudePluginAction
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.SharedMcpSnapshot
import ai.antigem.data.agent.extensions.marketplace.McpPlazaCatalog
import ai.antigem.data.agent.extensions.marketplace.McpPlazaClient
import ai.antigem.data.agent.extensions.marketplace.McpPlazaPreset
import ai.antigem.data.agent.extensions.marketplace.McpRegistryEntry
import ai.antigem.data.agent.extensions.marketplace.McpRegistryRemote
import ai.antigem.data.agent.extensions.marketplace.OpenCodeNpmPluginItem
import ai.antigem.data.agent.extensions.marketplace.PluginMarketplaceSourcePreset
import ai.antigem.data.agent.extensions.marketplace.PluginsPlazaAggregator
import ai.antigem.data.agent.extensions.marketplace.PluginsPlazaClient
import ai.antigem.data.agent.extensions.marketplace.SkillsDirectoryItem
import ai.antigem.data.agent.extensions.marketplace.SkillsPlazaClient
import ai.antigem.data.agent.extensions.marketplace.UnifiedPluginItem
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.skills.AgentSkillsClient
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsKeyValueItem
import ai.antigem.ui.designsystem.DsLoadingState
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSelectionCheck
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class PlazaExtensionType { MCP, SKILLS, PLUGINS }
private enum class McpPlazaSource { CURATED, REGISTRY, MODELSCOPE }
internal enum class McpAttrFilter { ALL, FREE, CN, GLOBAL }
internal enum class SkillsPlazaSource { CURATED, TRENDING }
internal enum class SkillsRegionFilter { ALL, CN, OFFICIAL }

/**
 * 统一「发现广场」单页信息流（符合 V1 UI 标准）：
 * 顶部「类型切换 + 锚定来源/筛选浮层」宽屏同排，窄屏按可用宽度折行；
 * 彩色品牌图标提供扫读锚点，文档与完整元数据收敛至自适应详情底部抽屉。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UnifiedExtensionsPlaza(
    mcpManager: SharedMcpManager,
    claude: ClaudeConfigManager?,
    codexAvailable: Boolean,
    openCode: OpenCodeChatBackend?,
    enabledAgents: Set<AgentKind>,
    dsh: DshChatBackend? = null,
    skillsTarget: AgentSkillsClient.Target,
    onInspectSkillRepo: (SkillsInstallSheetRequest) -> Unit,
    onOpenPlugins: (AgentKind) -> Unit,
    onOpenCodexSource: (String) -> Unit,
    onNavigateToInstalled: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val agyNative = remember(context) { AgyNativePluginManager(context) }

    var query by rememberSaveable { mutableStateOf("") }
    var activeType by rememberSaveable { mutableStateOf(PlazaExtensionType.MCP) }
    var mcpSource by rememberSaveable { mutableStateOf(McpPlazaSource.CURATED) }
    var mcpAttr by rememberSaveable { mutableStateOf(McpAttrFilter.ALL) }
    var mcpCategory by rememberSaveable { mutableStateOf<String?>(null) }
    var skillsSource by rememberSaveable { mutableStateOf(SkillsPlazaSource.CURATED) }
    var skillsRegion by rememberSaveable { mutableStateOf(SkillsRegionFilter.ALL) }
    var officialDirectory by rememberSaveable { mutableStateOf(false) }
    var pluginAgentName by rememberSaveable { mutableStateOf<String?>(null) }
    val pluginAgent = remember(pluginAgentName) {
        pluginAgentName?.let { name -> AgentKind.entries.firstOrNull { it.name == name } }
    }
    val catalogAgent = if (officialDirectory) AgentKind.CLAUDE else pluginAgent
    var sourceMenuOpen by remember { mutableStateOf(false) }
    var activeDetail by remember { mutableStateOf<PlazaItemDetailSpec?>(null) }

    var mcpSnapshot by remember { mutableStateOf<SharedMcpSnapshot?>(null) }
    var installedSkillIds by remember(skillsTarget) { mutableStateOf<Set<String>>(emptySet()) }
    val savedKeyGroups = remember { mutableStateMapOf<String, String>() }
    var openKeyCardId by remember { mutableStateOf<String?>(null) }
    val busyKeys = remember { mutableStateMapOf<String, Boolean>() }

    val catalogQuery = query.trim()
    // Online MCP Registry
    var registryEntries by remember(catalogQuery) { mutableStateOf<List<McpRegistryEntry>>(emptyList()) }
    var registryNextCursor by remember(catalogQuery) { mutableStateOf<String?>(null) }
    var registryLoading by remember(catalogQuery) { mutableStateOf(false) }
    var registryError by remember(catalogQuery) { mutableStateOf<String?>(null) }
    var registryLoadedOnce by remember(catalogQuery) { mutableStateOf(false) }

    // Online ModelScope
    var modelScopeEntries by remember(catalogQuery) { mutableStateOf<List<McpRegistryEntry>>(emptyList()) }
    var modelScopeLoading by remember(catalogQuery) { mutableStateOf(false) }
    var modelScopeError by remember(catalogQuery) { mutableStateOf<String?>(null) }
    var modelScopeLoadedOnce by remember(catalogQuery) { mutableStateOf(false) }

    // Online skills.sh
    var trendingSkills by remember(catalogQuery) { mutableStateOf<List<SkillsDirectoryItem>>(emptyList()) }
    var trendingLoading by remember(catalogQuery) { mutableStateOf(false) }
    var trendingError by remember(catalogQuery) { mutableStateOf<String?>(null) }
    var trendingLoadedOnce by remember(catalogQuery) { mutableStateOf(false) }

    // Native results are scoped to the explicitly selected provider.
    var pluginItems by remember(skillsTarget, enabledAgents, catalogAgent) { mutableStateOf<List<UnifiedPluginItem>>(emptyList()) }
    var pluginsLoading by remember(skillsTarget, catalogAgent) { mutableStateOf(false) }
    var npmItems by remember(catalogQuery) { mutableStateOf<List<OpenCodeNpmPluginItem>>(emptyList()) }
    var pendingNpm by remember { mutableStateOf<String?>(null) }
    val unavailable = remember(skillsTarget, catalogAgent) { mutableStateMapOf<AgentKind, Boolean>() }
    var npmLoading by remember(catalogQuery) { mutableStateOf(false) }
    var npmUnavailable by remember(catalogQuery) { mutableStateOf(false) }

    val availableMcpCategories = remember {
        McpPlazaCatalog.allPresets.map { it.category }.filter { it.isNotBlank() }.distinct()
    }
    val activePluginAgents = remember(enabledAgents, skillsTarget.remoteUrl, codexAvailable, claude, openCode, dsh) {
        enabledAgents.filter {
            when (it) {
                AgentKind.AGY -> skillsTarget.remoteUrl == null
                AgentKind.CODEX -> codexAvailable
                AgentKind.CLAUDE -> claude != null
                AgentKind.OPENCODE -> openCode != null
                AgentKind.DSH -> dsh != null
            }
        }
    }

    suspend fun refreshLocalState() {
        runCatching { mcpManager.snapshot() }.onSuccess { mcpSnapshot = it }
        AgentSkillsClient.list(null, skillsTarget).onSuccess { res ->
            installedSkillIds = res.skills.map { it.id.lowercase() }.toSet()
        }
    }

    LaunchedEffect(mcpManager, skillsTarget) { refreshLocalState() }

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
                remoteOnly = true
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

    suspend fun loadPlugins() {
        val agent = catalogAgent ?: return
        if (pluginsLoading || agent !in activePluginAgents || agent == AgentKind.CODEX || agent == AgentKind.OPENCODE) return
        pluginsLoading = true
        try {
            runCatching {
                unavailable.clear()
                PluginsPlazaAggregator.loadProviderCatalog(agent, agyNative, claude, dsh) {
                    unavailable[agent] = true
                }
            }.onSuccess { pluginItems = it }.onFailure {
                if (it is CancellationException) throw it
                pluginItems = emptyList()
                plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
            }
        } finally {
            pluginsLoading = false
        }
    }

    suspend fun loadNpm() {
        if (npmLoading) return
        npmLoading = true
        try {
            PluginsPlazaClient.searchOpenCodeNpmPlugins(query = catalogQuery, size = 20)
                .onSuccess {
                    npmItems = it
                    npmUnavailable = false
                }.onFailure {
                    if (it is CancellationException) throw it
                    npmItems = emptyList()
                    npmUnavailable = true
                }
        } finally {
            npmLoading = false
        }
    }

    LaunchedEffect(activeType, skillsTarget, enabledAgents, catalogAgent) {
        if (activeType == PlazaExtensionType.PLUGINS) loadPlugins()
    }
    LaunchedEffect(activeType, mcpSource, skillsSource, query, officialDirectory, pluginAgent) {
        when {
            activeType == PlazaExtensionType.MCP && mcpSource == McpPlazaSource.REGISTRY -> {
                if (query.isNotBlank()) delay(350)
                if ((query.trim().isEmpty() && !registryLoadedOnce) || query.trim().length >= 3) {
                    loadRegistry(reset = true)
                }
            }
            activeType == PlazaExtensionType.MCP && mcpSource == McpPlazaSource.MODELSCOPE -> {
                if (query.isNotBlank()) delay(350)
                if (!modelScopeLoadedOnce || query.isNotBlank()) loadModelScope()
            }
            activeType == PlazaExtensionType.SKILLS && skillsSource == SkillsPlazaSource.TRENDING -> {
                if (query.isNotBlank()) delay(350)
                if (!trendingLoadedOnce || query.isNotBlank()) loadTrendingSkills()
            }
            activeType == PlazaExtensionType.PLUGINS -> {
                if (!officialDirectory && pluginAgent == AgentKind.OPENCODE &&
                    AgentKind.OPENCODE in enabledAgents && openCode != null) {
                    if (query.isNotBlank()) delay(350)
                    loadNpm()
                }
            }
        }
    }

    val existingUrls = remember(mcpSnapshot) {
        mcpSnapshot?.definitions?.mapNotNull { it.url.trim().trimEnd('/').takeIf(String::isNotEmpty) }?.toSet().orEmpty()
    }
    val existingNames = remember(mcpSnapshot) {
        mcpSnapshot?.definitions?.map { it.name.lowercase() }?.toSet().orEmpty()
    }

    fun installMcpPreset(preset: McpPlazaPreset, apiKey: String?) {
        val opKey = "mcp:${preset.id}"
        if (busyKeys[opKey] == true) return
        busyKeys[opKey] = true
        scope.launch {
            try {
                if (!apiKey.isNullOrBlank() && preset.sharedKeyGroup.isNotBlank()) {
                    savedKeyGroups[preset.sharedKeyGroup] = apiKey.trim()
                }
                checkPlazaOrigin(context, skillsTarget)
                val def = McpPlazaCatalog.buildDefinition(preset, apiKey)
                mcpManager.add(def)
                onNavigateToInstalled()
                openKeyCardId = null
                plazaToast(context.getString(R.string.ext_plaza_mcp_added_toast, preset.name), ok = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
            } finally {
                busyKeys.remove(opKey)
            }
        }
    }

    fun installRegistryRemote(entry: McpRegistryEntry, urlOverride: String?, headerValues: Map<String, String>) {
        val opKey = "reg:${entry.id}"
        if (busyKeys[opKey] == true) return
        busyKeys[opKey] = true
        scope.launch {
            try {
                val baseRemote = entry.preferredRemote
                val finalUrl = (urlOverride ?: baseRemote?.url).orEmpty().trim()
                val remote = baseRemote?.copy(url = finalUrl) ?: McpRegistryRemote("streamable-http", finalUrl)
                val def = McpPlazaCatalog.buildDefinitionFromRemote(entry.name, remote, headerValues)
                mcpManager.add(def)
                onNavigateToInstalled()
                openKeyCardId = null
                plazaToast(
                    context.getString(R.string.ext_plaza_mcp_added_toast, entry.title.ifBlank { entry.name }),
                    ok = true
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
            } finally {
                busyKeys.remove(opKey)
            }
        }
    }

    fun addPluginSource(preset: PluginMarketplaceSourcePreset, target: AgentKind) {
        if (target == AgentKind.CODEX) {
            onOpenCodexSource(preset.repo)
            return
        }
        val opKey = "src:${preset.id}:${target.name}"
        if (busyKeys[opKey] == true) return
        busyKeys[opKey] = true
        scope.launch {
            try {
                check(target in enabledAgents)
                addClaudePlazaSource(context, skillsTarget, preset.repo, claude)
                loadPlugins()
                plazaToast(context.getString(R.string.ext_plaza_plugins_source_added_toast, preset.name), ok = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                plazaToast(e.message ?: preset.repo, ok = false)
            } finally {
                busyKeys.remove(opKey)
            }
        }
    }

    fun installNativePlugin(item: UnifiedPluginItem) {
        val opKey = "plug:${item.id}"
        if (busyKeys[opKey] == true) return
        busyKeys[opKey] = true
        scope.launch {
            try {
                check(item.canInstall && item.targetAgent in enabledAgents && !item.installed)
                checkPlazaOrigin(context, skillsTarget)
                when (item.targetAgent) {
                    AgentKind.AGY -> {
                        val runtimeId = checkNotNull(skillsTarget.runtimeId)
                        val market = AgyPluginMarketplace.entries.single { it.source == item.agyMarketplace }
                        check(agyNative.inspect().plugins.none { it.name == item.name })
                        check(agyNative.installOfficial(runtimeId, item.name, market).plugins.any { it.name == item.name }) {
                            context.getString(R.string.ext_plaza_unconfirmed)
                        }
                    }
                    AgentKind.CLAUDE -> {
                        val mgr = claude ?: error("Claude Code 未启用")
                        mgr.installFromPlaza(ClaudePluginAction(plugin = item.installSpec, scope = "user"))
                    }
                    AgentKind.CODEX -> error(context.getString(R.string.ext_plaza_open_in_codex))
                    AgentKind.DSH -> {
                        val backend = dsh ?: error("DeepSeek DSH 未启用")
                        check(backend.listPluginBundles().getOrThrow().none { it.installed && it.name == item.name })
                        val receipt = backend.installPluginBundle(item.installSpec, enabled = true, registry = item.dshRegistry).getOrThrow()
                        check(receipt.applied) { receipt.errorMessage ?: context.getString(R.string.ext_plaza_action_failed) }
                        if (receipt.restartRequired) {
                            plazaToast(context.getString(R.string.ext_plaza_restart), ok = true)
                            onOpenPlugins(AgentKind.DSH)
                            return@launch
                        }
                    }
                    AgentKind.OPENCODE -> error("Use the npm confirmation")
                }
                checkPlazaOrigin(context, skillsTarget)
                loadPlugins()
                val installed = pluginItems.any { it.id == item.id && it.installed }
                when {
                    !installed -> plazaToast(context.getString(R.string.ext_plaza_unconfirmed), ok = false)
                    else -> plazaToast(context.getString(R.string.ext_plaza_plugins_installed_toast, item.displayName), ok = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                plazaToast(e.message ?: item.displayName, ok = false)
            } finally {
                busyKeys.remove(opKey)
            }
        }
    }

    pendingNpm?.let { spec ->
        if (openCode != null) ConfirmPlazaNpm(openCode, skillsTarget, spec, { pendingNpm = null }) {
            pendingNpm = null
            onOpenPlugins(AgentKind.OPENCODE)
        }
    }

    activeDetail?.let { spec ->
        PlazaItemDetailBottomSheet(
            spec = spec,
            onOpenDocs = { url -> openExternalUrl(context, url) },
            onDismiss = { activeDetail = null }
        )
    }

    val searchPlaceholder = when (activeType) {
        PlazaExtensionType.MCP -> stringResource(R.string.ext_plaza_mcp_search_hint)
        PlazaExtensionType.SKILLS -> stringResource(R.string.ext_plaza_skills_search_hint)
        PlazaExtensionType.PLUGINS -> stringResource(R.string.ext_plaza_plugins_search_hint)
    }

    val triggerLabel = when (activeType) {
        PlazaExtensionType.MCP -> when (mcpSource) {
            McpPlazaSource.CURATED -> stringResource(R.string.ext_plaza_source_curated)
            McpPlazaSource.REGISTRY -> stringResource(R.string.ext_plaza_filter_registry)
            McpPlazaSource.MODELSCOPE -> stringResource(R.string.ext_plaza_filter_modelscope)
        }
        PlazaExtensionType.SKILLS -> when (skillsSource) {
            SkillsPlazaSource.CURATED -> stringResource(R.string.ext_plaza_skills_filter_curated)
            SkillsPlazaSource.TRENDING -> stringResource(R.string.ext_plaza_skills_filter_trending)
        }
        PlazaExtensionType.PLUGINS -> if (officialDirectory) stringResource(R.string.ext_plaza_claude_library)
            else pluginAgent?.let { plazaAgentLabel(it) }
            ?: stringResource(R.string.ext_plaza_agent_all)
    }

    val activeFilterParts = buildList {
        if (activeType == PlazaExtensionType.MCP && mcpSource == McpPlazaSource.CURATED) {
            when (mcpAttr) {
                McpAttrFilter.FREE -> add(stringResource(R.string.ext_plaza_filter_free))
                McpAttrFilter.CN -> add(stringResource(R.string.ext_plaza_region_cn))
                McpAttrFilter.GLOBAL -> add(stringResource(R.string.ext_plaza_region_global))
                McpAttrFilter.ALL -> Unit
            }
            mcpCategory?.let { add(it) }
        } else if (activeType == PlazaExtensionType.SKILLS && skillsSource == SkillsPlazaSource.CURATED) {
            when (skillsRegion) {
                SkillsRegionFilter.CN -> add(stringResource(R.string.ext_plaza_skills_filter_cn))
                SkillsRegionFilter.OFFICIAL -> add(stringResource(R.string.ext_plaza_skills_filter_official))
                SkillsRegionFilter.ALL -> Unit
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        DsSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = searchPlaceholder,
            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
            modifier = Modifier.fillMaxWidth(),
            onSearch = {
                scope.launch {
                    when {
                        activeType == PlazaExtensionType.MCP && mcpSource == McpPlazaSource.REGISTRY -> loadRegistry(reset = true)
                        activeType == PlazaExtensionType.MCP && mcpSource == McpPlazaSource.MODELSCOPE -> loadModelScope()
                        activeType == PlazaExtensionType.SKILLS && skillsSource == SkillsPlazaSource.TRENDING -> loadTrendingSkills()
                        activeType == PlazaExtensionType.PLUGINS && pluginAgent == AgentKind.OPENCODE && openCode != null -> loadNpm()
                    }
                }
            }
        )

        // Keep the source trigger reachable when type tabs no longer fit on one line.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                DsPresetChip(stringResource(R.string.ext_plaza_type_mcp), activeType == PlazaExtensionType.MCP, onClick = {
                    activeType = PlazaExtensionType.MCP
                    sourceMenuOpen = false
                })
                DsPresetChip(stringResource(R.string.ext_plaza_type_skill), activeType == PlazaExtensionType.SKILLS, onClick = {
                    activeType = PlazaExtensionType.SKILLS
                    sourceMenuOpen = false
                })
                DsPresetChip(stringResource(R.string.ext_plaza_type_plugin), activeType == PlazaExtensionType.PLUGINS, onClick = {
                    activeType = PlazaExtensionType.PLUGINS
                    sourceMenuOpen = false
                })
            }

            Box {
                Surface(
                    shape = RoundedCornerShape(AgclioDesign.radii.pill),
                    color = dsGroupedCardColor(),
                    modifier = Modifier
                        .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                        .clickable(role = Role.Button) { sourceMenuOpen = !sourceMenuOpen }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (activeFilterParts.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                            )
                        }
                        Text(
                            text = triggerLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Icon(
                            imageVector = DsRoundedIcons.Down,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }

                DsAnchoredPopup(
                    expanded = sourceMenuOpen,
                    onDismissRequest = { sourceMenuOpen = false },
                    maxMenuWidth = 256.dp,
                    belowAnchor = true
                ) {
                    when (activeType) {
                        PlazaExtensionType.MCP -> {
                            PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_source_section))
                            PlazaPopupCheckItem(
                                label = stringResource(R.string.ext_plaza_source_curated),
                                selected = mcpSource == McpPlazaSource.CURATED
                            ) {
                                mcpSource = McpPlazaSource.CURATED
                                sourceMenuOpen = false
                            }
                            PlazaPopupCheckItem(
                                label = stringResource(R.string.ext_plaza_filter_registry),
                                selected = mcpSource == McpPlazaSource.REGISTRY
                            ) {
                                mcpSource = McpPlazaSource.REGISTRY
                                sourceMenuOpen = false
                            }
                            PlazaPopupCheckItem(
                                label = stringResource(R.string.ext_plaza_filter_modelscope),
                                selected = mcpSource == McpPlazaSource.MODELSCOPE
                            ) {
                                mcpSource = McpPlazaSource.MODELSCOPE
                                sourceMenuOpen = false
                            }

                            if (mcpSource == McpPlazaSource.CURATED) {
                                DsHairlineDivider()
                                PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_filter_section))
                                PlazaPopupCheckItem(stringResource(R.string.ext_plaza_attr_all), mcpAttr == McpAttrFilter.ALL) {
                                    mcpAttr = McpAttrFilter.ALL
                                    sourceMenuOpen = false
                                }
                                PlazaPopupCheckItem(stringResource(R.string.ext_plaza_filter_free), mcpAttr == McpAttrFilter.FREE) {
                                    mcpAttr = McpAttrFilter.FREE
                                    sourceMenuOpen = false
                                }
                                PlazaPopupCheckItem(stringResource(R.string.ext_plaza_region_cn), mcpAttr == McpAttrFilter.CN) {
                                    mcpAttr = McpAttrFilter.CN
                                    sourceMenuOpen = false
                                }
                                PlazaPopupCheckItem(stringResource(R.string.ext_plaza_region_global), mcpAttr == McpAttrFilter.GLOBAL) {
                                    mcpAttr = McpAttrFilter.GLOBAL
                                    sourceMenuOpen = false
                                }

                                if (availableMcpCategories.isNotEmpty()) {
                                    DsHairlineDivider()
                                    PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_category_section))
                                    PlazaPopupCheckItem(stringResource(R.string.ext_plaza_category_all), mcpCategory == null) {
                                        mcpCategory = null
                                        sourceMenuOpen = false
                                    }
                                    availableMcpCategories.forEach { cat ->
                                        PlazaPopupCheckItem(cat, mcpCategory == cat) {
                                            mcpCategory = cat
                                            sourceMenuOpen = false
                                        }
                                    }
                                }
                            }
                        }

                        PlazaExtensionType.SKILLS -> {
                            PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_source_section))
                            PlazaPopupCheckItem(
                                label = stringResource(R.string.ext_plaza_skills_filter_curated),
                                selected = skillsSource == SkillsPlazaSource.CURATED
                            ) {
                                skillsSource = SkillsPlazaSource.CURATED
                                sourceMenuOpen = false
                            }
                            PlazaPopupCheckItem(
                                label = stringResource(R.string.ext_plaza_skills_filter_trending),
                                selected = skillsSource == SkillsPlazaSource.TRENDING
                            ) {
                                skillsSource = SkillsPlazaSource.TRENDING
                                sourceMenuOpen = false
                            }
                            if (skillsSource == SkillsPlazaSource.CURATED) {
                                DsHairlineDivider()
                                PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_filter_section))
                                PlazaPopupCheckItem(stringResource(R.string.ext_plaza_filter_all), skillsRegion == SkillsRegionFilter.ALL) {
                                    skillsRegion = SkillsRegionFilter.ALL
                                    sourceMenuOpen = false
                                }
                                PlazaPopupCheckItem(stringResource(R.string.ext_plaza_skills_filter_cn), skillsRegion == SkillsRegionFilter.CN) {
                                    skillsRegion = SkillsRegionFilter.CN
                                    sourceMenuOpen = false
                                }
                                PlazaPopupCheckItem(stringResource(R.string.ext_plaza_skills_filter_official), skillsRegion == SkillsRegionFilter.OFFICIAL) {
                                    skillsRegion = SkillsRegionFilter.OFFICIAL
                                    sourceMenuOpen = false
                                }
                            }
                        }

                        PlazaExtensionType.PLUGINS -> {
                            PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_source_section))
                            PlazaPopupCheckItem(stringResource(R.string.ext_plaza_claude_library), officialDirectory) {
                                officialDirectory = true
                                pluginAgentName = null
                                sourceMenuOpen = false
                            }
                            PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_agent_section))
                            PlazaPopupCheckItem(stringResource(R.string.ext_plaza_agent_all), !officialDirectory && pluginAgent == null) {
                                officialDirectory = false
                                pluginAgentName = null
                                sourceMenuOpen = false
                            }
                            activePluginAgents.filterNot { it == AgentKind.CODEX }.forEach { agent ->
                                PlazaPopupCheckItem(plazaAgentLabel(agent), pluginAgent == agent) {
                                    officialDirectory = false
                                    pluginAgentName = agent.name
                                    sourceMenuOpen = false
                                }
                            }
                        }
                    }
                }
            }
        }

        if (activeFilterParts.isNotEmpty()) {
            DsGroupedCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.ext_plaza_active_filter, activeFilterParts.joinToString(" · ")),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    DsButton(
                        text = stringResource(R.string.ext_plaza_reset_filter),
                        onClick = {
                            mcpAttr = McpAttrFilter.ALL
                            mcpCategory = null
                            skillsRegion = SkillsRegionFilter.ALL
                        },
                        kind = DsButtonKind.TEXT,
                        size = DsButtonSize.COMPACT
                    )
                }
            }
        }

        val q = query.trim().lowercase()

        when (activeType) {
            PlazaExtensionType.MCP -> when (mcpSource) {
                McpPlazaSource.CURATED -> PlazaMcpPresets(
                    q, mcpAttr, mcpCategory, existingUrls, existingNames, busyKeys, savedKeyGroups, openKeyCardId,
                    setDrawer = { openKeyCardId = it },
                    showDetail = { activeDetail = it },
                    installMcpPreset = ::installMcpPreset,
                    onNavigateToInstalled = onNavigateToInstalled
                )

                McpPlazaSource.REGISTRY -> {
                    if (query.trim().isNotEmpty() && query.trim().length < 3) {
                        DsHintBanner(stringResource(R.string.ext_plaza_registry_min_chars), tone = DsStatusTone.NEUTRAL)
                    }
                    registryError?.let {
                        DsHintBanner(it, tone = DsStatusTone.DANGER)
                        DsButton(stringResource(R.string.ext_plaza_retry), { scope.launch { loadRegistry(true) } }, kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT)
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
                                if (i > 0) DsHairlineDivider()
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
                                                activeDetail = null
                                                when {
                                                    installed -> onNavigateToInstalled()
                                                    needsDrawer -> openKeyCardId = entry.id
                                                    else -> installRegistryRemote(entry, null, emptyMap())
                                                }
                                            }
                                        )
                                    }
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
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                McpPlazaSource.MODELSCOPE -> {
                    DsHintBanner(stringResource(R.string.ext_plaza_modelscope_hint), tone = DsStatusTone.NEUTRAL)
                    modelScopeError?.let {
                        DsHintBanner(it, tone = DsStatusTone.DANGER)
                        DsButton(stringResource(R.string.ext_plaza_retry), { scope.launch { loadModelScope() } }, kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT)
                    }
                    if (modelScopeLoading && modelScopeEntries.isEmpty()) {
                        DsLoadingState(label = stringResource(R.string.ext_plaza_filter_modelscope))
                    } else if (modelScopeEntries.isEmpty() && !modelScopeLoading) {
                        DsEmptyState(DsRoundedIcons.Mcp, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
                    } else {
                        DsGroupedCard(Modifier.fillMaxWidth()) {
                            modelScopeEntries.forEachIndexed { i, entry ->
                                if (i > 0) DsHairlineDivider()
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
                                                DsKeyValueItem(context.getString(R.string.ext_plaza_detail_auth), context.getString(R.string.ext_plaza_badge_hosted_personal))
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
                                                activeDetail = null
                                                if (installed) onNavigateToInstalled() else openKeyCardId = entry.id
                                            }
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }

            PlazaExtensionType.SKILLS -> PlazaSkills(
                q, skillsSource, skillsRegion, installedSkillIds, trendingSkills, trendingError, trendingLoading,
                onRetry = { scope.launch { loadTrendingSkills() } },
                showDetail = { activeDetail = it },
                onInspectSkillRepo = onInspectSkillRepo,
                onNavigateToInstalled = onNavigateToInstalled
            )
            PlazaExtensionType.PLUGINS -> if (officialDirectory) {
                ClaudeOfficialPlaza(
                    query = q,
                    manager = claude?.takeIf { AgentKind.CLAUDE in activePluginAgents },
                    busyKeys = busyKeys,
                    onAddSource = { addPluginSource(it, AgentKind.CLAUDE) },
                    onInstall = ::installNativePlugin,
                    onManage = { onOpenPlugins(AgentKind.CLAUDE) },
                    showDetail = { activeDetail = it }
                )
            } else PlazaPlugins(
                q, pluginAgent, activePluginAgents,
                if (pluginAgent == AgentKind.OPENCODE && npmUnavailable) mapOf(AgentKind.OPENCODE to true) else unavailable,
                pluginItems, pluginsLoading, busyKeys,
                skillsTarget.remoteUrl == null, npmItems, npmLoading,
                showDetail = { activeDetail = it },
                addPluginSource = ::addPluginSource,
                installNativePlugin = ::installNativePlugin,
                onNpm = { pendingNpm = it },
                browseOfficial = { officialDirectory = true; pluginAgentName = null },
                onOpenPlugins = onOpenPlugins
            )
        }
    }
}

@Composable
private fun PlazaPopupSectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
    )
}

@Composable
private fun PlazaPopupCheckItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    DsActionItem(
        text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingIcon = if (selected) { { DsSelectionCheck() } } else null,
        selected = selected,
        onClick = onClick
    )
}
