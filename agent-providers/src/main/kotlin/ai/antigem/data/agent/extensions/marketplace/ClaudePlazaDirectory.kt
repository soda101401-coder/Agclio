package ai.antigem.data.agent.extensions.marketplace

import ai.antigem.data.local.SharedHttpClient
import ai.antigem.domain.model.AgentKind
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request

/** Read-only discovery. Never execute a manifest command, clone its sources, or trust its URLs. */
object ClaudePlazaDirectory {
    private const val LIMIT = 2L * 1024 * 1024
    private const val URL = "https://raw.githubusercontent.com/anthropics/claude-plugins-official/main/.claude-plugin/marketplace.json"
    private val validName = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
    private val client by lazy {
        SharedHttpClient.root.newBuilder().followRedirects(false).followSslRedirects(false)
            .callTimeout(25, TimeUnit.SECONDS).build()
    }

    data class Entry(val name: String, val description: String, val category: String, val nativeSource: Boolean) {
        val spec: String get() = "$name@${PlazaPicks.CLAUDE_MARKET}"

        fun matches(query: String): Boolean = query.isBlank() ||
            name.contains(query, true) || category.contains(query, true) || description.contains(query, true)

        /** Keep only CLI-owned IDs and state. The remote index alone never grants an install action. */
        fun resolve(inventory: Map<String, UnifiedPluginItem>): UnifiedPluginItem {
            val item = inventory[spec]?.takeIf {
                it.targetAgent == AgentKind.CLAUDE && it.installSpec == spec && it.name == name
            }
            return item?.copy(canInstall = item.canInstall && nativeSource, category = category,
                description = item.description.ifBlank { description })
                ?: UnifiedPluginItem("claude:$spec", name, name, description, category,
                    targetAgent = AgentKind.CLAUDE, sourceLabel = PlazaPicks.CLAUDE_MARKET,
                    installSpec = spec, canInstall = false)
        }
    }

    suspend fun load(): Result<List<Entry>> = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url(URL).header("User-Agent", "Agclio-Android").build()
            val text = client.newCall(request).execute().use { response ->
                check(response.isSuccessful)
                val body = checkNotNull(response.body)
                check(body.contentLength() <= LIMIT)
                val input = body.source()
                check(!input.request(LIMIT + 1))
                input.readUtf8()
            }
            parse(text)
        }.onFailure { if (it is CancellationException) throw it }
    }

    internal fun parse(raw: String): List<Entry> {
        val root = Json.parseToJsonElement(raw) as? JsonObject ?: error("Missing marketplace")
        require(root.text("name") == PlazaPicks.CLAUDE_MARKET)
        val entries = root["plugins"] as? JsonArray ?: error("Missing plugins")
        require(entries.size in 1..5000)
        val seen = mutableSetOf<String>()
        return entries.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val name = obj.text("name")
            if (!validName.matches(name) || !seen.add(name.lowercase())) return@mapNotNull null
            val supportedSource = when (val source = obj["source"]) {
                is JsonPrimitive -> source.isString && source.content.startsWith("./plugins/")
                is JsonObject -> source.text("source") in setOf("url", "git-subdir", "github")
                else -> false
            }
            Entry(name, obj.text("description").take(1600), obj.text("category").take(72), supportedSource)
        }.also { require(it.isNotEmpty()) }
    }

    private fun JsonObject.text(field: String) =
        (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
}
