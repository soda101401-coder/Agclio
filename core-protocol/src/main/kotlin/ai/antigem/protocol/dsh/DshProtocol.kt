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
import kotlinx.serialization.json.jsonObject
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
 * WebSocket multiplexing, and host-owned `account/` methods OAuth sign-in.
 */
object DshProtocol {
    const val REMOTE_MUX_PATH = "/api/remote.mux"
    const val HOST_EVENTS_ENDPOINT = "\$events"
    const val HOST_EVENTS_RESULT_ENDPOINT = "\$events/result"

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
        val type = root.str("type")
        if (type != null && type != "server-response") {
            throw DshProtocolException("Unexpected RPC envelope type: $type")
        }
        val result = root["result"] as? JsonObject
            ?: throw DshProtocolException("Missing result object in RPC response")
        return if (result.bool("ok") == true) {
            DshRpcOutcome.Ok(result["value"] ?: JsonNull)
        } else {
            val errObj = result["error"] as? JsonObject
            DshRpcOutcome.Error(
                DshRemoteException(
                    code = errObj?.str("code") ?: "remote/error",
                    remoteMessage = errObj?.str("message") ?: "Unknown DSH error",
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
        val type = obj.str("type") ?: throw DshProtocolException("Mux frame missing type")
        val streamId = obj.str("streamId") ?: throw DshProtocolException("Mux frame missing streamId")
        return when (type) {
            "item" -> DshMuxFrame.Item(streamId, obj["value"] ?: JsonNull)
            "end" -> DshMuxFrame.End(streamId)
            "error" -> {
                val err = obj["error"] as? JsonObject
                DshMuxFrame.Error(
                    streamId = streamId,
                    code = err?.str("code") ?: "mux/error",
                    message = err?.str("message") ?: "Mux stream error",
                    details = err?.get("details")
                )
            }
            else -> throw DshProtocolException("Unknown mux frame type: $type")
        }
    }

    /** Parses a `$events` stream item (`ready`, `emit`, `waterfall`, `cancel`). */
    fun decodeHostEvent(element: JsonElement): DshHostEvent {
        val obj = element.jsonObject
        return when (val type = obj.str("type")) {
            "ready" -> DshHostEvent.Ready(
                clientId = obj.str("clientId").orEmpty(),
                hostHome = (obj["host"] as? JsonObject)?.str("home").orEmpty()
            )
            "emit" -> DshHostEvent.Emit(
                name = obj.str("event") ?: obj.str("name").orEmpty(),
                payload = obj["args"] ?: obj["payload"] ?: JsonNull
            )
            "waterfall" -> DshHostEvent.Waterfall(
                eventId = obj.str("eventId").orEmpty(),
                name = obj.str("event") ?: obj.str("name").orEmpty(),
                agentId = obj.str("agentId").orEmpty(),
                payload = obj["request"] ?: obj["payload"] ?: JsonNull
            )
            "cancel" -> DshHostEvent.Cancel(eventId = obj.str("eventId").orEmpty())
            else -> DshHostEvent.Unknown(type = type.orEmpty(), raw = obj)
        }
    }

    /** Decodes an `approval/request` waterfall payload into [DshApprovalRequest]. */
    fun decodeApprovalRequest(eventId: String, agentId: String, payload: JsonObject): DshApprovalRequest {
        val displayReason = (payload["displayReason"] as? JsonObject)?.entries
            ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
            ?.toMap()
            .orEmpty()
        val reason = payload.str("reason")
            ?: payload.str("description")
            ?: payload.str("summary")
            ?: ""
        return DshApprovalRequest(
            eventId = eventId,
            sessionId = agentId.ifBlank { payload.str("sessionId") ?: payload.str("agentId").orEmpty() },
            callId = payload.str("callId").orEmpty(),
            toolName = payload.str("toolName") ?: payload.str("name") ?: "tool",
            description = reason,
            displayReason = displayReason,
            rawPayload = payload
        )
    }

    /** Decodes a `user-questions/request` waterfall payload into [DshUserQuestionRequest]. */
    fun decodeUserQuestionRequest(eventId: String, agentId: String, payload: JsonObject): DshUserQuestionRequest {
        val waitObj = payload["wait"] as? JsonObject
        val waitCallId = waitObj?.str("callId")
        val timed = waitObj?.bool("timed") == true
        val rawQuestions = payload["questions"] as? JsonArray
        val questions = if (rawQuestions != null && rawQuestions.isNotEmpty()) {
            rawQuestions.mapIndexedNotNull { idx, el ->
                val qObj = el as? JsonObject ?: return@mapIndexedNotNull null
                val opts = (qObj["options"] as? JsonArray).orEmpty().mapNotNull { oEl ->
                    when (oEl) {
                        is JsonObject -> {
                            val label = oEl.str("label") ?: oEl.str("value") ?: return@mapNotNull null
                            DshQuestionOption(label = label, description = oEl.str("description"))
                        }
                        is JsonPrimitive -> oEl.contentOrNull?.let { DshQuestionOption(label = it) }
                        else -> null
                    }
                }
                val intentObj = qObj["intent"] as? JsonObject
                val isPlanReview = intentObj?.str("kind") == "plan-review"
                DshUserQuestion(
                    id = qObj.str("id")?.takeIf { it.isNotBlank() } ?: "q-$idx",
                    question = qObj.str("question") ?: qObj.str("prompt") ?: "",
                    detail = qObj.str("detail"),
                    header = qObj.str("header"),
                    options = opts,
                    multiSelect = qObj.bool("multiSelect") == true,
                    isPlanReview = isPlanReview,
                    planApproveLabel = intentObj?.str("approve")
                )
            }
        } else {
            val legacyOpts = (payload["options"] as? JsonArray).orEmpty().mapNotNull { oEl ->
                when (oEl) {
                    is JsonObject -> oEl.str("label")?.let { DshQuestionOption(label = it, description = oEl.str("description")) }
                    is JsonPrimitive -> oEl.contentOrNull?.let { DshQuestionOption(label = it) }
                    else -> null
                }
            }
            val legacyQ = payload.str("question") ?: payload.str("message") ?: ""
            if (legacyQ.isNotBlank() || legacyOpts.isNotEmpty()) {
                listOf(
                    DshUserQuestion(
                        id = payload.str("callId")?.takeIf { it.isNotBlank() } ?: eventId,
                        question = legacyQ,
                        options = legacyOpts,
                        multiSelect = payload.bool("multiSelect") == true
                    )
                )
            } else {
                emptyList()
            }
        }
        val first = questions.firstOrNull()
        return DshUserQuestionRequest(
            eventId = eventId,
            sessionId = agentId.ifBlank { payload.str("sessionId") ?: payload.str("agentId").orEmpty() },
            callId = waitCallId ?: payload.str("callId").orEmpty(),
            question = first?.question ?: payload.str("question") ?: payload.str("message") ?: "",
            options = first?.options?.map { it.label }.orEmpty(),
            questions = questions,
            waitCallId = waitCallId,
            timed = timed,
            rawPayload = payload
        )
    }

    /** Parses `AccountView` from `account/getState`, `account/watch`, `account/startSignIn`, etc. */
    fun decodeAccountView(element: JsonElement): DshAccountView {
        val obj = element.jsonObject
        val status = when (val raw = obj.str("status")) {
            "credential-stored" -> DshAccountStatus.CREDENTIAL_STORED
            "signed-out" -> DshAccountStatus.SIGNED_OUT
            else -> throw DshProtocolException("Unknown account status: $raw")
        }
        val links = (obj["links"] as? JsonObject)?.let { linksObj ->
            val usage = linksObj.str("usageUrl")
            val topUp = linksObj.str("topUpUrl")
            if (usage != null && topUp != null) DshAccountLinks(usageUrl = usage, topUpUrl = topUp) else null
        }

        val attempt = (obj["attempt"] as? JsonObject)?.let { attemptObj ->
            val id = attemptObj.str("id")
            val phase = DshSignInPhase.fromWire(attemptObj.str("phase"))
            if (!id.isNullOrBlank() && phase != null) {
                DshSignInAttempt(
                    id = id,
                    phase = phase,
                    authorizeUrl = attemptObj.str("authorizeUrl"),
                    expiresAtMs = attemptObj.long("expiresAt"),
                    errorCode = DshSignInErrorCode.fromWire(attemptObj.str("errorCode"))
                )
            } else null
        }

        return DshAccountView(status = status, links = links, attempt = attempt)
    }

    fun decodeAccountProfile(element: JsonElement): DshAccountProfile? {
        val obj = readyObject(element) ?: return null
        val value = (obj["value"] as? JsonObject) ?: obj
        fun text(key: String): String? = value.str(key)?.trim()?.takeIf { it.isNotEmpty() }
        return DshAccountProfile(
            id = text("id"),
            name = text("name"),
            contact = text("contact"),
            avatarUrl = text("avatarUrl")
        )
    }

    fun decodeAccountBalance(element: JsonElement): DshAccountBalance? {
        val obj = readyObject(element) ?: return null
        fun parseWallets(el: JsonElement?): List<DshAccountWallet> {
            val arr = el as? JsonArray ?: return emptyList()
            return arr.mapNotNull { item ->
                val map = item as? JsonObject ?: return@mapNotNull null
                val currency = map.str("currency") ?: return@mapNotNull null
                val balance = map.str("balance") ?: return@mapNotNull null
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
        val id = obj.str("sessionId") ?: obj.str("id") ?: return null
        val projections = obj["projections"] as? JsonObject
        val projValues = (projections?.get("values") as? JsonObject) ?: projections
        return DshSessionSummary(
            sessionId = id,
            title = obj.str("title")?.takeIf { it.isNotBlank() }
                ?: projValues?.str("title")?.takeIf { it.isNotBlank() },
            cwd = obj.str("cwd"),
            workspaceId = obj.str("workspaceId"),
            parentSessionId = obj.str("parentSessionId")?.takeIf { it.isNotBlank() },
            origin = obj.str("origin")?.takeIf { it.isNotBlank() },
            createdAtMs = obj.long("createdAt") ?: 0L,
            updatedAtMs = obj.long("updatedAt") ?: obj.long("lastActivityAt") ?: 0L,
            archived = obj.bool("archived") == true,
            running = obj.bool("running") == true
        )
    }

    fun decodeModelCatalog(element: JsonElement): DshModelCatalog {
        val obj = element as? JsonObject ?: return DshModelCatalog()
        val defaultSelection = ((obj["default"] as? JsonObject) ?: (obj["defaultModel"] as? JsonObject))?.let { defaultObj ->
            val provider = defaultObj.str("provider")
            val model = defaultObj.str("model")
            if (!provider.isNullOrBlank() && !model.isNullOrBlank()) {
                DshModelSelection(
                    provider = provider,
                    model = model,
                    reasoningEffort = defaultObj.str("reasoningEffort") ?: defaultObj.str("reasoning_effort")
                )
            } else null
        }

        val rawGroups = (obj["groups"] as? JsonArray) ?: (obj["providers"] as? JsonArray)
        val providers = rawGroups.orEmpty().mapNotNull { pEl ->
            val pObj = pEl as? JsonObject ?: return@mapNotNull null
            val providerId = pObj.str("id") ?: pObj.str("provider") ?: return@mapNotNull null
            val providerName = pObj.str("name") ?: pObj.str("displayName") ?: providerId
            val available = pObj.bool("available") ?: true
            val models = (pObj["models"] as? JsonArray).orEmpty().mapNotNull { mEl ->
                val mObj = mEl as? JsonObject ?: return@mapNotNull null
                val modelId = mObj.str("id") ?: return@mapNotNull null
                val reasoningObj = mObj["reasoning"] as? JsonObject
                val rawEfforts = (reasoningObj?.get("efforts") as? JsonArray)
                    ?: (reasoningObj?.get("levels") as? JsonArray)
                    ?: (mObj["reasoningEfforts"] as? JsonArray)
                    ?: (mObj["reasoning_efforts"] as? JsonArray)
                    ?: (mObj["thinkingLevels"] as? JsonArray)
                    ?: (mObj["effortLevels"] as? JsonArray)
                val parsedEfforts = rawEfforts.orEmpty().mapNotNull { el ->
                    when (el) {
                        is JsonPrimitive -> el.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                        is JsonObject -> (el.str("id") ?: el.str("value") ?: el.str("level"))?.trim()?.takeIf { it.isNotBlank() }
                        else -> null
                    }
                }
                val defaultEffort = reasoningObj?.str("defaultEffort")?.trim()?.takeIf { it.isNotBlank() }
                    ?: reasoningObj?.str("default_effort")?.trim()?.takeIf { it.isNotBlank() }
                val rawInputs = (mObj["inputModalities"] as? JsonArray)
                    ?: (mObj["input_modalities"] as? JsonArray)
                    ?: (mObj["input"] as? JsonArray)
                    ?: ((mObj["capabilities"] as? JsonObject)?.get("inputModalities") as? JsonArray)
                    ?: ((mObj["modalities"] as? JsonObject)?.get("input") as? JsonArray)
                val inputs = rawInputs.orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() }
                val explicitSupportsImages = mObj.bool("supportsImages")
                    ?: mObj.bool("supports_images")
                    ?: mObj.bool("imageInput")
                    ?: mObj.bool("image_input")
                    ?: (mObj["capabilities"] as? JsonObject)?.let { cap ->
                        cap.bool("image") ?: cap.bool("vision") ?: cap.bool("supportsImages")
                    }
                val supportsImages: Boolean? = when {
                    explicitSupportsImages != null -> explicitSupportsImages
                    inputs.isNotEmpty() -> inputs.contains("image")
                    else -> null
                }
                val displayName = (mObj.str("name") ?: mObj.str("displayName") ?: mObj.str("label"))
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: modelId
                DshModelSpec(
                    providerId = providerId,
                    providerName = providerName,
                    modelId = modelId,
                    displayName = displayName,
                    contextWindow = mObj.int("contextWindow") ?: mObj.int("context_window"),
                    maxOutputTokens = mObj.int("maxOutputTokens") ?: mObj.int("max_output_tokens") ?: mObj.int("maxTokens"),
                    reasoningEfforts = parsedEfforts,
                    defaultReasoningEffort = defaultEffort,
                    supportsImages = supportsImages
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

    private fun readyObject(element: JsonElement): JsonObject? {
        val obj = element as? JsonObject ?: return null
        val status = obj.str("status")
        return if (status != null && status != "ready") null else obj
    }

    private fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.bool(key: String): Boolean? = (get(key) as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull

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
    data class Waterfall(val eventId: String, val name: String, val agentId: String = "", val payload: JsonElement) : DshHostEvent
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
    val parentSessionId: String? = null,
    val origin: String? = null,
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
    val defaultReasoningEffort: String? = null,
    val supportsImages: Boolean? = null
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
    val displayReason: Map<String, String> = emptyMap(),
    val rawPayload: JsonObject
) {
    fun describe(locale: String = "zh"): String =
        displayReason[locale]
            ?: displayReason["zh-CN"]
            ?: displayReason["en"]
            ?: description.takeIf { it.isNotBlank() }
            ?: toolName
}

data class DshQuestionOption(
    val label: String,
    val description: String? = null
)

data class DshUserQuestion(
    val id: String,
    val question: String,
    val detail: String? = null,
    val header: String? = null,
    val options: List<DshQuestionOption> = emptyList(),
    val multiSelect: Boolean = false,
    val isPlanReview: Boolean = false,
    val planApproveLabel: String? = null
)

data class DshQuestionAnswer(
    val id: String,
    val selected: List<String> = emptyList(),
    val custom: String? = null
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(id))
        put("selected", buildJsonArray { selected.forEach { add(JsonPrimitive(it)) } })
        custom?.takeIf { it.isNotBlank() }?.let { put("custom", JsonPrimitive(it)) }
    }
}

data class DshUserQuestionRequest(
    val eventId: String,
    val sessionId: String,
    val callId: String,
    val question: String,
    val options: List<String> = emptyList(),
    val questions: List<DshUserQuestion> = emptyList(),
    val waitCallId: String? = null,
    val timed: Boolean = false,
    val rawPayload: JsonObject
)
