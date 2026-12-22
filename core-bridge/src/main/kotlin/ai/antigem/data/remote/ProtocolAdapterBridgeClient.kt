package ai.antigem.data.remote

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

@Serializable
data class AcpCapabilitiesDto(
    val supportsHttpMcp: Boolean = false,
    val supportsSseMcp: Boolean = false,
    val canCloseSession: Boolean = false,
    val canForkSession: Boolean = false,
    val canDeleteSession: Boolean = false,
    val canGetSessionOptions: Boolean = false,
    val canListSessions: Boolean = false,
    val canLoadSession: Boolean = false,
    val canRestoreSession: Boolean = false,
    val canLogout: Boolean = false,
    val canAuthStatus: Boolean = false,
    val supportsSteeringExtension: Boolean = false,
    val agentVersion: String? = null,
    val supportsAgyPromptSteering: Boolean = false,
    val supportsAgyEmbeddedBlobs: Boolean = false,
    val supportsAgyPerTurnFork: Boolean = false,
    val canAuthenticateMethod: Boolean? = null,
)

@Serializable
data class PaseoSelectionStateDto(
    val selectedHost: String? = null,
    val selectedWorkspace: String? = null,
    val selectedProvider: String? = null,
    val selectedModel: String? = null,
    val selectedProfile: String? = null,
    val selectedMode: String? = null,
    val selectedThinking: String? = null,
    val selectedFeaturesJson: String = "{}",
)

@Serializable
data class DshLaunchUrlDto(
    val baseUrl: String = "",
    val authority: String = "",
    val token: String = "",
)

data class DshModelMetaDto(
    val efforts: List<String> = emptyList(),
    val supportsImages: Boolean? = null,
)

/**
 * Thin HTTP client for Rust-owned stateless protocol codecs (`protocols-v1`):
 * ACP, Paseo, and DSH endpoints under `/api/protocols/`.
 *
 * Intentionally decoupled from `:core-protocol` so `:core-bridge` stays free of
 * protocol-module circularity while callers in `:agent-providers` can opt in safely.
 */
object ProtocolAdapterBridgeClient {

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
        RustPublicServices.hasActiveCapability("protocols-v1")
    }.getOrDefault(false)

    // ---- ACP ----

    suspend fun acpDecodeLine(
        line: String,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<JsonElement> = post(
        path = "/api/protocols/acp/decode-line",
        payload = buildJsonObject { put("line", line) },
        scope = scope,
        allowColdStart = allowColdStart,
    ) { obj -> obj["frame"] ?: JsonNull }

    suspend fun acpInspectCapabilities(
        initialization: JsonObject,
        authMethodId: String? = null,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<AcpCapabilitiesDto> = post(
        path = "/api/protocols/acp/capabilities",
        payload = buildJsonObject {
            put("initialization", initialization)
            if (!authMethodId.isNullOrBlank()) put("authMethodId", authMethodId)
        },
        scope = scope,
        allowColdStart = allowColdStart,
    ) { obj ->
        val el = obj["capabilities"] ?: error("Missing capabilities")
        json.decodeFromJsonElement<AcpCapabilitiesDto>(el)
    }

    suspend fun acpAgyForkMetadata(
        messageId: String,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<JsonElement> = post(
        path = "/api/protocols/acp/agy-fork-metadata",
        payload = buildJsonObject { put("messageId", messageId) },
        scope = scope,
        allowColdStart = allowColdStart,
    ) { obj -> obj["metadata"] ?: JsonNull }

    // ---- Paseo ----

    suspend fun paseoEncodeSelection(
        state: PaseoSelectionStateDto,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<JsonElement> = post(
        path = "/api/protocols/paseo/selection/encode",
        payload = json.encodeToJsonElement(state).jsonObject,
        scope = scope,
        allowColdStart = allowColdStart,
    ) { obj -> obj["encoded"] ?: JsonNull }

    suspend fun paseoDecodeSelection(
        value: JsonElement,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<PaseoSelectionStateDto> = post(
        path = "/api/protocols/paseo/selection/decode",
        payload = buildJsonObject { put("value", value) },
        scope = scope,
        allowColdStart = allowColdStart,
    ) { obj ->
        val el = obj["state"] ?: error("Missing paseo selection state")
        json.decodeFromJsonElement<PaseoSelectionStateDto>(el)
    }

    // ---- DSH ----

    suspend fun dshParseLaunchUrl(
        text: String,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<DshLaunchUrlDto?> = post(
        path = "/api/protocols/dsh/parse-launch-url",
        payload = buildJsonObject { put("text", text) },
        scope = scope,
        allowColdStart = allowColdStart,
    ) { obj ->
        val el = obj["launchUrl"]
        if (el == null || el is JsonNull) null else json.decodeFromJsonElement<DshLaunchUrlDto>(el)
    }

    suspend fun dshLoopbackCallbackOrigin(
        baseUrl: String?,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<String?> = post(
        path = "/api/protocols/dsh/loopback-callback-origin",
        payload = buildJsonObject {
            if (baseUrl != null) put("baseUrl", baseUrl)
        },
        scope = scope,
        allowColdStart = allowColdStart,
    ) { obj -> obj["origin"]?.jsonPrimitive?.contentOrNull }

    suspend fun dshExpectedCookieName(
        authority: String,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<String> = post(
        path = "/api/protocols/dsh/cookie-name",
        payload = buildJsonObject { put("authority", authority) },
        scope = scope,
        allowColdStart = allowColdStart,
    ) { obj -> obj["cookieName"]?.jsonPrimitive?.contentOrNull.orEmpty() }

    suspend fun dshExtractModelMeta(
        model: JsonObject,
        scope: String = storageScope(),
        allowColdStart: Boolean = false,
    ): Result<DshModelMetaDto> = post(
        path = "/api/protocols/dsh/model-meta",
        payload = buildJsonObject { put("model", model) },
        scope = scope,
        allowColdStart = allowColdStart,
    ) { obj ->
        val efforts = obj["efforts"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { s -> s.isNotBlank() } }
            .orEmpty()
        val supportsImages = obj["supportsImages"]?.jsonPrimitive?.booleanOrNull
        DshModelMetaDto(efforts = efforts, supportsImages = supportsImages)
    }

    private suspend fun <T> post(
        path: String,
        payload: JsonObject,
        scope: String,
        allowColdStart: Boolean,
        parse: (JsonObject) -> T,
    ): Result<T> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}$path")
                .tag(
                    RustPublicServices.ProtocolAdapterRequest::class.java,
                    RustPublicServices.ProtocolAdapterRequest(scope, allowColdStart),
                )
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            executeJson(req, parse)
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
