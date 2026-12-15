package ai.antigem.ui.settings.marketplace

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.data.agent.agy.AgyPluginMarketplace
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.claude.ClaudePluginAction
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.SharedMcpSnapshot
import ai.antigem.data.agent.extensions.marketplace.McpPlazaAuthType
import ai.antigem.data.agent.extensions.marketplace.McpPlazaCatalog
import ai.antigem.data.agent.extensions.marketplace.McpPlazaClient
import ai.antigem.data.agent.extensions.marketplace.McpPlazaPreset
import ai.antigem.data.agent.extensions.marketplace.McpPlazaRegion
import ai.antigem.data.agent.extensions.marketplace.McpRegistryEntry
import ai.antigem.data.agent.extensions.marketplace.McpRegistryRemote
import ai.antigem.data.agent.extensions.marketplace.OpenCodeNpmPluginItem
import ai.antigem.data.agent.extensions.marketplace.PluginMarketplaceSourcePreset
import ai.antigem.data.agent.extensions.marketplace.PluginsPlazaAggregator
import ai.antigem.data.agent.extensions.marketplace.PluginsPlazaCatalog
import ai.antigem.data.agent.extensions.marketplace.PluginsPlazaClient
import ai.antigem.data.agent.extensions.marketplace.SkillsDirectoryItem
import ai.antigem.data.agent.extensions.marketplace.SkillsPlazaCatalog
import ai.antigem.data.agent.extensions.marketplace.SkillsPlazaCategory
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
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSelectionCheck
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private enum class PlazaExtensionType { MCP, SKILLS, PLUGINS }
private enum class McpPlazaSource { CURATED, REGISTRY, MODELSCOPE }
private enum class McpAttrFilter { ALL, FREE, CN, GLOBAL }
private enum class SkillsPlazaSource { CURATED, TRENDING }
private enum class SkillsRegionFilter { ALL, CN, OFFICIAL }

