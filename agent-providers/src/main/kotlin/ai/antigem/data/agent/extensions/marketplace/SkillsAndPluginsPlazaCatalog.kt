package ai.antigem.data.agent.extensions.marketplace

import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.data.agent.agy.AgyPluginMarketplace
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.claude.ClaudePluginsResponse
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.domain.model.AgentKind
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

object SkillsPlazaCatalog {

    val curatedRepos: List<SkillsPlazaRepoPreset> = listOf(
        SkillsPlazaRepoPreset(
            id = "anthropics-skills",
            repo = "anthropics/skills",
            title = "Anthropic Official Skills",
            description = "Anthropic 官方技能仓库，涵盖文档处理、前端设计、MCP 构建与工程工作流。",
            category = SkillsPlazaCategory.OFFICIAL,
            skillCountHint = 16,
            starsHint = 30000
        ),
        SkillsPlazaRepoPreset(
            id = "vercel-labs-agent-skills",
            repo = "vercel-labs/agent-skills",
            title = "Vercel Labs Agent Skills",
            description = "Vercel 官方 Agent 技能合集，聚焦 React、Next.js 性能与 Web 设计规范。",
            category = SkillsPlazaCategory.OFFICIAL,
            skillCountHint = 8,
            starsHint = 12000
        ),
        SkillsPlazaRepoPreset(
            id = "vercel-labs-skills",
            repo = "vercel-labs/skills",
            title = "Vercel Labs Skills CLI & Catalog",
            description = "Vercel Labs 通用技能规范与 skills.sh 生态核心技能模板。",
            category = SkillsPlazaCategory.OFFICIAL,
            skillCountHint = 6,
            starsHint = 8000
        ),
        SkillsPlazaRepoPreset(
            id = "openai-skills",
            repo = "openai/skills",
            title = "OpenAI Official Skills",
            description = "OpenAI 官方 Codex / Agent 技能仓库，提供系统与精选开发工作流。",
            category = SkillsPlazaCategory.OFFICIAL,
            skillCountHint = 12,
            starsHint = 15000
        ),
        SkillsPlazaRepoPreset(
            id = "microsoft-skills",
            repo = "microsoft/skills",
            title = "Microsoft Official Skills",
            description = "Microsoft 官方工程与云开发技能集合，覆盖 Azure、TypeScript 与 .NET。",
            category = SkillsPlazaCategory.OFFICIAL,
            skillCountHint = 10,
            starsHint = 6000
        ),
        SkillsPlazaRepoPreset(
            id = "nature-skills",
            repo = "yuan1z0825/nature-skills",
            title = "Nature Skills",
            description = "中文科研与自然语言写作技能合集，支持论文润色、文献研读与图表规范。",
            category = SkillsPlazaCategory.CN_DEV,
            skillCountHint = 10,
            starsHint = 1200
        ),
        SkillsPlazaRepoPreset(
            id = "baoyu-skills",
            repo = "JimLiu/baoyu-skills",
            title = "宝玉 Skills",
            description = "宝玉开源的中文内容创作、技术翻译、配图与发布自动化技能集。",
            category = SkillsPlazaCategory.CN_DEV,
            skillCountHint = 14,
            starsHint = 4500
        ),
        SkillsPlazaRepoPreset(
            id = "larksuite-cli",
            repo = "larksuite/cli",
            title = "飞书开放平台 CLI & Skills",
            description = "飞书官方 CLI 与 Agent 技能，支持飞书文档、多维表格与消息自动化。",
            category = SkillsPlazaCategory.CN_DEV,
            skillCountHint = 6,
            starsHint = 1800
        ),
        SkillsPlazaRepoPreset(
            id = "dbskill",
            repo = "dontbesilent2025/dbskill",
            title = "DBSkill 中文效率技能",
            description = "中文开发与效率工作流技能库，涵盖需求分析、代码审查与知识整理。",
            category = SkillsPlazaCategory.CN_DEV,
            skillCountHint = 8,
            starsHint = 900
        ),
        SkillsPlazaRepoPreset(
            id = "wechatpay-skills",
            repo = "wechatpay-apiv3/wechatpay-skills",
            title = "微信支付 APIv3 官方 Skills",
            description = "微信支付官方 APIv3 接入技能，辅助签名验证、回调处理与支付接口开发。",
            category = SkillsPlazaCategory.CN_DEV,
            skillCountHint = 5,
            starsHint = 700
        ),
        SkillsPlazaRepoPreset(
            id = "skills-zh",
            repo = "MarcelLeon/skills-zh",
            title = "Skills-ZH 中文精选技能",
            description = "社区维护的中文精选 Agent 技能合集，适配多款主流编码代理。",
            category = SkillsPlazaCategory.CN_DEV,
            skillCountHint = 12,
            starsHint = 1100
        )
    )
}

