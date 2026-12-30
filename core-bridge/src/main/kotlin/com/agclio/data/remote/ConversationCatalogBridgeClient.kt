package com.agclio.data.remote

import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.localSharedBridgeScope
import com.agclio.data.local.sharedBridgeScope
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
data class ConversationCatalogRowDto(
    val id: String = "",
    val provider: String? = null,
    val title: String = "",
    val primaryAgent: String = "",
    val acpProvider: String? = null,
    val workspaceUri: String = "",
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val isRunning: Boolean = false,
    val archived: Boolean = false,
    val pinned: Boolean = false,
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
                provider = when { acp != null -> "acp"; else -> primary },
                title = conversation.title.trim().ifBlank { "New Chat" },
                primaryAgent = primary,
                acpProvider = acp,
                workspaceUri = conversation.workspaceUri.trim(),
                createdAtMs = conversation.createdAt,
                updatedAtMs = conversation.updatedAt,
                isRunning = conversation.isRunning,
                archived = conversation.archived,
                pinned = conversation.pinned,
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

/**
 * Thin HTTP client for the Rust-owned unified conversation catalog service
 * (`/api/catalog/conversations`, `/api/catalog/conversations/upsert`, `/api/catalog/conversations/mutate`).
 */
object ConversationCatalogBridgeClient {

    fun storageScope(): String = RustPublicServices.sharedBridgeScope()

    fun localStorageScope(): String? = RustPublicServices.localSharedBridgeScope("conversation-catalog-v1")

    /** Read the Rust-owned projection without starting a CLI or host. */
    suspend fun readCold(scope: String): Result<ConversationCatalogSnapshotDto> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${SharedBridgeJsonClient.baseUrl()}/api/catalog/conversations?includeArchived=true&limit=2000")
                .tag(
                    RustPublicServices.ConversationCatalogRequest::class.java,
                    RustPublicServices.ConversationCatalogRequest(scope, false),
                )
                .get()
                .build()
            SharedBridgeJsonClient.executeJson(req, scope, "conversation-catalog-v1") { obj ->
                val el = obj["snapshot"] ?: error("Missing conversation catalog snapshot")
                SharedBridgeJsonClient.json.decodeFromJsonElement<ConversationCatalogSnapshotDto>(el)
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
                put("rows", SharedBridgeJsonClient.json.encodeToJsonElement(rows))
                if (acknowledgeIds.isNotEmpty()) {
                    put("acknowledgeIds", buildJsonArray { acknowledgeIds.forEach { add(SharedBridgeJsonClient.json.encodeToJsonElement(it)) } })
                }
                if (updatedAtMs != null && updatedAtMs > 0L) put("updatedAtMs", updatedAtMs)
            }
            val req = Request.Builder()
                .url("${SharedBridgeJsonClient.baseUrl()}/api/catalog/conversations/upsert")
                .tag(
                    RustPublicServices.ConversationCatalogRequest::class.java,
                    RustPublicServices.ConversationCatalogRequest(scope, allowColdStart),
                )
                .post(payload.toString().toRequestBody(SharedBridgeJsonClient.jsonMediaType))
                .build()
            SharedBridgeJsonClient.executeJson(req, scope, "conversation-catalog-v1") { obj ->
                val el = obj["snapshot"] ?: error("Missing conversation catalog snapshot")
                SharedBridgeJsonClient.json.decodeFromJsonElement<ConversationCatalogSnapshotDto>(el)
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun mutatePin(
        id: String,
        provider: String?,
        pinned: Boolean,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
        missingRow: ConversationCatalogRowDto? = null,
    ): Result<ConversationCatalogSnapshotDto> {
        val mutation = withContext(Dispatchers.IO) {
            runCatching {
                val payload = buildJsonObject {
                    put("id", id)
                    if (!provider.isNullOrBlank()) put("provider", provider)
                    put("op", "pin")
                    put("pinned", pinned)
                }
                val req = Request.Builder()
                    .url("${SharedBridgeJsonClient.baseUrl()}/api/catalog/conversations/mutate")
                    .tag(
                        RustPublicServices.ConversationCatalogRequest::class.java,
                        RustPublicServices.ConversationCatalogRequest(scope, allowColdStart),
                    )
                    .post(payload.toString().toRequestBody(SharedBridgeJsonClient.jsonMediaType))
                    .build()
                SharedBridgeJsonClient.executeJson(req, scope, "conversation-catalog-v1") { obj ->
                    val el = obj["snapshot"] ?: error("Missing conversation catalog snapshot")
                    SharedBridgeJsonClient.json.decodeFromJsonElement<ConversationCatalogSnapshotDto>(el)
                }
            }.onFailure { if (it is CancellationException) throw it }
        }
        val failure = mutation.exceptionOrNull() as? SharedBridgeHttpFailure
        // Only a definitive missing catalog row permits creating it. Unknown
        // acknowledgements, connection/scope errors and other rejections never write again.
        if (pinned && missingRow != null && failure?.statusCode == 404 &&
            failure.message == "conversation not found"
        ) {
            return upsert(
                rows = listOf(missingRow.copy(pinned = true)),
                scope = scope,
                allowColdStart = allowColdStart,
            )
        }
        return mutation
    }
}
