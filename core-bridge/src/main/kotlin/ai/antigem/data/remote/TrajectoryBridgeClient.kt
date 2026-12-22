package ai.antigem.data.remote

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

@Serializable
data class TrajectoryRunStateDto(
    val phase: String = "IDLE",
    val label: String = "",
    val targetObject: String? = null,
    val turnId: String? = null,
    val startedAtMs: Long? = null,
    val isWaitingInteraction: Boolean = false,
    val isCompacting: Boolean = false,
)

@Serializable
data class TrajectoryMetricValueDto(
    val value: Long? = null,
    val source: String = "unknown",
    val updatedAtMs: Long = 0L,
)

@Serializable
data class TrajectoryContextStateDto(
    val currentTokens: TrajectoryMetricValueDto = TrajectoryMetricValueDto(),
    val maxContextTokens: TrajectoryMetricValueDto = TrajectoryMetricValueDto(),
    val isCompacting: Boolean = false,
    val contextTokenStepIndex: Int = 0,
    val tokenGroups: Map<String, Long> = emptyMap(),
)

@Serializable
data class TrajectorySnapshotDto(
    val conversationId: String = "",
    val revision: Long = 0L,
    val messageCount: Int = 0,
    val runState: TrajectoryRunStateDto = TrajectoryRunStateDto(),
    val contextState: TrajectoryContextStateDto = TrajectoryContextStateDto(),
    val sessionUsage: UsageSummaryDto = UsageSummaryDto(),
    val messages: JsonArray = JsonArray(emptyList()),
)

/**
 * Thin HTTP client for the Rust-owned Trajectory Engine (`trajectory-engine-v1`):
 * `/api/trajectory/ingest`, `/api/trajectory/project`, `/api/trajectory/get`,
 * `/api/trajectory/metrics`, and `/api/trajectory/reset`.
 *
 * Always fails soft (`Result.failure`) so callers can fall back to the local
 * Kotlin `TrajectoryEngine` when remote or offline without stalling UI commits.
 */
object TrajectoryBridgeClient {

    const val CAPABILITY = "trajectory-engine-v1"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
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
        RustPublicServices.hasActiveCapability(CAPABILITY)
    }.getOrDefault(false)

    suspend fun ingest(
        conversationId: String,
        update: JsonObject,
        profile: String? = null,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<TrajectorySnapshotDto> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                if (!profile.isNullOrBlank()) put("profile", profile)
                put("conversationId", conversationId)
                put("update", update)
            }
            val req = Request.Builder()
                .url("${baseUrl()}/api/trajectory/ingest")
                .tag(
                    RustPublicServices.TrajectoryRequest::class.java,
                    RustPublicServices.TrajectoryRequest(scope, allowColdStart),
                )
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            executeJson(req) { obj -> json.decodeFromJsonElement<TrajectorySnapshotDto>(obj) }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun projectStateless(
        steps: JsonArray,
        conversationId: String? = null,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<JsonArray> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                if (!conversationId.isNullOrBlank()) put("conversationId", conversationId)
                put("steps", steps)
            }
            val req = Request.Builder()
                .url("${baseUrl()}/api/trajectory/project")
                .tag(
                    RustPublicServices.TrajectoryRequest::class.java,
                    RustPublicServices.TrajectoryRequest(scope, allowColdStart),
                )
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            executeJson(req) { obj ->
                (obj["messages"] as? JsonArray) ?: JsonArray(emptyList())
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun getSnapshot(
        conversationId: String,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<TrajectorySnapshotDto> = withContext(Dispatchers.IO) {
        runCatching {
            val encoded = URLEncoder.encode(conversationId, "UTF-8")
            val req = Request.Builder()
                .url("${baseUrl()}/api/trajectory/get?conversationId=$encoded")
                .tag(
                    RustPublicServices.TrajectoryRequest::class.java,
                    RustPublicServices.TrajectoryRequest(scope, allowColdStart),
                )
                .get()
                .build()
            executeJson(req) { obj -> json.decodeFromJsonElement<TrajectorySnapshotDto>(obj) }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun getMetrics(
        conversationId: String,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<TrajectorySnapshotDto> = withContext(Dispatchers.IO) {
        runCatching {
            val encoded = URLEncoder.encode(conversationId, "UTF-8")
            val req = Request.Builder()
                .url("${baseUrl()}/api/trajectory/metrics?conversationId=$encoded")
                .tag(
                    RustPublicServices.TrajectoryRequest::class.java,
                    RustPublicServices.TrajectoryRequest(scope, allowColdStart),
                )
                .get()
                .build()
            executeJson(req) { obj -> json.decodeFromJsonElement<TrajectorySnapshotDto>(obj) }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun reset(
        conversationId: String,
        profile: String? = null,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                if (!profile.isNullOrBlank()) put("profile", profile)
                put("conversationId", conversationId)
            }
            val req = Request.Builder()
                .url("${baseUrl()}/api/trajectory/reset")
                .tag(
                    RustPublicServices.TrajectoryRequest::class.java,
                    RustPublicServices.TrajectoryRequest(scope, allowColdStart),
                )
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            executeJson(req) { obj -> obj["revision"]?.jsonPrimitive?.longOrNull ?: 0L }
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