object SkillsPlazaClient {

    private const val SKILLS_SH_TRENDING_BASE = "https://skills.sh/api/skills/trending/"
    private const val SKILLS_SH_SEARCH_BASE = "https://skills.sh/api/search"
    private const val USER_AGENT = "Agclio-Android"

    private val officialOrgs = setOf("anthropics", "vercel-labs", "openai", "microsoft", "google")

    private val httpClient: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun fetchTrending(page: Int = 0): Result<List<SkillsDirectoryItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val safePage = page.coerceAtLeast(0)
            val request = Request.Builder()
                .url("$SKILLS_SH_TRENDING_BASE$safePage")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
            val body = httpClient.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "skills.sh trending HTTP ${response.code}" }
                response.body?.string() ?: error("Empty response from skills.sh trending")
            }
            parseSkillsShJson(body)
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun search(query: String, limit: Int = 30): Result<List<SkillsDirectoryItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = SKILLS_SH_SEARCH_BASE.toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .addQueryParameter("limit", limit.coerceIn(1, 100).toString())
                .build()
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
            val body = httpClient.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "skills.sh search HTTP ${response.code}" }
                response.body?.string() ?: error("Empty response from skills.sh search")
            }
            parseSkillsShJson(body)
        }.onFailure { if (it is CancellationException) throw it }
    }

    internal fun parseSkillsShJson(raw: String): List<SkillsDirectoryItem> {
        val parsed = json.parseToJsonElement(raw.trim())
        val itemsArray: JsonArray = when (parsed) {
            is JsonArray -> parsed
            is JsonObject -> (parsed["skills"] as? JsonArray)
                ?: (parsed["items"] as? JsonArray)
                ?: (parsed["data"] as? JsonArray)
                ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        val seen = LinkedHashSet<String>()
        return itemsArray.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val rawId = obj.str("id")
            val sourceRepo = obj.str("source")
                ?: obj.str("sourceRepo")
                ?: obj.str("repo")
                ?: rawId?.let { inferRepoFromId(it) }
                ?: return@mapNotNull null
            val skillId = obj.str("skillId")
                ?: obj.str("slug")
                ?: rawId?.substringAfterLast('/')
                ?: obj.str("name")
                ?: return@mapNotNull null
            val name = obj.str("name") ?: obj.str("title") ?: skillId
            val id = rawId ?: "$sourceRepo/$skillId"
            if (!seen.add(id)) return@mapNotNull null
            val installs = obj.long("installs") ?: obj.long("installCount") ?: 0L
            val org = sourceRepo.substringBefore('/').lowercase()
            val isOfficial = obj.bool("isOfficial")
                ?: obj.bool("official")
                ?: (org in officialOrgs)
            SkillsDirectoryItem(
                id = id,
                sourceRepo = sourceRepo,
                skillId = skillId,
                name = name,
                installs = installs,
                isOfficial = isOfficial
            )
        }
    }

    private fun inferRepoFromId(id: String): String? {
        val parts = id.split('/').filter { it.isNotBlank() }
        return if (parts.size >= 3) "${parts[0]}/${parts[1]}" else null
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull
}

