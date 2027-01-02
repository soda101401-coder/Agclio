package com.agclio.data.session

import com.agclio.data.remote.applyBridgeHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Thin Kotlin gateway for Rust `session-runtime-v2`.
 * Owns zero provider business logic: dispatches commands via HTTP and projects
 * authoritative snapshots/deltas from a single hot-switchable WebSocket stream.
 */
class AgclioSessionClient(
    private val baseUrlProvider: () -> String,
    private val headersProvider: () -> Map<String, String> = { emptyMap() },
    private val requestAuthorizer: (suspend (Request) -> Request)? = null,
    httpClient: OkHttpClient? = null,
    private val prepareCodexCommand: (suspend (String, String, String?, JsonObject) -> CodexCommandBinding?)? = null,
) {
    /** Creation/reopen may enroll Team. Send only contributes validated UI intent, never a private routing generation. */
    data class CodexCommandBinding(
        val generation: Long?,
        val params: JsonObject,
        val isCurrent: () -> Boolean,
        val onCreated: (String) -> Unit = {},
        val finishTeamEnrollment: (suspend (JsonObject?) -> Unit)? = null,
        val runtimeId: String? = null,
        val onCreatedReceipt: (JsonObject) -> Unit = {},
    )

    companion object {
        const val CAPABILITY = "session-runtime-v2"
        const val PROFILE_HEADER = AGCLIO_PROFILE_HEADER
        const val CODEX_GENERATION_HEADER = "x-agclio-codex-generation"
        const val INSTANCE_ID_HEADER = "x-agclio-instance-id"
        const val ERR_QUOTA_EXHAUSTED = -32003
        const val ERR_MCP_HEADER_MISMATCH = -32020
        const val ERR_UNSUPPORTED_PROTOCOL_VERSION = -32022
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }

    private val http: OkHttpClient = httpClient ?: noProxyHttpClientBuilder(readTimeoutSeconds = 150).build()

    private val resourceHttp by lazy { http.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    private val wsHttp: OkHttpClient = http.newBuilder()
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private fun baseUrl(): String = baseUrlProvider().trimEnd('/')

    private fun Request.Builder.applyHeaders(
        profile: String?,
        extraHeaders: Map<String, String>,
    ): Request.Builder = applyBridgeHeaders(
        baseHeaders = headersProvider(),
        profile = profile,
        extraHeaders = extraHeaders,
        profileHeader = PROFILE_HEADER,
        extraAfterProfile = true,
    )

    suspend fun providerCapabilities(
        profile: String = "default",
        provider: ProviderId? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        conversationId: String? = null,
    ): Result<List<ProviderCapabilities>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = (baseUrl() + "/api/v2/providers").toHttpUrl().newBuilder()
                .addQueryParameter("profile", profile)
                .apply {
                    provider?.let { addQueryParameter("provider", it.wire) }
                    conversationId?.let { addQueryParameter("conversationId", it) }
                }
                .build()
            val req = Request.Builder().url(url).get()
                .applyHeaders(profile, extraHeaders)
                .build()
            val obj = executeJson(req)
            SessionRuntimeJson.decodeFromJsonElement<List<ProviderCapabilities>>(
                obj["providers"] ?: error("Missing providers array")
            )
        }
    }

    suspend fun providerControls(
        profile: String,
        provider: ProviderId,
        conversationId: String? = null,
        runtimeId: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        cwd: String? = null,
        allowWake:Boolean=true,
        cacheOnly: Boolean = false,
        refresh: Boolean = false,
        acpProviderId: String? = null,
    ): Result<ProviderControlCatalogResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val url = (baseUrl() + "/api/v2/providers/controls").toHttpUrl().newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("provider", provider.wire)
                .apply {
                    conversationId?.let { addQueryParameter("conversationId", it) }
                    runtimeId?.let { addQueryParameter("runtimeId", it) }
                    cwd?.let { addQueryParameter("cwd", it) }
                    acpProviderId?.let { addQueryParameter("acpProviderId", it) }
                    if (!allowWake || cacheOnly) addQueryParameter("wake", "false")
                    if (cacheOnly) addQueryParameter("cacheOnly", "true")
                    if (refresh && !cacheOnly) addQueryParameter("refresh", "true")
                }.build()
            val req = Request.Builder().url(url).get().applyHeaders(profile, extraHeaders).build()
            val response = SessionRuntimeJson.decodeFromJsonElement<ProviderControlCatalogResponse>(executeJson(req))
            check(response.profile == profile && response.catalog.provider == provider) { "Provider control scope changed" }
            response
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun listSessions(
        profile: String = "default",
        provider: ProviderId? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<List<SessionSummary>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = (baseUrl() + "/api/v2/sessions").toHttpUrl().newBuilder()
                .addQueryParameter("profile", profile)
                .apply {
                    provider?.let { addQueryParameter("provider", it.wire) }
                }
                .build()
            val req = Request.Builder().url(url).get()
                .applyHeaders(profile, extraHeaders)
                .build()
            val obj = executeJson(req)
            decodeSessionCatalogResponse(obj, profile, provider)
        }
    }

    suspend fun snapshot(
        key: SessionKey,
        extraHeaders: Map<String, String> = emptyMap(),
        historyWindow: Boolean = false,
    ): Result<SessionSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val url = (baseUrl() + "/api/v2/sessions/snapshot").toHttpUrl().newBuilder()
                .addQueryParameter("profile", key.profile)
                .addQueryParameter("provider", key.provider.wire)
                .addQueryParameter("conversationId", key.conversationId)
                .build()
            val req = Request.Builder().url(url).get()
                .applyHeaders(key.profile, extraHeaders + if (historyWindow) mapOf("x-agclio-history-window" to "1") else emptyMap())
                .build()
            val obj = executeJson(req)
            SessionRuntimeJson.decodeFromJsonElement<SessionSnapshot>(
                obj["snapshot"] ?: error("Missing snapshot payload")
            )
        }
    }

    /** Read a resource of this exact native session. The host owns the destination stream. */
    internal suspend fun copyResource(
        key: SessionKey,
        messageId: String,
        resourceId: String,
        extraHeaders: Map<String, String>,
        output: java.io.OutputStream,
        isCurrent: () -> Boolean,
    ) = withContext(Dispatchers.IO) {
        val origin = baseUrl()
        val url = (origin + "/api/v2/resources/content").toHttpUrl().newBuilder()
            .addQueryParameter("profile", key.profile).addQueryParameter("provider", key.provider.wire)
            .addQueryParameter("conversationId", key.conversationId).addQueryParameter("messageId", messageId)
            .addQueryParameter("resourceId", resourceId).build()
        fun verifyCurrent() {
            if (origin != baseUrl() || !isCurrent()) throw IOException("Attachment source changed")
        }
        verifyCurrent()
        val request = Request.Builder().url(url).get().applyHeaders(key.profile, extraHeaders).build()
        val routed = requestAuthorizer?.invoke(request) ?: request
        verifyCurrent()
        resourceHttp.newCall(routed).execute().use { response ->
            val body = response.body ?: throw IOException("Attachment unavailable")
            if (response.code != 200) throw IOException("Attachment HTTP ${response.code}")
            val limit = 12L * 1024L * 1024L
            if (body.contentLength() > limit) throw IOException("Attachment is too large")
            body.byteStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                var count = 0L
                while (true) {
                    verifyCurrent()
                    val n = input.read(buffer)
                    if (n < 0) break
                    count += n
                    if (count > limit) throw IOException("Attachment is too large")
                    output.write(buffer, 0, n)
                }
                if (count == 0L || body.contentLength() >= 0 && count != body.contentLength()) throw IOException("Incomplete attachment")
            }
            verifyCurrent()
        }
    }

    suspend fun createSession(
        profile: String,
        provider: ProviderId,
        params: JsonElement = JsonObject(emptyMap()),
        extraHeaders: Map<String, String> = emptyMap(),
        runtimeId: String? = null,
    ): Result<SessionSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("command", "create")
                put("provider", provider.wire)
                put("params", params)
            }
            val obj = postCommand(profile, body, extraHeaders, runtimeId = runtimeId)
            SessionRuntimeJson.decodeFromJsonElement<SessionSnapshot>(
                obj["snapshot"] ?: error("Missing snapshot payload")
            )
        }
    }

    suspend fun resumeSession(
        key: SessionKey,
        params: JsonElement = JsonObject(emptyMap()),
        extraHeaders: Map<String, String> = emptyMap(),
        historyWindow: Boolean = false,
    ): Result<SessionSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("command", "resume")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
                put("params", params)
            }
            val obj = postCommand(key.profile, body, extraHeaders + if (historyWindow) mapOf("x-agclio-history-window" to "1") else emptyMap())
            SessionRuntimeJson.decodeFromJsonElement<SessionSnapshot>(
                obj["snapshot"] ?: error("Missing snapshot payload")
            )
        }
    }

    suspend fun sendTurn(
        key: SessionKey,
        input: JsonElement,
        attachments: List<SessionAttachment> = emptyList(),
        params: JsonElement = JsonObject(emptyMap()),
        timeoutMs: Long? = null,
        clientTxnId: String? = null,
        deliveryMode: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        mayDispatch: () -> Boolean = { true },
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = sendTurnBody(key,input,attachments,params,timeoutMs,clientTxnId,deliveryMode)
            val command = postCommand(key.profile, body, extraHeaders, mayDispatch = mayDispatch)
            directSendResult(command, key.provider)
                .also {
                    if ((command["receiptDurable"] as? JsonPrimitive)?.booleanOrNull == false) {
                        android.util.Log.w("AgclioSessionClient", "Native send accepted, but durable admission receipt was not saved; do not replay")
                    }
                }
        }
    }

    private fun sendTurnBody(
        key: SessionKey, input: JsonElement, attachments: List<SessionAttachment>,
        params: JsonElement, timeoutMs: Long?, clientTxnId: String?, deliveryMode: String?,
    ): JsonObject = buildJsonObject {
                put("command", "send")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
                put("input", input)
                if (attachments.isNotEmpty()) {
                    put(
                        "attachments",
                        SessionRuntimeJson.encodeToJsonElement(
                            ListSerializer(SessionAttachment.serializer()),
                            attachments,
                        ),
                    )
                }
                put("params", params)
                timeoutMs?.let { put("timeoutMs", it) }
                clientTxnId?.takeIf { it.isNotBlank() }?.let { put("clientTxnId", it) }
                deliveryMode?.takeIf { it.isNotBlank() }?.let { put("deliveryMode", it) }
            }

    /** Freeze native transport parameters before the UI can change its model or permission selection.
     * Codex send preparation is intent-only; it must not be repeated while draining.
     */
    internal suspend fun freezeOutboxSend(
        key: SessionKey,input: JsonElement,attachments: List<SessionAttachment>,params: JsonObject,
        intentId: String,runtimeId: String,deliveryMode: String?,isCurrent: () -> Boolean,
    ): JsonObject {
        check(isCurrent()) { "Original session changed before offline enqueue" }
        val codex = if (key.provider == ProviderId.CODEX)
            prepareCodexCommand?.invoke(key.profile,"send",key.conversationId,params) else null
        check(codex?.generation == null && codex?.finishTeamEnrollment == null &&
            (codex?.runtimeId == null || codex.runtimeId == runtimeId) &&
            codex?.isCurrent?.invoke() != false && isCurrent()) { "Native scope changed before offline enqueue" }
        return sendTurnBody(key,input,attachments,codex?.params ?: params,null,intentId,deliveryMode)
    }

    internal suspend fun deliverOutbox(row: QueuedNativeTurn,isCurrent: () -> Boolean): Result<JsonObject> =
        withContext(Dispatchers.IO) {
            runCatching { postCommand(row.key.profile,row.body,emptyMap(),isCurrent,row.runtimeId,prepareHostTransport = false) }
        }

    // Never add a receipt-only flag to a send request: an older server might
    // ignore the flag and execute it. A distinct route is safe on old peers.
    internal suspend fun readOutboxReceipt(row: QueuedNativeTurn,isCurrent: () -> Boolean): Result<JsonObject> =
        withContext(Dispatchers.IO) {
            runCatching {
                val destination = baseUrl()
                val url = (destination + "/api/v2/sessions/receipt").toHttpUrl().newBuilder()
                    .addQueryParameter("profile",row.key.profile).addQueryParameter("runtimeId",row.runtimeId).build()
                val req = Request.Builder().url(url).applyHeaders(row.key.profile,emptyMap())
                    .post(SessionRuntimeJson.encodeToString(JsonObject.serializer(),row.body).toRequestBody(JSON_MEDIA_TYPE)).build()
                executeJson(req) { destination == baseUrl() && isCurrent() }
            }
        }

    internal suspend fun confirmOutboxResources(row:QueuedNativeTurn,isCurrent:()->Boolean):Result<Boolean> =
        withContext(Dispatchers.IO) {
            runCatching {
                val destination=baseUrl()
                val url=(destination+"/api/v2/resources").toHttpUrl().newBuilder()
                    .addQueryParameter("profile",row.key.profile)
                    .addQueryParameter("provider",row.key.provider.wire)
                    .addQueryParameter("conversationId",row.key.conversationId)
                    .addQueryParameter("runtimeId",row.runtimeId).build()
                val request=Request.Builder().url(url).applyHeaders(row.key.profile,emptyMap()).get().build()
                val response=executeJson(request){destination==baseUrl() && isCurrent()}
                val keys=(response["references"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull{(it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull}?.toSet().orEmpty()
                isCurrent() && row.resourceKeys.isNotEmpty() && keys.containsAll(row.resourceKeys)
            }
        }

    suspend fun voiceTurn(profile:String,transactionId:String,afterRevision:Long?,isCurrent:()->Boolean):Result<VoiceTurnStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val url=(baseUrl()+"/api/v2/voice/turn").toHttpUrl().newBuilder().addQueryParameter("profile",profile).addQueryParameter("transactionId",transactionId).apply{afterRevision?.let{addQueryParameter("afterRevision",it.toString())}}.build()
            val req=Request.Builder().url(url).get().applyHeaders(profile,emptyMap()).build()
            val value=SessionRuntimeJson.decodeFromJsonElement<VoiceTurnStatus>(executeJson(req,isCurrent))
            check(isCurrent()){ "Voice turn route changed" };value
        }.onFailure{if(it is CancellationException)throw it}
    }

    suspend fun finishVoiceTurn(profile:String,transactionId:String,cancel:Boolean,isCurrent:()->Boolean):Result<Unit> = withContext(Dispatchers.IO){
        runCatching {
            val body=buildJsonObject{put("profile",profile);put("transactionId",transactionId)}
            val req=Request.Builder().url(baseUrl()+"/api/v2/voice/turn/"+(if(cancel)"cancel" else "release"))
                .applyHeaders(profile,emptyMap()).post(body.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
            executeJson(req,isCurrent);Unit
        }.onFailure{if(it is CancellationException)throw it}
    }

    suspend fun cancelTurn(
        key: SessionKey,
        extraHeaders: Map<String, String> = emptyMap(),
        mayDispatch: () -> Boolean = { true },
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            if (!mayDispatch()) throw SessionCommandFailure("The session runtime changed before dispatch", "notDispatched")
            val body = buildJsonObject {
                put("command", "cancel")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
            }
            postCommand(key.profile, body, extraHeaders, mayDispatch)["result"] ?: JsonNull
        }
    }

    suspend fun respondApproval(
        key: SessionKey,
        requestId: String,
        result: JsonElement? = null,
        error: JsonElement? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        mayDispatch: () -> Boolean = { true },
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("command", "approve")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
                put("requestId", requestId)
                result?.let { put("result", it) }
                error?.let { put("error", it) }
            }
            postCommand(key.profile, body, extraHeaders, mayDispatch)["result"] ?: JsonNull
        }
    }

    suspend fun setConfig(
        key: SessionKey,
        patch: JsonElement,
        extraHeaders: Map<String, String> = emptyMap(),
        mayDispatch: () -> Boolean = { true },
        persistDefault: Boolean = false,
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("command", "setConfig")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
                put("patch", patch)
                if (persistDefault) put("persistDefault", true)
            }
            postCommand(key.profile, body, extraHeaders, mayDispatch)["result"] ?: JsonNull
        }
    }

    suspend fun saveProviderDefault(
        profile: String,
        provider: ProviderId,
        runtimeId: String?,
        configId: String,
        value: JsonElement,
        modelId: String? = null,
        modelScoped: Boolean? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        mayDispatch: () -> Boolean = { true },
        conversationId: String? = null,
        acpProviderId: String? = null,
        cwd: String? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("profile", profile)
                put("provider", provider.wire)
                runtimeId?.takeIf(String::isNotBlank)?.let { put("runtimeId", it) }
                conversationId?.let { put("conversationId", it) }
                acpProviderId?.let { put("acpProviderId", it) }
                cwd?.let { put("cwd", it) }
                put("configId", configId)
                put("value", value)
                modelId?.takeIf(String::isNotBlank)?.let { put("modelId", it) }
                modelScoped?.let { put("modelScoped", it) }
            }
            val req = Request.Builder()
                .url(baseUrl() + "/api/v2/providers/defaults")
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .applyHeaders(profile, extraHeaders)
                .build()
            executeJson(req, mayDispatch)
            Unit
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun deleteSession(
        key: SessionKey,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("command", "delete")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
            }
            postCommand(key.profile, body, extraHeaders)["result"] ?: JsonNull
        }
    }

    suspend fun renameSession(
        key: SessionKey,
        title: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("command", "rename")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
                put("title", title)
            }
            postCommand(key.profile, body, extraHeaders)["result"] ?: JsonNull
        }
    }

    suspend fun archiveSession(
        key: SessionKey,
        archived: Boolean,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("command", "archive")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
                put("archived", archived)
            }
            postCommand(key.profile, body, extraHeaders)["result"] ?: JsonNull
        }
    }

    suspend fun forkSession(
        key: SessionKey,
        params: JsonElement = JsonObject(emptyMap()),
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<SessionSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("command", "fork")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
                put("params", params)
            }
            val obj = postCommand(key.profile, body, extraHeaders)
            SessionRuntimeJson.decodeFromJsonElement<SessionSnapshot>(
                obj["snapshot"] ?: error("Missing forked snapshot payload")
            )
        }
    }

    suspend fun compactSession(
        key: SessionKey,
        params: JsonElement = JsonObject(emptyMap()),
        extraHeaders: Map<String, String> = emptyMap(),
        mayDispatch: () -> Boolean = { true },
        runtimeId: String? = null,
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("command", "compact")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
                put("params", params)
            }
            postCommand(key.profile, body, extraHeaders, mayDispatch, runtimeId)["result"] ?: JsonNull
        }
    }

    suspend fun revertSession(
        key: SessionKey,
        params: JsonElement = JsonObject(emptyMap()),
        extraHeaders: Map<String, String> = emptyMap(),
        mayDispatch: () -> Boolean = { true },
        runtimeId: String? = null,
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("command", "revert")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
                put("params", params)
            }
            postCommand(key.profile, body, extraHeaders, mayDispatch, runtimeId, prepareHostTransport = false)["result"] ?: JsonNull
        }
    }

    suspend fun nativeAction(
        key: SessionKey,
        action: String,
        params: JsonElement = JsonObject(emptyMap()),
        extraHeaders: Map<String, String> = emptyMap(),
        mayDispatch: () -> Boolean = { true },
        runtimeId: String? = null,
        prepareHostTransport: Boolean = true,
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("command", "action")
                put("provider", key.provider.wire)
                put("conversationId", key.conversationId)
                put("action", action)
                put("params", params)
            }
            postCommand(key.profile, body, extraHeaders, mayDispatch, runtimeId, prepareHostTransport)["result"] ?: JsonNull
        }
    }

    /**
     * Opens a single hot-switchable WebSocket subscription bound to [initialKey].
     * Foreign-key or stale-revision frames are discarded strictly on receipt.
     */
    suspend fun openStream(
        initialKey: SessionKey,
        initialSnapshot: SessionSnapshot? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        historyWindow: Boolean = false,
    ): SessionStream {
        val base = initialSnapshot?.takeIf { it.key == initialKey && it.revision > 0L && it.bridgeEpoch > 0L }
        val stream = SessionStream(initialKey, base)
        val sinceRevision = base?.takeIf { it.historyWindow == null }?.revision
        val sinceEpoch = base?.takeIf { it.historyWindow == null }?.bridgeEpoch
        val url = (baseUrl() + "/api/v2/sessions/ws").toHttpUrl().newBuilder()
            .addQueryParameter("profile", initialKey.profile)
            .addQueryParameter("provider", initialKey.provider.wire)
            .addQueryParameter("conversationId", initialKey.conversationId)
            .apply {
                if (historyWindow) addQueryParameter("historyWindow", "true")
                sinceRevision?.let { addQueryParameter("sinceRevision", it.toString()) }
                sinceEpoch?.let { addQueryParameter("sinceEpoch", it.toString()) }
            }
            .build()
            .toString()
            .replaceFirst("http", "ws")
        val rawReq = Request.Builder().url(url)
            .applyHeaders(initialKey.profile, extraHeaders)
            .build()
        val req = withContext(Dispatchers.IO) { requestAuthorizer?.invoke(rawReq) ?: rawReq }
        val socket = wsHttp.newWebSocket(req, stream.listener)
        stream.attach(socket)
        return stream
    }

    /** A single lightweight profile directory subscription; never launches a native CLI. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observeRunDirectory(profile: String): Flow<RunDirectoryObservation> = callbackFlow<List<SessionSnapshot>> {
        val url = (baseUrl() + "/api/v2/sessions/ws").toHttpUrl().newBuilder()
            .addQueryParameter("profile", profile).addQueryParameter("runDirectory", "true")
            .build().toString().replaceFirst("http", "ws")
        val raw = Request.Builder().url(url).applyHeaders(profile, emptyMap()).build()
        val req = withContext(Dispatchers.IO) { requestAuthorizer?.invoke(raw) ?: raw }
        val socket = wsHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = runCatching { SessionRuntimeJson.decodeFromString(RunDirectoryFrame.serializer(), text) }.getOrNull() ?: return
                if (frame.profile == profile && frame.runs.all { it.key.profile == profile }) trySend(frame.runs)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close(RunDirectoryDisconnected(code !in setOf(1008, 4401, 4403)))
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                close(RunDirectoryDisconnected(response?.code !in setOf(400, 401, 403, 404, 422)))
            }
        })
        awaitClose { socket.cancel() }
    }.conflate().recoverRunDirectory { error ->
        error !is RunDirectoryDisconnected || error.retryable
    }

    @Serializable
    private data class RunDirectoryFrame(val profile: String, val runs: List<SessionSnapshot>)
    private class RunDirectoryDisconnected(val retryable: Boolean) : IOException()

    /** Passive Rust auth catalog + preflight snapshot on the existing authenticated session socket. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun observeAuthCatalog(
        profile: String,
        preflightRuntimeId: String? = null,
        refreshPreflightTrigger: Flow<Unit> = emptyFlow(),
    ): Flow<AuthCatalogFrame> = callbackFlow {
        val urlBuilder = (baseUrl() + "/api/v2/sessions/ws").toHttpUrl().newBuilder()
            .addQueryParameter("profile", profile)
            .addQueryParameter("authCatalog", "true")
        preflightRuntimeId?.trim()?.takeIf { it.isNotEmpty() }?.let {
            urlBuilder.addQueryParameter("preflightRuntimeId", it)
        }
        val url = urlBuilder.build().toString().replaceFirst("http", "ws")
        val raw = Request.Builder().url(url).applyHeaders(profile, emptyMap()).build()
        val request = withContext(Dispatchers.IO) { requestAuthorizer?.invoke(raw) ?: raw }
        val socket = wsHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = runCatching { SessionRuntimeJson.decodeFromString(AuthCatalogFrame.serializer(), text) }.getOrNull() ?: return
                if (frame.profile == profile && frame.statuses.all { it.profile == profile }) trySend(frame)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close(AuthCatalogDisconnected(code !in setOf(1008, 4401, 4403)))
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                close(AuthCatalogDisconnected(response?.code !in setOf(400, 401, 403, 404, 422)))
            }
        })
        val refreshJob = launch {
            refreshPreflightTrigger.collect {
                socket.send("""{"type":"refreshPreflight"}""")
            }
        }
        awaitClose {
            refreshJob.cancel()
            socket.cancel()
        }
    }.conflate()

    private suspend fun postCommand(
        profile: String,
        body: JsonObject,
        extraHeaders: Map<String, String>,
        mayDispatch: () -> Boolean = { true },
        runtimeId: String? = null,
        prepareHostTransport: Boolean = true,
    ): JsonObject {
        val destination = baseUrl()
        val command = (body["command"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        // Existing owned cancellation/approval/config uses Rust directly. No preflight can wake or rebind it.
        val needsIntent = command !in setOf("cancel", "approve", "setConfig", "set_config")
        val codex = if (prepareHostTransport && needsIntent && ((body["provider"] as? JsonPrimitive)?.contentOrNull == ProviderId.CODEX.wire &&
            extraHeaders.keys.none { it.equals(CODEX_GENERATION_HEADER, ignoreCase = true) })) {
            try {
                prepareCodexCommand?.invoke(
                    profile, command, (body["conversationId"] as? JsonPrimitive)?.contentOrNull,
                    body["params"] as? JsonObject ?: JsonObject(emptyMap()),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw SessionCommandFailure(error.message ?: "Codex runtime unavailable", "notDispatched", error)
            }
        } else null
        var ownedSnapshot: JsonObject? = null
        try {
            val params = if (codex != null && (body.containsKey("params") || codex.params.isNotEmpty())) {
                JsonObject(body + ("params" to codex.params))
            } else body
            val raw = SessionRuntimeJson.encodeToString(JsonObject.serializer(), params)
            val selectedRuntime = codex?.runtimeId ?: runtimeId
            if (codex?.runtimeId != null && runtimeId != null && runtimeId != selectedRuntime) {
                throw SessionCommandFailure("The Codex runtime selection changed", "notDispatched")
            }
            val url = (destination + "/api/v2/sessions/command").toHttpUrl().newBuilder()
                .addQueryParameter("profile", profile)
                .apply { selectedRuntime?.let { addQueryParameter("runtimeId", it) } }
                .build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders(profile, extraHeaders)
                .apply { codex?.generation?.let { header(CODEX_GENERATION_HEADER, it.toString()) } }
                .post(raw.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val response = executeJson(req) {
                destination == baseUrl() && (codex?.isCurrent?.invoke() != false) && mayDispatch()
            }
            if (codex != null && (command == "create" || command == "resume")) {
                val snapshot = response["snapshot"] as? JsonObject
                val key = snapshot?.get("key") as? JsonObject
                val returnedId = (key?.get("conversationId") as? JsonPrimitive)?.contentOrNull
                val requestedId = (body["conversationId"] as? JsonPrimitive)?.contentOrNull
                if ((key?.get("profile") as? JsonPrimitive)?.contentOrNull == profile &&
                    (key.get("provider") as? JsonPrimitive)?.contentOrNull == ProviderId.CODEX.wire &&
                    !returnedId.isNullOrBlank() && (command == "create" || requestedId == returnedId)
                ) {
                    // The exact receipt remains available for actor cleanup even
                    // if the UI has since switched. Only current UI may promote.
                    ownedSnapshot = snapshot
                }
            }
            return response
        } finally {
            try {
                codex?.finishTeamEnrollment?.let { complete ->
                    withContext(NonCancellable) { complete(ownedSnapshot) }
                }
            } finally {
                // Team attachment tests the still-current draft permission scope.
                // Promote its controls only after the exact actor is settled.
                val receipt = ownedSnapshot
                if (command == "create" && receipt != null && codex != null &&
                    codex.isCurrent() && destination == baseUrl()) {
                    val key = receipt["key"] as? JsonObject
                    val id = (key?.get("conversationId") as? JsonPrimitive)?.contentOrNull
                    if (!id.isNullOrBlank()) {
                        codex.onCreatedReceipt(receipt)
                        codex.onCreated(id)
                    }
                }
            }
        }
    }

    private suspend fun executeJson(request: Request, isCurrent: () -> Boolean = { true }): JsonObject {
        val routed = try {
            requestAuthorizer?.invoke(request) ?: request
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            throw SessionCommandFailure(error.message ?: "SessionRuntime unavailable", "notDispatched", error)
        }
        if (!isCurrent()) throw SessionCommandFailure("The session runtime changed before dispatch", "notDispatched")
        http.newCall(routed).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            val obj = runCatching { SessionRuntimeJson.parseToJsonElement(raw).jsonObject }.getOrNull()
            if (!response.isSuccessful || obj?.get("success")?.jsonPrimitive?.booleanOrNull != true) {
                val decoded = decodeBridgeErrorEnvelope(obj, "SessionRuntime HTTP ${response.code}")
                throw SessionCommandFailure(
                    message = decoded.message,
                    outcome = decoded.outcome,
                    errorCode = decoded.numericCode,
                    driverCode = decoded.code,
                    wakeRequired = decoded.wakeRequired,
                )
            }
            return obj
        }
    }
}

/** A confirmed direct native admission may be shown even when the receipt journal failed.
 * The durable offline outbox continues using its own receipt/recovery contract.
 * Older bridges that cannot distinguish these facts remain conservative.
 */
