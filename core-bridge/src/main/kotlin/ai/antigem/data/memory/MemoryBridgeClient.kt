package ai.antigem.data.memory

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.OpenCodeExtractionScope
import ai.antigem.data.remote.BridgeHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import kotlin.coroutines.resume
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** A routing hint only: the bridge still revalidates the active profile and endpoint. */
internal fun isLocalRecallScope(scope: String): Boolean =
    (scope.startsWith("shared-local:") || scope.startsWith("session:local:")) &&
        !scope.endsWith(":unavailable")

/** The IDE bridge's /api/memory (its pkg/memory): memory files and chat history, kept next to the agents. */
object MemoryBridgeClient {

    @Serializable
    data class Memory(
        val id: String = "",
        val file: String = "",
        /** global | project */
        val scope: String = "global",
        val project: String = "",
        @SerialName("project_dir") val projectDir: String = "",
        /** always | passive */
        val mode: String = "passive",
        val description: String = "",
        val text: String = "",
        /** unix ms */
        val updated: Long = 0,
        /** Who saved it: claude, codex, opencode, agy or user. */
        val agent: String = "",
        val source: String = "",
        val path: String = ""
    ) {
        val nativeOrigin get() = NativeMemoryOrigin.parse(source)
        val isAlways get() = mode == "always"
        val isProject get() = scope == "project"
        val name get() = file.removeSuffix(".md")
        /** The project's folder name ("" for a global memory). */
        val projectName get() = project.trimEnd('/').substringAfterLast('/').ifBlank { projectDir.substringBeforeLast('-') }
    }

    /** What happened to one ```antigem-memory block. */
    @Serializable
    data class Applied(
        val key: String = "",
        val found: Boolean = false,
        /** saved | updated | deleted | error */
        val action: String = "",
        val id: String = "",
        val description: String = "",
        val error: String = "",
        val undone: Boolean = false,
        val at: Long = 0
    )

    @Serializable
    data class HistoryHit(
        @SerialName("chat_id") val chatId: String = "",
        val title: String = "",
        val agent: String = "",
        val project: String = "",
        val file: String = "",
        val path: String = "",
        val updated: Long = 0,
        val snippet: String = "",
        val score: Int = 0
    )

    data class SearchResult(val memories: List<Memory>, val history: List<HistoryHit>)

    /** Hidden memory context assembled for the first user message of a chat. */
    data class MemoryContext(val text: String, val always: Int, val listed: Int, val more: Int)