object PluginsPlazaCatalog {

    val curatedMarketplaceSources: List<PluginMarketplaceSourcePreset> = listOf(
        PluginMarketplaceSourcePreset(
            id = "anthropic-claude-plugins-official",
            repo = PlazaPicks.CLAUDE_SOURCE,
            name = "Anthropic Official Plugins",
            description = "Anthropic 官方维护的 Claude Code 插件市场，涵盖代码审查、LSP、MCP 与开发工作流。",
            targetAgents = setOf(AgentKind.CLAUDE, AgentKind.CODEX),
            pluginCountHint = 20
        ),
        PluginMarketplaceSourcePreset(
            id = "anthropic-skills-market",
            repo = "anthropics/skills",
            name = "Anthropic Skills Marketplace",
            description = "Anthropic 官方技能与插件源，包含文档生成、前端设计与工程模板。",
            targetAgents = setOf(AgentKind.CLAUDE, AgentKind.CODEX),
            pluginCountHint = 16
        ),
        PluginMarketplaceSourcePreset(
            id = "wshobson-agents",
            repo = "wshobson/agents",
            name = "wshobson Agents Marketplace",
            description = "社区热门多角色子代理与专业开发插件市场。",
            targetAgents = setOf(AgentKind.CLAUDE),
            pluginCountHint = 60
        ),
        PluginMarketplaceSourcePreset(
            id = "phuryn-pm-skills",
            repo = "phuryn/pm-skills",
            name = "PM Skills Marketplace",
            description = "面向产品经理的需求拆解、PRD、调研与路线图插件集合。",
            targetAgents = setOf(AgentKind.CLAUDE),
            pluginCountHint = 15
        ),
        PluginMarketplaceSourcePreset(
            id = "fivetaku-gptaku-plugins",
            repo = "fivetaku/gptaku_plugins",
            name = "GPTaku Plugins",
            description = "实用型工程效率与自动化插件市场源。",
            targetAgents = setOf(AgentKind.CLAUDE),
            pluginCountHint = 10
        ),
        PluginMarketplaceSourcePreset(
            id = "obra-superpowers-marketplace",
            repo = "obra/superpowers-marketplace",
            name = "Superpowers Marketplace",
            description = "Superpowers 工程纪律与系统化 TDD / 规划插件市场。",
            targetAgents = setOf(AgentKind.CLAUDE, AgentKind.CODEX),
            pluginCountHint = 8
        ),
        PluginMarketplaceSourcePreset(
            id = "numman-ali-n-skills",
            repo = "numman-ali/n-skills",
            name = "n-skills Marketplace",
            description = "跨代理工程与调试技能插件市场源。",
            targetAgents = setOf(AgentKind.CLAUDE, AgentKind.CODEX),
            pluginCountHint = 12
        ),
        PluginMarketplaceSourcePreset(
            id = "openai-plugins",
            repo = "openai/plugins",
            name = "OpenAI Codex Plugins",
            description = "OpenAI 官方 Codex 插件市场源，包含官方集成与工作流插件。",
            targetAgents = setOf(AgentKind.CODEX),
            pluginCountHint = 15
        )
    )
}

object PluginsPlazaClient {

    private const val NPM_SEARCH_BASE = "https://registry.npmjs.org/-/v1/search"
    private const val USER_AGENT = "Agclio-Android"

