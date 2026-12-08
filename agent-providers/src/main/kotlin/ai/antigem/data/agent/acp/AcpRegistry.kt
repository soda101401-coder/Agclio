package ai.antigem.data.agent.acp

import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal object AcpRegistry {
    private const val ENDPOINT = "https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json"
    private const val MAX_BYTES = 2 * 1024 * 1024

    fun fetch(): List<AcpProvider> {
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
            parse(bytes.decodeToString())
        }
    }

    fun parse(source: String): List<AcpProvider> {
        val agents = (Json.parseToJsonElement(source) as? JsonObject)?.get("agents") as? JsonArray
            ?: error("Invalid ACP Registry")
        return agents.flatMap { element ->
            val entry = element as? JsonObject ?: return@flatMap emptyList()
            val id = entry.string("id") ?: return@flatMap emptyList()
            val name = entry.string("name") ?: return@flatMap emptyList()
            val distributions = entry.obj("distribution") ?: return@flatMap emptyList()
            // Registry paths are relative to an archive, whereas local discovery uses PATH.
            // Never pass download commands, distribution environment variables or archive paths to a shell.
            val binaries = distributions.obj("binary")
            val binaryCommands = listOf("linux-aarch64", "linux-aarch64-musl").mapNotNull { platform ->
                val target = binaries?.obj(platform) ?: return@mapNotNull null
                val path = target.string("cmd") ?: return@mapNotNull null
                val relative = path.removePrefix("./")
                if (!relative.split('/').all { it.matches(COMMAND) && it != "." && it != ".." }) return@mapNotNull null
                val args = target.arguments() ?: return@mapNotNull null
                listOf(relative.substringAfterLast('/')) + args
            }
            binaryCommands.distinct().map { AcpProvider("", name, it, registryId = id) }
        }
    }

    private val COMMAND = Regex("[A-Za-z0-9._-]+")
    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.obj(key: String) = get(key) as? JsonObject
    private fun JsonObject.arguments(): List<String>? {
        val value = get("args") ?: return emptyList()
        return (value as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null }
    }
}
