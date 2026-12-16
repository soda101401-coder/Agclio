package ai.antigem.data.agent.extensions.marketplace

import ai.antigem.data.agent.extensions.SharedMcpDefinition
import ai.antigem.data.local.SharedHttpClient
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

object McpPlazaCatalog {

    val domesticPresets: List<McpPlazaPreset> = listOf(
        PlazaPicks.aiHot,
        McpPlazaPreset(
            id = "aliyun-websearch",
            slug = "aliyun-websearch",
            name = "阿里云百炼 · 联网搜索",
            description = "阿里云百炼官方联网搜索 MCP，支持中文实时网页检索与摘要。",
            category = "搜索",
            region = McpPlazaRegion.CN,
            url = "https://dashscope.aliyuncs.com/api/v1/mcps/WebSearch/mcp",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "DASHSCOPE_API_KEY",
            keyPlaceholder = "sk-...",
            docsUrl = "https://bailian.console.aliyun.com/"
        ),
        McpPlazaPreset(
            id = "aliyun-webparser",
            slug = "aliyun-webparser",
            name = "阿里云百炼 · 网页解析",
            description = "阿里云百炼官方网页正文解析 MCP，提取结构化文本内容。",
            category = "网页",
            region = McpPlazaRegion.CN,
            url = "https://dashscope.aliyuncs.com/api/v1/mcps/WebParser/mcp",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "DASHSCOPE_API_KEY",
            keyPlaceholder = "sk-...",
            docsUrl = "https://bailian.console.aliyun.com/"
        ),
        McpPlazaPreset(
            id = "aliyun-webfetch",
            slug = "aliyun-webfetch",
            name = "阿里云百炼 · 网页抓取",
            description = "阿里云百炼官方网页抓取 MCP，快速获取指定 URL 的页面内容。",
            category = "网页",
            region = McpPlazaRegion.CN,
            url = "https://dashscope.aliyuncs.com/api/v1/mcps/WebFetch/mcp",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "DASHSCOPE_API_KEY",
            keyPlaceholder = "sk-...",
            docsUrl = "https://bailian.console.aliyun.com/"
        ),
        McpPlazaPreset(
            id = "aliyun-amap",
            slug = "aliyun-amap",
            name = "阿里云百炼 · 高德地图",
            description = "通过阿里云百炼托管的高德地图 MCP，支持地点检索、路径规划与天气查询。",
            category = "地图出行",
            region = McpPlazaRegion.CN,
            url = "https://dashscope.aliyuncs.com/api/v1/mcps/amap-maps/mcp",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "DASHSCOPE_API_KEY",
            keyPlaceholder = "sk-...",
            docsUrl = "https://bailian.console.aliyun.com/"
        ),
        McpPlazaPreset(
            id = "aliyun-code-interpreter",
            slug = "aliyun-code-interpreter",
            name = "阿里云百炼 · 代码解释器",
            description = "阿里云百炼托管沙箱代码解释器 MCP，支持数据分析与脚本执行。",
            category = "开发工具",
            region = McpPlazaRegion.CN,
            url = "https://dashscope.aliyuncs.com/api/v1/mcps/code_interpreter_mcp/mcp",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "DASHSCOPE_API_KEY",
            keyPlaceholder = "sk-...",
            docsUrl = "https://bailian.console.aliyun.com/"
        ),
        McpPlazaPreset(
            id = "aliyun-wan21",
            slug = "aliyun-wan21",
            name = "阿里云百炼 · 通义万相",
            description = "阿里云百炼通义万相视觉生成 MCP，支持文生图与图像创作。",
            category = "多模态",
            region = McpPlazaRegion.CN,
            url = "https://dashscope.aliyuncs.com/api/v1/mcps/Wan21/mcp",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "DASHSCOPE_API_KEY",
            keyPlaceholder = "sk-...",
            docsUrl = "https://bailian.console.aliyun.com/"
        ),
        McpPlazaPreset(
            id = "amap-maps",
            slug = "amap-maps",
            name = "高德地图官方 MCP",
            description = "高德开放平台官方 MCP 服务，提供地理编码、POI 搜索、驾车/步行/骑行/公交规划与天气。",
            category = "地图出行",
            region = McpPlazaRegion.CN,
            url = "https://mcp.amap.com/mcp",
            authType = McpPlazaAuthType.API_KEY_QUERY,
            authParamName = "key",
            sharedKeyGroup = "AMAP_MAPS_API_KEY",
            keyPlaceholder = "高德 Web 服务 API Key",
            docsUrl = "https://lbs.amap.com/api/mcp-server/summary"
        ),
        McpPlazaPreset(
            id = "baidu-map",
            slug = "baidu-map",
            name = "百度地图官方 MCP",
            description = "百度地图开放平台官方 MCP 服务，提供地点检索、地理编码、路线规划与路况查询。",
            category = "地图出行",
            region = McpPlazaRegion.CN,
            url = "https://mcp.map.baidu.com/mcp",
            authType = McpPlazaAuthType.API_KEY_QUERY,
            authParamName = "ak",
            sharedKeyGroup = "BAIDU_MAP_AK",
            keyPlaceholder = "百度地图服务端 AK",
            docsUrl = "https://lbsyun.baidu.com/faq/api?title=mcpserver/base"
        ),
        McpPlazaPreset(
            id = "tencent-map",
            slug = "tencent-map",
            name = "腾讯位置服务 MCP",
            description = "腾讯位置服务官方 MCP，支持地点搜索、逆地址解析、距离计算与出行规划。",
            category = "地图出行",
            region = McpPlazaRegion.CN,
            url = "https://mcp.map.qq.com/mcp",
            authType = McpPlazaAuthType.API_KEY_QUERY,
            authParamName = "key",
            sharedKeyGroup = "TENCENT_MAP_KEY",
            keyPlaceholder = "腾讯位置服务 Key",
            docsUrl = "https://lbs.qq.com/"
        ),
        McpPlazaPreset(
            id = "zhipu-web-search",
            slug = "zhipu-web-search",
            name = "智谱 BigModel · 联网搜索",
            description = "智谱 BigModel 官方 Web Search Prime MCP，面向大模型优化的实时中文检索。",
            category = "搜索",
            region = McpPlazaRegion.CN,
            url = "https://open.bigmodel.cn/api/mcp/web_search_prime/mcp",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "ZHIPU_API_KEY",
            keyPlaceholder = "智谱 API Key",
            docsUrl = "https://docs.bigmodel.cn/"
        ),
        McpPlazaPreset(
            id = "zhipu-web-reader",
            slug = "zhipu-web-reader",
            name = "智谱 BigModel · 网页读取",
            description = "智谱 BigModel 官方 Web Reader MCP，提取网页结构化正文与元数据。",
            category = "网页",
            region = McpPlazaRegion.CN,
            url = "https://open.bigmodel.cn/api/mcp/web_reader/mcp",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "ZHIPU_API_KEY",
            keyPlaceholder = "智谱 API Key",
            docsUrl = "https://docs.bigmodel.cn/"
        ),
        McpPlazaPreset(
            id = "zhipu-zread",
            slug = "zhipu-zread",
            name = "智谱 BigModel · ZRead",
            description = "智谱 BigModel 官方 ZRead MCP，检索开源仓库结构、源码与技术文档。",
            category = "文档知识",
            region = McpPlazaRegion.CN,
            url = "https://open.bigmodel.cn/api/mcp/zread/mcp",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "ZHIPU_API_KEY",
            keyPlaceholder = "智谱 API Key",
            docsUrl = "https://docs.bigmodel.cn/"
        ),
        McpPlazaPreset(
            id = "bocha-search",
            slug = "bocha-search",
            name = "博查 AI 中文搜索",
            description = "博查 AI 官方 MCP 服务，专为中文互联网与多模态网页搜索优化。",
            category = "搜索",
            region = McpPlazaRegion.CN,
            url = "https://mcp.bochaai.com/mcp",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "BOCHA_API_KEY",
            keyPlaceholder = "sk-...",
            docsUrl = "https://open.bochaai.com/"
        ),
        McpPlazaPreset(
            id = "metaso-search",
            slug = "metaso-search",
            name = "秘塔 AI 搜索 MCP",
            description = "秘塔 AI 官方搜索与学术检索 MCP，支持高质量中文问答与文献查找。",
            category = "搜索",
            region = McpPlazaRegion.CN,
            url = "https://metaso.cn/api/mcp",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "METASO_API_KEY",
            keyPlaceholder = "mk-...",
            docsUrl = "https://metaso.cn/"
        )
    )