    private val httpClient: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun searchOpenCodeNpmPlugins(
        query: String = "",
        size: Int = 20
    ): Result<List<OpenCodeNpmPluginItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = query.trim()
            val searchText = when {
                trimmed.isEmpty() -> "opencode-plugin"
                trimmed.contains("opencode", ignoreCase = true) -> trimmed
                else -> "opencode-plugin $trimmed"
            }
            val url = NPM_SEARCH_BASE.toHttpUrl().newBuilder()
                .addQueryParameter("text", searchText)
                .addQueryParameter("size", size.coerceIn(1, 100).toString())
                .build()
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
            val body = httpClient.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "npm registry search HTTP ${response.code}" }
                response.body?.string() ?: error("Empty response from npm registry search")
            }
            parseNpmSearchJson(body)
        }.onFailure { if (it is CancellationException) throw it }
    }

    internal fun parseNpmSearchJson(raw: String): List<OpenCodeNpmPluginItem> {
        val root = json.parseToJsonElement(raw.trim()) as? JsonObject ?: return emptyList()
        val objects = root["objects"] as? JsonArray ?: return emptyList()
        return objects.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val pkg = obj["package"] as? JsonObject ?: return@mapNotNull null
            val packageName = pkg.str("name") ?: return@mapNotNull null
            val version = pkg.str("version").orEmpty()
            val description = pkg.str("description").orEmpty()
            val links = pkg["links"] as? JsonObject
            val npmUrl = links?.str("npm")
                ?: links?.str("homepage")
                ?: "https://www.npmjs.com/package/$packageName"
            OpenCodeNpmPluginItem(
                packageName = packageName,
                version = version,
                description = description,
                npmUrl = npmUrl
            )
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
}

object PluginsPlazaAggregator {

    private const val CLAUDE_LOAD_TIMEOUT_MS = 4_000L
    private const val CODEX_RPC_TIMEOUT_MS = 15_000L

    suspend fun loadAll(
        agyNative: AgyNativePluginManager?,
        claude: ClaudeConfigManager?,
        codex: CodexChatBackend?,
        dsh: DshChatBackend?,
        enabledAgents: Set<AgentKind>,
        onUnavailable: (AgentKind) -> Unit = {}
    ): List<UnifiedPluginItem> = coroutineScope {
        val agyDeferred = async {
            if (AgentKind.AGY !in enabledAgents || agyNative == null) emptyList()
            else safeLoad({ onUnavailable(AgentKind.AGY) }) { loadAgyPlugins(agyNative) }
        }
        val claudeDeferred = async {
            if (AgentKind.CLAUDE !in enabledAgents || claude == null) emptyList()
            else safeLoad({ onUnavailable(AgentKind.CLAUDE) }) { loadClaudePlugins(claude) }
        }
        val codexDeferred = async {
            if (AgentKind.CODEX !in enabledAgents || codex == null) emptyList()
            else safeLoad({ onUnavailable(AgentKind.CODEX) }) { loadCodexPlugins(codex) }
        }
        val dshDeferred = async {
            if (AgentKind.DSH !in enabledAgents || dsh == null || !dsh.connected.value) emptyList()
            else safeLoad({ onUnavailable(AgentKind.DSH) }) { loadDshPlugins(dsh) }
        }
        agyDeferred.await() + claudeDeferred.await() + codexDeferred.await() + dshDeferred.await()
    }

    private suspend inline fun safeLoad(unavailable: () -> Unit, block: () -> List<UnifiedPluginItem>): List<UnifiedPluginItem> =
        runCatching { block() }
            .onFailure { if (it is CancellationException) throw it else unavailable() }
            .getOrDefault(emptyList())

