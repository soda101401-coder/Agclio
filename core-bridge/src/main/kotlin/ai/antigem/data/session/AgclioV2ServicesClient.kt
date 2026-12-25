package ai.antigem.data.session

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Thin HTTP client for the three Rust v2 cross-provider services:
 * - Auth Catalog (`/api/v2/auth/status`, `/api/v2/auth/login`, `/api/v2/auth/logout`)
 * - ACP Discovery & Registry (`/api/v2/acp/discover`, `/api/v2/acp/registry`)
 * - Prompt Pipeline (`/api/v2/prompts/slash`, `/api/v2/prompts/context`, `/api/v2/prompts/expand`)
 */
class AgclioV2ServicesClient(
    private val baseUrlProvider: () -> String,
    private val headersProvider: () -> Map<String, String> = { emptyMap() },
    private val requestAuthorizer: (suspend (Request) -> Request)? = null,
    httpClient: OkHttpClient? = null,
) {
    companion object {
        const val PROFILE_HEADER = "x-agclio-persistence-environment"
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        fun forPinnedSharedBridge(nativeHostTimeoutSeconds:Long?=null): AgclioV2ServicesClient {
            val url=AuthPreferences.currentBridgeHttpUrl
            val scope=RustPublicServices.sharedBridgeScope()
            return AgclioV2ServicesClient(
                baseUrlProvider={url},
                httpClient=nativeHostTimeoutSeconds?.let { seconds -> SharedHttpClient.root.newBuilder().proxy(Proxy.NO_PROXY).connectTimeout(10,TimeUnit.SECONDS).readTimeout(seconds,TimeUnit.SECONDS).writeTimeout(20,TimeUnit.SECONDS).retryOnConnectionFailure(false).build() },
                requestAuthorizer={req ->
                    check(RustPublicServices.sharedBridgeScope()==scope) { "Rust Bridge 已切换" }
                    RustPublicServices.routeSharedBridge(req,scope,AgclioSessionClient.CAPABILITY).also {
                        check(RustPublicServices.sharedBridgeScope()==scope) { "Rust Bridge 已切换" }
                    }
                },
            )
        }

        fun forSharedBridge(): AgclioV2ServicesClient = AgclioV2ServicesClient(
            baseUrlProvider = { AuthPreferences.currentBridgeHttpUrl },
            requestAuthorizer = { req ->
                RustPublicServices.routeSharedBridge(
                    req,
                    RustPublicServices.sharedBridgeScope(),
                    AgclioSessionClient.CAPABILITY,
                )
            },
        )
    }

    private val client: OkHttpClient = httpClient ?: SharedHttpClient.root.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private fun baseUrl(): String = baseUrlProvider().trimEnd('/')

    private fun Request.Builder.applyHeaders(
        profile: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Request.Builder {
        headersProvider().forEach { (k, v) -> header(k, v) }
        extraHeaders.forEach { (k, v) -> header(k, v) }
        if (!profile.isNullOrBlank()) {
            header(PROFILE_HEADER, profile)
        }
        return this
    }

    // ---- Auth Catalog (/api/v2/auth) ----

    suspend fun getAuthStatuses(
        profile: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<AuthStatusListResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val urlBuilder = "${baseUrl()}/api/v2/auth/status".toHttpUrl().newBuilder()
            if (!profile.isNullOrBlank()) urlBuilder.addQueryParameter("profile", profile)
            val req = Request.Builder()
                .url(urlBuilder.build())
                .applyHeaders(profile = profile, extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AuthStatusListResponse.serializer(), raw)
        }
    }

    suspend fun getAuthStatus(
        provider: ProviderId,
        profile: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        runtimeId: String? = null,
    ): Result<ProviderAuthStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val urlBuilder = "${baseUrl()}/api/v2/auth/status".toHttpUrl().newBuilder()
                .addQueryParameter("provider", provider.wire)
            if (!profile.isNullOrBlank()) urlBuilder.addQueryParameter("profile", profile)
            runtimeId?.let { urlBuilder.addQueryParameter("runtimeId", it) }
            val req = Request.Builder()
                .url(urlBuilder.build())
                .applyHeaders(profile = profile, extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            val parsed = SessionRuntimeJson.decodeFromString(AuthStatusListResponse.serializer(), raw)
            parsed.status ?: parsed.statuses.firstOrNull { it.provider == provider }
                ?: throw IOException("Missing auth status for ${provider.wire}")
        }
    }

    suspend fun updateAuthStatus(
        request: AuthStatusUpdateRequest,
        extraHeaders: Map<String, String> = emptyMap(),
        runtimeId: String? = null,
    ): Result<ProviderAuthStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(request).toRequestBody(JSON_MEDIA_TYPE)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/auth/status".toHttpUrl().newBuilder().apply { runtimeId?.let { addQueryParameter("runtimeId", it) } }.build())
                .applyHeaders(profile = request.profile, extraHeaders = extraHeaders)
                .post(body)
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AuthStatusResponse.serializer(), raw).status
        }
    }

    suspend fun startAuthLogin(
        request: AuthLoginRequest,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<ProviderAuthStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(request).toRequestBody(JSON_MEDIA_TYPE)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/auth/login")
                .applyHeaders(profile = request.profile, extraHeaders = extraHeaders)
                .post(body)
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AuthStatusResponse.serializer(), raw).status
        }
    }

    suspend fun logoutAuth(
        request: AuthLogoutRequest,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<ProviderAuthStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(request).toRequestBody(JSON_MEDIA_TYPE)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/auth/logout")
                .applyHeaders(profile = request.profile, extraHeaders = extraHeaders)
                .post(body)
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AuthStatusResponse.serializer(), raw).status
        }
    }

    /** Dispatch a provider's genuine native authentication command, not an optimistic catalog update.
     * Native payloads are preserved. Only the selected provider/runtime receives the credentials.
     * A lost receipt is not a reason to replay a login or credential mutation. */
    suspend fun providerAuthAction(
        provider: ProviderId, action: String, params: JsonObject = JsonObject(emptyMap()),
        profile: String? = null, runtimeId: String? = null,
        extraHeaders: Map<String, String> = emptyMap(), mayDispatch: () -> Boolean = { true },
    ): Result<JsonElement> = withContext(Dispatchers.IO) {
        try {
            check(mayDispatch()) { "Authentication owner changed" }
            val url = "${baseUrl()}/api/v2/auth/action".toHttpUrl().newBuilder().apply {
                profile?.let { addQueryParameter("profile",it) }
                runtimeId?.let { addQueryParameter("runtimeId",it) }
            }.build()
            val payload=buildJsonObject { put("provider",provider.wire);put("action",action);put("params",params) }
            val request=Request.Builder().url(url).applyHeaders(profile,extraHeaders)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
            val raw=executeRawSuccess(request,authorizer={ req ->
                check(mayDispatch()) { "Authentication owner changed" }
                (requestAuthorizer?.invoke(req)?:req).also { check(mayDispatch()) { "Authentication owner changed" } }
            },allowWakeRetry=false)
            check(mayDispatch()) { "Authentication owner changed" }
            val envelope=SessionRuntimeJson.parseToJsonElement(raw).jsonObject
            if(envelope["success"]?.jsonPrimitive?.booleanOrNull!=true)throw parseBridgeFailure(envelope,"Native authentication request failed")
            if(profile!=null)check(envelope["profile"]?.jsonPrimitive?.contentOrNull==profile.removePrefix("shared:")) { "Authentication response belongs to another profile" }
            Result.success(requireNotNull(envelope["result"]) { "Missing native authentication receipt" })
        } catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){Result.failure(failure)}
    }

    /** Ask Rust to read the actual native account, rather than manufacture its state in the shell. */
    suspend fun probeProviderAuth(provider:ProviderId,profile:String?,runtimeId:String?,
        extraHeaders:Map<String,String> = emptyMap(),mayDispatch:()->Boolean={true}):Result<ProviderAuthStatus> = withContext(Dispatchers.IO){
        try{
            check(mayDispatch()){ "Authentication owner changed" }
            val result=updateAuthStatus(AuthStatusUpdateRequest(provider,profile,probeOnly=true),extraHeaders,runtimeId).getOrThrow()
            check(mayDispatch()&&result.provider==provider&&(profile==null||result.profile==profile.removePrefix("shared:"))&&(runtimeId==null||result.runtimeId==runtimeId)){ "Authentication owner changed" }
            Result.success(result)
        }catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){Result.failure(failure)}
    }

    // ---- ACP Discovery & Registry (/api/v2/acp) ----

    suspend fun discoverAcpProviders(
        runtimeId: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<AcpDiscoverResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val urlBuilder = "${baseUrl()}/api/v2/acp/discover".toHttpUrl().newBuilder()
            if (!runtimeId.isNullOrBlank()) urlBuilder.addQueryParameter("runtimeId", runtimeId)
            val req = Request.Builder()
                .url(urlBuilder.build())
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AcpDiscoverResponse.serializer(), raw)
        }
    }

    suspend fun resolveAcpProvider(providerId: String, runtimeId: String): Result<AcpProviderConfigDto> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "${baseUrl()}/api/v2/acp/provider".toHttpUrl().newBuilder()
                    .addQueryParameter("providerId", providerId)
                    .addQueryParameter("runtimeId", runtimeId)
                    .build()
                val request = Request.Builder().url(url).applyHeaders().get().build()
                val raw = executeCheckedEnvelope(request)
                val provider = SessionRuntimeJson.parseToJsonElement(raw).jsonObject.getValue("provider")
                SessionRuntimeJson.decodeFromJsonElement(AcpProviderConfigDto.serializer(), provider)
            }
        }

    suspend fun getAcpRegistry(
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<AcpRegistryResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/acp/registry")
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AcpRegistryResponse.serializer(), raw)
        }
    }

    suspend fun upsertAcpProvider(
        provider: AcpProviderConfigDto,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<AcpRegistryResponse> = mutateAcpRegistry(
        AcpRegistryMutationRequest(action = "upsert", provider = provider),
        extraHeaders = extraHeaders,
    )

    suspend fun deleteAcpProvider(
        id: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<AcpRegistryResponse> = mutateAcpRegistry(
        AcpRegistryMutationRequest(action = "delete", id = id),
        extraHeaders = extraHeaders,
    )

    suspend fun importLegacyAcpProviders(providers: List<AcpProviderConfigDto>): Result<AcpRegistryResponse> =
        mutateAcpRegistry(AcpRegistryMutationRequest(action = "importAndroidLegacy", providers = providers), emptyMap())

    private suspend fun mutateAcpRegistry(
        mutation: AcpRegistryMutationRequest,
        extraHeaders: Map<String, String>,
    ): Result<AcpRegistryResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(mutation).toRequestBody(JSON_MEDIA_TYPE)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/acp/registry")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body)
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AcpRegistryResponse.serializer(), raw)
        }
    }

    // ---- Prompt Pipeline (/api/v2/prompts) ----

    suspend fun getSlashCommands(
        profile: String = "default",
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<SlashCommandsResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/prompts/slash")
                .applyHeaders(profile = profile, extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(SlashCommandsResponse.serializer(), raw)
        }
    }

    suspend fun upsertSlashCommand(
        command: SlashCommandEntryDto,
        profile: String = "default",
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<SlashCommandsResponse> = postSlashMutation(
        payload = buildJsonObject {
            put("command", SessionRuntimeJson.encodeToJsonElement(command))
        },
        profile = profile,
        extraHeaders = extraHeaders,
    )

    suspend fun replaceSlashCommands(
        commands: List<SlashCommandEntryDto>,
        profile: String = "default",
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<SlashCommandsResponse> = postSlashMutation(
        payload = buildJsonObject {
            put("commands", SessionRuntimeJson.encodeToJsonElement(commands))
        },
        profile = profile,
        extraHeaders = extraHeaders,
    )

    suspend fun deleteSlashCommand(
        name: String,
        profile: String = "default",
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<SlashCommandsResponse> = postSlashMutation(
        payload = buildJsonObject { put("delete", name) },
        profile = profile,
        extraHeaders = extraHeaders,
    )

    internal suspend fun postSlashMutation(
        payload: JsonObject,
        profile: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<SlashCommandsResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/prompts/slash")
                .applyHeaders(profile = profile, extraHeaders = extraHeaders)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(SlashCommandsResponse.serializer(), raw)
        }
    }

    suspend fun getGlobalContexts(
        profile: String = "default",
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<GlobalContextsResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/prompts/context")
                .applyHeaders(profile = profile, extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(GlobalContextsResponse.serializer(), raw)
        }
    }

    suspend fun upsertGlobalContext(
        entry: GlobalContextEntryDto,
        profile: String = "default",
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<GlobalContextsResponse> = postContextMutation(
        payload = buildJsonObject {
            put("entry", SessionRuntimeJson.encodeToJsonElement(entry))
        },
        profile = profile,
        extraHeaders = extraHeaders,
    )

    suspend fun replaceGlobalContexts(
        entries: List<GlobalContextEntryDto>,
        profile: String = "default",
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<GlobalContextsResponse> = postContextMutation(
        payload = buildJsonObject {
            put("entries", SessionRuntimeJson.encodeToJsonElement(entries))
        },
        profile = profile,
        extraHeaders = extraHeaders,
    )

    suspend fun deleteGlobalContext(
        id: String,
        profile: String = "default",
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<GlobalContextsResponse> = postContextMutation(
        payload = buildJsonObject { put("delete_id", id) },
        profile = profile,
        extraHeaders = extraHeaders,
    )

    private suspend fun postContextMutation(
        payload: JsonObject,
        profile: String,
        extraHeaders: Map<String, String>,
    ): Result<GlobalContextsResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/prompts/context")
                .applyHeaders(profile = profile, extraHeaders = extraHeaders)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(GlobalContextsResponse.serializer(), raw)
        }
    }

    suspend fun expandPrompt(
        request: ExpandPromptRequest,
        profile: String = request.profile ?: "default",
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<ExpandPromptResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(request).toRequestBody(JSON_MEDIA_TYPE)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/prompts/expand")
                .applyHeaders(profile = profile, extraHeaders = extraHeaders)
                .post(body)
                .build()
            val raw = executeRawSuccess(req)
            SessionRuntimeJson.decodeFromString(ExpandPromptResponse.serializer(), raw)
        }
    }

    // ---- Shared HTTP Execution ----

    var onWakeRequired: (suspend (BridgeApiException) -> Boolean)? = null

    private fun parseBridgeFailure(obj: JsonObject?, fallbackMessage: String, httpStatus: Int? = null): BridgeApiException {
        val errorEl = obj?.get("error")
        val errorObj = errorEl as? JsonObject
        val msg = (errorEl as? JsonPrimitive)?.contentOrNull
            ?: (errorObj?.get("message") as? JsonPrimitive)?.contentOrNull
            ?: obj?.get("message")?.jsonPrimitive?.contentOrNull
            ?: fallbackMessage
        val rawCode = (obj?.get("code") as? JsonPrimitive)?.contentOrNull
            ?: (errorObj?.get("code") as? JsonPrimitive)?.contentOrNull
            ?: (obj?.get("errorCode") as? JsonPrimitive)?.contentOrNull
        val numericCode = rawCode?.toIntOrNull()
            ?: (obj?.get("errorCode") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        val wakeRequired = (obj?.get("wakeRequired") as? JsonPrimitive)?.booleanOrNull == true ||
            rawCode.equals("RUNTIME_SLEEPING", ignoreCase = true)
        val outcome = (obj?.get("outcome") as? JsonPrimitive)?.contentOrNull
        return BridgeApiException(
            message = msg,
            code = rawCode,
            numericCode = numericCode,
            wakeRequired = wakeRequired,
            httpStatus = httpStatus,
            outcome = outcome,
        )
    }

    private suspend fun executeCheckedEnvelope(request: Request): String {
        val raw = executeRawSuccess(request)
        val obj = runCatching { SessionRuntimeJson.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: throw IOException("Invalid JSON response from bridge")
        if (obj["success"]?.jsonPrimitive?.booleanOrNull != true) {
            throw parseBridgeFailure(obj, "Bridge request failed")
        }
        return raw
    }

    // ── Paseo Connection & Control (/api/v2/paseo/*) ─────────────────────────

    suspend fun paseoGetConfig(
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<PaseoV2Config> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/paseo/config")
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(PaseoV2ConfigResponse.serializer(), raw).config
        }
    }

    suspend fun paseoUpdateConfig(
        request: PaseoV2ConfigUpdateRequest,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<PaseoV2Config> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(PaseoV2ConfigUpdateRequest.serializer(), request)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/paseo/config")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(PaseoV2ConfigResponse.serializer(), raw).config
        }
    }

    suspend fun paseoStatus(
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<PaseoV2Status> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/paseo/status")
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(PaseoV2StatusResponse.serializer(), raw).status
        }
    }

    suspend fun paseoConnect(
        probeOnly: Boolean = false,
        refreshProviders: Boolean = false,
        runtimeId: String? = null,
        cwd: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<PaseoV2ConnectResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("probeOnly", probeOnly)
                put("refreshProviders", refreshProviders)
                runtimeId?.takeIf { it.isNotBlank() }?.let { put("runtimeId", it) }
                cwd?.takeIf { it.isNotBlank() }?.let { put("cwd", it) }
            }.toString()
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/paseo/connect")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(PaseoV2ConnectResponse.serializer(), raw)
        }
    }

    suspend fun paseoDisconnect(
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<PaseoV2Status> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/paseo/disconnect")
                .applyHeaders(extraHeaders = extraHeaders)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(PaseoV2StatusResponse.serializer(), raw).status
        }
    }

    suspend fun paseoProviders(
        cwd: String? = null,
        refresh: Boolean = false,
        runtimeId: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<List<JsonObject>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl()}/api/v2/paseo/providers".toHttpUrl().newBuilder().apply {
                cwd?.takeIf { it.isNotBlank() }?.let { addQueryParameter("cwd", it) }
                if (refresh) addQueryParameter("refresh", "true")
                runtimeId?.takeIf { it.isNotBlank() }?.let { addQueryParameter("runtimeId", it) }
            }.build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(PaseoV2ProvidersResponse.serializer(), raw).providers
        }
    }

    suspend fun paseoDirectory(runtimeId: String? = null): Result<JsonObject> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "${baseUrl()}/api/v2/paseo/directory".toHttpUrl().newBuilder().apply {
                    runtimeId?.takeIf(String::isNotBlank)?.let { addQueryParameter("runtimeId", it) }
                }.build()
                val req = Request.Builder().url(url).applyHeaders().get().build()
                SessionRuntimeJson.parseToJsonElement(executeCheckedEnvelope(req)).jsonObject
            }
        }

    suspend fun paseoMutateHost(body: JsonObject, runtimeId: String? = null): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = buildJsonObject {
                    body.forEach { (key, value) -> put(key, value) }
                    runtimeId?.takeIf(String::isNotBlank)?.let { put("runtimeId", it) }
                }.toString()
                val req = Request.Builder().url("${baseUrl()}/api/v2/paseo/hosts").applyHeaders()
                    .post(request.toRequestBody(JSON_MEDIA_TYPE)).build()
                executeCheckedEnvelope(req)
                Unit
            }
        }

    suspend fun paseoPrepareTeam(
        providerId: String,
        runtimeId: String? = null,
        cwd: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<PaseoV2PrepareTeamResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("providerId", providerId)
                runtimeId?.takeIf { it.isNotBlank() }?.let { put("runtimeId", it) }
                cwd?.takeIf { it.isNotBlank() }?.let { put("cwd", it) }
            }.toString()
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/paseo/prepare-team")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(PaseoV2PrepareTeamResponse.serializer(), raw)
        }
    }

    suspend fun paseoSetOrchestration(
        enabled: Boolean,
        runtimeId: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("enabled", enabled)
                runtimeId?.takeIf { it.isNotBlank() }?.let { put("runtimeId", it) }
            }.toString()
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/paseo/orchestration")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(PaseoV2OrchestrationResponse.serializer(), raw).toolsInjected
        }
    }

    // ── AGY P1 Extras (/api/v2/agy/...) ──────────────────────────────────────

    suspend fun agyAccount(
        routeScope: String,
        profile: String,
        runtimeId: String?,
        generation: Long?,
        forceRefresh: Boolean,
    ): Result<AgyAccountV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            check(routeScope == RustPublicServices.sharedBridgeScope()) { "AGY Hub connection changed." }
            val url = "${baseUrl()}/api/v2/agy/account".toHttpUrl().newBuilder().apply {
                runtimeId?.let { addQueryParameter("runtimeId", it) }
                generation?.let { addQueryParameter("generation", it.toString()) }
                addQueryParameter("forceRefresh", forceRefresh.toString())
            }.build()
            val request = Request.Builder().url(url).applyHeaders(profile = profile).get().build()
            val authorized = RustPublicServices.routeSharedBridge(request, routeScope, AgclioSessionClient.CAPABILITY)
            check(routeScope == RustPublicServices.sharedBridgeScope()) { "AGY Hub connection changed." }
            val raw = executeRawSuccess(authorized, authorizer = null)
            SessionRuntimeJson.decodeFromString(AgyAccountV2Response.serializer(), raw).also {
                check(it.success) { "AGY Hub account read failed." }
            }
        }
    }

    suspend fun agyBtw(
        request: AgyBtwV2Request,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<AgyBtwV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(AgyBtwV2Request.serializer(), request)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/agy/btw")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AgyBtwV2Response.serializer(), raw)
        }
    }

    suspend fun agyConfig(
        runtimeId: String? = null,
        generation: Long? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<AgyConfigV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl()}/api/v2/agy/config".toHttpUrl().newBuilder().apply {
                runtimeId?.takeIf { it.isNotBlank() }?.let { addQueryParameter("runtimeId", it) }
                generation?.let { addQueryParameter("generation", it.toString()) }
            }.build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AgyConfigV2Response.serializer(), raw)
        }
    }

    suspend fun updateAgyConfig(
        request: AgyConfigUpdateV2Request,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<AgyConfigV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(AgyConfigUpdateV2Request.serializer(), request)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/agy/config")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AgyConfigV2Response.serializer(), raw)
        }
    }

    internal suspend fun agyWorkspaceSecurity(runtimeId: String?, generation: Long): Result<AgyWorkspaceSecurityReceipt> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "${baseUrl()}/api/v2/agy/workspaces/security".toHttpUrl().newBuilder().apply {
                    runtimeId?.let { addQueryParameter("runtimeId", it) }
                    addQueryParameter("generation", generation.toString())
                }.build()
                val raw = executeCheckedEnvelope(Request.Builder().url(url).applyHeaders().get().build())
                SessionRuntimeJson.decodeFromString(AgyWorkspaceSecurityReceipt.serializer(), raw)
            }.onFailure { if (it is CancellationException) throw it }
        }

    internal suspend fun updateAgyWorkspaceSecurity(intent: AgyWorkspaceSecurityIntent): Result<AgyWorkspaceSecurityReceipt> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = SessionRuntimeJson.encodeToString(AgyWorkspaceSecurityIntent.serializer(), intent)
                val request = Request.Builder().url("${baseUrl()}/api/v2/agy/workspaces/security").applyHeaders()
                    .post(body.toRequestBody(JSON_MEDIA_TYPE)).build()
                SessionRuntimeJson.decodeFromString(AgyWorkspaceSecurityReceipt.serializer(), executeCheckedEnvelope(request))
            }.onFailure { if (it is CancellationException) throw it }
        }

    suspend fun agyPlugins(
        runtimeId: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<List<AgyNativePluginV2>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl()}/api/v2/agy/plugins".toHttpUrl().newBuilder().apply {
                runtimeId?.takeIf { it.isNotBlank() }?.let { addQueryParameter("runtimeId", it) }
            }.build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AgyPluginsV2Response.serializer(), raw).plugins
        }
    }

    suspend fun mutateAgyPlugin(
        request: AgyPluginActionV2Request,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<AgyPluginActionV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(AgyPluginActionV2Request.serializer(), request)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/agy/plugins")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeRawSuccess(req,allowWakeRetry=false)
            val response=SessionRuntimeJson.decodeFromString(AgyPluginActionV2Response.serializer(),raw)
            check(response.success) { "Native AGY plugin change not confirmed" };response
        }
    }

    suspend fun agyNativeMcp(runtimeId:String,profile:String,name:String?=null,enabled:Boolean?=null):Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint="${baseUrl()}/api/v2/agy/native-mcp"
            val request=Request.Builder().applyHeaders(profile=profile).apply {
                if(name==null) url(endpoint.toHttpUrl().newBuilder().addQueryParameter("runtimeId",runtimeId).build()).get()
                else url(endpoint).post(buildJsonObject {put("runtimeId",runtimeId);put("name",name);put("enabled",checkNotNull(enabled))}.toString().toRequestBody(JSON_MEDIA_TYPE))
            }.build()
            val obj=SessionRuntimeJson.parseToJsonElement(executeRawSuccess(request,allowWakeRetry=false)).jsonObject
            check(obj["success"]?.jsonPrimitive?.booleanOrNull==true && obj["runtimeId"]?.jsonPrimitive?.contentOrNull==runtimeId)
            checkNotNull(obj["output"]?.jsonPrimitive?.contentOrNull)
        }
    }

    suspend fun agyNativeConfig(runtimeId:String,profile:String,intent:JsonObject):Result<JsonObject> = withContext(Dispatchers.IO) {
        runCatching {
            val body=JsonObject(intent+("runtimeId" to JsonPrimitive(runtimeId)))
            val request=Request.Builder().applyHeaders(profile=profile).url("${baseUrl()}/api/v2/agy/native-config")
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
            val obj=SessionRuntimeJson.parseToJsonElement(executeRawSuccess(request,allowWakeRetry=false)).jsonObject
            check(obj["success"]?.jsonPrimitive?.booleanOrNull==true && obj["runtimeId"]?.jsonPrimitive?.contentOrNull==runtimeId)
            checkNotNull(obj["observation"] as? JsonObject)
        }
    }

    suspend fun agyCloudProjects(
        runtimeId: String? = null,
        generation: Long? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<List<AgyCloudProjectV2>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl()}/api/v2/agy/cloud/projects".toHttpUrl().newBuilder().apply {
                runtimeId?.takeIf { it.isNotBlank() }?.let { addQueryParameter("runtimeId", it) }
                generation?.let { addQueryParameter("generation", it.toString()) }
            }.build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(AgyCloudProjectsV2Response.serializer(), raw).projects
        }
    }

    // ── Codex & Claude P1 Extras (/api/v2/codex/..., /api/v2/claude/...) ─────

    suspend fun codexCloudWorkspaces(
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<List<CodexCloudWorkspaceV2>> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/codex/cloud/workspaces")
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(CodexCloudWorkspacesV2Response.serializer(), raw).workspaces
        }
    }

    suspend fun mutateCodexCloudWorkspaces(
        request: CodexCloudWorkspaceMutationV2Request,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<CodexCloudWorkspacesV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(
                CodexCloudWorkspaceMutationV2Request.serializer(),
                request,
            )
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/codex/cloud/workspaces")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(CodexCloudWorkspacesV2Response.serializer(), raw)
        }
    }

    suspend fun dispatchCodexGoal(
        request: CodexGoalV2Request,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<CodexGoalV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(CodexGoalV2Request.serializer(), request)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/codex/goal")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(CodexGoalV2Response.serializer(), raw)
        }
    }

    suspend fun claudeQuotaGroups(
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<ClaudeQuotaGroupsV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/claude/quota-groups")
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(ClaudeQuotaGroupsV2Response.serializer(), raw)
        }
    }

    suspend fun claudeVoiceToken(
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<ClaudeVoiceTokenStatusV2> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/claude/voice-token")
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(ClaudeVoiceTokenV2Response.serializer(), raw).token
        }
    }

    /** Managed Claude daemon status, using the same pinned authorizer as its voice-token read. */
    suspend fun probeClaudeVoiceAuthStatus(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("${baseUrl()}/api/claude/status").get().build()
            executeRawSuccess(req)
            Unit
        }
    }

    // ── WebPreview, DSH Pricing & Extensions Marketplace ─────────────────────

    suspend fun verifyDesignTarget(target:ai.antigem.data.webpreview.DesignTarget):Unit=withContext(Dispatchers.IO){
        val body=org.json.JSONObject().put("profile",target.key.profile).put("provider",target.key.provider.wire)
            .put("conversationId",target.key.conversationId).put("runtimeId",target.runtimeId)
            .put("cwd",target.cwd).put("bridgeEpoch",target.bridgeEpoch)
        val request=Request.Builder().url("${baseUrl()}/api/v2/design/verify")
            .applyHeaders(extraHeaders=mapOf("x-agclio-persistence-environment" to target.key.profile))
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
        executeCheckedEnvelope(request)
        Unit
    }

    suspend fun webPreviewSessions(
        activeOnly: Boolean = false,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<List<WebPreviewSessionV2>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl()}/api/v2/webpreview/sessions".toHttpUrl().newBuilder().apply {
                if (activeOnly) addQueryParameter("activeOnly", "true")
            }.build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(WebPreviewSessionsV2Response.serializer(), raw).sessions
        }
    }

    suspend fun upsertWebPreviewSession(
        request: WebPreviewUpsertV2Request,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<WebPreviewSessionsV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(WebPreviewUpsertV2Request.serializer(), request)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/webpreview/sessions")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(WebPreviewSessionsV2Response.serializer(), raw)
        }
    }

    suspend fun deleteWebPreviewSession(
        id: String? = null,
        all: Boolean = false,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<WebPreviewSessionsV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl()}/api/v2/webpreview/sessions".toHttpUrl().newBuilder().apply {
                id?.takeIf { it.isNotBlank() }?.let { addQueryParameter("id", it) }
                if (all) addQueryParameter("all", "true")
            }.build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders(extraHeaders = extraHeaders)
                .delete()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(WebPreviewSessionsV2Response.serializer(), raw)
        }
    }

    suspend fun dshPricing(
        modelId: String? = null,
        currency: String = "CNY",
        timestampMs: Long? = null,
        promptTokens: Long? = null,
        cachedTokens: Long? = null,
        outputTokens: Long? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<DshPricingV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl()}/api/v2/dsh/pricing".toHttpUrl().newBuilder().apply {
                modelId?.takeIf { it.isNotBlank() }?.let { addQueryParameter("modelId", it) }
                addQueryParameter("currency", currency)
                timestampMs?.let { addQueryParameter("timestampMs", it.toString()) }
                promptTokens?.let { addQueryParameter("promptTokens", it.toString()) }
                cachedTokens?.let { addQueryParameter("cachedTokens", it.toString()) }
                outputTokens?.let { addQueryParameter("outputTokens", it.toString()) }
            }.build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(DshPricingV2Response.serializer(), raw)
        }
    }

    suspend fun extensionsMarketplace(
        source: String? = null,
        query: String? = null,
        refresh: Boolean = false,
        extraHeaders: Map<String, String> = emptyMap(),
        cacheOnly: Boolean = false,
    ): Result<MarketplaceV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${baseUrl()}/api/v2/extensions/marketplace".toHttpUrl().newBuilder().apply {
                source?.takeIf { it.isNotBlank() }?.let { addQueryParameter("source", it) }
                query?.takeIf { it.isNotBlank() }?.let { addQueryParameter("query", it) }
                if (refresh) addQueryParameter("refresh", "true")
                if (cacheOnly) addQueryParameter("cacheOnly", "true")
            }.build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(MarketplaceV2Response.serializer(), raw)
        }
    }

    suspend fun mutateExtensionsMarketplace(
        request: MarketplaceMutationV2Request,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<MarketplaceV2Response> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(MarketplaceMutationV2Request.serializer(), request)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/extensions/marketplace")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(MarketplaceV2Response.serializer(), raw)
        }
    }

    suspend fun prewarmProviders(
        providers: List<ProviderId>,
        mode: String = "sweep",
        profile: String? = null,
        runtimeId: String? = null,
        cwd: String? = null,
        force: Boolean = false,
    ): Result<PrewarmProvidersResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = SessionRuntimeJson.encodeToString(
                PrewarmProvidersRequest.serializer(),
                PrewarmProvidersRequest(
                    providers = providers,
                    mode = mode,
                    profile = profile,
                    runtimeId = runtimeId,
                    cwd = cwd,
                    force = force,
                ),
            )
            val request = Request.Builder()
                .url("${baseUrl()}/api/v2/providers/prewarm")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeRawSuccess(request, allowWakeRetry = false)
            SessionRuntimeJson.decodeFromString(PrewarmProvidersResponse.serializer(), raw)
        }
    }

    // ---- Preflight & Runtime Lifecycle (/api/v2/preflight, /api/v2/runtime/lifecycle) ----

    suspend fun getPreflight(
        profile: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<PreflightResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val urlBuilder = "${baseUrl()}/api/v2/preflight".toHttpUrl().newBuilder()
            if (!profile.isNullOrBlank()) urlBuilder.addQueryParameter("profile", profile)
            val req = Request.Builder()
                .url(urlBuilder.build())
                .applyHeaders(profile = profile, extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(PreflightResponse.serializer(), raw)
        }
    }

    private val _runtimeSlots = MutableStateFlow<Map<String, RuntimeSlotState>>(emptyMap())
    val runtimeSlots: StateFlow<Map<String, RuntimeSlotState>> = _runtimeSlots.asStateFlow()

    suspend fun getRuntimeLifecycleWithStatus(
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<RuntimeLifecycleResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/runtime/lifecycle")
                .applyHeaders(extraHeaders = extraHeaders)
                .get()
                .build()
            val raw = executeCheckedEnvelope(req)
            val decoded = SessionRuntimeJson.decodeFromString(RuntimeLifecycleResponse.serializer(), raw)
            if (decoded.runtimes.isNotEmpty()) _runtimeSlots.value = decoded.runtimes
            decoded
        }
    }

    suspend fun setRuntimeLifecycle(
        request: RuntimeLifecycleUpdateRequest,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Result<RuntimeLifecyclePolicy> = withContext(Dispatchers.IO) {
        runCatching {
            val body = SessionRuntimeJson.encodeToString(RuntimeLifecycleUpdateRequest.serializer(), request)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/runtime/lifecycle")
                .applyHeaders(extraHeaders = extraHeaders)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeCheckedEnvelope(req)
            SessionRuntimeJson.decodeFromString(RuntimeLifecycleResponse.serializer(), raw).lifecycle
        }
    }

    private suspend fun executeRawSuccess(
        request: Request,
        authorizer: (suspend (Request) -> Request)? = requestAuthorizer,
        allowWakeRetry: Boolean = true,
    ): String {
        val authorized = try {
            authorizer?.invoke(request) ?: request
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
        val failure: BridgeApiException? = client.newCall(authorized).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (response.isSuccessful) return raw
            val obj = runCatching { SessionRuntimeJson.parseToJsonElement(raw).jsonObject }.getOrNull()
            parseBridgeFailure(obj, "HTTP ${response.code}", httpStatus = response.code)
        }
        if (failure != null) {
            if (allowWakeRetry && failure.isRuntimeSleeping) {
                val woken = runCatching { onWakeRequired?.invoke(failure) == true }.getOrDefault(false)
                if (woken) return executeRawSuccess(request, authorizer, allowWakeRetry = false)
            }
            throw failure
        }
        throw IOException("Unexpected empty bridge response")
    }
}