    val globalPresets: List<McpPlazaPreset> = PlazaPicks.docs + listOf(
        McpPlazaPreset(
            id = "deepwiki",
            slug = "deepwiki",
            name = "DeepWiki",
            description = "Zero-config MCP for reading architecture wikis and asking questions about any public GitHub repository.",
            category = "文档知识",
            region = McpPlazaRegion.GLOBAL,
            url = "https://mcp.deepwiki.com/mcp",
            authType = McpPlazaAuthType.NONE,
            docsUrl = "https://docs.devin.ai/work-with-devin/deepwiki-mcp"
        ),
        McpPlazaPreset(
            id = "context7",
            slug = "context7",
            name = "Context7",
            description = "Up-to-date, version-specific library documentation and code examples directly in context.",
            category = "文档知识",
            region = McpPlazaRegion.GLOBAL,
            url = "https://mcp.context7.com/mcp",
            authType = McpPlazaAuthType.NONE,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "CONTEXT7_API_KEY",
            keyPlaceholder = "Optional Context7 API Key",
            docsUrl = "https://context7.com/"
        ),
        McpPlazaPreset(
            id = "cloudflare-docs",
            slug = "cloudflare-docs",
            name = "Cloudflare Docs",
            description = "Official Cloudflare documentation search MCP covering Workers, R2, D1, Pages, and Zero Trust.",
            category = "文档知识",
            region = McpPlazaRegion.GLOBAL,
            url = "https://docs.mcp.cloudflare.com/mcp",
            authType = McpPlazaAuthType.NONE,
            docsUrl = "https://developers.cloudflare.com/"
        ),
        McpPlazaPreset(
            id = "microsoft-learn",
            slug = "microsoft-learn",
            name = "Microsoft Learn",
            description = "Official Microsoft Learn documentation MCP for Azure, .NET, TypeScript, and Windows APIs.",
            category = "文档知识",
            region = McpPlazaRegion.GLOBAL,
            url = "https://learn.microsoft.com/api/mcp",
            authType = McpPlazaAuthType.NONE,
            docsUrl = "https://learn.microsoft.com/"
        ),
        McpPlazaPreset(
            id = "aws-knowledge",
            slug = "aws-knowledge",
            name = "AWS Knowledge",
            description = "Official AWS Knowledge MCP for AWS documentation, best practices, and service references.",
            category = "文档知识",
            region = McpPlazaRegion.GLOBAL,
            url = "https://knowledge-mcp.global.api.aws",
            authType = McpPlazaAuthType.NONE,
            docsUrl = "https://docs.aws.amazon.com/"
        ),
        McpPlazaPreset(
            id = "gitmcp-docs",
            slug = "gitmcp-docs",
            name = "GitMCP Docs",
            description = "Instant MCP documentation endpoint for open-source GitHub repositories and llms.txt.",
            category = "文档知识",
            region = McpPlazaRegion.GLOBAL,
            url = "https://gitmcp.io/docs",
            authType = McpPlazaAuthType.NONE,
            docsUrl = "https://gitmcp.io/"
        ),
        McpPlazaPreset(
            id = "exa-search",
            slug = "exa-search",
            name = "Exa AI Search",
            description = "Semantic web and code search MCP powered by Exa AI (optional API key for higher limits).",
            category = "搜索",
            region = McpPlazaRegion.GLOBAL,
            url = "https://mcp.exa.ai/mcp",
            authType = McpPlazaAuthType.NONE,
            authParamName = "x-api-key",
            sharedKeyGroup = "EXA_API_KEY",
            keyPlaceholder = "Optional Exa API Key",
            docsUrl = "https://docs.exa.ai/"
        ),
        McpPlazaPreset(
            id = "huggingface",
            slug = "huggingface",
            name = "Hugging Face",
            description = "Official Hugging Face Hub MCP for searching models, datasets, Spaces, and papers.",
            category = "开发工具",
            region = McpPlazaRegion.GLOBAL,
            url = "https://huggingface.co/mcp",
            authType = McpPlazaAuthType.NONE,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "HF_TOKEN",
            keyPlaceholder = "Optional hf_... token",
            docsUrl = "https://huggingface.co/mcp"
        ),
        McpPlazaPreset(
            id = "github-official",
            slug = "github-official",
            name = "GitHub Official",
            description = "Official GitHub remote MCP server for issues, pull requests, repositories, and code search.",
            category = "开发工具",
            region = McpPlazaRegion.GLOBAL,
            url = "https://api.githubcopilot.com/mcp/",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "GITHUB_PERSONAL_ACCESS_TOKEN",
            keyPlaceholder = "ghp_... or github_pat_...",
            docsUrl = "https://github.com/github/github-mcp-server"
        ),
        McpPlazaPreset(
            id = "tavily",
            slug = "tavily",
            name = "Tavily",
            description = "Real-time web search and content extraction MCP built for AI agents.",
            category = "搜索",
            region = McpPlazaRegion.GLOBAL,
            url = "https://mcp.tavily.com/mcp/",
            authType = McpPlazaAuthType.API_KEY_HEADER,
            authParamName = "Authorization",
            authValuePrefix = "Bearer ",
            sharedKeyGroup = "TAVILY_API_KEY",
            keyPlaceholder = "tvly-...",
            docsUrl = "https://docs.tavily.com/"
        ),
        McpPlazaPreset(
            id = "notion",
            slug = "notion",
            name = "Notion",
            description = "Official Notion MCP server for searching, reading, and updating pages and databases.",
            category = "效率协作",
            region = McpPlazaRegion.GLOBAL,
            url = "https://mcp.notion.com/mcp",
            authType = McpPlazaAuthType.OAUTH,
            docsUrl = "https://developers.notion.com/"
        ),
        McpPlazaPreset(
            id = "linear",
            slug = "linear",
            name = "Linear",
            description = "Official Linear MCP server for managing issues, projects, cycles, and team workflows.",
            category = "效率协作",
            region = McpPlazaRegion.GLOBAL,
            url = "https://mcp.linear.app/mcp",
            authType = McpPlazaAuthType.OAUTH,
            docsUrl = "https://linear.app/docs/mcp"
        ),
        McpPlazaPreset(
            id = "sentry",
            slug = "sentry",
            name = "Sentry",
            description = "Official Sentry MCP server for inspecting issues, stack traces, and release health.",
            category = "开发工具",
            region = McpPlazaRegion.GLOBAL,
            url = "https://mcp.sentry.dev/mcp",
            authType = McpPlazaAuthType.OAUTH,
            docsUrl = "https://docs.sentry.io/"
        ),
        McpPlazaPreset(
            id = "supabase",
            slug = "supabase",
            name = "Supabase",
            description = "Official Supabase MCP server for Postgres queries, migrations, and project management.",
            category = "开发工具",
            region = McpPlazaRegion.GLOBAL,
            url = "https://mcp.supabase.com/mcp",
            authType = McpPlazaAuthType.OAUTH,
            docsUrl = "https://supabase.com/docs/guides/getting-started/mcp"
        ),
        McpPlazaPreset(
            id = "stripe",
            slug = "stripe",
            name = "Stripe",
            description = "Official Stripe MCP server for payments, customers, invoices, and API documentation.",
            category = "开发工具",
            region = McpPlazaRegion.GLOBAL,
            url = "https://mcp.stripe.com",
            authType = McpPlazaAuthType.OAUTH,
            docsUrl = "https://docs.stripe.com/mcp"
        )
    )

