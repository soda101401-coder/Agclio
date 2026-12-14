package ai.antigem.data.agent.acp

import android.content.Context
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class AcpBinaryDist(
    val platform: String,
    val archiveUrl: String? = null,
    val cmd: String,
    val args: List<String> = emptyList(),
    val sha256: String? = null,
    val env: Map<String, String> = emptyMap(),
)

data class AcpPackageDist(
    val runner: String,
    val packageSpec: String,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
)

data class AcpCatalogEntry(
    val id: String,
    val name: String,
    val description: String = "",
    val website: String? = null,
    val localCommands: List<List<String>> = emptyList(),
    val packageCommand: List<String>? = null,
    val version: String = "",
    val iconUrl: String? = null,
    val binaries: List<AcpBinaryDist> = emptyList(),
    val npx: AcpPackageDist? = null,
    val uvx: AcpPackageDist? = null,
) {
    val hasDownloadableBinary: Boolean
        get() = binaries.any { !it.archiveUrl.isNullOrBlank() }

    val supportedOnArm64: Boolean
        get() = hasDownloadableBinary || npx != null || uvx != null

    val primaryDistributionLabel: String
        get() = when {
            hasDownloadableBinary -> "二进制"
            npx != null -> "npx"
            uvx != null -> "uvx"
            localCommands.isNotEmpty() -> "本地 CLI"
            else -> "仅 x86_64"
        }
}

internal object AcpRegistry {
    private const val ENDPOINT = "https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json"
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val CACHE_FILE_NAME = "acp_registry_v1.json"
    private const val MEMORY_TTL_MS = 15 * 60 * 1000L

    @Volatile
    private var cachedCatalog: List<AcpCatalogEntry>? = null

    @Volatile
    private var cachedAtMs: Long = 0L

    fun fetchRaw(bypassHttpCache: Boolean = true): String {
        val builder = okhttp3.Request.Builder()
            .url(ENDPOINT)
            .header("User-Agent", "Agclio-Android")
        if (bypassHttpCache) {
            builder.header("Cache-Control", "no-cache")
        }
        return ai.antigem.data.local.GitHubNetworkHelper.metadataClient.newCall(builder.build()).execute().use { resp ->
            check(resp.isSuccessful) { "ACP Registry request failed (HTTP ${resp.code})" }
            val stream = checkNotNull(resp.body).byteStream()
            val bytes = stream.readNBytes(MAX_BYTES + 1)
            require(bytes.size <= MAX_BYTES) { "ACP Registry response is too large" }
            bytes.decodeToString()
        }
    }