internal fun directSendResult(command: JsonObject, provider: ProviderId): JsonElement {
    if ((command["receiptDurable"] as? JsonPrimitive)?.booleanOrNull == false &&
        !(provider == ProviderId.CODEX &&
            (command["nativeAdmissionConfirmed"] as? JsonPrimitive)?.booleanOrNull == true)) {
        throw SessionCommandFailure("Native send receipt could not be saved", outcome = null)
    }
    return command["result"] ?: JsonNull
}

internal class SessionCommandFailure(
    message: String,
    val outcome: String?,
    cause: Throwable? = null,
    val errorCode: Int? = null,
    val driverCode: String? = null,
    val wakeRequired: Boolean = false,
) : IOException(message, cause) {
    val notAccepted = outcome == "notDispatched" || outcome == "rejected" || outcome == "notSupported"
    val isRuntimeSleeping = wakeRequired || driverCode.equals("RUNTIME_SLEEPING", ignoreCase = true)
    val isAuthRequired = driverCode.equals("AUTH_REQUIRED", ignoreCase = true)
    val isUnsupportedProtocolVersion = errorCode == AgclioSessionClient.ERR_UNSUPPORTED_PROTOCOL_VERSION
}

data class StreamDisconnect(
    val code: Int? = null,
    val message: String? = null,
    val retryable: Boolean = true,
    val requiresFullSnapshot: Boolean = false,
)

