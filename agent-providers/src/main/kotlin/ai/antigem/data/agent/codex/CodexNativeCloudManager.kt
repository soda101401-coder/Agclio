package ai.antigem.data.agent.codex

import android.content.Context
import ai.antigem.data.local.RustCodexRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

/** Native cloud management scoped to the active Codex runtime and account.
 * No token storage, browser fallback, or legacy task-ID conversion.
 */
class CodexNativeCloudManager(context: Context) {
    private val app = context.applicationContext
    data class Environment(val id: String, val name: String, val shared: Boolean)
    data class Thread(val id: String, val title: String, val model: String?, val status: String?)
    class Catalog internal constructor(
        val environments: List<Environment>, val threads: List<Thread>,
        internal val accountId: String, internal val generation: Long,
    )
    data class HistoryItem(val kind: String, val text: String)
    data class HistoryPage(val items: List<HistoryItem>, val nextCursor: String?)

    class Unavailable : IllegalStateException()
    class RuntimeChanged : IllegalStateException()

    private suspend fun request(operation: JsonObject, catalog: Catalog? = null): Pair<JsonObject, Long> =
        withContext(Dispatchers.IO) {
            val binding = RustCodexRuntime.binding(app) ?: throw Unavailable()
            if (catalog != null && catalog.generation != binding.generation) throw RuntimeChanged()
            val runtime = binding.runtime
            val helper = try {
                runtime.resolveExecutable("${runtime.homePath}/.local/bin/agclio-codex-cloud",
                    runtime.homePath, binding.environment)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { throw Unavailable() }
            val client = NativeCodexCloudClient(runtime, helper,
                binding.environment + ("CODEX_HOME" to "${runtime.homePath}/.codex"))
            val result = withTimeout(180_000L) {
                client.call(operation, expectedAccountId = catalog?.accountId)
            }
            if (RustCodexRuntime.activeGeneration(app) != binding.generation) throw RuntimeChanged()
            (result["data"] as? JsonObject ?: error("invalid_cloud_response")) to binding.generation
        }

    suspend fun catalog(): Catalog {
        val (data, generation) = request(buildJsonObject { put("type", "catalog") })
        return parseCatalog(data, generation)
    }

    suspend fun history(catalog: Catalog, threadId: String, cursor: String? = null): HistoryPage {
        require(catalog.threads.any { it.id == threadId }) { "Unknown cloud conversation" }
        val (data, _) = request(buildJsonObject {
            put("type", "items"); put("thread_id", threadId)
            cursor?.let { put("cursor", it) }
        }, catalog)
        return parseHistory(data, threadId)
    }

    companion object {
        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

        internal fun parseCatalog(data: JsonObject, generation: Long): Catalog {
            val account = data.string("account_id") ?: error("invalid_cloud_account")
            val environments = (data["environments"] as? JsonArray ?: error("invalid_environments")).map { value ->
                val env = value as? JsonObject ?: error("invalid_environment")
                val id = env.string("id") ?: error("invalid_environment_id")
                Environment(id, env.string("name") ?: id,
                    (env["workspace_shared"] as? JsonPrimitive)?.booleanOrNull == true)
            }.distinctBy { it.id }
            val threadPage = data["threads"] as? JsonObject ?: error("invalid_threads")
            val threads = (threadPage["data"] as? JsonArray ?: error("invalid_thread_page")).map { value ->
                val thread = value as? JsonObject ?: error("invalid_thread")
                val id = thread.string("id") ?: error("invalid_thread_id")
                Thread(id, thread.string("name") ?: thread.string("preview") ?: id,
                    thread.string("model"), (thread["status"] as? JsonObject)?.string("type"))
            }.distinctBy { it.id }
            return Catalog(environments, threads, account, generation)
        }

        internal fun parseHistory(data: JsonObject, threadId: String): HistoryPage {
            check(data.string("thread_id") == threadId) { "invalid_history_scope" }
            val entries = data["data"] as? JsonArray ?: error("invalid_history")
            val items = entries.map { value ->
                val entry = value as? JsonObject ?: error("invalid_history_item")
                val item = entry["summary"] as? JsonObject
                val type = item?.string("type") ?: "unsupported"
                val content = when (type) {
                    "user_message" -> (item?.get("content") as? JsonArray).orEmpty()
                        .mapNotNull { (it as? JsonObject)?.string("text") }.joinToString("\n")
                    "agent_message" -> item?.string("text").orEmpty()
                    "command_execution" -> item?.string("command").orEmpty()
                    "file_change" -> (item?.get("changes") as? JsonArray).orEmpty()
                        .mapNotNull { (it as? JsonObject)?.string("path") }.joinToString("\n")
                    else -> ""
                }
                HistoryItem(type, content.take(80_000))
            }
            return HistoryPage(items, data.string("next_cursor"))
        }
    }
}