    /** One message of a chat for the bridge: user | assistant | summary. */
    data class Turn(val role: String, val text: String, val at: Long = 0)

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false }
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val baseUrl get() = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/memory"
    private val client: OkHttpClient get() = BridgeHttpClient.client
    private var cachedSyncBase: OkHttpClient? = null
    private var cachedSyncClient: OkHttpClient? = null
    private val syncClient: OkHttpClient
        get() {
            val base = BridgeHttpClient.client
            return synchronized(this) {
                val recheck = cachedSyncClient
                if (recheck != null && cachedSyncBase === base) return@synchronized recheck
                base.newBuilder().apply {
                    if (!AuthPreferences.isRemoteEndpoint()) {
                        connectionPool(ai.antigem.data.local.SharedHttpClient.loopbackConnectionPool)
                    }
                    retryOnConnectionFailure(false)
                    writeTimeout(60, TimeUnit.SECONDS)
                    readTimeout(60, TimeUnit.SECONDS)
                }.build().also {
                    cachedSyncBase = base
                    cachedSyncClient = it
                }
            }
        }

    private suspend fun call(request: Request, http: OkHttpClient = client): Result<JsonObject> = withContext(Dispatchers.IO) {
        runCatching {
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!text.trimStart().startsWith("{")) {
                    if (resp.code == 404) error("The bridge is too old for Agent memory: update it (Settings → About).")
                    error("HTTP ${resp.code}")
                }
                val obj = json.parseToJsonElement(text).jsonObject
                if (!resp.isSuccessful || obj["success"]?.jsonPrimitive?.booleanOrNull != true) {
                    error(obj["error"]?.jsonPrimitive?.contentOrNull ?: "The bridge refused")
                }
                obj
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    const val DEFAULT_NAMESPACE = "default"
    const val DOT_NAMESPACE = "dot"

    fun normalizeNamespace(raw: String?): String {
        val clean = raw?.trim()?.lowercase().orEmpty()
        if (clean.isEmpty() || clean == DEFAULT_NAMESPACE || clean.length > 24) return DEFAULT_NAMESPACE
        return if (clean.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }) clean else DEFAULT_NAMESPACE
    }

    fun storageScope(): String = RustPublicServices.sharedMemoryScope()

    private fun request(path: String, scope: String, namespace: String = DEFAULT_NAMESPACE,
        extractionScope: OpenCodeExtractionScope? = null): Request.Builder {
        val ns = normalizeNamespace(namespace)
        if (extractionScope != null) {
            require(extractionScope.storageScope == scope)
            extractionScope.requireCurrent()
        }
        return Request.Builder()
            .url(baseUrl + path)
            .tag(RustPublicServices.MemoryRequest::class.java, RustPublicServices.MemoryRequest(scope, ns))
            .tag(OpenCodeExtractionScope::class.java, extractionScope)
            .apply { if (ns != DEFAULT_NAMESPACE) header("X-Memory-Namespace", ns) }
    }

    private suspend fun get(path: String, scope: String = storageScope(), namespace: String = DEFAULT_NAMESPACE,
        extractionScope: OpenCodeExtractionScope? = null) =
        call(request(path, scope, namespace, extractionScope).get().build())

    private suspend fun post(
        path: String,
        body: JSONObject,
        http: OkHttpClient = client,
        scope: String = storageScope(),
        namespace: String = DEFAULT_NAMESPACE,
        extractionScope: OpenCodeExtractionScope? = null,
    ) = call(request(path, scope, namespace, extractionScope).post(body.toString().toRequestBody(jsonType)).build(), http)

    private inline fun <reified T> JsonObject.field(name: String): T? =
        this[name]?.let { el: JsonElement -> runCatching { json.decodeFromJsonElement<T>(el) }.getOrNull() }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ------------------------------------------------------------------ chats

    /** Builds the hidden memory block (byte-bounded pinned text + top passive index + saving instructions). */
    suspend fun context(
        project: String?,
        agent: String,
        message: String,
        limit: Int = 10,
        history: Boolean = false,
        scope: String = storageScope(),
        namespace: String = DEFAULT_NAMESPACE,
    ): Result<MemoryContext> {
        val body = JSONObject()
            .put("project", project.orEmpty())
            .put("agent", agent)
            .put("message", message)
            .put("limit", limit)
            .put("history", history)
        return post("/context", body, scope = scope, namespace = namespace).mapCatching { obj ->
            MemoryContext(
                text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                always = obj["always"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                listed = obj["listed"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                more = obj["more"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            )
        }
    }

    /** Optional local recall: the native turn must proceed even if storage is slow or unavailable. */
    suspend fun recall(
        project: String?,
        message: String,
        scope: String,
        limit: Int,
        namespace: String = DEFAULT_NAMESPACE,
    ): String? {
        if (AuthPreferences.isRemoteEndpoint() || !isLocalRecallScope(scope) || message.isBlank()) return null
        return try {
            val body = JSONObject().put("project", project.orEmpty())
                .put("message", message.take(4000)).put("limit", limit.coerceIn(0, 3))
                .put("recall_only", true)
            val req = request("/context", scope, namespace).post(body.toString().toRequestBody(jsonType)).build()
            withTimeoutOrNull(500L) {
                suspendCancellableCoroutine<String?> { continuation ->
                    val call = client.newCall(req)
                    continuation.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            if (continuation.isActive) continuation.resume(null)
                        }
                        override fun onResponse(call: Call, response: Response) {
                            val text = response.use { resp ->
                                runCatching {
                                    if (!resp.isSuccessful) return@runCatching null
                                    val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                                    if (obj["recall_v1"]?.jsonPrimitive?.booleanOrNull != true ||
                                        obj["success"]?.jsonPrimitive?.booleanOrNull != true) null
                                    else obj["text"]?.jsonPrimitive?.contentOrNull?.takeIf {
                                        it.isNotBlank() && RustPublicServices.isPersistenceScopeCurrent(scope)
                                    }
                                }.getOrNull()
                            }
                            if (continuation.isActive) continuation.resume(text)
                        }
                    })
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    /** Scans assistant replies for ```antigem-memory blocks and commits any new changes atomically. */
    suspend fun sync(
        chatId: String,
        agent: String,
        project: String?,
        title: String,
        turns: List<Turn>,
        history: Boolean = false,
        scope: String = storageScope(),
        namespace: String = DEFAULT_NAMESPACE,
    ): Result<List<Applied>> {
        val arr = JSONArray()
        turns.forEach { t ->
            arr.put(JSONObject().put("role", t.role).put("text", t.text).put("at", t.at))
        }
        val body = JSONObject()
            .put("chat_id", chatId)
            .put("agent", agent)
            .put("project", project.orEmpty())
            .put("title", title)
            .put("turns", arr)
            .put("history", history)
            .put("write_only", true)
        return post("/sync", body, syncClient, scope, namespace).mapCatching { obj ->
            obj.field<List<Applied>>("applied").orEmpty()
        }
    }

    /** Removes a chat's history file; that chat is not saved again (new chats are). */
    suspend fun deleteHistory(chatId: String, scope: String = storageScope(), expected: Pair<HistoryChat, String>? = null): Result<Unit> =
        post("/history/delete", historyMutation(chatId, expected), scope = scope).map { }

    // ------------------------------------------------------------------ the history page

    /** One saved chat. */
    @Serializable
    data class HistoryChat(
        @SerialName("chat_id") val chatId: String = "",
        val title: String = "",
        /** claude, codex, opencode or agy */
        val agent: String = "",
        val project: String = "",
        val file: String = "",
        val path: String = "",
        val started: Long = 0,
        val updated: Long = 0,
        /** The user edited it: kept as is, the chat's new messages are added at the end. */
        val edited: Boolean = false,
        val size: Long = 0,
        @SerialName("text_sha256") val textSha256: String? = null
    ) {
        val projectName get() = project.trimEnd('/').substringAfterLast('/')
    }

    private fun historyMutation(chatId: String, expected: Pair<HistoryChat, String>?): JSONObject =
        JSONObject().put("chat_id", chatId).apply {
            if (expected != null) {
                val (record, original) = expected
                require(record.chatId == chatId && chatId.isNotBlank() && record.file.isNotBlank())
                put("expected", JSONObject().put("file", record.file).put("updated", record.updated)
                    .put("text_sha256", MessageDigest.getInstance("SHA-256").digest(original.toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it.toInt() and 255) }))
            }
        }

    /** Every saved chat, newest first. */
    suspend fun historyList(scope: String = storageScope()): Result<List<HistoryChat>> =
        get("/history/list", scope).mapCatching {
            val chats = it.field<List<HistoryChat>>("chats") ?: error("Missing history list")
            require(chats.all { chat -> chat.chatId.isNotBlank() } && chats.map { chat -> chat.chatId }.toSet().size == chats.size) {
                "Invalid or duplicate history identity"
            }
            chats
        }

    /** A saved chat and its file's text. */
    suspend fun historyGet(chatId: String, scope: String = storageScope()): Result<Pair<HistoryChat, String>> =
        get("/history/get?chat_id=${enc(chatId)}", scope).mapCatching {
            val record = it.field<HistoryChat>("chat") ?: error("Missing history record")
            require(chatId.isNotBlank() && record.chatId == chatId) { "History identity mismatch" }
            record to (it["text"]?.jsonPrimitive?.takeIf { value -> value.isString }?.contentOrNull ?: error("Missing history text"))
        }

    /** The user's edit of a saved chat (kept from now on). */
    suspend fun historySave(chatId: String, text: String, scope: String = storageScope(), expected: Pair<HistoryChat, String>? = null): Result<HistoryChat> =
        post("/history/save", historyMutation(chatId, expected).put("text", text), syncClient, scope)
            .mapCatching {
                val record = it.field<HistoryChat>("chat") ?: error("Missing saved history record")
                require(record.chatId == chatId) { "Saved history identity mismatch" }
                record
            }

    /** Removes every saved chat (they are not saved again; new chats are). Returns how many. */
    suspend fun historyClear(scope: String = storageScope(), expected: List<HistoryChat>? = null): Result<Int> {
        val local = scope.startsWith("local:")
        val body = runCatching {
            JSONObject().apply {
                if (local) {
                    val chats = requireNotNull(expected) { "请先核对要清除的历史列表。" }
                    require(chats.all { it.chatId.isNotBlank() && it.file.isNotBlank() && it.size >= 0 &&
                        it.textSha256?.matches(Regex("[0-9a-f]{64}")) == true } &&
                        chats.map { it.chatId }.toSet().size == chats.size) { "Invalid history inventory" }
                    put("expected", JSONObject().apply {
                        chats.forEach { chat -> put(chat.chatId, JSONObject()
                            .put("file", chat.file).put("updated", chat.updated).put("size", chat.size)
                            .put("text_sha256", chat.textSha256)) }
                    })
                }
            }
        }.getOrElse { return Result.failure(it) }
        return post("/history/clear", body, syncClient, scope).mapCatching {
            val count = it["removed"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: error("Missing deletion count")
            require(count >= 0 && (!local || count == expected?.size)) { "Unexpected history deletion count" }
            count
        }
    }

    /** Rust owns serialization and import validation. Android only moves the archive bytes. */
    suspend fun historyExport(chatId: String? = null, scope: String = storageScope()): Result<String> =
        get("/history/export" + (chatId?.let { "?chat_id=${enc(it)}" } ?: ""), scope)
            .mapCatching { it["archive"]?.jsonObject?.toString() ?: error("Missing history archive") }

    data class HistoryImportResult(val imported: Int, val unchanged: Int)

    suspend fun historyImport(archive: String, scope: String = storageScope()): Result<HistoryImportResult> {
        if (archive.toByteArray(Charsets.UTF_8).size > 16 * 1024 * 1024)
            return Result.failure(IllegalArgumentException("History archive exceeds 16 MiB"))
        val payload = runCatching { JSONObject().put("archive", JSONObject(archive)) }.getOrElse {
            return Result.failure(it)
        }
        return post("/history/import", payload, syncClient, scope).mapCatching {
            HistoryImportResult(
                it["imported"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: error("Missing import count"),
                it["unchanged"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: error("Missing unchanged count")
            )
        }
    }

    // ------------------------------------------------------------------ the chip

    private fun decodeApplied(response: JsonObject, key: String): Applied {
        val record = response.field<Applied>("applied") ?: error("Missing applied memory record")
        require(record.key == key) { "Applied memory identity mismatch" }
        return record
    }

    fun isLocalStorageScope(scope: String): Boolean =
        scope.startsWith("local:") || scope.startsWith("shared-local:")

    suspend fun applied(
        key: String,
        scope: String = storageScope(),
        namespace: String = DEFAULT_NAMESPACE,
    ): Result<Applied> =
        get("/applied?key=${enc(key)}", scope, namespace).mapCatching { decodeApplied(it, key) }

    @Serializable
    data class UndoFile(val id: String, val current: String?, val previous: String?)

    @Serializable
    data class UndoPreview(val token: String, val changes: List<UndoFile>)

    fun canUndoLegacyBlock(scope: String): Boolean =
        scope == storageScope()

    suspend fun previewUndo(
        key: String,
        scope: String,
        namespace: String = DEFAULT_NAMESPACE,
    ): Result<UndoPreview> {
        if (!canUndoLegacyBlock(scope) || !isLocalStorageScope(scope))
            return Result.failure(IllegalStateException("记忆存储环境已切换。"))
        return post("/undo/preview", JSONObject().put("key", key), syncClient, scope, namespace).mapCatching {
            val raw = (it["preview"] as? JsonObject)?.get("changes") as? kotlinx.serialization.json.JsonArray
                ?: error("Missing memory undo changes")
            require(raw.all { row -> row is JsonObject && listOf("current", "previous").all { name ->
                val value = row[name]
                value == kotlinx.serialization.json.JsonNull ||
                    (value as? kotlinx.serialization.json.JsonPrimitive)?.isString == true
            } }) { "Incomplete memory undo preview" }
            val preview = it.field<UndoPreview>("preview") ?: error("Missing memory undo preview")
            require(preview.token.matches(Regex("[0-9a-f]{64}")) &&
                preview.changes.isNotEmpty() && preview.changes.all { file -> file.id.isNotBlank() } &&
                preview.changes.map { file -> file.id }.toSet().size == preview.changes.size) {
                "Invalid memory undo preview"
            }
            preview
        }
    }

    suspend fun undo(
        key: String,
        scope: String = storageScope(),
        token: String? = null,
        namespace: String = DEFAULT_NAMESPACE,
    ): Result<Applied> {
        if (!canUndoLegacyBlock(scope) || (isLocalStorageScope(scope) && token.isNullOrBlank()))
            return Result.failure(IllegalStateException("请重新预览并确认记忆撤销。"))
        val body = JSONObject().put("key", key)
        if (token != null) body.put("token", token)
        return post("/undo", body, syncClient, scope, namespace).mapCatching {
            decodeApplied(it, key).also { record ->
                require(record.found && record.undone) { "Memory undo not confirmed" }
            }
        }
    }

    /** The key the bridge files a memory block under: sha1 of its text without \r, trimmed. */
    fun blockKey(body: String): String =
        MessageDigest.getInstance("SHA-1").digest(body.replace("\r", "").trim().toByteArray())
            .joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------------ settings

    /** Every memory and the folder they are in (on the bridge's machine). */
    // An unreadable inventory must never become an authoritative empty list.
    // Both current Rust and legacy Go return an explicit array (including []).
    internal fun decodeInventory(response: JsonObject): Pair<String, List<Memory>> {
        val root = response["root"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: error("记忆服务未返回存储目录。")
        val raw = response["memories"] as? kotlinx.serialization.json.JsonArray
            ?: error("记忆服务未返回有效的记忆列表。")
        val notes = raw.map { element ->
            val record = element as? JsonObject ?: error("记忆列表包含无效记录。")
            require(listOf("id", "file", "scope", "text").all { key ->
                (record[key] as? kotlinx.serialization.json.JsonPrimitive)?.isString == true
            }) { "记忆记录不完整，不能用于索引核验。" }
            json.decodeFromJsonElement<Memory>(record).also {
                require(it.id.isNotBlank() && it.file.isNotBlank() && it.scope in setOf("global", "project")) {
                    "记忆记录身份无效。"
                }
            }
        }
        require(notes.map { it.id }.toSet().size == notes.size) { "记忆服务返回重复身份，请重新读取。" }
        return root to notes
    }

    suspend fun list(
        scope: String = storageScope(),
        namespace: String = DEFAULT_NAMESPACE,
        extractionScope: OpenCodeExtractionScope? = null,
    ): Result<Pair<String, List<Memory>>> =
        get("/list", scope, namespace, extractionScope).mapCatching(::decodeInventory)

    private fun expectedRevision(memory: Memory): JSONObject = JSONObject()
        .put("id", memory.id).put("file", memory.file).put("scope", memory.scope)
        .put("project", memory.project).put("project_dir", memory.projectDir)
        .put("mode", memory.mode).put("description", memory.description)
        .put("updated", memory.updated).put("agent", memory.agent).put("source", memory.source)
        .put("text_sha256", MessageDigest.getInstance("SHA-256").digest(memory.text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) })

    suspend fun save(
        id: String?,
        file: String,
        scope: String,
        project: String?,
        mode: String,
        description: String,
        text: String,
        storageScope: String = storageScope(),
        origin: NativeMemoryOrigin? = null,
        expected: Memory? = null,
        namespace: String = DEFAULT_NAMESPACE,
        extractionScope: OpenCodeExtractionScope? = null,
    ): Result<Memory> {
        val body = JSONObject()
            .put("id", id.orEmpty()).put("file", file).put("scope", scope).put("project", project.orEmpty())
            .put("mode", mode).put("description", description).put("text", text)
        if (origin != null) body.put("source", origin.encoded)
        if (expected != null) {
            require(expected.id == id && !id.isNullOrBlank())
            body.put("expected", expectedRevision(expected))
        }
        return post("/save", body, scope = storageScope, namespace = namespace, extractionScope = extractionScope).mapCatching { it.field<Memory>("memory") ?: error("The bridge sent no memory back") }
    }

    suspend fun delete(
        id: String,
        storageScope: String = storageScope(),
        expected: Memory? = null,
        namespace: String = DEFAULT_NAMESPACE,
    ): Result<Unit> {
        val body = JSONObject().put("id", id)
        if (expected != null) {
            require(expected.id == id)
            body.put("expected", expectedRevision(expected))
        }
        return post("/delete", body, scope = storageScope, namespace = namespace).map { }
    }

    suspend fun search(
        query: String,
        project: String? = null,
        scope: String = storageScope(),
        namespace: String = DEFAULT_NAMESPACE,
    ): Result<SearchResult> =
        get("/search?q=${enc(query)}" + (project?.let { "&project=${enc(it)}" } ?: ""), scope, namespace).mapCatching {
            val memories = it.field<List<Memory>>("memories") ?: error("Missing memory search results")
            val history = it.field<List<HistoryHit>>("history") ?: error("Missing history search results")
            require(memories.all { memory -> memory.id.isNotBlank() } &&
                memories.map { memory -> memory.id }.toSet().size == memories.size) { "Invalid memory search identities" }
            require(history.all { hit -> hit.chatId.isNotBlank() } &&
                history.map { hit -> hit.chatId }.toSet().size == history.size) { "Invalid history search identities" }
            SearchResult(memories, history)
        }

    @Serializable
    data class GlobalContextBlockEntry(
        val title: String = "",
        val text: String = "",
        val enabled: Boolean = true,
        val nativeOnly: Boolean = false
    )

    @Serializable
    data class GlobalContextBlockRender(
        val state: String = "",
        val before: String? = null,
        val after: String? = null,
        val updated: String = "",
        val changed: Boolean = false
    )

    @Serializable
    data class MemoryIndexBlockRender(
        val before: String? = null,
        val after: String? = null,
        val references: List<String> = emptyList(),
        val unresolved: List<String> = emptyList(),
        val updated: String = "",
        val changed: Boolean = false
    )

    @Serializable
    data class MemoryIndexBlockObservation(
        val before: String? = null,
        val references: List<String> = emptyList(),
        val unresolved: List<String> = emptyList()
    )

    @Serializable
    data class LearningExcerptValidation(
        val text: String = "",
        val fileName: String? = null
    )

    suspend fun renderGlobalContextBlock(
        original: String,
        entries: List<GlobalContextBlockEntry>,
        storageScope: String = storageScope(),
    ): Result<GlobalContextBlockRender> {
        val arr = JSONArray()
        entries.forEach { entry ->
            arr.put(JSONObject()
                .put("title", entry.title)
                .put("text", entry.text)
                .put("enabled", entry.enabled)
                .put("nativeOnly", entry.nativeOnly))
        }
        val body = JSONObject().put("original", original).put("entries", arr)
        return post("/managed-blocks/global-context/render", body, scope = storageScope)
            .mapCatching { json.decodeFromJsonElement<GlobalContextBlockRender>(it) }
    }

    suspend fun renderMemoryIndexBlock(
        original: String,
        references: List<String>,
        global: Boolean,
        knownReferences: Set<String> = emptySet(),
        storageScope: String = storageScope(),
    ): Result<MemoryIndexBlockRender> {
        val body = JSONObject()
            .put("original", original)
            .put("global", global)
            .put("references", JSONArray(references))
            .put("knownReferences", JSONArray(knownReferences.toList()))
        return post("/managed-blocks/index/render", body, scope = storageScope)
            .mapCatching { json.decodeFromJsonElement<MemoryIndexBlockRender>(it) }
    }

    suspend fun observeMemoryIndexBlock(
        original: String,
        global: Boolean,
        knownReferences: Set<String> = emptySet(),
        storageScope: String = storageScope(),
    ): Result<MemoryIndexBlockObservation> {
        val body = JSONObject()
            .put("original", original)
            .put("global", global)
            .put("knownReferences", JSONArray(knownReferences.toList()))
        return post("/managed-blocks/index/observe", body, scope = storageScope)
            .mapCatching { json.decodeFromJsonElement<MemoryIndexBlockObservation>(it) }
    }

    suspend fun validateLearningExcerpt(
        source: String,
        excerpt: String,
        path: String = "",
        storageScope: String = storageScope(),
    ): Result<LearningExcerptValidation> {
        val body = JSONObject()
            .put("source", source)
            .put("excerpt", excerpt)
            .put("path", path)
        return post("/managed-blocks/excerpt/validate", body, scope = storageScope)
            .mapCatching { json.decodeFromJsonElement<LearningExcerptValidation>(it) }
    }
}
