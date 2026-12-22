package ai.antigem.data.remote

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.local.canAttemptSharedBridge
import ai.antigem.data.local.localSharedBridgeScope
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.ModelUsageRecord
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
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
data class ModelUsageRecordDto(
    val modelId: String = "",
    val requestCount: Int = 0,
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val costUsd: Double? = null,
)

@Serializable
data class ContextCompactionRecordDto(
    val timestampMs: Long = 0L,
    val tokensBefore: Long? = null,
    val tokensAfter: Long? = null,
    val trigger: String? = null,
    val summary: String? = null,
)

@Serializable
data class UsageSummaryDto(
    val conversationId: String = "",
    val totalInputTokens: Long = 0L,
    val totalOutputTokens: Long = 0L,
    val totalReasoningTokens: Long = 0L,
    val totalCacheReadTokens: Long = 0L,
    val totalCacheWriteTokens: Long = 0L,
    val totalRequests: Int = 0,
    val totalDurationMs: Long = 0L,
    val totalCostUsd: Double? = null,
    val source: String = "unknown",
    val modelRecords: List<ModelUsageRecordDto> = emptyList(),
    val compactionRecords: List<ContextCompactionRecordDto> = emptyList(),
    val updatedAtMs: Long = 0L,
    val revision: Long = 0L,
) {
    fun toDomain(): SessionUsageSummary {
        val metricSource = when (source.lowercase()) {
            "exact" -> MetricSource.EXACT
            "estimated" -> MetricSource.ESTIMATED
            "last_known" -> MetricSource.LAST_KNOWN
            else -> MetricSource.UNKNOWN
        }
        return SessionUsageSummary(
            conversationId = conversationId,
            totalInputTokens = totalInputTokens,
            totalOutputTokens = totalOutputTokens,
            totalReasoningTokens = totalReasoningTokens,
            totalCacheReadTokens = totalCacheReadTokens,
            totalCacheWriteTokens = totalCacheWriteTokens,
            totalRequests = totalRequests,
            totalDurationMs = totalDurationMs,
            totalCostUsd = totalCostUsd,
            source = metricSource,
            modelRecords = modelRecords.map { rec ->
                ModelUsageRecord(
                    modelId = rec.modelId,
                    requestCount = rec.requestCount,
                    inputTokens = rec.inputTokens.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                    outputTokens = rec.outputTokens.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                    reasoningTokens = rec.reasoningTokens.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                    cacheReadTokens = rec.cacheReadTokens.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                    cacheWriteTokens = rec.cacheWriteTokens.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                    costUsd = rec.costUsd,
                )
            },
            compactionRecords = compactionRecords.map { comp ->
                ContextCompactionRecord(
                    timestampMs = comp.timestampMs,
                    beforeTokens = comp.tokensBefore?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt(),
                    afterTokens = comp.tokensAfter?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt(),
                    summary = comp.summary.orEmpty(),
                )
            },
            updatedAtMs = updatedAtMs,
        )
    }
}

/**
 * Thin HTTP client for the Rust-owned session usage ledger (`/api/usage/list`, `/api/usage/get`, `/api/usage/record`, `/api/usage/delete`).
 */
object UsageLedgerBridgeClient {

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

    fun localStorageScope(): String? = RustPublicServices.localSharedBridgeScope("usage-ledger-v1")

    fun canAttempt(scope: String): Boolean = RustPublicServices.canAttemptSharedBridge(scope, "usage-ledger-v1")

    suspend fun list(
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<List<UsageSummaryDto>> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/usage/list")
                .tag(
                    RustPublicServices.UsageLedgerRequest::class.java,
                    RustPublicServices.UsageLedgerRequest(scope, allowColdStart),
                )
                .get()
                .build()
            executeJson(req, scope) { obj ->
                val el = obj["summaries"]
                if (el == null || el is JsonNull) {
                    emptyList()
                } else {
                    json.decodeFromJsonElement<List<UsageSummaryDto>>(el)
                }
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun get(
        conversationId: String,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<UsageSummaryDto?> = withContext(Dispatchers.IO) {
        runCatching {
            val encoded = URLEncoder.encode(conversationId, "UTF-8")
            val req = Request.Builder()
                .url("${baseUrl()}/api/usage/get?conversationId=$encoded")
                .tag(
                    RustPublicServices.UsageLedgerRequest::class.java,
                    RustPublicServices.UsageLedgerRequest(scope, allowColdStart),
                )
                .get()
                .build()
            executeJson(req, scope) { obj ->
                val el = obj["summary"]
                if (el == null || el is JsonNull) {
                    null
                } else {
                    json.decodeFromJsonElement<UsageSummaryDto>(el)
                }
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun recordReplace(
        summary: SessionUsageSummary,
        costOnlyIsData: Boolean = false,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<UsageSummaryDto> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                put("conversationId", summary.conversationId)
                put("mode", "replace")
                put("inputTokens", summary.totalInputTokens)
                put("outputTokens", summary.totalOutputTokens)
                put("reasoningTokens", summary.totalReasoningTokens)
                put("cacheReadTokens", summary.totalCacheReadTokens)
                put("cacheWriteTokens", summary.totalCacheWriteTokens)
                put("requests", summary.totalRequests)
                put("durationMs", summary.totalDurationMs)
                if (summary.totalCostUsd != null) put("costUsd", summary.totalCostUsd)
                if (summary.updatedAtMs > 0L) put("updatedAtMs", summary.updatedAtMs)
                put("costOnlyIsData", costOnlyIsData)
                put(
                    "modelRecords",
                    buildJsonArray {
                        summary.modelRecords.forEach { rec ->
                            add(
                                buildJsonObject {
                                    put("modelId", rec.modelId)
                                    put("requestCount", rec.requestCount)
                                    put("inputTokens", rec.inputTokens.toLong())
                                    put("outputTokens", rec.outputTokens.toLong())
                                    put("reasoningTokens", rec.reasoningTokens.toLong())
                                    put("cacheReadTokens", rec.cacheReadTokens.toLong())
                                    put("cacheWriteTokens", rec.cacheWriteTokens.toLong())
                                    if (rec.costUsd != null) put("costUsd", rec.costUsd)
                                },
                            )
                        }
                    },
                )
                put(
                    "compactionRecords",
                    buildJsonArray {
                        summary.compactionRecords.forEach { comp ->
                            add(
                                buildJsonObject {
                                    put("timestampMs", comp.timestampMs)
                                    if (comp.beforeTokens != null) put("tokensBefore", comp.beforeTokens.toLong())
                                    if (comp.afterTokens != null) put("tokensAfter", comp.afterTokens.toLong())
                                    if (comp.summary.isNotBlank()) put("summary", comp.summary)
                                },
                            )
                        }
                    },
                )
            }
            val req = Request.Builder()
                .url("${baseUrl()}/api/usage/record")
                .tag(
                    RustPublicServices.UsageLedgerRequest::class.java,
                    RustPublicServices.UsageLedgerRequest(scope, allowColdStart),
                )
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            executeJson(req, scope) { obj ->
                val el = obj["summary"] ?: error("Missing usage summary in response")
                json.decodeFromJsonElement<UsageSummaryDto>(el)
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun delete(
        conversationId: String,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val encoded = URLEncoder.encode(conversationId, "UTF-8")
            val req = Request.Builder()
                .url("${baseUrl()}/api/usage/delete?conversationId=$encoded")
                .tag(
                    RustPublicServices.UsageLedgerRequest::class.java,
                    RustPublicServices.UsageLedgerRequest(scope, allowColdStart),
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
        val routed = RustPublicServices.routeSharedBridge(req, scope, "usage-ledger-v1")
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
