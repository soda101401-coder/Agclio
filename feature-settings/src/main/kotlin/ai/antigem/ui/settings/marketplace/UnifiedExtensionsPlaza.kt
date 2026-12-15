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
import ai.antigem.ui.designsystem.DsStatusTone
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private enum class UnifiedPlazaFilter {
    ALL, MCP, SKILLS, PLUGINS, CN, FREE, GLOBAL, REGISTRY, MODELSCOPE, TRENDING
}

/**
 * 统一「发现广场」单页信息流：无多层嵌套 Tab，直接浏览并一键安装 MCP / Skills / 插件，
 * 需密钥 MCP 在卡片内联平滑展开输入框；安装后点击「已安装 · 配置」直达设置页。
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
    var filter by rememberSaveable { mutableStateOf(UnifiedPlazaFilter.ALL) }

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
    var detailItem by remember { mutableStateOf<PlazaItemDetailRequest?>(null) }
    val unavailable = remember { mutableStateMapOf<AgentKind, Boolean>() }
    var npmLoading by remember { mutableStateOf(false) }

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

    LaunchedEffect(filter) {
        if (filter == UnifiedPlazaFilter.PLUGINS) loadPlugins()
    }
    LaunchedEffect(filter, query) {
        when (filter) {
            UnifiedPlazaFilter.REGISTRY -> {
                if (query.isNotBlank()) delay(350)
                if ((query.trim().isEmpty() && !registryLoadedOnce) || query.trim().length >= 3) {
                    loadRegistry(reset = true)
                }
            }
            UnifiedPlazaFilter.MODELSCOPE -> {
                if (query.isNotBlank()) delay(350)
                if (!modelScopeLoadedOnce || query.isNotBlank()) loadModelScope()
            }
            UnifiedPlazaFilter.TRENDING -> {
                if (query.isNotBlank()) delay(350)
                if (!trendingLoadedOnce || query.isNotBlank()) loadTrendingSkills()
            }
            UnifiedPlazaFilter.PLUGINS -> {
                if (AgentKind.OPENCODE in enabledAgents && openCode != null) {
                    if (query.isNotBlank()) delay(350)
                    loadNpm()
                }
            }
            else -> Unit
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

    detailItem?.let { req ->
        PlazaItemDetailBottomSheet(
            request = req,
            onDismiss = { detailItem = null }
        )
    }

    fun inspectMcpPreset(preset: McpPlazaPreset, installed: Boolean) {
        val regionLabel = context.getString(
            if (preset.region == McpPlazaRegion.CN) R.string.ext_plaza_region_cn else R.string.ext_plaza_region_global
        )
        val authBadge = when (preset.authType) {
            McpPlazaAuthType.NONE -> PlazaDetailBadge(context.getString(R.string.ext_plaza_badge_no_key), DsStatusTone.SUCCESS, lifecycleDot = true)
            McpPlazaAuthType.API_KEY_HEADER, McpPlazaAuthType.API_KEY_QUERY -> PlazaDetailBadge(context.getString(R.string.ext_plaza_badge_api_key), DsStatusTone.WARNING, lifecycleDot = true)
            McpPlazaAuthType.OAUTH -> PlazaDetailBadge(context.getString(R.string.ext_plaza_badge_oauth), DsStatusTone.NEUTRAL, lifecycleDot = true)
        }
        val needsKey = preset.authType == McpPlazaAuthType.API_KEY_HEADER ||
            preset.authType == McpPlazaAuthType.API_KEY_QUERY
        detailItem = PlazaItemDetailRequest(
            title = preset.name,
            description = preset.description,
            badges = listOf(
                PlazaDetailBadge(context.getString(R.string.ext_plaza_type_mcp)),
                PlazaDetailBadge(regionLabel),
                authBadge
            ),
            metadata = buildList {
                add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_region), regionLabel))
                add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_auth), authBadge.label))
                if (preset.transport.isNotBlank()) {
                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_transport), preset.transport, monospace = true))
                }
                if (preset.url.isNotBlank()) {
                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_endpoint), preset.url, monospace = true))
                }
            },
            docsUrl = preset.docsUrl.takeIf { it.isNotBlank() },
            primaryActionLabel = context.getString(
                if (installed) R.string.ext_plaza_installed_configure else R.string.ext_plaza_skills_install_action
            ),
            primaryActionKind = if (installed) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY,
            onPrimaryAction = {
                if (installed) onNavigateToInstalled()
                else if (needsKey) openKeyCardId = preset.id
                else installMcpPreset(preset, null)
            }
        )
    }

    fun inspectRegistryEntry(entry: McpRegistryEntry, installed: Boolean, isModelScope: Boolean) {
        val firstRemote = entry.remotes.firstOrNull { it.type.lowercase() in setOf("streamable-http", "http") } ?: entry.remotes.firstOrNull()
        val requiredHeaders = firstRemote?.requiredHeaders.orEmpty()
        val needsDrawer = isModelScope || entry.isHostedPersonal || firstRemote == null || requiredHeaders.any { it.isRequired }
        val supported = installed || firstRemote == null || firstRemote.type.lowercase() in setOf("http", "streamable-http")
        detailItem = PlazaItemDetailRequest(
            title = entry.title.ifBlank { entry.name },
            subtitle = entry.name.takeIf { entry.title.isNotBlank() && it != entry.title }.orEmpty(),
            description = entry.description,
            badges = buildList {
                add(PlazaDetailBadge(context.getString(R.string.ext_plaza_type_mcp)))
                if (entry.isHostedPersonal) {
                    add(PlazaDetailBadge(context.getString(R.string.ext_plaza_badge_hosted_personal), DsStatusTone.WARNING, lifecycleDot = true))
                } else if (firstRemote != null) {
                    add(PlazaDetailBadge(firstRemote.type))
                }
            },
            metadata = buildList {
                if (entry.source.isNotBlank()) {
                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_source), entry.source))
                }
                if (entry.version.isNotBlank()) {
                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_version), entry.version, monospace = true))
                }
                if (firstRemote != null) {
                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_transport), firstRemote.type, monospace = true))
                    if (firstRemote.url.isNotBlank()) {
                        add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_endpoint), firstRemote.url, monospace = true))
                    }
                }
            },
            docsUrl = entry.docsUrl.takeIf { it.isNotBlank() },
            primaryActionLabel = if (supported) {
                context.getString(if (installed) R.string.ext_plaza_installed_configure else R.string.ext_plaza_skills_install_action)
            } else null,
            primaryActionKind = if (installed) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY,
            onPrimaryAction = if (supported) {
                {
                    if (installed) onNavigateToInstalled()
                    else if (needsDrawer) openKeyCardId = entry.id
                    else installRegistryRemote(entry, null, emptyMap())
                }
            } else null
        )
    }

    fun inspectPluginSource(src: PluginMarketplaceSourcePreset, targets: List<AgentKind>) {
        val singleTarget = targets.singleOrNull()
        detailItem = PlazaItemDetailRequest(
            title = src.name,
            subtitle = src.repo,
            description = src.description,
            badges = buildList {
                add(PlazaDetailBadge(context.getString(R.string.ext_plaza_type_plugin)))
                src.targetAgents.forEach { add(PlazaDetailBadge(plazaAgentLabel(it))) }
            },
            metadata = listOf(
                DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), src.repo, monospace = true)
            ),
            docsUrl = "https://github.com/${src.repo}",
            primaryActionLabel = singleTarget?.let { context.getString(R.string.ext_plaza_skills_install_action) },
            onPrimaryAction = singleTarget?.let { t -> { addPluginSource(src, t) } }
        )
    }

    fun inspectOpenCodeNpm(pkg: OpenCodeNpmPluginItem, onCopyPkg: () -> Unit, canInstall: Boolean) {
        detailItem = PlazaItemDetailRequest(
            title = pkg.packageName,
            description = pkg.description,
            badges = buildList {
                add(PlazaDetailBadge(context.getString(R.string.ext_plaza_type_plugin)))
                add(PlazaDetailBadge("npm"))
                if (pkg.version.isNotBlank()) add(PlazaDetailBadge("v${pkg.version}"))
            },
            metadata = buildList {
                add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_package), pkg.packageName, monospace = true))
                if (pkg.version.isNotBlank()) {
                    add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_version), pkg.version, monospace = true))
                }
            },
            docsUrl = pkg.npmUrl.takeIf { it.isNotBlank() },
            secondaryActionLabel = context.getString(R.string.ext_plaza_detail_copy_package),
            secondaryActionIcon = DsRoundedIcons.Copy,
            onSecondaryAction = onCopyPkg,
            primaryActionLabel = if (canInstall) context.getString(R.string.agclio_opencode_native_plugin_install) else null,
            onPrimaryAction = if (canInstall) ({ pendingNpm = pkg.packageName }) else null
        )
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        DsSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.ext_plaza_mcp_search_hint),
            clearDescription = stringResource(R.string.ext_plaza_cancel),
            modifier = Modifier.fillMaxWidth(),
            onSearch = {
                scope.launch {
                    when (filter) {
                        UnifiedPlazaFilter.REGISTRY -> loadRegistry(reset = true)
                        UnifiedPlazaFilter.MODELSCOPE -> loadModelScope()
                        UnifiedPlazaFilter.TRENDING -> loadTrendingSkills()
                        UnifiedPlazaFilter.PLUGINS -> if (openCode != null && AgentKind.OPENCODE in enabledAgents) loadNpm()
                        else -> Unit
                    }
                }
            }
        )

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            DsPresetChip(stringResource(R.string.ext_plaza_filter_all), filter == UnifiedPlazaFilter.ALL, { filter = UnifiedPlazaFilter.ALL })
            DsPresetChip(stringResource(R.string.ext_plaza_type_mcp), filter == UnifiedPlazaFilter.MCP, { filter = UnifiedPlazaFilter.MCP })
            DsPresetChip(stringResource(R.string.ext_plaza_type_skill), filter == UnifiedPlazaFilter.SKILLS, { filter = UnifiedPlazaFilter.SKILLS })
            DsPresetChip(stringResource(R.string.ext_plaza_type_plugin), filter == UnifiedPlazaFilter.PLUGINS, { filter = UnifiedPlazaFilter.PLUGINS })
            DsPresetChip(stringResource(R.string.ext_plaza_filter_cn), filter == UnifiedPlazaFilter.CN, { filter = UnifiedPlazaFilter.CN })
            DsPresetChip(stringResource(R.string.ext_plaza_filter_free), filter == UnifiedPlazaFilter.FREE, { filter = UnifiedPlazaFilter.FREE })
            DsPresetChip(stringResource(R.string.ext_plaza_filter_global), filter == UnifiedPlazaFilter.GLOBAL, { filter = UnifiedPlazaFilter.GLOBAL })
            DsPresetChip(stringResource(R.string.ext_plaza_filter_registry), filter == UnifiedPlazaFilter.REGISTRY, { filter = UnifiedPlazaFilter.REGISTRY })
            DsPresetChip(stringResource(R.string.ext_plaza_filter_modelscope), filter == UnifiedPlazaFilter.MODELSCOPE, { filter = UnifiedPlazaFilter.MODELSCOPE })
            DsPresetChip(stringResource(R.string.ext_plaza_skills_filter_trending), filter == UnifiedPlazaFilter.TRENDING, { filter = UnifiedPlazaFilter.TRENDING })
        }

        val q = query.trim().lowercase()

        when (filter) {
            UnifiedPlazaFilter.REGISTRY -> {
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
                            val rUrl = (entry.remotes.firstOrNull { it.type.lowercase() in setOf("streamable-http", "http") } ?: entry.remotes.firstOrNull())?.url?.trim()?.trimEnd('/')
                            val installed = rUrl != null && rUrl in existingUrls
                            OnlineRegistryRow(
                                entry = entry,
                                installed = installed,
                                drawerOpen = openKeyCardId == entry.id,
                                busy = busyKeys["reg:${entry.id}"] == true,
                                onToggleDrawer = { openKeyCardId = if (openKeyCardId == entry.id) null else entry.id },
                                onInstallDirect = { installRegistryRemote(entry, null, emptyMap()) },
                                onInstallWithInputs = { customUrl, headers -> installRegistryRemote(entry, customUrl, headers) },
                                onConfigure = onNavigateToInstalled,
                                onInspect = { inspectRegistryEntry(entry, installed, isModelScope = false) }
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

            UnifiedPlazaFilter.MODELSCOPE -> {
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
                            OnlineRegistryRow(
                                entry = entry,
                                installed = installed,
                                drawerOpen = openKeyCardId == entry.id,
                                busy = busyKeys["reg:${entry.id}"] == true,
                                onToggleDrawer = { openKeyCardId = if (openKeyCardId == entry.id) null else entry.id },
                                onInstallDirect = { openKeyCardId = entry.id },
                                onInstallWithInputs = { customUrl, headers -> installRegistryRemote(entry, customUrl, headers) },
                                onConfigure = onNavigateToInstalled,
                                onInspect = { inspectRegistryEntry(entry, installed, isModelScope = true) }
                            )
                        }
                    }
                }
            }

            UnifiedPlazaFilter.TRENDING -> {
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
                            TrendingSkillRow(
                                item = item,
                                installed = installed,
                                onInstall = {
                                    onInspectSkillRepo(
                                        SkillsInstallSheetRequest(
                                            title = item.name.ifBlank { item.skillId },
                                            sourceRepo = item.sourceRepo,
                                            preselectSkillId = item.skillId
                                        )
                                    )
                                },
                                onConfigure = onNavigateToInstalled
                            )
                        }
                    }
                }
            }

            else -> {
                val showMcps = filter in setOf(
                    UnifiedPlazaFilter.ALL, UnifiedPlazaFilter.MCP, UnifiedPlazaFilter.CN,
                    UnifiedPlazaFilter.FREE, UnifiedPlazaFilter.GLOBAL
                )
                val showSkills = filter in setOf(
                    UnifiedPlazaFilter.ALL, UnifiedPlazaFilter.SKILLS, UnifiedPlazaFilter.CN,
                    UnifiedPlazaFilter.FREE, UnifiedPlazaFilter.GLOBAL
                )
                val showPlugins = filter in setOf(
                    UnifiedPlazaFilter.ALL, UnifiedPlazaFilter.PLUGINS, UnifiedPlazaFilter.GLOBAL
                )

                val matchedMcps = if (!showMcps) emptyList() else McpPlazaCatalog.allPresets.filter { preset ->
                    val regionOk = when (filter) {
                        UnifiedPlazaFilter.CN -> preset.region == McpPlazaRegion.CN
                        UnifiedPlazaFilter.GLOBAL -> preset.region == McpPlazaRegion.GLOBAL
                        UnifiedPlazaFilter.FREE -> preset.authType == McpPlazaAuthType.NONE
                        else -> true
                    }
                    val queryOk = q.isEmpty() || preset.name.lowercase().contains(q) ||
                        preset.description.lowercase().contains(q) || preset.category.lowercase().contains(q)
                    regionOk && queryOk
                }

                val matchedSkills = if (!showSkills) emptyList() else SkillsPlazaCatalog.curatedRepos.filter { repo ->
                    val regionOk = when (filter) {
                        UnifiedPlazaFilter.CN -> repo.category == SkillsPlazaCategory.CN_DEV
                        UnifiedPlazaFilter.GLOBAL -> repo.category == SkillsPlazaCategory.OFFICIAL
                        else -> true
                    }
                    val queryOk = q.isEmpty() || repo.title.lowercase().contains(q) ||
                        repo.repo.lowercase().contains(q) || repo.description.lowercase().contains(q)
                    regionOk && queryOk
                }

                val matchedSources = if (!showPlugins) emptyList() else PluginsPlazaCatalog.curatedMarketplaceSources.filter { src ->
                    q.isEmpty() || src.name.lowercase().contains(q) ||
                        src.repo.lowercase().contains(q) || src.description.lowercase().contains(q)
                }

                val matchedNativePlugins = if (filter != UnifiedPlazaFilter.PLUGINS) emptyList() else pluginItems.filter { p ->
                    q.isEmpty() || p.displayName.lowercase().contains(q) || p.description.lowercase().contains(q)
                }

                if (filter == UnifiedPlazaFilter.PLUGINS) {
                    DsHintBanner(stringResource(R.string.ext_plaza_plugin_hint), tone = DsStatusTone.NEUTRAL)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        enabledAgents.filter {
                            when (it) {
                                AgentKind.AGY -> skillsTarget.remoteUrl == null
                                AgentKind.CODEX -> codex != null
                                AgentKind.CLAUDE -> claude != null
                                AgentKind.OPENCODE -> openCode != null
                                AgentKind.DSH -> dsh != null
                            }
                        }.forEach { agent ->
                            DsButton(plazaAgentLabel(agent), { onOpenPlugins(agent) }, kind = DsButtonKind.TEXT, size = DsButtonSize.COMPACT)
                        }
                    }
                    if (unavailable.isNotEmpty()) DsHintBanner(
                        stringResource(R.string.ext_plaza_unavailable, unavailable.keys.joinToString { plazaAgentLabel(it) }),
                        tone = DsStatusTone.DANGER
                    )
                }
                if (filter != UnifiedPlazaFilter.PLUGINS && matchedMcps.isEmpty() && matchedSkills.isEmpty() && matchedSources.isEmpty() && matchedNativePlugins.isEmpty()) {
                    DsEmptyState(DsRoundedIcons.Extensions, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
                } else {
                    DsGroupedCard(Modifier.fillMaxWidth()) {
                        var rowIdx = 0
                        matchedMcps.forEach { preset ->
                            if (rowIdx++ > 0) DsHairlineDivider()
                            val normalizedUrl = preset.url.trim().trimEnd('/')
                            val installed = normalizedUrl in existingUrls || preset.slug.lowercase() in existingNames
                            UnifiedMcpPresetRow(
                                preset = preset,
                                installed = installed,
                                drawerOpen = openKeyCardId == preset.id,
                                prefilledKey = savedKeyGroups[preset.sharedKeyGroup].orEmpty(),
                                busy = busyKeys["mcp:${preset.id}"] == true,
                                onInstallClick = {
                                    val needsKey = preset.authType == McpPlazaAuthType.API_KEY_HEADER ||
                                        preset.authType == McpPlazaAuthType.API_KEY_QUERY
                                    if (needsKey) {
                                        openKeyCardId = if (openKeyCardId == preset.id) null else preset.id
                                    } else {
                                        installMcpPreset(preset, null)
                                    }
                                },
                                onConfirmKeyInstall = { key -> installMcpPreset(preset, key) },
                                onCloseDrawer = { openKeyCardId = null },
                                onConfigure = onNavigateToInstalled,
                                onInspect = { inspectMcpPreset(preset, installed) }
                            )
                        }

                        matchedSkills.forEach { repo ->
                            if (rowIdx++ > 0) DsHairlineDivider()
                            UnifiedSkillRepoRow(
                                repo = repo,
                                onInstall = {
                                    onInspectSkillRepo(SkillsInstallSheetRequest(repo.title, repo.repo))
                                }
                            )
                        }

                        matchedSources.forEach { src ->
                            if (rowIdx++ > 0) DsHairlineDivider()
                            val targets = src.targetAgents.filter { t ->
                                (t == AgentKind.CLAUDE && claude != null && AgentKind.CLAUDE in enabledAgents) ||
                                    (t == AgentKind.CODEX && codex != null && AgentKind.CODEX in enabledAgents)
                            }
                            UnifiedPluginSourceRow(
                                preset = src,
                                availableTargets = targets,
                                isBusy = { t -> busyKeys["src:${src.id}:${t.name}"] == true },
                                onAddSource = { t -> addPluginSource(src, t) },
                                onInspect = { inspectPluginSource(src, targets) }
                            )
                        }
                    }

                    if (filter == UnifiedPlazaFilter.PLUGINS) {
                        if (pluginsLoading && matchedNativePlugins.isEmpty()) {
                            DsLoadingRow(stringResource(R.string.ext_plaza_plugins_section_catalog))
                        } else if (matchedNativePlugins.isNotEmpty()) {
                            DsSectionHeader(title = stringResource(R.string.ext_plaza_plugins_section_catalog))
                            DsGroupedCard(Modifier.fillMaxWidth()) {
                                matchedNativePlugins.forEachIndexed { i, item ->
                                    if (i > 0) DsHairlineDivider()
                                    UnifiedNativePluginRow(
                                        item = item,
                                        busy = busyKeys["plug:${item.id}"] == true,
                                        onInstall = { installNativePlugin(item) },
                                        onConfigure = { onOpenPlugins(item.targetAgent) }
                                    )
                                }
                            }
                        }

                        if (AgentKind.OPENCODE in enabledAgents && openCode != null) {
                            DsSectionHeader(title = stringResource(R.string.ext_plaza_plugins_section_opencode_npm))
                            if (npmLoading && npmItems.isEmpty()) {
                                DsLoadingRow(stringResource(R.string.ext_plaza_plugins_section_opencode_npm))
                            } else if (npmItems.isNotEmpty()) {
                                DsGroupedCard(Modifier.fillMaxWidth()) {
                                    npmItems.forEachIndexed { i, pkg ->
                                        if (i > 0) DsHairlineDivider()
                                        val copyPkg = {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("opencode-plugin", pkg.packageName))
                                            plazaToast(context.getString(R.string.ext_plaza_plugins_opencode_copy_toast, pkg.packageName), ok = true)
                                        }
                                        val canInstallNpm = skillsTarget.remoteUrl == null
                                        OpenCodeNpmRow(
                                            item = pkg,
                                            onInstall = if (canInstallNpm) ({ pendingNpm = pkg.packageName }) else null,
                                            onCopy = copyPkg,
                                            onInspect = { inspectOpenCodeNpm(pkg, copyPkg, canInstallNpm) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
