package com.agclio.data.history

import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.SharedHttpClient
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.PromptExpansion
import com.agclio.data.session.SessionKey
import com.agclio.data.session.awaitBridgeRead
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Client for Agclio's cross-environment, engine-agnostic unified conversation mirror
 * (`/api/conversations` endpoints), stored under `<filesDir>/agent-data/profiles/<profile>/conversations/`.
 *
 * Each CLI keeps its own native session for Prompt Caching and native tool state while this store
 * enables offline unified browsing, cross-engine handoff, and `@thread` cross-conversation references.
 */
object UnifiedConversationStore {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val client: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val req = chain.request()
                val routed = RustPublicServices.route(req)
                if (routed != null) {
                    chain.proceed(routed)
                } else {
                    if (req.url.encodedPath in setOf("/api/conversations/cleanup", "/api/conversations/references", "/api/conversations/search")) {
                        throw java.io.IOException("Local history service unavailable")
                    }
                    val b = req.newBuilder()
                    val header = AuthPreferences.currentFramedHeader
                    if (header.isNotBlank()) b.header(header, "1")
                    chain.proceed(b.build())
                }
            }
            .build()
    }

    @Serializable
    data class UnifiedMessage(
        val id: String = "",
        val role: String = "",
        val content: String = "",
        val agent: String = "",
        val model: String = "",
        @SerialName("created_at") val createdAt: Long = 0L,
    )

    @Serializable
    data class UnifiedThread(
        val id: String = "",
        val title: String = "",
        @SerialName("primary_agent") val primaryAgent: String = "",
        @SerialName("workspace_uri") val workspaceUri: String = "",
        @SerialName("created_at") val createdAt: Long = 0L,
        @SerialName("updated_at") val updatedAt: Long = 0L,
        @SerialName("engine_bindings") val engineBindings: Map<String, String> = emptyMap(),
        val messages: List<UnifiedMessage> = emptyList(),
    )

    @Serializable
    data class UnifiedThreadSummary(
        val id: String = "",
        @SerialName("native_key") val nativeKey: SessionKey? = null,
        val title: String = "",
        @SerialName("primary_agent") val primaryAgent: String = "",
        @SerialName("workspace_uri") val workspaceUri: String = "",
        @SerialName("created_at") val createdAt: Long = 0L,
        @SerialName("updated_at") val updatedAt: Long = 0L,
        @SerialName("message_count") val messageCount: Int = 0,
        val preview: String = "",
        val engines: List<String> = emptyList(),
    )

    data class HandoffContext(
        val threadId: String,
        val title: String,
        val sourceAgent: String,
        val context: String,
        val nativeId: String? = null,
        val nativeProvider: String? = null,
    )

    fun storageScope(): String = RustPublicServices.sharedMemoryScope()

    fun providerFor(conversation: Conversation): String = when {
        !conversation.acpProvider.isNullOrBlank() -> "acp"
        else -> conversation.agent.name.lowercase()
    }

    private val baseUrl: String
        get() = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/conversations"

    private fun requestBuilder(path: String, scope: String): Request.Builder =
        Request.Builder()
            .url(baseUrl + path)
            .tag(RustPublicServices.ConversationRequest::class.java, RustPublicServices.ConversationRequest(scope))

    private class HttpFailure(val status: Int, detail: String) : java.io.IOException(detail)

    /** A cold-history import may only follow an actual missing record, not authentication/transport errors. */
    fun isMissing(failure: Throwable?): Boolean = (failure as? HttpFailure)?.status == 404

    private suspend fun call(req: Request): Result<JsonObject> = withContext(Dispatchers.IO) {
        runCatching {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val detail = runCatching { json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.contentOrNull }
                        .getOrNull()
                    throw HttpFailure(resp.code, detail ?: "HTTP ${resp.code}")
                }
                if (text.isBlank()) error("HTTP ${resp.code}")
                val obj = json.parseToJsonElement(text).jsonObject
                if (obj["success"]?.jsonPrimitive?.booleanOrNull != true) {
                    error(obj["error"]?.jsonPrimitive?.contentOrNull ?: "HTTP ${resp.code}")
                }
                obj
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    suspend fun list(
        query: String = "",
        agent: String = "",
        workspace: String = "",
        limit: Int = 100,
        scope: String = storageScope(),
    ): Result<List<UnifiedThreadSummary>> {
        val qs = buildList {
            if (query.isNotBlank()) add("query=${enc(query.trim())}")
            if (agent.isNotBlank()) add("agent=${enc(agent.trim())}")
            if (workspace.isNotBlank()) add("workspace=${enc(workspace.trim())}")
            add("limit=${limit.coerceIn(1, 500)}")
        }.joinToString("&")
        return call(requestBuilder("/list?$qs", scope).get().build()).mapCatching { obj ->
            obj["threads"]?.let { json.decodeFromJsonElement<List<UnifiedThreadSummary>>(it) }.orEmpty()
        }
    }

    /** Both reference pickers query the same Rust-owned view of local sessions. */
    suspend fun references(
        query: String,
        limit: Int,
        current: Conversation?,
    ): Result<List<UnifiedThreadSummary>> {
        if (AuthPreferences.isRemoteEndpoint()) {
            return list(query = query, limit = limit).map { rows -> rows.filterNot { it.id == current?.id } }
        }
        val scope = storageScope()
        val queryString = buildList {
            if (query.isNotBlank()) add("query=${enc(query.trim())}")
            add("limit=${limit.coerceIn(1, 500)}")
            if (current != null && current.id.isNotBlank()) {
                add("exclude_id=${enc(current.id)}")
                add("exclude_provider=${enc(providerFor(current))}")
            }
        }.joinToString("&")
        return call(requestBuilder("/references?$queryString", scope).get().build()).mapCatching { response ->
            check(scope == storageScope()) { "历史连接已切换，请重试。" }
            json.decodeFromJsonElement<List<UnifiedThreadSummary>>(response.getValue("threads"))
        }
    }

    @Serializable
    data class MessageSearchHit(val messageId: String, val snippet: String)

    @Serializable
    data class MessageSearchResult(
        val key: SessionKey,
        val available: Boolean,
        val partial: Boolean,
        val hit: MessageSearchHit? = null,
    )

    const val MESSAGE_SEARCH_PAGE = 24
    const val MESSAGE_SEARCH_QUERY_MAX = 256

    /** Only a bounded prefix of the explicit visible directory. Reads are
     * cancellable and cannot fall through to a remote endpoint or start a CLI. */
    suspend fun searchMessages(
        query: String,
        candidates: List<SessionKey>,
        scope: String,
    ): Result<List<MessageSearchResult>> = withContext(Dispatchers.IO) {
        runCatching {
            check(scope.startsWith("shared-local:") && scope == storageScope())
            require(query.isNotBlank() && candidates.isNotEmpty() && candidates.size <= MESSAGE_SEARCH_PAGE)
            val body = JSONObject().put("query", query).put("candidates", JSONArray().apply {
                candidates.forEach { key -> put(JSONObject()
                    .put("profile", key.profile)
                    .put("provider", key.provider.wire)
                    .put("conversationId", key.conversationId)) }
            })
            val req = requestBuilder("/search", scope).post(body.toString().toRequestBody(jsonType)).build()
            val (status, text) = client.newCall(req).awaitBridgeRead()
            if (status !in 200..299) throw HttpFailure(status, "HTTP $status")
            val payload = json.parseToJsonElement(text).jsonObject
            check(payload["success"]?.jsonPrimitive?.booleanOrNull == true)
            val results = json.decodeFromJsonElement<List<MessageSearchResult>>(payload.getValue("results"))
            check(validSearchPage(candidates, results) && scope == storageScope()) { "Invalid history search receipt" }
            results
        }.onFailure { if (it is CancellationException) throw it }
    }

    internal fun validSearchPage(candidates: List<SessionKey>, results: List<MessageSearchResult>): Boolean =
        results.isNotEmpty() && results.size <= candidates.size &&
            results.map { it.key } == candidates.take(results.size) &&
            results.all { result ->
                result.hit == null || result.available && result.hit.messageId.isNotBlank() && result.hit.snippet.isNotBlank()
            }

    suspend fun get(
        id: String,
        scope: String = storageScope(),
        provider: String? = null,
    ): Result<UnifiedThread> =
        call(requestBuilder("/get?id=${enc(id)}" + (provider?.let { "&provider=${enc(it)}" } ?: ""), scope).get().build()).mapCatching { obj ->
            val el = obj["thread"] ?: error("Missing thread payload")
            json.decodeFromJsonElement(el)
        }

    suspend fun upsert(
        id: String,
        title: String,
        primaryAgent: String,
        workspaceUri: String,
        createdAt: Long,
        updatedAt: Long,
        engineBindings: Map<String, String>,
        messages: List<UnifiedMessage>,
        scope: String = storageScope(),
        onlyIfMissing: Boolean = false,
        provider: String? = null,
    ): Result<UnifiedThreadSummary> {
        val bindingsObj = JSONObject()
        engineBindings.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) bindingsObj.put(k, v)
        }
        val messagesArr = JSONArray()
        for (m in messages) {
            messagesArr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("role", m.role)
                    .put("content", m.content)
                    .put("agent", m.agent)
                    .put("model", m.model)
                    .put("created_at", m.createdAt)
            )
        }
        val body = JSONObject()
            .put("id", id)
            .put("title", title)
            .put("primary_agent", primaryAgent)
            .put("workspace_uri", workspaceUri)
            .put("created_at", createdAt)
            .put("updated_at", updatedAt)
            .put("engine_bindings", bindingsObj)
            .put("messages", messagesArr)
            .put("only_if_missing", onlyIfMissing)
        provider?.let { body.put("provider", it) }
        return call(
            requestBuilder("/upsert", scope)
                .post(body.toString().toRequestBody(jsonType))
                .build()
        ).mapCatching { obj ->
            val el = obj["summary"] ?: error("Missing summary payload")
            json.decodeFromJsonElement(el)
        }
    }

    /**
     * Builds a bounded cross-engine handoff context (`mode = "continue"`) or cross-thread reference
     * (`mode = "reference"`) from any mirrored conversation.
     */
    suspend fun handoff(
        id: String,
        targetAgent: String = "",
        mode: String = "continue",
        maxMessages: Int = 12,
        maxChars: Int = 12_000,
        scope: String = storageScope(),
        provider: String? = null,
    ): Result<HandoffContext> {
        val body = JSONObject()
            .put("id", id)
            .put("target_agent", targetAgent)
            .put("mode", mode)
            .put("max_messages", maxMessages)
            .put("max_chars", maxChars)
        provider?.let { body.put("provider", it) }
        return call(
            requestBuilder("/handoff", scope)
                .post(body.toString().toRequestBody(jsonType))
                .build()
        ).mapCatching { obj ->
            HandoffContext(
                threadId = obj["thread_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                sourceAgent = obj["source_agent"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                context = obj["context"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                nativeId = obj["native_id"]?.jsonPrimitive?.contentOrNull,
                nativeProvider = obj["native_provider"]?.jsonPrimitive?.contentOrNull,
            )
        }
    }

    suspend fun delete(
        id: String,
        scope: String = storageScope(),
    ): Result<Unit> {
        val body = JSONObject().put("id", id)
        return call(
            requestBuilder("/delete", scope)
                .post(body.toString().toRequestBody(jsonType))
                .build()
        ).map { Unit }
    }

    /** Storage management only addresses the selected profile on this device. */
    suspend fun cleanupLocal(profile: String, cutoffMs: Long?): Result<Long> {
        val scope = storageScope()
        if (!scope.startsWith("shared-local:") || scope.substringAfterLast(':') != profile) {
            return Result.failure(java.io.IOException("Local history service or profile unavailable"))
        }
        val body = if (cutoffMs == null) JSONObject().put("mode", "all") else
            JSONObject().put("mode", "older_than").put("cutoff_ms", cutoffMs)
        return call(requestBuilder("/cleanup", scope).post(body.toString().toRequestBody(jsonType)).build())
            .mapCatching { json.decodeFromJsonElement<Long>(it.getValue("reclaimed_bytes")) }
    }

    /** Wraps a handoff or `@thread` reference block so the receiving model sees it while the chat UI hides it. */
    fun formatHiddenHandoffBlock(handoff: HandoffContext): String? =
        handoff.context.trim().takeIf { it.isNotEmpty() }?.let { PromptExpansion.hidden(it) }
}
