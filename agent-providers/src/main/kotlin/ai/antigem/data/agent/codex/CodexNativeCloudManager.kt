package ai.antigem.data.agent.codex

import android.content.Context
import ai.antigem.data.local.RustCodexRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

/** Read-only native management, scoped to the selected Codex runtime.
 * No token storage, browser fallback, or legacy task-ID conversion.
 */
class CodexNativeCloudManager(context: Context) {
    private val app = context.applicationContext
    data class Environment(val id: String, val name: String, val shared: Boolean)
    data class Thread(val id: String, val title: String, val model: String?, val status: String?)
    data class Catalog(val environments: List<Environment>, val threads: List<Thread>)

    class Unavailable : IllegalStateException()
    class RuntimeChanged : IllegalStateException()

    suspend fun catalog(): Catalog = withContext(Dispatchers.IO) {
        val binding = RustCodexRuntime.binding(app) ?: throw Unavailable()
        val runtime = binding.runtime
        val helper = try {
            runtime.resolveExecutable("${runtime.homePath}/.local/bin/agclio-codex-cloud",
                runtime.homePath, binding.environment)
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { throw Unavailable() }
        val client = NativeCodexCloudClient(runtime, helper,
            binding.environment + ("CODEX_HOME" to "${runtime.homePath}/.codex"))
        val result = withTimeout(180_000L) {
            client.call(buildJsonObject { put("type", "catalog") })
        }
        if (RustCodexRuntime.activeGeneration(app) != binding.generation) throw RuntimeChanged()
        parseCatalog(result["data"] as? JsonObject ?: error("invalid_catalog"))
    }

    companion object {
        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

        internal fun parseCatalog(data: JsonObject): Catalog {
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
            return Catalog(environments, threads)
        }
    }
}
