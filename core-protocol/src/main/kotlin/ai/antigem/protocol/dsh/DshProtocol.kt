package ai.antigem.protocol.dsh

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * Pure Kotlin wire protocol definitions and JSON codecs for official
 * DeepSeek Harness (`@deepseek-ai/dsh`, `dsh web`) HTTP RPC, `/api/remote.mux`
 * WebSocket multiplexing, and host-owned `account/*` OAuth sign-in.
 */
object DshProtocol {
    const val REMOTE_MUX_PATH = "/api/remote.mux"
    const val HOST_EVENTS_ENDPOINT = "\$events"
    const val HOST_EVENTS_RESULT_ENDPOINT = "\$events/result"
    const val FILE_UPLOAD_BINARY_PATH = "/api/session/uploadFileBinary"

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val endpointSegmentRegex = Regex("^[A-Za-z0-9_$.-]+$")
    private val launchUrlRegex = Regex("""https?://\S+""")

    fun validateEndpoint(endpoint: String) {
        val segments = endpoint.split('/')
        require(
            segments.isNotEmpty() &&
                segments.none { it.isEmpty() || it == "." || it == ".." || !endpointSegmentRegex.matches(it) }
        ) {
            "Invalid DSH RPC endpoint: $endpoint"
        }
    }

    /**
     * Parses `dsh web: http://127.0.0.1:3080/?token=...` or a bare launch URL
     * printed by `dsh web` on stdout.
     */
    fun parseLaunchUrl(text: String): DshLaunchUrl? {
        val match = launchUrlRegex.find(text) ?: return null
        val raw = match.value.trimEnd('.', ',', ';', ')', ']')
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val token = parseQueryParam(uri.rawQuery, "token")?.takeIf { it.isNotBlank() } ?: return null
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        val cleanPath = (uri.rawPath ?: "").trimEnd('/').takeIf { it.isNotEmpty() && it != "/" }.orEmpty()
        val baseUrl = "$scheme://$host$portPart$cleanPath"
        return DshLaunchUrl(baseUrl = baseUrl, authority = "$host$portPart", token = token)
    }

    /**
     * Derives the loopback OAuth callback origin (`http://127.0.0.1:<port>`) accepted
     * by `account/startSignIn`. Returns null for non-loopback or portless URLs.
     */
    fun loopbackCallbackOrigin(baseUrl: String?): String? {
        val uri = baseUrl?.let { runCatching { URI(it) }.getOrNull() } ?: return null
        if (uri.scheme?.lowercase() != "http" || uri.port <= 0) return null
        val host = uri.host?.lowercase() ?: return null
        val normalizedHost = when (host) {
            "127.0.0.1", "localhost" -> host
            "::1", "[::1]" -> "[::1]"
            else -> return null
        }
        return "http://$normalizedHost:${uri.port}"
    }

    /**
     * Computes the authority-bound cookie name minted by `dsh web`:
     * `dsh-auth-<base64url(sha256(authority))>`.
     */
    fun expectedCookieName(authority: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(authority.toByteArray(StandardCharsets.UTF_8))
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return "dsh-auth-$encoded"
    }

    /** Builds a unary RPC `client-request` envelope for `POST /api/<endpoint>`. */
    fun encodeRpcRequest(endpoint: String, args: JsonObject, rpcId: String = UUID.randomUUID().toString()): String {
        validateEndpoint(endpoint)
        return buildJsonObject {
            put("type", JsonPrimitive("client-request"))
            put("rpcId", JsonPrimitive(rpcId))
            put("method", JsonPrimitive(endpoint))
            put("payload", buildJsonObject {
                put("args", args)
            })
        }.toString()
    }

    /** Parses a unary RPC `server-response` envelope. */
    fun decodeRpcResponse(rawJson: String): DshRpcOutcome {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val type = root["type"]?.jsonPrimitive?.contentOrNull
        if (type != null && type != "server-response") {
            throw DshProtocolException("Unexpected RPC envelope type: $type")
        }
        val result = root["result"]?.jsonObject
            ?: throw DshProtocolException("Missing result object in RPC response")
        val ok = result["ok"]?.jsonPrimitive?.booleanOrNull == true
        return if (ok) {
            DshRpcOutcome.Ok(result["value"] ?: JsonNull)
        } else {
            val errObj = result["error"]?.jsonObject
            DshRpcOutcome.Error(
                DshRemoteException(
                    code = errObj?.get("code")?.jsonPrimitive?.contentOrNull ?: "remote/error",
                    remoteMessage = errObj?.get("message")?.jsonPrimitive?.contentOrNull ?: "Unknown DSH error",
                    details = errObj?.get("details")
                )
            )
        }
    }

