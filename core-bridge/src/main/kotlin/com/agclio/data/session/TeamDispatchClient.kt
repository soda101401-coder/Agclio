package com.agclio.data.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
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
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext


/** Carries the existing Dot journal reservation through the real Team dispatch. */
data class GroupNativeDispatch(
    val roomId: String, val messageId: String, val worker: String, val claimId: String,
    val attemptId: String, val memberId: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<GroupNativeDispatch>
    fun toJson(): JsonObject = buildJsonObject {
        put("room_id", roomId); put("message_id", messageId); put("worker", worker)
        put("claim_id", claimId); put("attempt_id", attemptId); put("member_id", memberId)
    }
}

/**
 * Thin Kotlin client for the Rust `TeamControlPlane` routes,
 * enabling direct Rust-to-Rust team dispatch via `SessionRuntime`.
 */
class TeamDispatchClient(
    private val baseUrlProvider: () -> String,
    private val headersProvider: () -> Map<String, String> = { emptyMap() },
    private val requestAuthorizer: (suspend (Request) -> Request)? = null,
    httpClient: OkHttpClient? = null,
    readTimeoutSeconds: Long = 60,
) {
    companion object {
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }

    private val http: OkHttpClient = httpClient ?: noProxyHttpClientBuilder(readTimeoutSeconds = readTimeoutSeconds).build()

    private fun baseUrl(): String = baseUrlProvider().trimEnd('/')

    private fun Request.Builder.applyHeaders(extra: Map<String, String>): Request.Builder {
        for ((k, v) in headersProvider()) header(k, v)
        for ((k, v) in extra) header(k, v)
        return this
    }

    suspend fun dispatchSend(
        key: SessionKey,
        executionId: String,
        input: JsonElement,
        attachments: List<SessionAttachment> = emptyList(),
        params: JsonElement = JsonObject(emptyMap()),
        timeoutMs: Long? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val memory = currentCoroutineContext()[TeamDotMemoryDispatch]?.take(key)
            val group = currentCoroutineContext()[GroupNativeDispatch]
            val body = buildJsonObject {
                putDispatchTarget(key)
                put("action", "send")
                memory?.let { put("dot_memory", it) }
                group?.let { put("group_attempt", it.toJson()) }
                put("input", input)
                if (attachments.isNotEmpty()) put("attachments", JsonArray(attachments.map {
                    SessionRuntimeJson.encodeToJsonElement(SessionAttachment.serializer(), it)
                }))
                put("params", params)
                timeoutMs?.let { put("timeout_ms", it) }
            }
            postJson("/api/local/team/control/dispatch", body, dispatchHeaders(executionId, extraHeaders))["result"] ?: JsonNull
        }
    }

    suspend fun dispatchCancel(
        key: SessionKey,
        executionId: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                putDispatchTarget(key)
                put("action", "cancel")
            }
            postJson("/api/local/team/control/dispatch", body, dispatchHeaders(executionId, extraHeaders))["result"] ?: JsonNull
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putDispatchTarget(key: SessionKey) {
        put("session_id", key.conversationId)
        put("provider", key.provider.wire)
        put("profile", key.profile)
    }

    private fun dispatchHeaders(executionId: String, extraHeaders: Map<String, String>): Map<String, String> {
        require(executionId.isNotBlank()) { "Team dispatch requires the current native execution ID" }
        val name = AgclioSessionClient.INSTANCE_ID_HEADER
        return extraHeaders.filterKeys { !it.equals(name, ignoreCase = true) } + (name to executionId)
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
