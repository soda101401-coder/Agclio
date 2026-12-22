package ai.antigem.data.remote

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

@Serializable
data class ConversationCatalogRowDto(
    val id: String = "",
    val title: String = "",
    val primaryAgent: String = "",
    val acpProvider: String? = null,
    val workspaceUri: String = "",
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val isRunning: Boolean = false,
    val archived: Boolean = false,
    val preview: String = "",
    val engines: List<String> = emptyList(),
    val localOptimistic: Boolean = false,
    val revision: Long = 0L,
    val parentConversationId: String? = null,
    val subagentRole: String? = null,
    val hideFromConversationList: Boolean = false,
) {
    companion object {
        private val whitespaceRegex = Regex("\\s+")

        fun fromConversation(
            conversation: Conversation,
            localOptimistic: Boolean = false,
            previewOverride: String? = null,
            enginesOverride: List<String>? = null,
        ): ConversationCatalogRowDto {
            val acp = conversation.acpProvider?.takeIf { it.isNotBlank() }
            val primary = conversation.agent.name.lowercase()
            val engines = enginesOverride ?: buildList {
                add(primary)
                if (acp != null) add("acp:${acp.lowercase()}")
            }
            val rawPreview = previewOverride ?: (conversation.latestDigest ?: conversation.summary).orEmpty()
            return ConversationCatalogRowDto(
                id = conversation.id,
                title = conversation.title.trim().ifBlank { "New Chat" },
                primaryAgent = primary,
                acpProvider = acp,
                workspaceUri = conversation.workspaceUri.trim(),
                createdAtMs = conversation.createdAt,
                updatedAtMs = conversation.updatedAt,
                isRunning = conversation.isRunning,
                archived = conversation.archived,
                preview = rawPreview.replace(whitespaceRegex, " ").trim().take(160),
                engines = engines,
                localOptimistic = localOptimistic,
                parentConversationId = conversation.parentConversationId?.takeIf { it.isNotBlank() },
                subagentRole = conversation.subagentRole?.takeIf { it.isNotBlank() },
                hideFromConversationList = conversation.hideFromConversationList,
            )
        }
    }
}

@Serializable
data class ConversationCatalogSnapshotDto(
    val profile: String = "",
    val updatedAtMs: Long = 0L,
    val revision: Long = 0L,
    val rows: List<ConversationCatalogRowDto> = emptyList(),
)

data class ConversationCatalogMutateResultDto(
    val snapshot: ConversationCatalogSnapshotDto,
    val deleted: Boolean = false,
)

/**
 * Thin HTTP client for the Rust-owned unified conversation catalog service
 * (`/api/catalog/conversations`, `/api/catalog/conversations/upsert`, `/api/catalog/conversations/mutate`).
 */
