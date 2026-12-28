package com.agclio.core.video

import com.agclio.data.local.SharedHttpClient
import com.agclio.data.local.RustPublicServices
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Typed HTTP client talking to Agclio's local Rust bridge the `/api/video/` routes.
 * Reuses the bridge's ephemeral loopback port and per-launch auth header.
 */
class VideoBridgeClient(
    private val context: Context,
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    private val appContext = context.applicationContext

    @Serializable
    private data class CreateSessionPayload(
        val planId: String? = null,
        val probe: MediaProbe,
        val transcript: Transcript,
        val request: EditRequest = EditRequest(),
    )

    @Serializable
    private data class PlanEnvelope(
        val success: Boolean = false,
        val plan: EditPlan? = null,
        val activeVersion: Int? = null,
        val versionCount: Int? = null,
        val request: EditRequest? = null,
        val error: String? = null,
    )

    @Serializable
    private data class PackedEnvelope(
        val success: Boolean = false,
        val packed: PackedTranscript? = null,
        val error: String? = null,
    )

    @Serializable
    private data class ExportPayload(
        val resolution: String = "1080p",
        val includeSrt: Boolean = true,
    )

    @Serializable
    data class ExportReceipt(
        val success: Boolean = false,
        val status: String = "",
        val planId: String = "",
        val version: Int = 0,
        val resolution: String = "1080p",
        val srt: String? = null,
        val error: String? = null,
    )

    @Serializable
    data class SessionSummary(
        val planId: String,
        val fileName: String = "",
        val contentUri: String? = null,
        val activeVersion: Int = 1,
        val versionCount: Int = 1,
        val sourceDurationMs: Long = 0L,
        val outputDurationMs: Long = 0L,
        val savedMs: Long = 0L,
        val savedRatio: Float = 0f,
        val segmentCount: Int = 0,
        val style: EditStyle = EditStyle.NATURAL,
        val aspectRatio: AspectRatio = AspectRatio.PORTRAIT_9X16,
        val captionPreset: CaptionPreset = CaptionPreset.CLEAN,
        val updatedAtMs: Long = 0L,
    )

    @Serializable
    private data class SessionsEnvelope(
        val success: Boolean = false,
        val sessions: List<SessionSummary> = emptyList(),
        val error: String? = null,
    )

    data class SessionSnapshot(
        val activeVersion: Int,
        val versionCount: Int,
        val request: EditRequest,
        val plan: EditPlan,
    )

    private suspend fun resolveBase(): Pair<String, Map<String, String>> {
        val endpoint = RustPublicServices.localVideoMcpEndpoint(appContext)
            ?: throw IOException("本地视频剪辑服务当前不可用，请确认 Rust 本地桥已启动。")
        val baseUrl = endpoint.url.removeSuffix("/api/mcp/video").trimEnd('/')
        return baseUrl to endpoint.headers
    }

    suspend fun createSession(
        probe: MediaProbe,
        transcript: Transcript,
        initialRequest: EditRequest = EditRequest(),
        planId: String? = null,
    ): EditPlan = withContext(Dispatchers.IO) {
        val (baseUrl, headers) = resolveBase()
        val payload = json.encodeToString(
            CreateSessionPayload(
                planId = planId,
                probe = probe,
                transcript = transcript,
                request = initialRequest,
            )
        )
        val env = postJson<PlanEnvelope>("$baseUrl/api/video/sessions", headers, payload)
        env.plan ?: throw IOException(env.error ?: "创建剪辑会话失败")
    }

    suspend fun listSessions(): List<SessionSummary> = withContext(Dispatchers.IO) {
        val (baseUrl, headers) = resolveBase()
        val env = getJson<SessionsEnvelope>("$baseUrl/api/video/sessions", headers)
        if (!env.success && !env.error.isNullOrBlank()) {
            throw IOException(env.error)
        }
        env.sessions
    }

    suspend fun getSession(planId: String): SessionSnapshot = withContext(Dispatchers.IO) {
        val (baseUrl, headers) = resolveBase()
        val env = getJson<PlanEnvelope>("$baseUrl/api/video/sessions/$planId", headers)
        val plan = env.plan ?: throw IOException(env.error ?: "未找到剪辑会话：$planId")
        SessionSnapshot(
            activeVersion = env.activeVersion ?: plan.version,
            versionCount = env.versionCount ?: plan.version,
            request = env.request ?: EditRequest(),
            plan = plan,
        )
    }

    suspend fun applyPatch(planId: String, patch: EditPatch): EditPlan = withContext(Dispatchers.IO) {
        val (baseUrl, headers) = resolveBase()
        val payload = json.encodeToString(patch)
        val env = postJson<PlanEnvelope>("$baseUrl/api/video/sessions/$planId/plan", headers, payload)
        env.plan ?: throw IOException(env.error ?: "应用剪辑修改失败")
    }

    suspend fun selectVersion(planId: String, version: Int): EditPlan = withContext(Dispatchers.IO) {
        val (baseUrl, headers) = resolveBase()
        val env = postJson<PlanEnvelope>("$baseUrl/api/video/sessions/$planId/version/$version", headers, "{}")
        env.plan ?: throw IOException(env.error ?: "切换剪辑版本失败")
    }

    suspend fun getPackedTranscript(planId: String): PackedTranscript = withContext(Dispatchers.IO) {
        val (baseUrl, headers) = resolveBase()
        val env = getJson<PackedEnvelope>("$baseUrl/api/video/sessions/$planId/transcript", headers)
        env.packed ?: throw IOException(env.error ?: "读取压缩转写稿失败")
    }

    suspend fun getSrt(planId: String): String = withContext(Dispatchers.IO) {
        val (baseUrl, headers) = resolveBase()
        val req = Request.Builder()
            .url("$baseUrl/api/video/sessions/$planId/srt")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("获取 SRT 失败 (${resp.code}): $body")
            body
        }
    }

    suspend fun requestExport(
        planId: String,
        resolution: String = "1080p",
        includeSrt: Boolean = true,
    ): ExportReceipt = withContext(Dispatchers.IO) {
        val (baseUrl, headers) = resolveBase()
        val payload = json.encodeToString(ExportPayload(resolution = resolution, includeSrt = includeSrt))
        val receipt = postJson<ExportReceipt>("$baseUrl/api/video/sessions/$planId/export", headers, payload)
        if (!receipt.success) throw IOException(receipt.error ?: "触发导出失败")
        receipt
    }

    private inline fun <reified T> getJson(url: String, headers: Map<String, String>): T {
        val req = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful && raw.isBlank()) {
                throw IOException("HTTP ${resp.code} from $url")
            }
            return json.decodeFromString(raw)
        }
    }

    private inline fun <reified T> postJson(
        url: String,
        headers: Map<String, String>,
        bodyJson: String,
    ): T {
        val req = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful && raw.isBlank()) {
                throw IOException("HTTP ${resp.code} from $url")
            }
            return json.decodeFromString(raw)
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

        private fun defaultHttpClient(): OkHttpClient = SharedHttpClient.root.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