    fun loadCachedCatalog(context: Context): List<AcpCatalogEntry>? {
        cachedCatalog?.let { return it }
        val file = File(context.cacheDir, CACHE_FILE_NAME)
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_BYTES) return null
        val parsed = runCatching { parseCatalog(file.readText()) }.getOrNull() ?: return null
        if (parsed.isNotEmpty()) {
            cachedCatalog = parsed
        }
        return parsed.takeIf { it.isNotEmpty() }
    }

    fun fetchCatalog(context: Context, forceRefresh: Boolean = false): List<AcpCatalogEntry> {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val memory = cachedCatalog
            if (memory != null && cachedAtMs > 0L && now - cachedAtMs < MEMORY_TTL_MS) {
                return memory
            }
        }
        val raw = fetchRaw(bypassHttpCache = forceRefresh)
        val parsed = parseCatalog(raw)
        cachedCatalog = parsed
        cachedAtMs = System.currentTimeMillis()
        runCatching {
            val dir = context.cacheDir
            if (dir.isDirectory || dir.mkdirs()) {
                val target = File(dir, CACHE_FILE_NAME)
                val tmp = File(dir, "$CACHE_FILE_NAME.tmp")
                tmp.writeText(raw)
                if (!tmp.renameTo(target)) {
                    target.writeText(raw)
                    tmp.delete()
                }
            }
        }
        return parsed
    }

    fun fetch(): List<AcpProvider> = parse(fetchRaw())

    /**
     * Local binary-only parser (preserved for safe PATH probing: never returns npx/uvx download commands).
     */
    fun parse(source: String): List<AcpProvider> {
        return parseCatalog(source).flatMap { entry ->
            entry.localCommands.map { cmd -> AcpProvider("", entry.name, cmd, registryId = entry.id, iconUrl = entry.iconUrl) }
        }
    }

    /**
     * Full official ACP Registry catalog parser supporting binary (with archive/sha256), npx, uvx,
     * icons, versions, environment variables, and unsupported-architecture visibility.
     */
    fun parseCatalog(source: String): List<AcpCatalogEntry> {
        val agents = (Json.parseToJsonElement(source) as? JsonObject)?.get("agents") as? JsonArray
            ?: error("Invalid ACP Registry")
        return agents.mapNotNull { element ->
            val entry = element as? JsonObject ?: return@mapNotNull null
            val id = entry.string("id")?.takeIf { it.matches(AGENT_ID) } ?: return@mapNotNull null
            val name = entry.string("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val version = entry.string("version").orEmpty()
            val description = entry.string("description").orEmpty()
            val website = entry.httpsUrl("website") ?: entry.httpsUrl("repository")
            val iconUrl = entry.httpsUrl("icon")
            val distributions = entry.obj("distribution") ?: return@mapNotNull null
            val binariesObj = distributions.obj("binary")
            val binaryDists = listOf("linux-aarch64", "linux-aarch64-musl").mapNotNull { platform ->
                val target = binariesObj?.obj(platform) ?: return@mapNotNull null
                val rawCmd = target.string("cmd") ?: return@mapNotNull null
                val relative = rawCmd.removePrefix("./")
                if (relative.isEmpty() || !relative.split('/').all { it.matches(COMMAND) && it != "." && it != ".." }) {
                    return@mapNotNull null
                }
                val args = target.arguments() ?: return@mapNotNull null
                val archiveUrl = target.httpsUrl("archive")
                val sha256 = target.string("sha256")?.lowercase()?.takeIf { it.matches(SHA256_HEX) }
                val env = target.envMap()
                AcpBinaryDist(
                    platform = platform,
                    archiveUrl = archiveUrl,
                    cmd = relative,
                    args = args,
                    sha256 = sha256,
                    env = env,
                )
            }
            val binaryCommands = binaryDists.map { dist ->
                listOf(dist.cmd.substringAfterLast('/')) + dist.args
            }.distinct()
            val npxDist = distributions.obj("npx")?.toPackageDist("npx")
            val uvxDist = distributions.obj("uvx")?.toPackageDist("uvx")
            val packageCommand = npxDist?.let { listOf("npx", "-y", it.packageSpec) + it.args }
                ?: uvxDist?.let { listOf("uvx", it.packageSpec) + it.args }
            AcpCatalogEntry(
                id = id,
                name = name,
                description = description,
                website = website,
                localCommands = binaryCommands,
                packageCommand = packageCommand,
                version = version,
                iconUrl = iconUrl,
                binaries = binaryDists,
                npx = npxDist,
                uvx = uvxDist,
            )
        }
    }

    /**
     * Well-known ACP CLI local binary entrypoints used as offline/PATH discovery fallback.
     * Discovery only surfaces entries whose executable actually exists on the local runtime PATH.
     */
    fun builtInCliPresets(): List<AcpProvider> = listOf(
        AcpProvider("", "Gemini CLI", listOf("gemini", "--acp"), registryId = "gemini"),
        AcpProvider("", "Claude Code (ACP)", listOf("claude-agent-acp"), registryId = "claude-acp"),
        AcpProvider("", "Qwen Code", listOf("qwen", "--acp"), registryId = "qwen-code"),
        AcpProvider("", "Kimi CLI", listOf("kimi", "acp"), registryId = "kimi"),
        AcpProvider("", "DeepSeek Harness", listOf("dsh", "acp"), registryId = "deepseek-harness"),
        AcpProvider("", "CodeBuddy", listOf("codebuddy", "--acp"), registryId = "codebuddy"),
        AcpProvider("", "Cursor CLI", listOf("cursor-agent", "acp"), registryId = "cursor"),
        AcpProvider("", "GitHub Copilot CLI", listOf("copilot", "--acp", "--stdio"), registryId = "github-copilot"),
        AcpProvider("", "Kiro CLI", listOf("kiro-cli", "acp"), registryId = "kiro"),
        AcpProvider("", "Factory Droid", listOf("droid", "exec", "--output-format", "acp"), registryId = "factory-droid"),
        AcpProvider("", "iFlow CLI", listOf("iflow", "--experimental-acp"), registryId = "iflow"),
        AcpProvider("", "Kilocode", listOf("kilocode", "acp"), registryId = "kilocode"),
        AcpProvider("", "Pi Coding Agent", listOf("pi-acp"), registryId = "pi"),
        AcpProvider("", "Goose", listOf("goose", "acp"), registryId = "goose"),
        AcpProvider("", "Auggie CLI", listOf("auggie", "--acp"), registryId = "auggie"),
        AcpProvider("", "Mistral Vibe", listOf("vibe-acp"), registryId = "mistral-vibe"),
        AcpProvider("", "JetBrains Junie", listOf("junie", "--acp", "true"), registryId = "junie"),
        AcpProvider("", "Cline", listOf("cline", "--acp"), registryId = "cline"),
        AcpProvider("", "Trae CLI", listOf("traecli", "acp", "serve"), registryId = "traecli"),
        AcpProvider("", "Devin CLI", listOf("devin", "acp"), registryId = "devin"),
    )

    private val AGENT_ID = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]*$")
    private val COMMAND = Regex("[A-Za-z0-9._-]+")
    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")
    private val PACKAGE_SPEC = Regex("^(@[A-Za-z0-9._-]+/)?[A-Za-z0-9._-]+(@[A-Za-z0-9._+-]+|==[A-Za-z0-9._+-]+)?$")
    private val ENV_KEY = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    private fun JsonObject.httpsUrl(key: String) = string(key)?.trim()?.takeIf { it.startsWith("https://") }

    private fun JsonObject.arguments(): List<String>? {
        val value = get("args") ?: return emptyList()
        return (value as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null }
    }

    private fun JsonObject.envMap(): Map<String, String> {
        val obj = obj("env") ?: return emptyMap()
        return buildMap {
            obj.forEach { (k, v) ->
                val str = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (k.matches(ENV_KEY) && str != null) put(k, str)
            }
        }
    }

    private fun JsonObject.toPackageDist(runner: String): AcpPackageDist? {
        val pkg = string("package")?.trim()?.takeIf { it.matches(PACKAGE_SPEC) } ?: return null
        val args = arguments() ?: return null
        return AcpPackageDist(
            runner = runner,
            packageSpec = pkg,
            args = args,
            env = envMap(),
        )
    }
}