/**
 * Live WebSocket subscription holder exposing a single [StateFlow] for the active [SessionKey],
 * plus revision-gap resync signals and single-terminal disconnect events for supervised reconnects.
 */
class SessionStream internal constructor(initialKey: SessionKey, base: SessionSnapshot? = null) : Closeable {
    companion object {
        private val NON_RETRYABLE_HTTP_CODES = setOf(401, 403, 404, 426)
        private val NON_RETRYABLE_CLOSE_CODES = setOf(1008, 4003, 4401, 4403)
    }

    private val lock = Any()
    private var selectedKey = initialKey
    private var socket: WebSocket? = null
    private var closed = false
    private var terminated = false
    private val _snapshot = MutableStateFlow<SessionSnapshot?>(base?.takeIf { it.key == initialKey })
    private val _connected = MutableStateFlow(false)
    private val _observationLive = MutableStateFlow(false)
    private var resyncPending = false
    private var historyPageLoading = false
    private val _lastError = MutableStateFlow<String?>(null)
    private val _disconnect = MutableStateFlow<StreamDisconnect?>(null)
    private val _healthyFrames = MutableStateFlow(0L)
    private val _resyncRequests = MutableSharedFlow<SessionKey>(
        replay = 1,
        extraBufferCapacity = 3,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val snapshot: StateFlow<SessionSnapshot?> = _snapshot.asStateFlow()
    val connected: StateFlow<Boolean> = _connected.asStateFlow()
    internal val observationLive: StateFlow<Boolean> = _observationLive.asStateFlow()
    val lastError: StateFlow<String?> = _lastError.asStateFlow()
    val disconnect: StateFlow<StreamDisconnect?> = _disconnect.asStateFlow()
    val healthyFrames: StateFlow<Long> = _healthyFrames.asStateFlow()
    val resyncRequests: SharedFlow<SessionKey> = _resyncRequests.asSharedFlow()

    val activeKey: SessionKey get() = synchronized(lock) { selectedKey }

    internal fun attach(socket: WebSocket) {
        val attached = synchronized(lock) {
            if (closed) false else {
                this.socket = socket
                true
            }
        }
        if (!attached) socket.close(1000, "closed")
    }

    /** Sends an application-level ping frame on the live socket to detect half-open links. */
    fun sendPing(): Boolean {
        val text = "{\"type\":\"ping\"}"
        return synchronized(lock) {
            if (closed || terminated) return@synchronized false
            socket?.send(text) == true
        }
    }

    /** Probes socket liveness on foreground resume; returns false if no inbound frame arrives before timeout. */
    suspend fun verifyLiveness(timeoutMs: Long = 4_500L): Boolean {
        val before = _healthyFrames.value
        if (!_connected.value || !sendPing()) return false
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            _healthyFrames.first { it > before }
            true
        } == true
    }

