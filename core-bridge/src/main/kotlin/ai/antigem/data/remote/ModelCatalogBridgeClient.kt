package ai.antigem.data.remote

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.local.canAttemptSharedBridge
import ai.antigem.data.local.localSharedBridgeScope
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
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
data class ModelEntryDto(
    val id: String = "",
    val displayName: String = "",
    val family: String = "OTHER",
    val supportsThinking: Boolean = false,
    val description: String = "",
    val isDefault: Boolean = false,
    val key: String = "",
    val baseName: String = "",
    val tier: String? = null,
    val supportsImages: Boolean? = null,
    val nativeMaxTokens: Long? = null,
    val nativeMaxOutputTokens: Long? = null,
    val extra: Map<String, JsonElement> = emptyMap(),
) {
    fun toAiModel(
        defaultFamily: ModelFamily = ModelFamily.OTHER,
        defaultKey: (String) -> String = { it },
        defaultBaseName: String = "",
        defaultModelId: String? = null,
    ): AiModel {
        val resolvedFamily = runCatching { ModelFamily.valueOf(family) }.getOrDefault(defaultFamily)
        return AiModel(
            id = id,
            displayName = displayName.ifBlank { id },
            family = resolvedFamily,
            supportsThinking = supportsThinking,
            description = description,
            isDefault = isDefault || (!defaultModelId.isNullOrBlank() && id == defaultModelId),
            key = key.ifBlank { defaultKey(id) },
            baseName = baseName.ifBlank { defaultBaseName },
            tier = tier?.takeIf { it.isNotBlank() },
            supportsImages = supportsImages,
            nativeMaxTokens = nativeMaxTokens?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt(),
            nativeMaxOutputTokens = nativeMaxOutputTokens?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt(),
        )
    }
}

@Serializable
data class ModelCatalogSnapshotDto(
    val provider: String = "",
    val defaultModelId: String? = null,
    val updatedAtMs: Long = 0L,
    val revision: Long = 0L,
    val models: List<ModelEntryDto> = emptyList(),
)

/**
 * Thin HTTP client for the Rust-owned unified model catalog service (`/api/models/catalog*`).
 */
object ModelCatalogBridgeClient {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    fun storageScope(): String = RustPublicServices.sharedBridgeScope()

    fun localStorageScope(): String? = RustPublicServices.localSharedBridgeScope("model-catalog-v1")

    fun canAttempt(scope: String): Boolean = RustPublicServices.canAttemptSharedBridge(scope, "model-catalog-v1")

    /**
     * Normalizes an arbitrary provider/origin key to match Rust `model_catalog::sanitize_provider`:
     * lowercase `[a-z0-9-_:.]`, no `..`, max 64 chars.
     */
    fun sanitizeProviderKey(prefix: String, origin: String): String {
        val raw = "${prefix.trim()}:${origin.trim()}"
        val cleaned = buildString(raw.length) {
            for (ch in raw.lowercase()) {
                when {
                    ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == ':' || ch == '.' -> append(ch)
                    else -> append('_')
                }
            }
        }.replace("..", "_")
        return if (cleaned.length <= 64) cleaned else cleaned.take(64)
    }

    suspend fun getCatalog(
        provider: String,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<ModelCatalogSnapshotDto?> = withContext(Dispatchers.IO) {
        runCatching {
            val encoded = URLEncoder.encode(provider, "UTF-8")
            val req = Request.Builder()
                .url("${baseUrl()}/api/models/catalog?provider=$encoded")
                .tag(
                    RustPublicServices.ModelCatalogRequest::class.java,
                    RustPublicServices.ModelCatalogRequest(scope, allowColdStart),
                )
                .get()
                .build()
            executeJson(req, scope) { obj ->
                val el = obj["snapshot"]
                if (el == null || el is JsonNull) {
                    null
                } else {
                    json.decodeFromJsonElement<ModelCatalogSnapshotDto>(el)
                }
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun listCatalogs(
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<List<ModelCatalogSnapshotDto>> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/models/catalogs")
                .tag(
                    RustPublicServices.ModelCatalogRequest::class.java,
                    RustPublicServices.ModelCatalogRequest(scope, allowColdStart),
                )
                .get()
                .build()
            executeJson(req, scope) { obj ->
                val el = obj["snapshots"]
                if (el == null || el is JsonNull) {
                    emptyList()
                } else {
                    json.decodeFromJsonElement<List<ModelCatalogSnapshotDto>>(el)
                }
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun upsertCatalog(
        provider: String,
        models: List<JsonObject>,
        defaultModelId: String? = null,
        defaultFamily: String? = null,
        defaultBaseName: String? = null,
        updatedAtMs: Long? = null,
        maxCount: Int? = null,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<ModelCatalogSnapshotDto> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                put("provider", provider)
                if (!defaultModelId.isNullOrBlank()) put("defaultModelId", defaultModelId)
                if (!defaultFamily.isNullOrBlank()) put("defaultFamily", defaultFamily)
                if (!defaultBaseName.isNullOrBlank()) put("defaultBaseName", defaultBaseName)
                if (updatedAtMs != null && updatedAtMs > 0L) put("updatedAtMs", updatedAtMs)
                if (maxCount != null && maxCount > 0) put("maxCount", maxCount)
                put("models", JsonArray(models))
            }
            val req = Request.Builder()
                .url("${baseUrl()}/api/models/catalog")
                .tag(
                    RustPublicServices.ModelCatalogRequest::class.java,
                    RustPublicServices.ModelCatalogRequest(scope, allowColdStart),
                )
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            executeJson(req, scope) { obj ->
                val el = obj["snapshot"] ?: error("Missing model catalog snapshot in response")
                json.decodeFromJsonElement<ModelCatalogSnapshotDto>(el)
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun deleteCatalog(
        provider: String,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val encoded = URLEncoder.encode(provider, "UTF-8")
            val req = Request.Builder()
                .url("${baseUrl()}/api/models/catalog?provider=$encoded")
                .tag(
                    RustPublicServices.ModelCatalogRequest::class.java,
                    RustPublicServices.ModelCatalogRequest(scope, allowColdStart),
                )
                .delete()
                .build()
            executeJson(req, scope) { obj ->
                obj["deleted"]?.jsonPrimitive?.booleanOrNull ?: false
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    private fun baseUrl(): String = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')

    private suspend fun <T> executeJson(req: Request, scope: String, parse: (JsonObject) -> T): T {
        val routed = RustPublicServices.routeSharedBridge(req, scope, "model-catalog-v1")
        client.newCall(routed).execute().use { resp ->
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
