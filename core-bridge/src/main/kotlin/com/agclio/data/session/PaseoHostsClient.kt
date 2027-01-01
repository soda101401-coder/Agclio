package com.agclio.data.session

import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.routeSharedBridge
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.applyBridgeHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

@Serializable
enum class PaseoHostPhase {
    @SerialName("disconnected") DISCONNECTED,
    @SerialName("connecting") CONNECTING,
    @SerialName("connected") CONNECTED,
    @SerialName("error") ERROR,
}

@Serializable
enum class PaseoSecurityMode {
    @SerialName("protected") PROTECTED,
    @SerialName("direct") DIRECT,
}

@Serializable
data class PaseoHostSummary(
    val id: String,
    val label: String,
    val endpoint: String,
    val securityMode: PaseoSecurityMode = PaseoSecurityMode.DIRECT,
    val phase: PaseoHostPhase = PaseoHostPhase.DISCONNECTED,
    val hostname: String? = null,
    val daemonVersion: String? = null,
    val serverId: String? = null,
    val lastError: String? = null,
    val addedAtMs: Long = 0L,
    val lastConnectedAtMs: Long? = null,
)

@Serializable
data class PaseoHostsListResponse(
    val hosts: List<PaseoHostSummary> = emptyList(),
)

@Serializable
data class PaseoPairRequest(
    val input: String,
    val label: String? = null,
    val password: String? = null,
    val connect: Boolean = true,
)

@Serializable
data class PaseoHostActionResponse(
    val ok: Boolean = false,
    val host: PaseoHostSummary? = null,
    val error: String? = null,
)

@Serializable
data class PaseoHostRemoveResponse(
    val ok: Boolean = false,
    val removed: Boolean = false,
    val error: String? = null,
)

/**
 * Thin HTTP client for the Rust local-bridge Paseo desktop host control plane
 * (`/api/v2/paseo/hosts` and its child routes). All Noise_NK E2EE handshakes, Ed25519 device auth,
 * and persistent WebSocket sessions run exclusively inside Rust.
 */
class PaseoHostsClient(
    private val baseUrlProvider: () -> String = { AuthPreferences.currentBridgeHttpUrl },
    private val headersProvider: () -> Map<String, String> = { emptyMap() },
    private val requestAuthorizer: (suspend (Request) -> Request)? = { req ->
        RustPublicServices.routeSharedBridge(
            req,
            RustPublicServices.sharedBridgeScope(),
            AgclioSessionClient.CAPABILITY,
        )
    },
    httpClient: OkHttpClient? = null,
) {
    companion object {
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        fun forSharedBridge(): PaseoHostsClient = PaseoHostsClient()
    }

    private val client: OkHttpClient = httpClient ?: noProxyHttpClientBuilder(
        connectTimeoutSeconds = 10,
        readTimeoutSeconds = 30,
        writeTimeoutSeconds = 20,
    ).build()

    private fun baseUrl(): String = baseUrlProvider().trimEnd('/')

    private fun Request.Builder.applyHeaders(): Request.Builder = applyBridgeHeaders(
        baseHeaders = headersProvider(),
        profile = null,
        extraHeaders = emptyMap(),
        profileHeader = AGCLIO_PROFILE_HEADER,
        extraAfterProfile = false,
    )

    suspend fun listHosts(): Result<List<PaseoHostSummary>> = withContext(Dispatchers.IO) {
        executeCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/paseo/hosts".toHttpUrl())
                .applyHeaders()
                .get()
                .build()
            val raw = executeRequest(req)
            SessionRuntimeJson.decodeFromString(PaseoHostsListResponse.serializer(), raw).hosts
        }
    }

    suspend fun pairHost(
        input: String,
        label: String? = null,
        password: String? = null,
        connect: Boolean = true,
    ): Result<PaseoHostSummary> = withContext(Dispatchers.IO) {
        executeCatching {
            val payload = PaseoPairRequest(
                input = input.trim(),
                label = label?.trim()?.takeIf { it.isNotEmpty() },
                password = password?.takeIf { it.isNotEmpty() },
                connect = connect,
            )
            val body = SessionRuntimeJson.encodeToString(payload).toRequestBody(JSON_MEDIA_TYPE)
            val req = Request.Builder()
                .url("${baseUrl()}/api/v2/paseo/hosts/pair".toHttpUrl())
                .applyHeaders()
                .post(body)
                .build()
            val raw = executeRequest(req)
            val resp = SessionRuntimeJson.decodeFromString(PaseoHostActionResponse.serializer(), raw)
            if (!resp.ok || resp.host == null) {
                throw IOException(resp.error?.takeIf { it.isNotBlank() } ?: "Pairing failed")
            }
            resp.host
        }
    }

    suspend fun connectHost(hostId: String): Result<PaseoHostSummary> = withContext(Dispatchers.IO) {
        executeCatching {
            val url = "${baseUrl()}/api/v2/paseo/hosts".toHttpUrl().newBuilder()
                .addPathSegment(hostId)
                .addPathSegment("connect")
                .build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders()
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val raw = executeRequest(req)
            val resp = SessionRuntimeJson.decodeFromString(PaseoHostActionResponse.serializer(), raw)
            if (!resp.ok || resp.host == null) {
                throw IOException(resp.error?.takeIf { it.isNotBlank() } ?: "Connection failed")
            }
            resp.host
        }
    }

    suspend fun disconnectHost(hostId: String): Result<Unit> = withContext(Dispatchers.IO) {
        executeCatching {
            val url = "${baseUrl()}/api/v2/paseo/hosts".toHttpUrl().newBuilder()
                .addPathSegment(hostId)
                .addPathSegment("disconnect")
                .build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders()
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeRequest(req)
            Unit
        }
    }

    suspend fun removeHost(hostId: String): Result<Boolean> = withContext(Dispatchers.IO) {
        executeCatching {
            val url = "${baseUrl()}/api/v2/paseo/hosts".toHttpUrl().newBuilder()
                .addPathSegment(hostId)
                .build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders()
                .delete()
                .build()
            val raw = executeRequest(req)
            val resp = SessionRuntimeJson.decodeFromString(PaseoHostRemoveResponse.serializer(), raw)
            if (!resp.ok) {
                throw IOException(resp.error?.takeIf { it.isNotBlank() } ?: "Remove failed")
            }
            resp.removed
        }
    }

    suspend fun listWorkspaces(hostId: String): Result<JsonElement?> = withContext(Dispatchers.IO) {
        executeCatching {
            val url = "${baseUrl()}/api/v2/paseo/hosts".toHttpUrl().newBuilder()
                .addPathSegment(hostId)
                .addPathSegment("workspaces")
                .build()
            val req = Request.Builder()
                .url(url)
                .applyHeaders()
                .get()
                .build()
            val raw = executeRequest(req)
            val obj = SessionRuntimeJson.parseToJsonElement(raw).jsonObject
            if (obj["ok"]?.jsonPrimitive?.booleanOrNull == false) {
                throw IOException(obj["error"]?.jsonPrimitive?.contentOrNull ?: "Failed to load workspaces")
            }
            obj["data"]
        }
    }

    private suspend fun executeRequest(request: Request): String {
        val authorized = requestAuthorizer?.invoke(request) ?: request
        return client.newCall(authorized).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (response.isSuccessful) {
                raw
            } else {
                val errMsg = runCatching {
                    SessionRuntimeJson.parseToJsonElement(raw).jsonObject["error"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                throw IOException(errMsg?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}")
            }
        }
    }

    private inline fun <T> executeCatching(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
}