    // Discard a broken transport, not the known good transcript. The next
    // subscription requests a full authoritative snapshot before new deltas.
    internal fun reconnectForResync() {
        val old = synchronized(lock) {
            val ws = socket ?: return
            finishOnceLocked(ws, null, "Session revision gap", retryable = true, requiresFullSnapshot = true)
            ws
        }
        old.close(1000, "resync")
    }

    /**
     * Hot-switches the subscription to [nextKey] without reconnecting the WebSocket.
     * Immediately clears stale UI state if the key changed so old frames can never paint.
     */
    fun switch(nextKey: SessionKey, sinceRevision: Long? = null, sinceEpoch: Long? = null): Boolean {
        val frame = buildJsonObject {
            put("type", "switch")
            put("profile", nextKey.profile)
            put("provider", nextKey.provider.wire)
            put("conversationId", nextKey.conversationId)
            sinceRevision?.let { put("sinceRevision", it) }
            sinceEpoch?.let { put("sinceEpoch", it) }
        }
        val text = SessionRuntimeJson.encodeToString(JsonObject.serializer(), frame)
        return synchronized(lock) {
            if (closed) return@synchronized false
            if (selectedKey != nextKey) {
                selectedKey = nextKey
                _snapshot.value = null
                _observationLive.value = false
                resyncPending = false
                historyPageLoading = false
            }
            socket?.send(text) == true
        }
    }

