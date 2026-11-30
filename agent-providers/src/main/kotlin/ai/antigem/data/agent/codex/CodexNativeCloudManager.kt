package ai.antigem.data.agent.codex

import android.content.Context
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.RuntimeEnvironmentType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.collect
import java.io.File
import java.security.MessageDigest
import java.util.UUID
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
    data class HistoryItem(val kind: String, val text: String, val clientId: String? = null)
    data class HistoryPage(val items: List<HistoryItem>, val nextCursor: String?)

    class Session internal constructor(val thread: Thread, internal val catalog: Catalog, val prepared: Boolean) {
        @Volatile internal var needsActivation: Boolean = !prepared
    }
    data class Admission(val turnId: String?, val kind: String)
    data class TurnState(val activeTurnId: String?)
    data class LiveEvent(val kind: String, val turnId: String? = null, val text: String? = null)
    class PendingSubmission : IllegalStateException()
    class Unavailable : IllegalStateException()
    class RuntimeChanged : IllegalStateException()

    private suspend fun client(catalog: Catalog?): Pair<NativeCodexCloudClient, Long> =
        withContext(Dispatchers.IO) {
            val binding = RustCodexRuntime.binding(app) ?: throw Unavailable()
            if (catalog != null && catalog.generation != binding.generation) throw RuntimeChanged()
            val runtime = binding.runtime
            val packaged = File(app.applicationInfo.nativeLibraryDir, "libagclio_codex_cloud.so")
            val candidate = if (runtime.identity.type == RuntimeEnvironmentType.ANDROID_NATIVE && packaged.canExecute())
                packaged.absolutePath else "${runtime.homePath}/.local/bin/agclio-codex-cloud"
            val helper = try {
                runtime.resolveExecutable(candidate, runtime.homePath, binding.environment)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { throw Unavailable() }
            NativeCodexCloudClient(runtime, helper,
                binding.environment + ("CODEX_HOME" to "${runtime.homePath}/.codex")) to binding.generation
        }

    private fun checkGeneration(generation: Long) {
        if (RustCodexRuntime.activeGeneration(app) != generation) throw RuntimeChanged()
    }

    private suspend fun request(operation: JsonObject, catalog: Catalog? = null): Pair<JsonObject, Long> {
        val (client, generation) = client(catalog)
        val timeout = if (operation.string("type") == "catalog") 330_000L else 180_000L
        val result = withTimeout(timeout) {
            client.call(operation, expectedAccountId = catalog?.accountId)
        }
        checkGeneration(generation)
        return (result["data"] as? JsonObject ?: error("invalid_cloud_response")) to generation
    }

    suspend fun catalog(): Catalog {
        val (data, generation) = request(buildJsonObject { put("type", "catalog") })
        return parseCatalog(data, generation)
    }

    fun open(catalog: Catalog, threadId: String): Session =
        Session(catalog.threads.single { it.id == threadId }, catalog, false)

    suspend fun start(catalog: Catalog, environmentId: String): Session {
        require(catalog.environments.any { it.id == environmentId })
        val (data, _) = request(buildJsonObject {
            put("type", "start"); put("environment_id", environmentId)
        }, catalog)
        val thread = parseThread(data["thread"] as? JsonObject ?: error("invalid_cloud_thread"))
        return Session(thread, catalog, true)
    }

    suspend fun history(catalog: Catalog, threadId: String, cursor: String? = null): HistoryPage =
        history(open(catalog, threadId), cursor)

    suspend fun history(session: Session, cursor: String? = null): HistoryPage {
        val (data, _) = request(buildJsonObject {
            put("type", "items"); put("thread_id", session.thread.id)
            cursor?.let { put("cursor", it) }
        }, session.catalog)
        val page = parseHistory(data, session.thread.id)
        val pending = pendingId(session)
        if (pending != null && page.items.any { it.clientId == pending }) {
            withContext(Dispatchers.IO) { clearPending(session, pending) }
        }
        return page
    }

    suspend fun turnState(session: Session): TurnState {
        val (data, _) = request(buildJsonObject {
            put("type", "turns"); put("thread_id", session.thread.id)
        }, session.catalog)
        return parseTurnState(data, session.thread.id)
    }

    // The durable journal records only an account/thread-scoped client message ID.
    // It is written before submission; an unknown outcome is never blindly retried.
    private val journal = app.getSharedPreferences("codex_cloud_pending", Context.MODE_PRIVATE)
    private fun journalKey(session: Session): String =
        MessageDigest.getInstance("SHA-256")
            .digest((session.catalog.accountId + "\u0000" + session.thread.id).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun pendingId(session: Session): String? = journal.getString(journalKey(session), null)

    private fun clearPending(session: Session, id: String) = synchronized(journalLock) {
        val key = journalKey(session)
        if (journal.getString(key, null) == id) {
            check(journal.edit().remove(key).commit()) { "cloud_journal_write_failed" }
        }
    }

    suspend fun send(session: Session, text: String): Admission = withContext(Dispatchers.IO) {
        require(text.isNotBlank() && text.toByteArray().size <= 256 * 1024)
        val id = synchronized(journalLock) {
            val key = journalKey(session)
            if (journal.getString(key, null) != null) throw PendingSubmission()
            UUID.randomUUID().toString().also {
                check(journal.edit().putString(key, it).commit()) { "cloud_journal_write_failed" }
            }
        }
        // For existing threads activate only on an explicit send, not when opening history.
        // Prewarm already returned the initial configuration for a new thread.
        try {
            if (session.needsActivation) request(buildJsonObject {
                put("type", "activate"); put("thread_id", session.thread.id)
            }, session.catalog)
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            clearPending(session, id)
            throw timeout
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // Cancellation during activation occurs before message dispatch.
            clearPending(session, id)
            throw cancelled
        } catch (failure: Exception) {
            // No user-message RPC was dispatched.
            clearPending(session, id)
            throw failure
        }
        session.needsActivation = true
        val (data, _) = request(buildJsonObject {
            put("type", "send"); put("thread_id", session.thread.id)
            put("message_id", id); put("text", text)
        }, session.catalog)
        check(data.string("thread_id") == session.thread.id && data.string("message_id") == id) {
            "invalid_admission_scope"
        }
        val outcome = data["outcome"] as? JsonObject ?: error("invalid_admission")
        val kind = outcome.string("type") ?: error("invalid_admission_kind")
        check(kind in setOf("started", "steered", "queued", "duplicate")) { "invalid_admission_kind" }
        val turn = (outcome["turn"] as? JsonObject)?.string("id") ?: outcome.string("turn_id")
        clearPending(session, id)
        Admission(turn, kind)
    }

    suspend fun interrupt(session: Session, turnId: String) {
        request(buildJsonObject {
            put("type", "interrupt"); put("thread_id", session.thread.id); put("turn_id", turnId)
        }, session.catalog)
    }

    fun live(session: Session): Flow<LiveEvent> = flow {
        val (client, generation) = client(session.catalog)
        client.exchange(buildJsonObject {
            put("type", "attach"); put("thread_id", session.thread.id)
        }, expectedAccountId = session.catalog.accountId).collect { frame ->
            checkGeneration(generation)
            val type = frame.string("type")
            if (type == "error") throw NativeCodexCloudClient.CloudFailure(frame.string("code") ?: "unknown_error")
            if (type == "attached") {
                check(frame.string("thread_id") == session.thread.id)
                emit(LiveEvent("attached"))
            } else if (type == "event") {
                val event = frame.string("event") ?: error("invalid_cloud_event")
                if (frame.string("thread_id") != null) check(frame.string("thread_id") == session.thread.id)
                val data = frame["data"] as? JsonObject
                val turn = data?.string("turn_id") ?: data?.string("id")
                emit(LiveEvent(event, turn, data?.string("delta")))
            }
        }
    }

    companion object {
        private val journalLock = Any()
        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

        internal fun parseThread(thread: JsonObject): Thread {
            val id = thread.string("id") ?: error("invalid_thread_id")
            return Thread(id, thread.string("name") ?: thread.string("preview") ?: id,
                thread.string("model"), (thread["status"] as? JsonObject)?.string("type"))
        }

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
                parseThread(thread)
            }.distinctBy { it.id }
            return Catalog(environments, threads, account, generation)
        }

        internal fun parseTurnState(data: JsonObject, threadId: String): TurnState {
            check(data.string("thread_id") == threadId) { "invalid_turn_scope" }
            val entries = data["data"] as? JsonArray ?: error("invalid_turns")
            val active = entries.map { it as? JsonObject ?: error("invalid_turn") }.firstOrNull {
                it.string("status") == "in_progress"
            }
            return TurnState(active?.let { it.string("id") ?: error("invalid_active_turn") })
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
                HistoryItem(type, content.take(80_000), item?.string("client_id"))
            }
            return HistoryPage(items, data.string("next_cursor"))
        }
    }
}