    val allPresets: List<McpPlazaPreset> = domesticPresets + globalPresets

    private val disallowedSlugChars = Regex("[^A-Za-z0-9_-]+")
    private val repeatedDash = Regex("-{2,}")

    fun sanitizeSlug(raw: String): String {
        val replaced = disallowedSlugChars.replace(raw.trim(), "-")
        val collapsed = repeatedDash.replace(replaced, "-")
        val trimmed = collapsed.trimStart('-', '_').trimEnd('-', '_')
        val candidate = if (trimmed.isEmpty()) "mcp-server" else trimmed
        return candidate.take(64).trimEnd('-', '_').ifEmpty { "mcp-server" }
    }

    fun buildDefinition(preset: McpPlazaPreset, apiKey: String? = null): SharedMcpDefinition {
        val trimmedKey = apiKey?.trim().orEmpty()
        val slug = sanitizeSlug(preset.slug.ifBlank { preset.id })
        val resolvedUrl: String
        val resolvedHeaders: Map<String, String>
        when (preset.authType) {
            McpPlazaAuthType.API_KEY_QUERY -> {
                resolvedUrl = if (trimmedKey.isNotBlank() && preset.authParamName.isNotBlank()) {
                    val separator = if ('?' in preset.url) "&" else "?"
                    val encodedParam = URLEncoder.encode(preset.authParamName, "UTF-8")
                    val encodedValue = URLEncoder.encode(trimmedKey, "UTF-8")
                    "${preset.url}$separator$encodedParam=$encodedValue"
                } else {
                    preset.url
                }
                resolvedHeaders = emptyMap()
            }
            McpPlazaAuthType.API_KEY_HEADER -> {
                resolvedUrl = preset.url
                resolvedHeaders = if (trimmedKey.isNotBlank() && preset.authParamName.isNotBlank()) {
                    mapOf(preset.authParamName to "${preset.authValuePrefix}$trimmedKey")
                } else {
                    emptyMap()
                }
            }
            McpPlazaAuthType.NONE -> {
                resolvedUrl = preset.url
                resolvedHeaders = if (trimmedKey.isNotBlank() && preset.authParamName.isNotBlank()) {
                    mapOf(preset.authParamName to "${preset.authValuePrefix}$trimmedKey")
                } else {
                    emptyMap()
                }
            }
            McpPlazaAuthType.OAUTH -> {
                resolvedUrl = preset.url
                resolvedHeaders = emptyMap()
            }
        }
        return SharedMcpDefinition(
            name = slug,
            url = resolvedUrl,
            headers = resolvedHeaders
        )
    }