    /** Explicit requests operate on the current socket/owner/revision only. */
    fun loadOlderHistory(): Boolean = synchronized(lock) {
        val base = _snapshot.value?.takeIf { it.key == selectedKey } ?: return@synchronized false
        val cursor = base.historyWindow ?: return@synchronized false
        if (closed || terminated || resyncPending || !_observationLive.value || historyPageLoading) return@synchronized false
        val frame = buildJsonObject {
            put("type", "historyBefore")
            put("key", SessionRuntimeJson.encodeToJsonElement(SessionKey.serializer(), base.key))
            put("bridgeEpoch", base.bridgeEpoch); put("revision", base.revision)
            put("beforeMessageId", cursor.firstMessageId); put("beforeCount", cursor.beforeCount)
        }
        val sent = socket?.send(frame.toString()) == true
        if (sent) historyPageLoading = true
        sent
    }

    suspend fun restoreFullHistory(): Boolean {
        val active = synchronized(lock) {
            val base = _snapshot.value?.takeIf { it.key == selectedKey } ?: return false
            if (base.historyWindow == null) return true
            if (closed || terminated || resyncPending || !_observationLive.value) return false
            val frame = buildJsonObject {
                put("type", "historyFull")
                put("key", SessionRuntimeJson.encodeToJsonElement(SessionKey.serializer(), base.key))
            }
            if (socket?.send(frame.toString()) != true) return false
            selectedKey
        }
        return kotlinx.coroutines.withTimeoutOrNull(5_000L) {
            _snapshot.first { it != null && it.key == active && it.historyWindow == null && it.bridgeEpoch > 0L && it.revision > 0L }
            synchronized(lock) { selectedKey == active && !closed && !resyncPending }
        } == true
    }

