package ai.antigem.data.agent.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class AcpCatalogEntry(
    val id: String,
    val name: String,
    val description: String = "",
    val website: String? = null,
    val localCommands: List<List<String>> = emptyList(),
    val packageCommand: List<String>? = null,
)

internal object AcpRegistry {
    private const val ENDPOINT = "https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json"
    private const val MAX_BYTES = 2 * 1024 * 1024

    fun fetchRaw(): String {
        val req = okhttp3.Request.Builder()
            .url(ENDPOINT)
            .header("User-Agent", "Agclio-Android")
            .header("Cache-Control", "no-cache")
            .build()
        return ai.antigem.data.local.GitHubNetworkHelper.metadataClient.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "ACP Registry request failed (HTTP ${resp.code})" }
            val stream = checkNotNull(resp.body).byteStream()
            val bytes = stream.readNBytes(MAX_BYTES + 1)
            require(bytes.size <= MAX_BYTES) { "ACP Registry response is too large" }
            bytes.decodeToString()
        }
    }

    fun fetch(): List<AcpProvider> = parse(fetchRaw())

    /**
     * Local binary-only parser (preserved for safe PATH probing: never returns npx/uvx download commands).
     */
    fun parse(source: String): List<AcpProvider> {
        return parseCatalog(source).flatMap { entry ->
            entry.localCommands.map { cmd -> AcpProvider("", entry.name, cmd, registryId = entry.id) }
        }
    }

    /**
     * Full official ACP Registry catalog parser supporting binary, npx, and uvx distributions.
     */
    fun parseCatalog(source: String): List<AcpCatalogEntry> {
        val agents = (Json.parseToJsonElement(source) as? JsonObject)?.get("agents") as? JsonArray
            ?: error("Invalid ACP Registry")
        return agents.mapNotNull { element ->
            val entry = element as? JsonObject ?: return@mapNotNull null
            val id = entry.string("id") ?: return@mapNotNull null
            val name = entry.string("name") ?: return@mapNotNull null
            val description = entry.string("description").orEmpty()
            val website = entry.string("website") ?: entry.string("repository")
            val distributions = entry.obj("distribution") ?: return@mapNotNull null
            val binaries = distributions.obj("binary")
            val binaryCommands = listOf("linux-aarch64", "linux-aarch64-musl").mapNotNull { platform ->
                val target = binaries?.obj(platform) ?: return@mapNotNull null
                val path = target.string("cmd") ?: return@mapNotNull null
                val relative = path.removePrefix("./")
                if (!relative.split('/').all { it.matches(COMMAND) && it != "." && it != ".." }) return@mapNotNull null
                val args = target.arguments() ?: return@mapNotNull null
                listOf(relative.substringAfterLast('/')) + args
            }.distinct()
            val packageCommand = distributions.obj("npx")?.toPackageCommand("npx", listOf("-y"))
                ?: distributions.obj("uvx")?.toPackageCommand("uvx", emptyList())
            if (binaryCommands.isEmpty() && packageCommand == null) return@mapNotNull null
            AcpCatalogEntry(
                id = id,
                name = name,
                description = description,
                website = website,
                localCommands = binaryCommands,
                packageCommand = packageCommand,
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
    )

    private val COMMAND = Regex("[A-Za-z0-9._-]+")
    private val PACKAGE_SPEC = Regex("^(@[A-Za-z0-9._-]+/)?[A-Za-z0-9._-]+(@[A-Za-z0-9._+-]+|==[A-Za-z0-9._+-]+)?$")
    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.obj(key: String) = get(key) as? JsonObject
    private fun JsonObject.arguments(): List<String>? {
        val value = get("args") ?: return emptyList()
        return (value as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null }
    }
    private fun JsonObject.toPackageCommand(runner: String, prefixArgs: List<String>): List<String>? {
        val pkg = string("package")?.trim()?.takeIf { it.matches(PACKAGE_SPEC) } ?: return null
        val args = arguments() ?: return null
        return listOf(runner) + prefixArgs + pkg + args
    }
}