    fun buildDefinitionFromRemote(
        name: String,
        remote: McpRegistryRemote,
        headerValues: Map<String, String> = emptyMap()
    ): SharedMcpDefinition {
        require(remote.type.lowercase() in setOf("http", "streamable-http")) { "Streamable HTTP required" }
        require(remote.requiredHeaders.none { it.isRequired && headerValues[it.name].isNullOrBlank() }) {
            "Required MCP header missing"
        }
        val specByName = remote.requiredHeaders.associateBy { it.name }
        val resolvedHeaders = buildMap {
            for ((rawKey, rawValue) in headerValues) {
                val key = rawKey.trim()
                val value = rawValue.trim()
                if (key.isEmpty() || value.isEmpty()) continue
                val template = specByName[key]?.valueTemplate.orEmpty()
                val formatted = formatHeaderValue(template, value)
                put(key, formatted)
            }
        }
        return SharedMcpDefinition(
            name = sanitizeSlug(name),
            url = remote.url.trim(),
            headers = resolvedHeaders
        )
    }

    private fun formatHeaderValue(template: String, rawValue: String): String {
        val placeholderStart = template.indexOf('{')
        val placeholderEnd = template.indexOf('}', startIndex = placeholderStart + 1)
        if (placeholderStart < 0 || placeholderEnd < 0) return rawValue
        val prefix = template.substring(0, placeholderStart)
        val suffix = template.substring(placeholderEnd + 1)
        return if (prefix.isNotEmpty() && rawValue.startsWith(prefix, ignoreCase = true)) {
            rawValue
        } else {
            "$prefix$rawValue$suffix"
        }
    }
}