    /** Builds an upstream `/api/remote.mux` `open` frame. */
    fun encodeMuxOpen(streamId: String, endpoint: String, args: JsonObject): String {
        validateEndpoint(endpoint)
        return buildJsonObject {
            put("type", JsonPrimitive("open"))
            put("streamId", JsonPrimitive(streamId))
            put("endpoint", JsonPrimitive(endpoint))
            put("payload", buildJsonObject {
                put("args", args)
            })
        }.toString()
    }

    /** Builds an upstream `/api/remote.mux` `cancel` frame. */
    fun encodeMuxCancel(streamId: String): String = buildJsonObject {
        put("type", JsonPrimitive("cancel"))
        put("streamId", JsonPrimitive(streamId))
    }.toString()

    /** Parses a downstream `/api/remote.mux` frame. */
    fun decodeMuxFrame(rawJson: String): DshMuxFrame {
        val obj = json.parseToJsonElement(rawJson).jsonObject
        val type = obj["type"]?.jsonPrimitive?.contentOrNull
            ?: throw DshProtocolException("Mux frame missing type")
        val streamId = obj["streamId"]?.jsonPrimitive?.contentOrNull
            ?: throw DshProtocolException("Mux frame missing streamId")
        return when (type) {
            "item" -> DshMuxFrame.Item(streamId, obj["value"] ?: JsonNull)
            "end" -> DshMuxFrame.End(streamId)
            "error" -> {
                val err = obj["error"]?.jsonObject
                DshMuxFrame.Error(
                    streamId = streamId,
                    code = err?.get("code")?.jsonPrimitive?.contentOrNull ?: "mux/error",
                    message = err?.get("message")?.jsonPrimitive?.contentOrNull ?: "Mux stream error",
                    details = err?.get("details")
                )
            }
            else -> throw DshProtocolException("Unknown mux frame type: $type")
        }
    }