    private fun isCurrentSocketLocked(webSocket: WebSocket): Boolean {
        if (closed) return false
        val current = socket
        if (current == null) {
            socket = webSocket
            return true
        }
        return current === webSocket
    }

    private fun finishOnceLocked(webSocket: WebSocket, code: Int?, message: String?, retryable: Boolean, requiresFullSnapshot: Boolean = false) {
        if (!isCurrentSocketLocked(webSocket) || terminated) return
        terminated = true
        closed = true
        socket = null
        _connected.value = false
        _observationLive.value = false
        historyPageLoading = false
        if (message != null) _lastError.value = message
        _disconnect.value = StreamDisconnect(code = code, message = message, retryable = retryable, requiresFullSnapshot = requiresFullSnapshot)
    }

    private fun requireResyncLocked() {
        resyncPending = true
        _observationLive.value = false
        _resyncRequests.tryEmit(selectedKey)
    }

    internal val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) {
                if (isCurrentSocketLocked(webSocket)) {
                    _connected.value = true
                    _lastError.value = null
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = runCatching {
                SessionRuntimeJson.decodeFromString(WsServerFrame.serializer(), text)
            }.getOrElse { err ->
                synchronized(lock) {
                    if (!isCurrentSocketLocked(webSocket)) return
                    android.util.Log.w("AgclioSessionClient", "Malformed WS frame (${err.javaClass.simpleName}): ${err.message}")
                    _lastError.value = "Session stream decode error"
                    requireResyncLocked()
                }
                return
            }
            synchronized(lock) {
                if (!isCurrentSocketLocked(webSocket)) return
                val expectedKey = selectedKey
                when (frame) {
                    is WsServerFrame.Snapshot -> {
                        if (frame.snapshot.key != expectedKey) return
                        val cur = _snapshot.value
                        val epochChanged = cur != null &&
                            frame.snapshot.bridgeEpoch != 0L &&
                            cur.bridgeEpoch != 0L &&
                            frame.snapshot.bridgeEpoch != cur.bridgeEpoch
                        if (cur != null && cur.key == expectedKey && !epochChanged && frame.snapshot.revision < cur.revision) return
                        if (cur != null && !epochChanged && cur.key == expectedKey && frame.snapshot.historyWindow != null &&
                            (cur.historyWindow == null || cur.revision == frame.snapshot.revision &&
                                cur.historyWindow.beforeCount < frame.snapshot.historyWindow.beforeCount)) {
                            // A bounded response cannot discard already loaded pages.
                            if (cur.revision < frame.snapshot.revision) {
                                requireResyncLocked()
                                return
                            }
                        } else _snapshot.value = frame.snapshot
                        historyPageLoading = false
                        resyncPending = false
                        _observationLive.value = true
                        _healthyFrames.value = _healthyFrames.value + 1L
                    }
                    is WsServerFrame.Resync -> {
                        if (frame.key != expectedKey || frame.snapshot.key != expectedKey) return
                        frame.reason.takeIf { it.isNotBlank() }?.let { reason ->
                            android.util.Log.d("AgclioSessionClient", "Session resync (${frame.key.conversationId}): $reason")
                        }
                        val cur = _snapshot.value
                        val epochChanged = cur != null &&
                            frame.snapshot.bridgeEpoch != 0L &&
                            cur.bridgeEpoch != 0L &&
                            frame.snapshot.bridgeEpoch != cur.bridgeEpoch
                        if (cur != null && cur.key == expectedKey && !epochChanged && frame.snapshot.revision < cur.revision) return
                        if (cur != null && !epochChanged && cur.key == expectedKey && frame.snapshot.historyWindow != null &&
                            (cur.historyWindow == null || cur.revision == frame.snapshot.revision &&
                                cur.historyWindow.beforeCount < frame.snapshot.historyWindow.beforeCount)) {
                            // A bounded response cannot discard already loaded pages.
                            if (cur.revision < frame.snapshot.revision) {
                                requireResyncLocked()
                                return
                            }
                        } else _snapshot.value = frame.snapshot
                        historyPageLoading = false
                        resyncPending = false
                        _observationLive.value = true
                        _healthyFrames.value = _healthyFrames.value + 1L
                    }
                    is WsServerFrame.HistoryPageFrame -> {
                        if (frame.page.key != expectedKey) return
                        val base = _snapshot.value?.takeIf { it.key == expectedKey } ?: return
                        val merged = base.prependHistory(frame.page)
                        historyPageLoading = false
                        if (merged != null) _snapshot.value = merged
                        else if (base.historyWindow != null) requireResyncLocked()
                        _healthyFrames.value = _healthyFrames.value + 1L
                    }
                    is WsServerFrame.HistoryPageStale -> {
                        if (frame.key == expectedKey) {
                            historyPageLoading = false
                            if (_snapshot.value?.historyWindow != null) requireResyncLocked()
                        }
                    }
                    is WsServerFrame.Delta -> {
                        if (frame.event.key != expectedKey) return
                        val base = _snapshot.value?.takeIf { it.key == expectedKey }
                        if (base == null) {
                            // Never fabricate an empty base for an incremental delta; request full snapshot resync.
                            requireResyncLocked()
                            return
                        }
                        val epochChanged = frame.event.bridgeEpoch != 0L &&
                            base.bridgeEpoch != 0L &&
                            frame.event.bridgeEpoch != base.bridgeEpoch
                        if (epochChanged) {
                            _snapshot.value = null
                            requireResyncLocked()
                            return
                        }
                        if (frame.event.revision <= base.revision) {
                            _healthyFrames.value = _healthyFrames.value + 1L
                            return
                        }
                        if (base.revision > 0L && frame.event.revision > base.revision + 1L) {
                            // Revision gap detected; refetch authoritative snapshot before applying further deltas.
                            requireResyncLocked()
                            return
                        }
                        if (base.historyWindow != null && (frame.event.canonicalMeta != null || !frame.event.delta.isHistoryWindowSafeDelta())) {
                            // An old/unsupported producer sent a mutation over a partial base.
                            requireResyncLocked()
                            return
                        }
                        _snapshot.value = base.applyEnvelope(frame.event)
                        if (!resyncPending) _observationLive.value = true
                        _healthyFrames.value = _healthyFrames.value + 1L
                    }
                    is WsServerFrame.Error -> _lastError.value = frame.message
                    is WsServerFrame.Pong -> {
                        _healthyFrames.value = _healthyFrames.value + 1L
                        frame.synchronized?.takeIf { it.key == expectedKey }?.let { receipt ->
                            val base = _snapshot.value
                            if (!resyncPending && base?.key == receipt.key &&
                                base.bridgeEpoch == receipt.bridgeEpoch && base.revision == receipt.revision) {
                                _observationLive.value = true
                            } else requireResyncLocked()
                        }
                    }
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            // Answer server close with 1000 (never echo 1005 which throws IllegalArgumentException).
            runCatching { webSocket.close(1000, null) }
            synchronized(lock) {
                finishOnceLocked(
                    webSocket = webSocket,
                    code = code,
                    message = reason.takeIf { it.isNotBlank() },
                    retryable = code !in NON_RETRYABLE_CLOSE_CODES,
                )
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val httpCode = response?.code
            synchronized(lock) {
                finishOnceLocked(
                    webSocket = webSocket,
                    code = httpCode,
                    message = t.message ?: "WebSocket failure",
                    retryable = httpCode !in NON_RETRYABLE_HTTP_CODES,
                )
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(lock) {
                finishOnceLocked(
                    webSocket = webSocket,
                    code = code,
                    message = reason.takeIf { it.isNotBlank() },
                    retryable = code !in NON_RETRYABLE_CLOSE_CODES,
                )
            }
        }
    }

    override fun close() {
        val detached = synchronized(lock) {
            if (closed) return
            closed = true
            terminated = true
            _connected.value = false
            _observationLive.value = false
            socket.also { socket = null }
        }
        detached?.close(1000, "closed")
    }
}
