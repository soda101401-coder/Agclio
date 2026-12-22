package ai.antigem.data.session

import ai.antigem.data.local.SharedHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Thin Kotlin client for Rust `TeamControlPlane` (`/api/local/team/control/*`),
 * enabling direct Rust-to-Rust team dispatch via `SessionRuntime`.
 */
class TeamControlClient(
    private val baseUrlProvider: () -> String,
    private val headersProvider: () -> Map<String, String> = { emptyMap() },
    private val requestAuthorizer: (suspend (Request) -> Request)? = null,
    httpClient: OkHttpClient? = null,
) {
    companion object {
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }

    private val http: OkHttpClient = httpClient ?: SharedHttpClient.root.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .retryOnConnectionFailure(false)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun baseUrl(): String = baseUrlProvider().trimEnd('/')

    private fun Request.Builder.applyHeaders(extra: Map<String, String>): Request.Builder {
        for ((k, v) in headersProvider()) header(k, v)
        for ((k, v) in extra) header(k, v)
        return this
    }

    suspend fun health(extraHeaders: Map<String, String> = emptyMap()): Result<JsonObject> =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url(baseUrl() + "/api/local/team/control/health")
                    .get()
                    .applyHeaders(extraHeaders)
                    .build()
                executeJson(req)
            }
        }

    suspend fun snapshot(extraHeaders: Map<String, String> = emptyMap()): Result<JsonObject> =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url(baseUrl() + "/api/local/team/control/snapshot")
                    .get()
                    .applyHeaders(extraHeaders)
                    .build()
                executeJson(req)
            }
        }

    suspend fun dispatchSend(
        sessionId: String,
        input: JsonElement,
        provider: ProviderId? = null,
        profile: String? = null,
        params: JsonElement = JsonObject(emptyMap()),
        timeoutMs: Long? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("action", "send")
                put("session_id", sessionId)
                provider?.let { put("provider", it.wire) }
                profile?.let { put("profile", it) }
                put("input", input)
                put("params", params)
                timeoutMs?.let { put("timeout_ms", it) }
            }
            postJson("/api/local/team/control/dispatch", body, extraHeaders)["result"] ?: JsonNull
        }
    }

    suspend fun dispatchCancel(
        sessionId: String,
        provider: ProviderId? = null,
        profile: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("action", "cancel")
                put("session_id", sessionId)
                provider?.let { put("provider", it.wire) }
                profile?.let { put("profile", it) }
            }
            postJson("/api/local/team/control/dispatch", body, extraHeaders)["result"] ?: JsonNull
        }
    }

    private suspend fun postJson(
        path: String,
        body: JsonObject,
        extraHeaders: Map<String, String>,
    ): JsonObject {
        val raw = SessionRuntimeJson.encodeToString(JsonObject.serializer(), body)
        val req = Request.Builder()
            .url(baseUrl() + path)
            .applyHeaders(extraHeaders)
            .post(raw.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return executeJson(req)
    }

    private suspend fun executeJson(request: Request): JsonObject {
        val routed = requestAuthorizer?.invoke(request) ?: request
        http.newCall(routed).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            val obj = runCatching { SessionRuntimeJson.parseToJsonElement(raw).jsonObject }.getOrNull()
            if (!response.isSuccessful || obj?.get("success")?.jsonPrimitive?.booleanOrNull == false) {
                val msg = obj?.get("error")?.jsonPrimitive?.contentOrNull
                    ?: "TeamControl HTTP ${response.code}"
                throw IllegalStateException(msg)
            }
            return obj ?: JsonObject(emptyMap())
        }
    }
}