object ConversationCatalogBridgeClient {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val req = chain.request()
                val routed = RustPublicServices.route(req)
                val finalReq = routed ?: req.newBuilder()
                    .header(AuthPreferences.currentFramedHeader, "1")
                    .build()
                chain.proceed(finalReq)
            }
            .build()
    }

    fun storageScope(): String = RustPublicServices.sharedMemoryScope()

    fun isAvailable(): Boolean = runCatching {
        RustPublicServices.hasActiveCapability("conversation-catalog-v1")
    }.getOrDefault(false)

    suspend fun list(
        agent: String? = null,
        workspaceUri: String? = null,
        includeArchived: Boolean = false,
        query: String? = null,
        limit: Int = 200,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<ConversationCatalogSnapshotDto> = withContext(Dispatchers.IO) {
        runCatching {
            val params = buildList {
                if (!agent.isNullOrBlank()) add("agent=${URLEncoder.encode(agent, "UTF-8")}")
                if (!workspaceUri.isNullOrBlank()) add("workspaceUri=${URLEncoder.encode(workspaceUri, "UTF-8")}")
                add("includeArchived=$includeArchived")
                if (!query.isNullOrBlank()) add("q=${URLEncoder.encode(query, "UTF-8")}")
                add("limit=${limit.coerceIn(1, 500)}")
            }.joinToString("&")
            val req = Request.Builder()
                .url("${baseUrl()}/api/catalog/conversations?$params")
                .tag(
                    RustPublicServices.ConversationCatalogRequest::class.java,
                    RustPublicServices.ConversationCatalogRequest(scope, allowColdStart),
                )
                .get()
                .build()
            executeJson(req) { obj ->
                val el = obj["snapshot"] ?: error("Missing conversation catalog snapshot")
                json.decodeFromJsonElement<ConversationCatalogSnapshotDto>(el)
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun upsert(
        rows: List<ConversationCatalogRowDto>,
        source: String = "native",
        acknowledgeIds: List<String> = emptyList(),
        updatedAtMs: Long? = null,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<ConversationCatalogSnapshotDto> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                put("source", source)
                put("rows", json.encodeToJsonElement(rows))
                if (acknowledgeIds.isNotEmpty()) {
                    put("acknowledgeIds", buildJsonArray { acknowledgeIds.forEach { add(json.encodeToJsonElement(it)) } })
                }
                if (updatedAtMs != null && updatedAtMs > 0L) put("updatedAtMs", updatedAtMs)
            }
            val req = Request.Builder()
                .url("${baseUrl()}/api/catalog/conversations/upsert")
                .tag(
                    RustPublicServices.ConversationCatalogRequest::class.java,
                    RustPublicServices.ConversationCatalogRequest(scope, allowColdStart),
                )
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            executeJson(req) { obj ->
                val el = obj["snapshot"] ?: error("Missing conversation catalog snapshot")
                json.decodeFromJsonElement<ConversationCatalogSnapshotDto>(el)
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun mutateRename(
        id: String,
        title: String,
        updatedAtMs: Long? = null,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<ConversationCatalogSnapshotDto> = mutate(
        payload = buildJsonObject {
            put("id", id)
            put("op", "rename")
            put("title", title)
            if (updatedAtMs != null && updatedAtMs > 0L) put("updatedAtMs", updatedAtMs)
        },
        scope = scope,
        allowColdStart = allowColdStart,
    ).map { it.snapshot }

    suspend fun mutateArchive(
        id: String,
        archived: Boolean,
        updatedAtMs: Long? = null,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<ConversationCatalogSnapshotDto> = mutate(
        payload = buildJsonObject {
            put("id", id)
            put("op", "archive")
            put("archived", archived)
            if (updatedAtMs != null && updatedAtMs > 0L) put("updatedAtMs", updatedAtMs)
        },
        scope = scope,
        allowColdStart = allowColdStart,
    ).map { it.snapshot }

    suspend fun mutateSetRunning(
        id: String,
        isRunning: Boolean,
        updatedAtMs: Long? = null,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<ConversationCatalogSnapshotDto> = mutate(
        payload = buildJsonObject {
            put("id", id)
            put("op", "setRunning")
            put("isRunning", isRunning)
            if (updatedAtMs != null && updatedAtMs > 0L) put("updatedAtMs", updatedAtMs)
        },
        scope = scope,
        allowColdStart = allowColdStart,
    ).map { it.snapshot }

    suspend fun mutateDelete(
        id: String,
        updatedAtMs: Long? = null,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<ConversationCatalogMutateResultDto> = mutate(
        payload = buildJsonObject {
            put("id", id)
            put("op", "delete")
            if (updatedAtMs != null && updatedAtMs > 0L) put("updatedAtMs", updatedAtMs)
        },
        scope = scope,
        allowColdStart = allowColdStart,
    )

    private suspend fun mutate(
        payload: JsonObject,
        scope: String,
        allowColdStart: Boolean,
    ): Result<ConversationCatalogMutateResultDto> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/catalog/conversations/mutate")
                .tag(
                    RustPublicServices.ConversationCatalogRequest::class.java,
                    RustPublicServices.ConversationCatalogRequest(scope, allowColdStart),
                )
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            executeJson(req) { obj ->
                val el = obj["snapshot"] ?: error("Missing conversation catalog snapshot")
                val snapshot = json.decodeFromJsonElement<ConversationCatalogSnapshotDto>(el)
                val deleted = obj["deleted"]?.jsonPrimitive?.booleanOrNull ?: false
                ConversationCatalogMutateResultDto(snapshot = snapshot, deleted = deleted)
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    private fun baseUrl(): String = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')

    private fun <T> executeJson(req: Request, parse: (JsonObject) -> T): T {
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val obj = if (raw.isNotBlank()) {
                runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            } else {
                null
            }
            val ok = obj?.get("success")?.jsonPrimitive?.booleanOrNull == true
            if (!resp.isSuccessful || !ok || obj == null) {
                val msg = obj?.get("error")?.jsonPrimitive?.contentOrNull
                    ?: "HTTP ${resp.code}"
                error(msg)
            }
            return parse(obj)
        }
    }
}