object McpPlazaClient {

    private const val OFFICIAL_REGISTRY_BASE = "https://registry.modelcontextprotocol.io/v0.1/servers"
    private const val MODELSCOPE_LIST_BASE = "https://modelscope.cn/api/v1/mcpServers/list"
    private const val USER_AGENT = "Agclio-Android"

    private val httpClient: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun searchOfficialRegistry(
        query: String = "",
        limit: Int = 30,
        cursor: String? = null,
        remoteOnly: Boolean = true
    ): Result<McpRegistryPage> = withContext(Dispatchers.IO) {
        runCatching {
            val urlBuilder = OFFICIAL_REGISTRY_BASE.toHttpUrl().newBuilder()
                .addQueryParameter("version", "latest")
                .addQueryParameter("limit", limit.coerceIn(1, 100).toString())
            val trimmedQuery = query.trim()
            if (trimmedQuery.length >= 3) {
                urlBuilder.addQueryParameter("search", trimmedQuery)
            }
            val trimmedCursor = cursor?.trim().orEmpty()
            if (trimmedCursor.isNotEmpty()) {
                urlBuilder.addQueryParameter("cursor", trimmedCursor)
            }
            val request = Request.Builder()
                .url(urlBuilder.build())
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
            val body = httpClient.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Official MCP registry HTTP ${response.code}" }
                response.body?.string() ?: error("Empty response from official MCP registry")
            }
            parseOfficialRegistryJson(body, remoteOnly = remoteOnly)
        }.onFailure { if (it is CancellationException) throw it }
    }

    internal fun parseOfficialRegistryJson(raw: String, remoteOnly: Boolean = true): McpRegistryPage {
        val root = json.parseToJsonElement(raw.trim()) as? JsonObject
            ?: return McpRegistryPage(emptyList(), null)
        val serversArray = root["servers"] as? JsonArray ?: JsonArray(emptyList())
        val nextCursor = (root["metadata"] as? JsonObject)?.str("nextCursor")
            ?: root.str("nextCursor")

        val entries = serversArray.mapNotNull { element ->
            val wrapper = element as? JsonObject ?: return@mapNotNull null
            val serverObj = (wrapper["server"] as? JsonObject) ?: wrapper
            val name = serverObj.str("name") ?: return@mapNotNull null
            val title = serverObj.str("title")
                ?: name.substringAfterLast('/').ifBlank { name }
            val description = serverObj.str("description").orEmpty()
            val version = serverObj.str("version").orEmpty()
            val docsUrl = serverObj.str("websiteUrl")
                ?: (serverObj["repository"] as? JsonObject)?.str("url")
                ?: ""

            val remotes = (serverObj["remotes"] as? JsonArray).orEmpty().mapNotNull { remoteEl ->
                val remoteObj = remoteEl as? JsonObject ?: return@mapNotNull null
                val url = remoteObj.str("url") ?: return@mapNotNull null
                if (!url.startsWith("http://", ignoreCase = true) &&
                    !url.startsWith("https://", ignoreCase = true)
                ) return@mapNotNull null
                val type = remoteObj.str("type")
                    ?: remoteObj.str("transportType")
                    ?: "streamable-http"
                val headers = (remoteObj["headers"] as? JsonArray).orEmpty().mapNotNull { hEl ->
                    val hObj = hEl as? JsonObject ?: return@mapNotNull null
                    val hName = hObj.str("name") ?: return@mapNotNull null
                    McpHeaderSpec(
                        name = hName,
                        description = hObj.str("description").orEmpty(),
                        isRequired = hObj.bool("isRequired") ?: hObj.bool("required") ?: false,
                        isSecret = hObj.bool("isSecret") ?: hObj.bool("secret") ?: true,
                        valueTemplate = hObj.str("value")
                            ?: hObj.str("valueTemplate")
                            ?: hObj.str("format")
                            ?: ""
                    )
                }
                McpRegistryRemote(type = type, url = url, requiredHeaders = headers)
            }

            if (remoteOnly && remotes.isEmpty()) return@mapNotNull null

            McpRegistryEntry(
                id = "official:$name",
                name = name,
                title = title,
                description = description,
                version = version,
                source = "official-registry",
                remotes = remotes,
                docsUrl = docsUrl,
                isHostedPersonal = false
            )
        }
        return McpRegistryPage(entries = entries, nextCursor = nextCursor)
    }

    suspend fun fetchModelScopeDirectory(
        page: Int = 1,
        pageSize: Int = 30,
        query: String = ""
    ): Result<List<McpRegistryEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = MODELSCOPE_LIST_BASE.toHttpUrl().newBuilder()
                .addQueryParameter("PageNumber", page.coerceAtLeast(1).toString())
                .addQueryParameter("PageSize", pageSize.coerceIn(1, 100).toString())
                .build()
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
            val body = httpClient.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "ModelScope MCP directory HTTP ${response.code}" }
                response.body?.string() ?: error("Empty response from ModelScope MCP directory")
            }
            parseModelScopeJson(body, query = query)
        }.onFailure { if (it is CancellationException) throw it }
    }

    internal fun parseModelScopeJson(raw: String, query: String = ""): List<McpRegistryEntry> {
        val parsed = json.parseToJsonElement(raw.trim())
        val listElement: JsonArray = when (parsed) {
            is JsonArray -> parsed
            is JsonObject -> {
                val data = parsed["Data"] ?: parsed["data"]
                when (data) {
                    is JsonArray -> data
                    is JsonObject -> (data["McpServers"] as? JsonArray)
                        ?: (data["mcp_servers"] as? JsonArray)
                        ?: (data["list"] as? JsonArray)
                        ?: (data["servers"] as? JsonArray)
                        ?: JsonArray(emptyList())
                    else -> (parsed["McpServers"] as? JsonArray)
                        ?: (parsed["servers"] as? JsonArray)
                        ?: JsonArray(emptyList())
                }
            }
            else -> JsonArray(emptyList())
        }

        val entries = listElement.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val rawId = obj.str("Id") ?: obj.str("id") ?: obj.str("Name") ?: obj.str("name")
                ?: return@mapNotNull null
            val name = obj.str("Name") ?: obj.str("name") ?: rawId
            val title = obj.str("ChineseName")
                ?: obj.str("chinese_name")
                ?: obj.str("Title")
                ?: obj.str("title")
                ?: name
            val description = obj.str("AbstractCN")
                ?: obj.str("abstract_cn")
                ?: obj.str("Description")
                ?: obj.str("description")
                ?: obj.str("Abstract")
                ?: ""
            val version = obj.str("Version") ?: obj.str("version") ?: ""
            val isHosted = obj.bool("Hosted")
                ?: obj.bool("hosted")
                ?: obj.bool("IsHosted")
                ?: obj.bool("is_hosted")
                ?: false
            val docsUrl = obj.str("Homepage")
                ?: obj.str("homepage")
                ?: obj.str("SourceUrl")
                ?: obj.str("source_url")
                ?: "https://modelscope.cn/mcp/servers/$rawId"

            val remotes = extractModelScopeRemotes(obj)

            McpRegistryEntry(
                id = "modelscope:$rawId",
                name = name,
                title = title,
                description = description,
                version = version,
                source = "modelscope",
                remotes = remotes,
                docsUrl = docsUrl,
                isHostedPersonal = isHosted
            )
        }

        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) return entries
        return entries.filter { entry ->
            entry.name.contains(trimmedQuery, ignoreCase = true) ||
                entry.title.contains(trimmedQuery, ignoreCase = true) ||
                entry.description.contains(trimmedQuery, ignoreCase = true) ||
                entry.id.contains(trimmedQuery, ignoreCase = true)
        }
    }

    private fun extractModelScopeRemotes(obj: JsonObject): List<McpRegistryRemote> {
        val result = mutableListOf<McpRegistryRemote>()
        val directUrl = obj.str("Url") ?: obj.str("url") ?: obj.str("ServerUrl") ?: obj.str("server_url")
        if (directUrl != null && isHttpUrl(directUrl)) {
            result += McpRegistryRemote(type = "streamable-http", url = directUrl)
        }
        val urlsArray = (obj["ServerUrls"] as? JsonArray)
            ?: (obj["server_urls"] as? JsonArray)
            ?: (obj["Remotes"] as? JsonArray)
            ?: (obj["remotes"] as? JsonArray)
        urlsArray?.forEach { item ->
            when (item) {
                is JsonPrimitive -> {
                    val u = item.contentOrNull?.trim()
                    if (u != null && isHttpUrl(u)) {
                        result += McpRegistryRemote(type = "streamable-http", url = u)
                    }
                }
                is JsonObject -> {
                    val u = item.str("url") ?: item.str("Url")
                    if (u != null && isHttpUrl(u)) {
                        val t = item.str("type") ?: item.str("Type") ?: "streamable-http"
                        result += McpRegistryRemote(type = t, url = u)
                    }
                }
                else -> Unit
            }
        }
        return result.distinctBy { it.url }
    }

    private fun isHttpUrl(value: String): Boolean =
        value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