    /** Parses a `$events` stream item. */
    fun decodeHostEvent(element: JsonElement): DshHostEvent {
        val obj = element.jsonObject
        return when (val type = obj["type"]?.jsonPrimitive?.contentOrNull) {
            "ready" -> {
                val clientId = obj["clientId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val home = obj["host"]?.jsonObject?.get("home")?.jsonPrimitive?.contentOrNull.orEmpty()
                DshHostEvent.Ready(clientId = clientId, hostHome = home)
            }
            "emit" -> {
                val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val payload = obj["payload"] ?: JsonNull
                DshHostEvent.Emit(name = name, payload = payload)
            }
            "waterfall" -> {
                val eventId = obj["eventId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val payload = obj["payload"] ?: JsonNull
                DshHostEvent.Waterfall(eventId = eventId, name = name, payload = payload)
            }
            "cancel" -> {
                val eventId = obj["eventId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                DshHostEvent.Cancel(eventId = eventId)
            }
            else -> DshHostEvent.Unknown(type = type.orEmpty(), raw = obj)
        }
    }

    /** Parses `AccountView` from `account/getState`, `account/watch`, `account/startSignIn`, etc. */
    fun decodeAccountView(element: JsonElement): DshAccountView {
        val obj = element.jsonObject
        val status = when (val raw = obj["status"]?.jsonPrimitive?.contentOrNull) {
            "credential-stored" -> DshAccountStatus.CREDENTIAL_STORED
            "signed-out" -> DshAccountStatus.SIGNED_OUT
            else -> throw DshProtocolException("Unknown account status: $raw")
        }
        val linksObj = obj["links"] as? JsonObject
        val links = if (linksObj != null) {
            val usage = linksObj["usageUrl"]?.jsonPrimitive?.contentOrNull
            val topUp = linksObj["topUpUrl"]?.jsonPrimitive?.contentOrNull
            if (usage != null && topUp != null) DshAccountLinks(usageUrl = usage, topUpUrl = topUp) else null
        } else null

        val attemptObj = obj["attempt"] as? JsonObject
        val attempt = if (attemptObj != null) {
            val id = attemptObj["id"]?.jsonPrimitive?.contentOrNull
            val phase = DshSignInPhase.fromWire(attemptObj["phase"]?.jsonPrimitive?.contentOrNull)
            if (!id.isNullOrBlank() && phase != null) {
                DshSignInAttempt(
                    id = id,
                    phase = phase,
                    authorizeUrl = attemptObj["authorizeUrl"]?.jsonPrimitive?.contentOrNull,
                    expiresAtMs = attemptObj["expiresAt"]?.jsonPrimitive?.longOrNull,
                    errorCode = DshSignInErrorCode.fromWire(attemptObj["errorCode"]?.jsonPrimitive?.contentOrNull)
                )
            } else null
        } else null

        return DshAccountView(status = status, links = links, attempt = attempt)
    }

    fun decodeAccountProfile(element: JsonElement): DshAccountProfile? {
        if (element is JsonNull) return null
        val obj = element as? JsonObject ?: return null
        val status = obj["status"]?.jsonPrimitive?.contentOrNull
        if (status != null && status != "ready") return null
        val value = (obj["value"] as? JsonObject) ?: obj
        fun text(key: String): String? = value[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        return DshAccountProfile(
            id = text("id"),
            name = text("name"),
            contact = text("contact"),
            avatarUrl = text("avatarUrl")
        )
    }

    fun decodeAccountBalance(element: JsonElement): DshAccountBalance? {
        if (element is JsonNull) return null
        val obj = element as? JsonObject ?: return null
        val status = obj["status"]?.jsonPrimitive?.contentOrNull
        if (status != null && status != "ready") return null
        fun parseWallets(el: JsonElement?): List<DshAccountWallet> {
            val arr = el as? JsonArray ?: return emptyList()
            return arr.mapNotNull { item ->
                val map = item as? JsonObject ?: return@mapNotNull null
                val currency = map["currency"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val balance = map["balance"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                DshAccountWallet(currency = currency, balance = balance)
            }
        }
        return DshAccountBalance(
            recharge = parseWallets(obj["value"]),
            bonus = parseWallets(obj["bonusWallets"])
        )
    }

    fun decodeSessionSummary(element: JsonElement): DshSessionSummary? {
        val obj = element as? JsonObject ?: return null
        val id = obj["sessionId"]?.jsonPrimitive?.contentOrNull
            ?: obj["id"]?.jsonPrimitive?.contentOrNull
            ?: return null
        return DshSessionSummary(
            sessionId = id,
            title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            cwd = obj["cwd"]?.jsonPrimitive?.contentOrNull,
            workspaceId = obj["workspaceId"]?.jsonPrimitive?.contentOrNull,
            createdAtMs = obj["createdAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            updatedAtMs = obj["updatedAt"]?.jsonPrimitive?.longOrNull
                ?: obj["lastActivityAt"]?.jsonPrimitive?.longOrNull
                ?: 0L,
            archived = obj["archived"]?.jsonPrimitive?.booleanOrNull == true,
            running = obj["running"]?.jsonPrimitive?.booleanOrNull == true
        )
    }

    fun decodeModelCatalog(element: JsonElement): DshModelCatalog {
        val obj = element as? JsonObject ?: return DshModelCatalog()
        val defaultObj = obj["default"] as? JsonObject
        val defaultSelection = if (defaultObj != null) {
            val provider = defaultObj["provider"]?.jsonPrimitive?.contentOrNull
            val model = defaultObj["model"]?.jsonPrimitive?.contentOrNull
            if (!provider.isNullOrBlank() && !model.isNullOrBlank()) {
                DshModelSelection(
                    provider = provider,
                    model = model,
                    reasoningEffort = defaultObj["reasoningEffort"]?.jsonPrimitive?.contentOrNull
                )
            } else null
        } else null

        val providers = (obj["providers"] as? JsonArray).orEmpty().mapNotNull { pEl ->
            val pObj = pEl as? JsonObject ?: return@mapNotNull null
            val providerId = pObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val providerName = pObj["name"]?.jsonPrimitive?.contentOrNull ?: providerId
            val available = pObj["available"]?.jsonPrimitive?.booleanOrNull ?: true
            val models = (pObj["models"] as? JsonArray).orEmpty().mapNotNull { mEl ->
                val mObj = mEl as? JsonObject ?: return@mapNotNull null
                val modelId = mObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val efforts = (mObj["reasoningEfforts"] as? JsonArray).orEmpty()
                    .mapNotNull { it.jsonPrimitive.contentOrNull }
                val inputs = (mObj["input"] as? JsonArray).orEmpty()
                    .mapNotNull { it.jsonPrimitive.contentOrNull }
                DshModelSpec(
                    providerId = providerId,
                    providerName = providerName,
                    modelId = modelId,
                    displayName = mObj["name"]?.jsonPrimitive?.contentOrNull ?: modelId,
                    contextWindow = mObj["contextWindow"]?.jsonPrimitive?.intOrNull,
                    maxOutputTokens = mObj["maxTokens"]?.jsonPrimitive?.intOrNull,
                    reasoningEfforts = efforts,
                    supportsImages = inputs.contains("image")
                )
            }
            DshProviderCatalog(id = providerId, name = providerName, available = available, models = models)
        }
        return DshModelCatalog(providers = providers, defaultSelection = defaultSelection)
    }

    /** Encodes a `session/prompt` request payload. */
    fun encodePromptArgs(
        sessionId: String,
        text: String,
        requestId: String = UUID.randomUUID().toString(),
        mode: String = "queue",
        images: List<DshPromptImage> = emptyList(),
        fileReceiptIds: List<String> = emptyList(),
        clientTimeZone: String? = null
    ): JsonObject = buildJsonObject {
        put("request", buildJsonObject {
            put("requestId", JsonPrimitive(requestId))
            put("sessionId", JsonPrimitive(sessionId))
            put("mode", JsonPrimitive(mode))
            put("content", buildJsonArray {
                if (text.isNotEmpty()) {
                    add(buildJsonObject {
                        put("type", JsonPrimitive("text"))
                        put("text", JsonPrimitive(text))
                    })
                }
                for (img in images) {
                    add(buildJsonObject {
                        put("type", JsonPrimitive("image"))
                        put("mediaType", JsonPrimitive(img.mediaType))
                        put("data", JsonPrimitive(img.base64Data))
                        img.name?.let { put("name", JsonPrimitive(it)) }
                    })
                }
                for (receiptId in fileReceiptIds) {
                    add(buildJsonObject {
                        put("type", JsonPrimitive("file"))
                        put("receiptId", JsonPrimitive(receiptId))
                    })
                }
            })
            clientTimeZone?.let { put("clientTimeZone", JsonPrimitive(it)) }
        })
    }

    private fun parseQueryParam(rawQuery: String?, name: String): String? {
        if (rawQuery.isNullOrBlank()) return null
        for (pair in rawQuery.split('&')) {
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            if (URLDecoder.decode(key, "UTF-8") == name) {
                val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
                return URLDecoder.decode(rawVal, "UTF-8")
            }
        }
        return null
    }
}

// ── Transport & Envelope Models ─────────────────────────────────────────────

data class DshLaunchUrl(
    val baseUrl: String,
    val authority: String,
    val token: String
)

data class DshCookie(
    val name: String,
    val value: String,
    val authority: String,
    val expiresAtMs: Long? = null
) {
    val header: String get() = "$name=$value"
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        expiresAtMs != null && nowMs >= expiresAtMs
}

sealed interface DshRpcOutcome {
    data class Ok(val value: JsonElement) : DshRpcOutcome
    data class Error(val error: DshRemoteException) : DshRpcOutcome
}

class DshProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

class DshRemoteException(
    val code: String,
    val remoteMessage: String,
    val details: JsonElement? = null
) : Exception("[$code] $remoteMessage")

sealed interface DshMuxFrame {
    val streamId: String
    data class Item(override val streamId: String, val value: JsonElement) : DshMuxFrame
    data class End(override val streamId: String) : DshMuxFrame
    data class Error(
        override val streamId: String,
        val code: String,
        val message: String,
        val details: JsonElement? = null
    ) : DshMuxFrame
}

sealed interface DshHostEvent {
    data class Ready(val clientId: String, val hostHome: String) : DshHostEvent
    data class Emit(val name: String, val payload: JsonElement) : DshHostEvent
    data class Waterfall(val eventId: String, val name: String, val payload: JsonElement) : DshHostEvent
    data class Cancel(val eventId: String) : DshHostEvent
    data class Unknown(val type: String, val raw: JsonObject) : DshHostEvent
}

// ── Official DeepSeek Account OAuth Models ──────────────────────────────────

enum class DshAccountStatus { SIGNED_OUT, CREDENTIAL_STORED }

enum class DshSignInPhase(val wire: String) {
    INITIALIZING("initializing"),
    WAITING_BROWSER("waiting-browser"),
    EXCHANGING("exchanging"),
    COMMITTING("committing"),
    SUCCEEDED("succeeded"),
    CANCELLED("cancelled"),
    EXPIRED("expired"),
    FAILED("failed");

    val isActive: Boolean
        get() = this == INITIALIZING || this == WAITING_BROWSER || this == EXCHANGING || this == COMMITTING

    companion object {
        fun fromWire(value: String?): DshSignInPhase? = entries.firstOrNull { it.wire == value }
    }
}

enum class DshSignInErrorCode(val wire: String) {
    NO_RESPONSE("no-response"),
    NETWORK("network"),
    PROTOCOL("protocol"),
    EXPIRED("expired"),
    STORAGE("storage"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(value: String?): DshSignInErrorCode? =
            if (value == null) null else entries.firstOrNull { it.wire == value } ?: UNKNOWN
    }
}

data class DshSignInAttempt(
    val id: String,
    val phase: DshSignInPhase,
    val authorizeUrl: String? = null,
    val expiresAtMs: Long? = null,
    val errorCode: DshSignInErrorCode? = null
)

data class DshAccountLinks(
    val usageUrl: String,
    val topUpUrl: String
)

data class DshAccountView(
    val status: DshAccountStatus,
    val links: DshAccountLinks? = null,
    val attempt: DshSignInAttempt? = null
) {
    val signedIn: Boolean get() = status == DshAccountStatus.CREDENTIAL_STORED
}

data class DshAccountProfile(
    val id: String? = null,
    val name: String? = null,
    val contact: String? = null,
    val avatarUrl: String? = null
) {
    val displayName: String
        get() = name?.takeIf { it.isNotBlank() }
            ?: contact?.takeIf { it.isNotBlank() }
            ?: "DeepSeek 账号"
}

data class DshAccountWallet(
    val currency: String,
    val balance: String
)

data class DshAccountBalance(
    val recharge: List<DshAccountWallet> = emptyList(),
    val bonus: List<DshAccountWallet> = emptyList()
)

data class DshAccountClientMetadata(
    val version: String = "1.0.0",
    val locale: String = "zh-CN",
    val timezoneOffsetSeconds: Int = java.util.TimeZone.getDefault().rawOffset / 1000
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("version", JsonPrimitive(version))
        put("locale", JsonPrimitive(locale))
        put("timezoneOffsetSeconds", JsonPrimitive(timezoneOffsetSeconds))
    }
}

// ── Session & Model Models ──────────────────────────────────────────────────

data class DshSessionSummary(
    val sessionId: String,
    val title: String? = null,
    val cwd: String? = null,
    val workspaceId: String? = null,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val archived: Boolean = false,
    val running: Boolean = false
)

data class DshSessionCreated(
    val sessionId: String,
    val agentPreset: String? = null
)

data class DshPromptImage(
    val mediaType: String,
    val base64Data: String,
    val name: String? = null
)

data class DshModelSelection(
    val provider: String,
    val model: String,
    val reasoningEffort: String? = null
) {
    val compositeId: String get() = "$provider:$model"
}

data class DshModelSpec(
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val displayName: String,
    val contextWindow: Int? = null,
    val maxOutputTokens: Int? = null,
    val reasoningEfforts: List<String> = emptyList(),
    val supportsImages: Boolean = false
) {
    val compositeId: String get() = "$providerId:$modelId"
}

data class DshProviderCatalog(
    val id: String,
    val name: String,
    val available: Boolean = true,
    val models: List<DshModelSpec> = emptyList()
)

data class DshModelCatalog(
    val providers: List<DshProviderCatalog> = emptyList(),
    val defaultSelection: DshModelSelection? = null
)

data class DshApprovalRequest(
    val eventId: String,
    val sessionId: String,
    val callId: String,
    val toolName: String,
    val description: String,
    val rawPayload: JsonObject
)

data class DshUserQuestionRequest(
    val eventId: String,
    val sessionId: String,
    val callId: String,
    val question: String,
    val options: List<String> = emptyList(),
    val rawPayload: JsonObject
)