    private suspend fun loadAgyPlugins(manager: AgyNativePluginManager): List<UnifiedPluginItem> {
        val installedByName = manager.inspect().plugins
            .associateBy { it.name }

        val items = mutableListOf<UnifiedPluginItem>()
        val seenNames = LinkedHashSet<String>()

        for (marketplace in AgyPluginMarketplace.entries) {
            val catalog = runCatching { manager.fetchMarketplaceCatalog(marketplace, forceRefresh = false) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrElse { manager.cachedMarketplaceCatalog(marketplace).orEmpty() }
            val sourceLabel = when (marketplace) {
                AgyPluginMarketplace.GOOGLE -> "AGY Official"
                AgyPluginMarketplace.PARTNER -> "AGY Partners"
            }
            for (plugin in catalog) {
                val installed = installedByName[plugin.name]
                seenNames.add(plugin.name)
                items += UnifiedPluginItem(
                    id = "agy:${marketplace.source}:${plugin.name}",
                    name = plugin.name,
                    displayName = plugin.displayName,
                    description = plugin.description,
                    category = plugin.category.orEmpty(),
                    logoUrl = plugin.logoUrl,
                    targetAgent = AgentKind.AGY,
                    sourceLabel = sourceLabel,
                    installSpec = "${plugin.name}@${marketplace.source}",
                    installed = installed != null,
                    enabled = installed?.enabled,
                    agyMarketplace = marketplace.source
                )
            }
        }

        for ((name, installed) in installedByName) {
            if (name in seenNames) continue
            items += UnifiedPluginItem(
                id = "agy:local:$name",
                name = name,
                displayName = name,
                description = "",
                category = "",
                logoUrl = null,
                targetAgent = AgentKind.AGY,
                sourceLabel = installed.source?.takeIf { it.isNotBlank() } ?: "AGY Installed",
                installSpec = name,
                installed = true,
                enabled = installed.enabled,
                agyMarketplace = installed.source
            )
        }
        return items
    }

    private suspend fun loadClaudePlugins(manager: ClaudeConfigManager): List<UnifiedPluginItem> {
        val response = manager.plugins.value ?: run {
            manager.loadPlugins()
            withTimeoutOrNull(CLAUDE_LOAD_TIMEOUT_MS) {
                combine(manager.plugins, manager.pluginsError) { plugins, error -> plugins to error }
                    .first { (plugins, error) -> plugins != null || error != null }
                    .first
            }
        } ?: error("Claude inventory unavailable")
        return claudeItems(response)
    }

    fun claudeItems(response: ClaudePluginsResponse): List<UnifiedPluginItem> {
        val installedKeys = LinkedHashSet<String>()
        val items = mutableListOf<UnifiedPluginItem>()

        for (entry in response.plugins.installed) {
            val key = PlazaPicks.claudeKey(entry.key, entry.marketplace)
            if (key.isBlank() || !installedKeys.add(key)) continue
            val resolvedName = entry.name.ifBlank { key.substringBefore('@') }
            items += UnifiedPluginItem(
                id = "claude:$key",
                name = resolvedName,
                displayName = resolvedName,
                description = entry.description,
                category = entry.category.orEmpty(),
                logoUrl = null,
                targetAgent = AgentKind.CLAUDE,
                sourceLabel = entry.marketplace?.takeIf { it.isNotBlank() } ?: "Claude Marketplace",
                installSpec = key,
                nativeVersion = entry.version,
                installed = true,
                enabled = entry.enabled
            )
        }

        for (entry in response.plugins.available) {
            val key = PlazaPicks.claudeKey(entry.key, entry.marketplace)
            if (key.isBlank() || key in installedKeys) continue
            val resolvedName = entry.name.ifBlank { key.substringBefore('@') }
            items += UnifiedPluginItem(
                id = "claude:$key",
                name = resolvedName,
                displayName = resolvedName,
                description = entry.description,
                category = entry.category.orEmpty(),
                logoUrl = null,
                targetAgent = AgentKind.CLAUDE,
                sourceLabel = entry.marketplace?.takeIf { it.isNotBlank() } ?: "Claude Marketplace",
                installSpec = key,
                nativeVersion = entry.version,
                installed = false,
                enabled = entry.enabled
            )
        }
        return items
    }

    private suspend fun loadCodexPlugins(backend: CodexChatBackend): List<UnifiedPluginItem> {
        val binding = backend.client.captureLocalBinding()
        val params = buildJsonObject {
            backend.nativePluginSettingsCwd(binding)?.let { cwd ->
                put("cwds", JsonArray(listOf(JsonPrimitive(cwd))))
            }
        }
        val result = backend.client.rpc(
            method = "plugin/list",
            params = params,
            timeoutMs = CODEX_RPC_TIMEOUT_MS,
            binding = binding
        ).getOrThrow()

        val root = result as? JsonObject ?: error("Invalid Codex inventory")
        val marketplaces = root["marketplaces"] as? JsonArray ?: error("Missing Codex marketplaces")
        val items = mutableListOf<UnifiedPluginItem>()
        val seenIds = LinkedHashSet<String>()

        for (marketEl in marketplaces) {
            val marketObj = marketEl as? JsonObject ?: continue
            val marketName = marketObj.str("name") ?: continue
            val marketPath = marketObj.str("path")
            val marketDisplay = (marketObj["interface"] as? JsonObject)?.str("displayName") ?: marketName
            val pluginsArray = marketObj["plugins"] as? JsonArray ?: continue

            for (pluginEl in pluginsArray) {
                val pluginObj = pluginEl as? JsonObject ?: continue
                val pName = pluginObj.str("name") ?: continue
                val pluginId = pluginObj.str("id") ?: "$pName@$marketName"
                if (!seenIds.add(pluginId)) continue
                val ui = pluginObj["interface"] as? JsonObject
                items += UnifiedPluginItem(
                    id = "codex:$pluginId",
                    name = pName,
                    displayName = ui?.str("displayName") ?: pName,
                    description = ui?.str("shortDescription") ?: ui?.str("longDescription") ?: "",
                    category = ui?.str("category").orEmpty(),
                    logoUrl = ui?.str("logoUrl"),
                    targetAgent = AgentKind.CODEX,
                    sourceLabel = marketDisplay,
                    installSpec = pluginId,
                    installed = pluginObj.bool("installed") == true,
                    enabled = pluginObj.bool("enabled"),
                    canInstall = pluginObj.str("installPolicy") != "NOT_AVAILABLE" &&
                        pluginObj.str("availability") != "DISABLED_BY_ADMIN",
                    codexMarketplacePath = marketPath,
                    codexRemoteMarketplaceName = if (marketPath == null) marketName else null
                )
            }
        }
        return items
    }

    private suspend fun loadDshPlugins(backend: DshChatBackend): List<UnifiedPluginItem> {
        val installedBundles = backend.listPluginBundles().getOrThrow().filter { it.installed }
        val installedByName = installedBundles.associateBy { it.name }
        val indexes = backend.listMarketIndexes().getOrThrow()

        val items = mutableListOf<UnifiedPluginItem>()
        val seenNames = LinkedHashSet<String>()

        for (index in indexes) {
            if (!index.error.isNullOrBlank()) continue
            val marketPlugins = backend.searchMarket(index.url, text = "", offset = 0, limit = 50)
                .getOrDefault(emptyList())
            val sourceLabel = index.title?.takeIf { it.isNotBlank() } ?: "DSH Market"
            for (plugin in marketPlugins) {
                if (!seenNames.add(plugin.name)) continue
                val bundle = installedByName[plugin.name]
                items += UnifiedPluginItem(
                    id = "dsh:${plugin.name}",
                    name = plugin.name,
                    displayName = plugin.displayTitle,
                    description = plugin.description.orEmpty(),
                    category = "",
                    logoUrl = null,
                    targetAgent = AgentKind.DSH,
                    sourceLabel = sourceLabel,
                    installSpec = plugin.installSpec,
                    installed = bundle != null,
                    enabled = bundle?.enabled,
                    canInstall = plugin.compatible && plugin.installationStatus == "not-installed",
                    dshRegistry = plugin.installRegistry
                )
            }
        }

        for (bundle in installedBundles) {
            if (!seenNames.add(bundle.name)) continue
            items += UnifiedPluginItem(
                id = "dsh:${bundle.name}",
                name = bundle.name,
                displayName = bundle.displayTitle,
                description = bundle.description.orEmpty(),
                category = "",
                logoUrl = null,
                targetAgent = AgentKind.DSH,
                sourceLabel = bundle.source?.takeIf { it.isNotBlank() } ?: "DSH Installed",
                installSpec = bundle.name,
                installed = bundle.installed,
                enabled = bundle.enabled
            )
        }
        return items
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