/**
 * 统一「发现广场」单页信息流（符合 V1 UI 标准）：
 * 顶部单行「类型切换 + 锚定来源/筛选浮层」，零多层堆叠胶囊；
 * 彩色品牌图标提供扫读锚点，文档与完整元数据收敛至自适应详情底部抽屉。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UnifiedExtensionsPlaza(
    mcpManager: SharedMcpManager,
    claude: ClaudeConfigManager?,
    codex: CodexChatBackend?,
    openCode: OpenCodeChatBackend?,
    enabledAgents: Set<AgentKind>,
    dsh: DshChatBackend? = null,
    skillsTarget: AgentSkillsClient.Target,
    onInspectSkillRepo: (SkillsInstallSheetRequest) -> Unit,
    onOpenPlugins: (AgentKind) -> Unit,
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
    var pluginAgentName by rememberSaveable { mutableStateOf<String?>(null) }
    val pluginAgent = remember(pluginAgentName) {
        pluginAgentName?.let { name -> AgentKind.entries.firstOrNull { it.name == name } }
    }
    var sourceMenuOpen by remember { mutableStateOf(false) }
    var activeDetail by remember { mutableStateOf<PlazaItemDetailSpec?>(null) }

    var mcpSnapshot by remember { mutableStateOf<SharedMcpSnapshot?>(null) }
    var installedSkillIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    val savedKeyGroups = remember { mutableStateMapOf<String, String>() }
    var openKeyCardId by remember { mutableStateOf<String?>(null) }
    val busyKeys = remember { mutableStateMapOf<String, Boolean>() }

    // Online MCP Registry
    var registryEntries by remember { mutableStateOf<List<McpRegistryEntry>>(emptyList()) }
    var registryNextCursor by remember { mutableStateOf<String?>(null) }
    var registryLoading by remember { mutableStateOf(false) }
    var registryError by remember { mutableStateOf<String?>(null) }
    var registryLoadedOnce by remember { mutableStateOf(false) }

    // Online ModelScope
    var modelScopeEntries by remember { mutableStateOf<List<McpRegistryEntry>>(emptyList()) }
    var modelScopeLoading by remember { mutableStateOf(false) }
    var modelScopeError by remember { mutableStateOf<String?>(null) }
    var modelScopeLoadedOnce by remember { mutableStateOf(false) }

    // Online skills.sh
    var trendingSkills by remember { mutableStateOf<List<SkillsDirectoryItem>>(emptyList()) }
    var trendingLoading by remember { mutableStateOf(false) }
    var trendingError by remember { mutableStateOf<String?>(null) }
    var trendingLoadedOnce by remember { mutableStateOf(false) }

    // Aggregated native plugins & OpenCode npm
    var pluginItems by remember { mutableStateOf<List<UnifiedPluginItem>>(emptyList()) }
    var pluginsLoading by remember { mutableStateOf(false) }
    var npmItems by remember { mutableStateOf<List<OpenCodeNpmPluginItem>>(emptyList()) }
    var pendingNpm by remember { mutableStateOf<String?>(null) }
    val unavailable = remember { mutableStateMapOf<AgentKind, Boolean>() }
    var npmLoading by remember { mutableStateOf(false) }

    val availableMcpCategories = remember {
        McpPlazaCatalog.allPresets.map { it.category }.filter { it.isNotBlank() }.distinct()
    }
    val activePluginAgents = remember(enabledAgents, skillsTarget.remoteUrl, codex, claude, openCode, dsh) {
        enabledAgents.filter {
            when (it) {
                AgentKind.AGY -> skillsTarget.remoteUrl == null
                AgentKind.CODEX -> codex != null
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
        if (pluginsLoading) return
        pluginsLoading = true
        try {
            runCatching {
                unavailable.clear()
                PluginsPlazaAggregator.loadAll(agyNative.takeIf { skillsTarget.remoteUrl == null }, claude, codex, dsh, enabledAgents) {
                    unavailable[it] = true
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
            PluginsPlazaClient.searchOpenCodeNpmPlugins(query = query.trim(), size = 20)
                .onSuccess { npmItems = it }.onFailure {
                    if (it is CancellationException) throw it
                    npmItems = emptyList()
                    unavailable[AgentKind.OPENCODE] = true
                }
        } finally {
            npmLoading = false
        }
    }

    LaunchedEffect(activeType) {
        if (activeType == PlazaExtensionType.PLUGINS) loadPlugins()
    }
    LaunchedEffect(activeType, mcpSource, skillsSource, query) {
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
                if (AgentKind.OPENCODE in enabledAgents && openCode != null) {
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
                val baseRemote = entry.remotes.firstOrNull { it.type.lowercase() in setOf("streamable-http", "http") } ?: entry.remotes.firstOrNull()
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
        val opKey = "src:${preset.id}:${target.name}"
        if (busyKeys[opKey] == true) return
        busyKeys[opKey] = true
        scope.launch {
            try {
                check(target in enabledAgents)
                addPlazaSource(context, skillsTarget, target, preset.repo, claude, codex)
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
                var needsAuth = false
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
                    AgentKind.CODEX -> {
                        val backend = codex ?: error("Codex 未启用")
                        val binding = backend.client.captureLocalBinding()
                        check(binding?.runtime?.id?.let { it == skillsTarget.runtimeId } != false)
                        val reply = backend.client.rpc("plugin/install", buildJsonObject {
                            put("pluginName", item.name)
                            if (item.codexMarketplacePath != null) put("marketplacePath", item.codexMarketplacePath)
                            else if (item.codexRemoteMarketplaceName != null) put("remoteMarketplaceName", item.codexRemoteMarketplaceName)
                        }, timeoutMs = 180_000L, binding = binding).getOrThrow()
                        val auth = (reply as? kotlinx.serialization.json.JsonObject)?.get("appsNeedingAuth")
                        needsAuth = (auth as? kotlinx.serialization.json.JsonArray)?.isNotEmpty() == true
                        backend.refreshSkills()
                    }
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
                    needsAuth -> {
                        plazaToast(context.getString(R.string.ext_plaza_needs_auth), ok = false)
                        onOpenPlugins(item.targetAgent)
                    }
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
        PlazaExtensionType.PLUGINS -> pluginAgent?.let { plazaAgentLabel(it) }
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
            clearDescription = stringResource(R.string.ext_plaza_cancel),
            modifier = Modifier.fillMaxWidth(),
            onSearch = {
                scope.launch {
                    when {
                        activeType == PlazaExtensionType.MCP && mcpSource == McpPlazaSource.REGISTRY -> loadRegistry(reset = true)
                        activeType == PlazaExtensionType.MCP && mcpSource == McpPlazaSource.MODELSCOPE -> loadModelScope()
                        activeType == PlazaExtensionType.SKILLS && skillsSource == SkillsPlazaSource.TRENDING -> loadTrendingSkills()
                        activeType == PlazaExtensionType.PLUGINS && openCode != null && AgentKind.OPENCODE in enabledAgents -> loadNpm()
                    }
                }
            }
        )

        // Single compact row: primary type tabs on the left, collapsed anchored source/filter menu on the right.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically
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
                            PlazaPopupSectionLabel(stringResource(R.string.ext_plaza_agent_section))
                            PlazaPopupCheckItem(stringResource(R.string.ext_plaza_agent_all), pluginAgent == null) {
                                pluginAgentName = null
                                sourceMenuOpen = false
                            }
                            activePluginAgents.forEach { agent ->
                                PlazaPopupCheckItem(plazaAgentLabel(agent), pluginAgent == agent) {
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
            Surface(
                shape = RoundedCornerShape(AgclioDesign.radii.md),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.ext_plaza_active_filter, activeFilterParts.joinToString(" · ")),
                        style = MaterialTheme.typography.labelMedium,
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
                McpPlazaSource.CURATED -> {
                    val matchedMcps = McpPlazaCatalog.allPresets.filter { preset ->
                        val attrOk = when (mcpAttr) {
                            McpAttrFilter.ALL -> true
                            McpAttrFilter.FREE -> preset.authType == McpPlazaAuthType.NONE
                            McpAttrFilter.CN -> preset.region == McpPlazaRegion.CN
                            McpAttrFilter.GLOBAL -> preset.region == McpPlazaRegion.GLOBAL
                        }
                        val catOk = mcpCategory == null || preset.category == mcpCategory
                        val queryOk = q.isEmpty() || preset.name.lowercase().contains(q) ||
                            preset.description.lowercase().contains(q) || preset.category.lowercase().contains(q)
                        attrOk && catOk && queryOk
                    }
                    if (matchedMcps.isEmpty()) {
                        DsEmptyState(DsRoundedIcons.Mcp, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
                    } else {
                        val grouped = if (mcpCategory == null) {
                            matchedMcps.groupBy { it.category.ifBlank { context.getString(R.string.ext_plaza_type_mcp) } }
                        } else {
                            mapOf("" to matchedMcps)
                        }
                        grouped.forEach { (catTitle, presets) ->
                            if (catTitle.isNotBlank()) {
                                DsSectionHeader(title = catTitle)
                            }
                            DsGroupedCard(Modifier.fillMaxWidth()) {
                                presets.forEachIndexed { idx, preset ->
                                    if (idx > 0) DsHairlineDivider()
                                    val normalizedUrl = preset.url.trim().trimEnd('/')
                                    val installed = normalizedUrl in existingUrls || preset.slug.lowercase() in existingNames
                                    val needsKey = preset.authType == McpPlazaAuthType.API_KEY_HEADER ||
                                        preset.authType == McpPlazaAuthType.API_KEY_QUERY
                                    val busy = busyKeys["mcp:${preset.id}"] == true
                                    UnifiedMcpPresetRow(
                                        preset = preset,
                                        installed = installed,
                                        drawerOpen = openKeyCardId == preset.id,
                                        prefilledKey = savedKeyGroups[preset.sharedKeyGroup].orEmpty(),
                                        busy = busy,
                                        onInstallClick = {
                                            if (needsKey) {
                                                openKeyCardId = if (openKeyCardId == preset.id) null else preset.id
                                            } else {
                                                installMcpPreset(preset, null)
                                            }
                                        },
                                        onConfirmKeyInstall = { key -> installMcpPreset(preset, key) },
                                        onCloseDrawer = { openKeyCardId = null },
                                        onConfigure = onNavigateToInstalled,
                                        onOpenDetail = {
                                            val authLabel = when (preset.authType) {
                                                McpPlazaAuthType.NONE -> context.getString(R.string.ext_plaza_badge_no_key)
                                                McpPlazaAuthType.API_KEY_HEADER, McpPlazaAuthType.API_KEY_QUERY -> context.getString(R.string.ext_plaza_badge_api_key)
                                                McpPlazaAuthType.OAUTH -> context.getString(R.string.ext_plaza_badge_oauth)
                                            }
                                            activeDetail = PlazaItemDetailSpec(
                                                title = preset.name,
                                                subtitle = context.getString(R.string.ext_plaza_source_curated),
                                                description = preset.description,
                                                brandHint = "${preset.id} ${preset.name}",
                                                fallbackKind = "mcp",
                                                metadata = buildList {
                                                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_type), context.getString(R.string.ext_plaza_type_mcp)))
                                                    if (preset.category.isNotBlank()) {
                                                        add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_category), preset.category))
                                                    }
                                                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_auth), authLabel))
                                                    if (preset.url.isNotBlank()) {
                                                        add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_endpoint), preset.url, monospace = true))
                                                    }
                                                },
                                                docsUrl = preset.docsUrl.takeIf { it.isNotBlank() },
                                                primaryLabel = context.getString(if (installed) R.string.ext_plaza_installed_configure else R.string.ext_plaza_skills_install_action),
                                                primaryBusy = busy,
                                                onPrimaryClick = {
                                                    activeDetail = null
                                                    when {
                                                        installed -> onNavigateToInstalled()
                                                        needsKey -> openKeyCardId = preset.id
                                                        else -> installMcpPreset(preset, null)
                                                    }
                                                }
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                McpPlazaSource.REGISTRY -> {
                    if (query.trim().isNotEmpty() && query.trim().length < 3) {
                        DsHintBanner(stringResource(R.string.ext_plaza_registry_min_chars), tone = DsStatusTone.NEUTRAL)
                    }
                    registryError?.let {
                        DsHintBanner(it, tone = DsStatusTone.DANGER)
                        DsButton(stringResource(R.string.ext_plaza_retry), { scope.launch { loadRegistry(true) } }, kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT)
                    }
                    if (registryLoading && registryEntries.isEmpty()) {
                        DsLoadingRow(stringResource(R.string.ext_plaza_filter_registry))
                    } else if (registryEntries.isEmpty() && !registryLoading) {
                        DsEmptyState(DsRoundedIcons.Mcp, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
                    } else {
                        DsGroupedCard(Modifier.fillMaxWidth()) {
                            registryEntries.forEachIndexed { i, entry ->
                                if (i > 0) DsHairlineDivider()
                                val firstRemote = entry.remotes.firstOrNull { it.type.lowercase() in setOf("streamable-http", "http") } ?: entry.remotes.firstOrNull()
                                val rUrl = firstRemote?.url?.trim()?.trimEnd('/')
                                val installed = rUrl != null && rUrl in existingUrls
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
                                            primaryLabel = context.getString(if (installed) R.string.ext_plaza_installed_configure else R.string.ext_plaza_skills_install_action),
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
                        if (registryNextCursor != null) {
                            DsButton(
                                text = stringResource(R.string.ext_plaza_action_load_more),
                                onClick = { scope.launch { loadRegistry(false) } },
                                kind = DsButtonKind.SECONDARY,
                                loading = registryLoading,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }

                McpPlazaSource.MODELSCOPE -> {
                    DsHintBanner(stringResource(R.string.ext_plaza_modelscope_hint), tone = DsStatusTone.NEUTRAL)
                    modelScopeError?.let {
                        DsHintBanner(it, tone = DsStatusTone.DANGER)
                        DsButton(stringResource(R.string.ext_plaza_retry), { scope.launch { loadModelScope() } }, kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT)
                    }
                    if (modelScopeLoading && modelScopeEntries.isEmpty()) {
                        DsLoadingRow(stringResource(R.string.ext_plaza_filter_modelscope))
                    } else if (modelScopeEntries.isEmpty() && !modelScopeLoading) {
                        DsEmptyState(DsRoundedIcons.Mcp, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
                    } else {
                        DsGroupedCard(Modifier.fillMaxWidth()) {
                            modelScopeEntries.forEachIndexed { i, entry ->
                                if (i > 0) DsHairlineDivider()
                                val installed = McpPlazaCatalog.sanitizeSlug(entry.name).lowercase() in existingNames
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
                                            primaryLabel = context.getString(if (installed) R.string.ext_plaza_installed_configure else R.string.ext_plaza_skills_install_action),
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

            PlazaExtensionType.SKILLS -> when (skillsSource) {
                SkillsPlazaSource.CURATED -> {
                    val matchedSkills = SkillsPlazaCatalog.curatedRepos.filter { repo ->
                        val regionOk = when (skillsRegion) {
                            SkillsRegionFilter.ALL -> true
                            SkillsRegionFilter.CN -> repo.category == SkillsPlazaCategory.CN_DEV
                            SkillsRegionFilter.OFFICIAL -> repo.category == SkillsPlazaCategory.OFFICIAL
                        }
                        val queryOk = q.isEmpty() || repo.title.lowercase().contains(q) ||
                            repo.repo.lowercase().contains(q) || repo.description.lowercase().contains(q)
                        regionOk && queryOk
                    }
                    if (matchedSkills.isEmpty()) {
                        DsEmptyState(DsRoundedIcons.Skills, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
                    } else {
                        DsGroupedCard(Modifier.fillMaxWidth()) {
                            matchedSkills.forEachIndexed { idx, repo ->
                                if (idx > 0) DsHairlineDivider()
                                UnifiedSkillRepoRow(
                                    repo = repo,
                                    onInstall = { onInspectSkillRepo(SkillsInstallSheetRequest(repo.title, repo.repo)) },
                                    onOpenDetail = {
                                        activeDetail = PlazaItemDetailSpec(
                                            title = repo.title,
                                            subtitle = repo.repo,
                                            description = repo.description,
                                            brandHint = "${repo.id} ${repo.repo} ${repo.title}",
                                            fallbackKind = "skills",
                                            metadata = listOf(
                                                DsKeyValueItem(context.getString(R.string.ext_plaza_detail_type), context.getString(R.string.ext_plaza_type_skill)),
                                                DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), repo.repo, monospace = true)
                                            ),
                                            docsUrl = "https://github.com/${repo.repo}",
                                            primaryLabel = context.getString(R.string.ext_plaza_skills_install_action),
                                            onPrimaryClick = {
                                                activeDetail = null
                                                onInspectSkillRepo(SkillsInstallSheetRequest(repo.title, repo.repo))
                                            }
                                        )
                                    }
                                )
                            }
                        }
                    }
                }

                SkillsPlazaSource.TRENDING -> {
                    trendingError?.let {
                        DsHintBanner(it, tone = DsStatusTone.DANGER)
                        DsButton(stringResource(R.string.ext_plaza_retry), { scope.launch { loadTrendingSkills() } }, kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT)
                    }
                    if (trendingLoading && trendingSkills.isEmpty()) {
                        DsLoadingRow(stringResource(R.string.ext_plaza_skills_filter_trending))
                    } else if (trendingSkills.isEmpty() && !trendingLoading) {
                        DsEmptyState(DsRoundedIcons.Skills, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
                    } else {
                        DsGroupedCard(Modifier.fillMaxWidth()) {
                            trendingSkills.forEachIndexed { i, item ->
                                if (i > 0) DsHairlineDivider()
                                val installed = item.skillId.lowercase() in installedSkillIds || item.name.lowercase() in installedSkillIds
                                val installReq = SkillsInstallSheetRequest(
                                    title = item.name.ifBlank { item.skillId },
                                    sourceRepo = item.sourceRepo,
                                    preselectSkillId = item.skillId
                                )
                                TrendingSkillRow(
                                    item = item,
                                    installed = installed,
                                    onInstall = { onInspectSkillRepo(installReq) },
                                    onConfigure = onNavigateToInstalled,
                                    onOpenDetail = {
                                        activeDetail = PlazaItemDetailSpec(
                                            title = item.name.ifBlank { item.skillId },
                                            subtitle = item.sourceRepo,
                                            description = "",
                                            brandHint = "trending skills.sh ${item.sourceRepo}",
                                            fallbackKind = "skills",
                                            metadata = listOf(
                                                DsKeyValueItem(context.getString(R.string.ext_plaza_detail_source), "skills.sh"),
                                                DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), item.sourceRepo, monospace = true)
                                            ),
                                            docsUrl = "https://github.com/${item.sourceRepo}",
                                            primaryLabel = context.getString(if (installed) R.string.ext_plaza_installed_configure else R.string.ext_plaza_skills_install_action),
                                            onPrimaryClick = {
                                                activeDetail = null
                                                if (installed) onNavigateToInstalled() else onInspectSkillRepo(installReq)
                                            }
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }

            PlazaExtensionType.PLUGINS -> {
                DsHintBanner(stringResource(R.string.ext_plaza_plugin_hint), tone = DsStatusTone.NEUTRAL)
                if (activePluginAgents.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        activePluginAgents.forEach { agent ->
                            DsButton(plazaAgentLabel(agent), { onOpenPlugins(agent) }, kind = DsButtonKind.TEXT, size = DsButtonSize.COMPACT)
                        }
                    }
                }
                if (unavailable.isNotEmpty()) {
                    DsHintBanner(
                        stringResource(R.string.ext_plaza_unavailable, unavailable.keys.joinToString { plazaAgentLabel(it) }),
                        tone = DsStatusTone.DANGER
                    )
                }

                val matchedSources = PluginsPlazaCatalog.curatedMarketplaceSources.filter { src ->
                    val agentOk = pluginAgent == null || pluginAgent in src.targetAgents
                    val queryOk = q.isEmpty() || src.name.lowercase().contains(q) ||
                        src.repo.lowercase().contains(q) || src.description.lowercase().contains(q)
                    agentOk && queryOk
                }
                val matchedNativePlugins = pluginItems.filter { p ->
                    val agentOk = pluginAgent == null || p.targetAgent == pluginAgent
                    val queryOk = q.isEmpty() || p.displayName.lowercase().contains(q) || p.description.lowercase().contains(q)
                    agentOk && queryOk
                }
                val showNpm = (pluginAgent == null || pluginAgent == AgentKind.OPENCODE) &&
                    AgentKind.OPENCODE in enabledAgents && openCode != null

                if (matchedSources.isNotEmpty()) {
                    DsSectionHeader(title = stringResource(R.string.ext_plaza_plugins_section_sources))
                    DsGroupedCard(Modifier.fillMaxWidth()) {
                        matchedSources.forEachIndexed { idx, src ->
                            if (idx > 0) DsHairlineDivider()
                            val targets = src.targetAgents.filter { t ->
                                (t == AgentKind.CLAUDE && claude != null && AgentKind.CLAUDE in enabledAgents) ||
                                    (t == AgentKind.CODEX && codex != null && AgentKind.CODEX in enabledAgents)
                            }
                            UnifiedPluginSourceRow(
                                preset = src,
                                availableTargets = targets,
                                isBusy = { t -> busyKeys["src:${src.id}:${t.name}"] == true },
                                onAddSource = { t -> addPluginSource(src, t) },
                                onOpenRepo = { openExternalUrl(context, "https://github.com/${src.repo}") },
                                onOpenDetail = {
                                    val firstTarget = targets.firstOrNull()
                                    activeDetail = PlazaItemDetailSpec(
                                        title = src.name,
                                        subtitle = src.repo,
                                        description = src.description,
                                        brandHint = "${src.id} ${src.repo} ${src.name}",
                                        fallbackKind = "plugin",
                                        metadata = listOf(
                                            DsKeyValueItem(context.getString(R.string.ext_plaza_detail_agent), src.targetAgents.joinToString(" · ") { plazaAgentLabel(it) }),
                                            DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), src.repo, monospace = true)
                                        ),
                                        docsUrl = "https://github.com/${src.repo}",
                                        primaryLabel = context.getString(if (firstTarget != null) R.string.ext_plaza_plugins_add_source else R.string.ext_plaza_detail_open_docs),
                                        onPrimaryClick = {
                                            activeDetail = null
                                            if (firstTarget != null) addPluginSource(src, firstTarget)
                                            else openExternalUrl(context, "https://github.com/${src.repo}")
                                        }
                                    )
                                }
                            )
                        }
                    }
                }

                if (pluginsLoading && matchedNativePlugins.isEmpty()) {
                    DsLoadingRow(stringResource(R.string.ext_plaza_plugins_section_catalog))
                } else if (matchedNativePlugins.isNotEmpty()) {
                    DsSectionHeader(title = stringResource(R.string.ext_plaza_plugins_section_catalog))
                    DsGroupedCard(Modifier.fillMaxWidth()) {
                        matchedNativePlugins.forEachIndexed { i, item ->
                            if (i > 0) DsHairlineDivider()
                            val busy = busyKeys["plug:${item.id}"] == true
                            UnifiedNativePluginRow(
                                item = item,
                                busy = busy,
                                onInstall = { installNativePlugin(item) },
                                onConfigure = { onOpenPlugins(item.targetAgent) },
                                onOpenDetail = {
                                    val configured = item.installed || !item.canInstall
                                    activeDetail = PlazaItemDetailSpec(
                                        title = item.displayName.ifBlank { item.name },
                                        subtitle = item.sourceLabel.ifBlank { plazaAgentLabel(item.targetAgent) },
                                        description = item.description,
                                        brandHint = "${item.targetAgent.name} ${item.name} ${item.displayName}",
                                        fallbackKind = "plugin",
                                        logoUrl = item.logoUrl,
                                        metadata = buildList {
                                            add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_agent), plazaAgentLabel(item.targetAgent)))
                                            if (item.sourceLabel.isNotBlank()) {
                                                add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_source), item.sourceLabel))
                                            }
                                            if (item.installSpec.isNotBlank()) {
                                                add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), item.installSpec, monospace = true))
                                            }
                                        },
                                        primaryLabel = context.getString(if (configured) R.string.ext_plaza_installed_configure else R.string.ext_plaza_skills_install_action),
                                        primaryBusy = busy,
                                        onPrimaryClick = {
                                            activeDetail = null
                                            if (configured) onOpenPlugins(item.targetAgent) else installNativePlugin(item)
                                        }
                                    )
                                }
                            )
                        }
                    }
                }

                if (showNpm) {
                    DsSectionHeader(title = stringResource(R.string.ext_plaza_plugins_section_opencode_npm))
                    if (npmLoading && npmItems.isEmpty()) {
                        DsLoadingRow(stringResource(R.string.ext_plaza_plugins_section_opencode_npm))
                    } else if (npmItems.isNotEmpty()) {
                        DsGroupedCard(Modifier.fillMaxWidth()) {
                            npmItems.forEachIndexed { i, pkg ->
                                if (i > 0) DsHairlineDivider()
                                val copySpec: () -> Unit = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("opencode-plugin", pkg.packageName))
                                    plazaToast(context.getString(R.string.ext_plaza_plugins_opencode_copy_toast, pkg.packageName), ok = true)
                                }
                                OpenCodeNpmRow(
                                    item = pkg,
                                    onInstall = if (skillsTarget.remoteUrl == null) ({ pendingNpm = pkg.packageName }) else null,
                                    onCopy = copySpec,
                                    onOpenDetail = {
                                        activeDetail = PlazaItemDetailSpec(
                                            title = pkg.packageName,
                                            subtitle = if (pkg.version.isNotBlank()) "v${pkg.version}" else "OpenCode npm",
                                            description = pkg.description,
                                            brandHint = "opencode npm ${pkg.packageName}",
                                            fallbackKind = "plugin",
                                            metadata = listOf(
                                                DsKeyValueItem(context.getString(R.string.ext_plaza_detail_source), "npm"),
                                                DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), pkg.packageName, monospace = true)
                                            ),
                                            docsUrl = pkg.npmUrl.takeIf { it.isNotBlank() },
                                            primaryLabel = context.getString(if (skillsTarget.remoteUrl == null) R.string.agclio_opencode_native_plugin_install else R.string.ext_plaza_skills_install_action),
                                            onPrimaryClick = {
                                                activeDetail = null
                                                if (skillsTarget.remoteUrl == null) pendingNpm = pkg.packageName else copySpec()
                                            }
                                        )
                                    }
                                )
                            }
                        }
                    }
                }

                if (matchedSources.isEmpty() && matchedNativePlugins.isEmpty() && (!showNpm || npmItems.isEmpty()) && !pluginsLoading && !npmLoading) {
                    DsEmptyState(DsRoundedIcons.Extensions, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
                }
            }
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
