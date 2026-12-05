package ai.antigem.data.agent.openai

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.SignedJWT
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

class SiwcException(
    val code: String,
    val httpStatus: Int? = null,
    val parameter: String? = null,
    val requestId: String? = null,
    val admissionDetail: Boolean = false,
    val detailMessage: String? = null
) : Exception("SIWC: " + code) {
    // Display diagnostics to the signed-in user; keep arbitrary admission text out of Exception.message.
    val diagnostic: String get() = buildString {
        append(code)
        httpStatus?.let { append(" · HTTP ").append(it) }
        parameter?.let { append(" · ").append(it) }
        requestId?.let { append(" · request ").append(it) }
        if (admissionDetail) append(" · admission")
        detailMessage?.let { append(" · ").append(it) }
        if (code == "subscription_sharing_usage_limit_exceeded") append(" · Check ChatGPT Settings → Usage")
    }
}

data class SiwcModel(val slug: String, val displayName: String,
    val reasoningEfforts: List<String> = emptyList(), val supportsImages: Boolean? = null,
    val supportsReasoningSummary: Boolean = false)
@kotlinx.serialization.Serializable
data class SiwcMessage(val role: String, val content: String,
    val attachments: List<ai.antigem.domain.model.ChatAttachment> = emptyList(),
    internal val responseItems: List<JsonObject> = emptyList()) {
    override fun toString() = "SiwcMessage(redacted)"
}
data class SiwcReasoning(val effort: String? = null, val summary: Boolean = false)

object SiwcInputLimits {
    // Local memory and HTTP history replay budget, not a claimed service-side limit.
    const val MAX_ATTACHMENT_BYTES = 8 * 1024 * 1024
    const val MAX_HISTORY_ATTACHMENT_BYTES = 16L * 1024 * 1024
    const val MAX_ATTACHMENTS_PER_TURN = 8
    val imageTypes = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    val documentTypes = mapOf(
        "pdf" to "application/pdf", "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "txt" to "text/plain", "md" to "text/markdown", "csv" to "text/csv",
        "json" to "application/json", "xml" to "application/xml", "html" to "text/html",
        "py" to "text/x-python", "js" to "text/javascript", "kt" to "text/plain",
        "java" to "text/plain", "rs" to "text/plain", "go" to "text/plain", "ts" to "text/plain")
    fun documentMime(name: String) = documentTypes[name.substringAfterLast('.', "").lowercase()]
}

data class SiwcIdentity(val subject: String, val email: String?)

internal object SiwcProtocol {
    const val ISSUER = "https://auth.openai.com"
    const val RESOURCE = "https://api.openai.com/v1"
    const val DYNAMIC_CLIENT = "dynamic_agent_client"
    const val SCOPES = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
    const val CALLBACK_PATH = "/auth/callback"
    private val random = SecureRandom()

    val http = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    fun randomValue(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also(random::nextBytes))

    fun challenge(verifier: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    fun authorize(clientId: String, hostId: String, redirect: String, state: String, nonce: String,
        verifier: String, requestConsent: Boolean = false): String = (ISSUER + "/api/accounts/authorize").toHttpUrl().newBuilder().apply {
        addQueryParameter("client_id", clientId)
        if (clientId == DYNAMIC_CLIENT) addQueryParameter("agent_name_hint", "Agclio")
        addQueryParameter("ext_agent_host_id", hostId)
        addQueryParameter("response_type", "code")
        addQueryParameter("redirect_uri", redirect)
        addQueryParameter("scope", SCOPES)
        addQueryParameter("resource", RESOURCE)
        addQueryParameter("state", state)
        addQueryParameter("nonce", nonce)
        addQueryParameter("code_challenge_method", "S256")
        if (requestConsent) addQueryParameter("prompt", "consent")
        addQueryParameter("code_challenge", challenge(verifier))
    }.build().toString()

    fun issuedClient(value: String?): Boolean =
        value != null && value != DYNAMIC_CLIENT && value.matches(Regex("[A-Za-z0-9_-]{1,256}"))

    fun errorCode(value: String?): String =
        value?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,96}")) } ?: "request_failed"

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun readJson(request: Request): JsonObject {
        http.newCall(request).execute().use { response ->
            val body = response.body ?: throw SiwcException("empty_response")
            val source = body.source()
            if (source.request(4L * 1024 * 1024 + 1)) throw SiwcException("response_too_large")
            val data = runCatching { Json.parseToJsonElement(source.readUtf8()) as? JsonObject }.getOrNull()
            if (!response.isSuccessful) throw httpError(response, data)
            return data ?: throw SiwcException("invalid_response")
        }
    }

    fun token(fields: Map<String, String>): JsonObject {
        val form = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        return readJson(Request.Builder().url(ISSUER + "/api/accounts/oauth/token").post(form).build())
    }

    fun validateIdentity(raw: String, clientId: String, nonce: String?): SiwcIdentity {
        val jwks = readJson(Request.Builder().url(ISSUER + "/.well-known/jwks.json").build())
        return validateIdentity(raw, clientId, nonce, JWKSet.parse(jwks.toString()), System.currentTimeMillis())
    }

    internal fun validateIdentity(raw: String, clientId: String, nonce: String?, keys: JWKSet,
        now: Long): SiwcIdentity {
        val jwt = SignedJWT.parse(raw)
        require(jwt.header.algorithm == JWSAlgorithm.RS256 && !jwt.header.keyID.isNullOrBlank())
        val key = keys.getKeyByKeyId(jwt.header.keyID) as? RSAKey ?: throw SiwcException("unknown_signing_key")
        require(!key.isPrivate && (key.algorithm == null || key.algorithm == JWSAlgorithm.RS256))
        require(jwt.verify(RSASSAVerifier(key.toRSAPublicKey()))) { "Invalid ID token signature" }
        val claims = jwt.jwtClaimsSet
        require(claims.issuer == ISSUER && clientId in claims.audience)
        if (claims.audience.size > 1 || claims.getStringClaim("azp") != null)
            require(claims.getStringClaim("azp") == clientId)
        require(claims.expirationTime?.time?.let { it > now } == true)
        require(claims.issueTime?.time?.let { it <= now + 60_000 } == true)
        require(claims.notBeforeTime?.time?.let { it <= now + 60_000 } != false)
        if (nonce != null) require(claims.getStringClaim("nonce") == nonce)
        val subject = claims.subject?.takeIf { it.isNotBlank() } ?: throw SiwcException("invalid_identity")
        return SiwcIdentity(subject, claims.getStringClaim("email"))
    }

    fun revoke(clientId: String, refreshToken: String): Boolean {
        val config = readJson(Request.Builder().url(ISSUER + "/.well-known/openid-configuration").build())
        val url = config.text("revocation_endpoint")?.toHttpUrl() ?: return false
        check(url.scheme == "https" && url.host == "auth.openai.com" && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        val body = FormBody.Builder().add("client_id", clientId).add("token", refreshToken)
            .add("token_type_hint", "refresh_token").build()
        return http.newCall(Request.Builder().url(url).post(body).build()).execute().use { it.code == 200 }
    }

    private fun diagnosticIdentifier(value: String?): String? =
        value?.takeIf { it.matches(Regex("[A-Za-z0-9_.:\\[\\]-]{1,160}")) }

    internal fun terminalRefreshError(code: String): Boolean = code in setOf(
        "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
        "refresh_token_invalidated", "refresh_token_reused"
    )

    internal fun httpError(response: Response, data: JsonObject?): SiwcException {
        val error = data?.get("error") as? JsonObject
        return SiwcException(
            errorCode(error?.text("code") ?: (data?.get("error") as? JsonPrimitive)?.contentOrNull
                ?: "http_" + response.code),
            response.code,
            diagnosticIdentifier(error?.text("param")),
            diagnosticIdentifier(response.header("x-request-id")),
            data?.containsKey("detail") == true,
            data?.text("detail")?.take(240)?.map { if (it.isISOControl()) ' ' else it }?.joinToString("")
        )
    }

    fun streamError(response: Response?): SiwcException {
        if (response == null) return SiwcException("stream_interrupted")
        val data = runCatching { Json.parseToJsonElement(response.peekBody(64L * 1024).string()) as? JsonObject }.getOrNull()
        return httpError(response, data)
    }

    internal fun eventError(event: JsonObject, type: String?, requestId: String?): SiwcException {
        val response = event["response"] as? JsonObject
        val error = response?.get("error") as? JsonObject ?: event["error"] as? JsonObject
        val incomplete = response?.get("incomplete_details") as? JsonObject
        return SiwcException(
            errorCode(error?.text("code") ?: event.text("code") ?: incomplete?.text("reason") ?: event.text("type") ?: type),
            parameter = diagnosticIdentifier(error?.text("param") ?: event.text("param")),
            requestId = diagnosticIdentifier(requestId)
        )
    }

    fun models(accessToken: String): List<SiwcModel> = parseModels(readJson(Request.Builder()
        .url(RESOURCE + "/models").header("Authorization", "Bearer " + accessToken).build()))

    private fun validEffort(value: String): Boolean = value.matches(Regex("[A-Za-z0-9_-]{1,64}"))

    internal fun parseModels(data: JsonObject): List<SiwcModel> {
        val entries = data["models"] as? JsonArray ?: throw SiwcException("invalid_model_catalog")
        return entries.mapNotNull { value ->
            val model = value as? JsonObject ?: return@mapNotNull null
            if (model.text("visibility") != "list") return@mapNotNull null
            val slug = model.text("slug")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val efforts = (model["supported_reasoning_efforts"] as? JsonArray).orEmpty().mapNotNull {
                when (it) {
                    is JsonObject -> it.text("effort") ?: it.text("reasoning_effort")
                    is JsonPrimitive -> it.contentOrNull
                    else -> null
                }
            }.filter(::validEffort).distinct()
            val modalities = model["input_modalities"] as? JsonArray
            val vision = (model["supports_images"] as? JsonPrimitive)?.booleanOrNull
                ?: modalities?.any { (it as? JsonPrimitive)?.contentOrNull == "image" }
            val summary = (model["supports_reasoning_summaries"] as? JsonPrimitive)?.booleanOrNull == true
            SiwcModel(slug, model.text("display_name") ?: slug, efforts, vision, summary)
        }.distinctBy { it.slug }
    }

    internal fun requestBody(model: String, history: List<SiwcMessage>, instructions: String?,
        reasoning: SiwcReasoning? = null, toolNamespaces: List<JsonObject> = emptyList()): JsonObject =
        buildJsonObject {
            require(model.isNotBlank() && history.isNotEmpty())
            put("model", model)
            put("store", false)
            put("stream", true)
            if (!instructions.isNullOrBlank()) put("instructions", instructions)
            val allAttachments = history.flatMap { it.attachments }
            require(allAttachments.sumOf { it.size } <= SiwcInputLimits.MAX_HISTORY_ATTACHMENT_BYTES)
            // No stored response IDs or hosted tools. Only explicitly enabled function namespaces.
            if (toolNamespaces.isNotEmpty()) {
                put("tools", JsonArray(toolNamespaces))
                if (toolNamespaces.any { it.text("type") == "namespace" })
                    put("include", JsonArray(listOf(JsonPrimitive("reasoning.encrypted_content"))))
            }
            reasoning?.takeIf { it.effort != null || it.summary }?.let { options ->
                put("reasoning", buildJsonObject {
                    options.effort?.let { effort ->
                        require(validEffort(effort))
                        put("effort", effort)
                    }
                    if (options.summary) put("summary", "auto")
                })
            }
            put("input", buildJsonArray {
                history.forEach { message ->
                    if (message.responseItems.isNotEmpty()) {
                        require(message.role == "assistant" && message.attachments.isEmpty())
                        message.responseItems.forEach { add(it) }
                        return@forEach
                    }
                    require(message.role in setOf("user", "assistant", "developer"))
                    require(message.attachments.isEmpty() || message.role == "user")
                    add(buildJsonObject {
                        put("role", message.role)
                        if (message.attachments.isEmpty()) put("content", message.content)
                        else put("content", buildJsonArray {
                            if (message.content.isNotBlank()) add(buildJsonObject {
                                put("type", "input_text"); put("text", message.content)
                            })
                            require(message.attachments.size <= SiwcInputLimits.MAX_ATTACHMENTS_PER_TURN)
                            message.attachments.forEach { attachment ->
                                val mime = attachment.mimeType ?: throw SiwcException("unsupported_attachment")
                                val bytes = attachment.base64 ?: throw SiwcException("missing_attachment_data")
                                require(attachment.size in 1L..SiwcInputLimits.MAX_ATTACHMENT_BYTES.toLong())
                                require(bytes.length.toLong() <= ((SiwcInputLimits.MAX_ATTACHMENT_BYTES + 2L) / 3L) * 4L)
                                val data = "data:$mime;base64,$bytes"
                                if (attachment.isImage) {
                                    require(mime in SiwcInputLimits.imageTypes)
                                    add(buildJsonObject {
                                        put("type", "input_image"); put("image_url", data); put("detail", "auto")
                                    })
                                } else {
                                    require(mime == SiwcInputLimits.documentMime(attachment.name))
                                    add(buildJsonObject {
                                        put("type", "input_file"); put("filename", attachment.name); put("file_data", data)
                                    })
                                }
                            }
                        })
                    })
                }
            })
        }

    fun responseRequest(token: String, model: String, history: List<SiwcMessage>, instructions: String?,
        reasoning: SiwcReasoning? = null, toolNamespaces: List<JsonObject> = emptyList()): Request =
        Request.Builder().url(RESOURCE + "/responses").header("Authorization", "Bearer " + token)
            .header("Accept", "text/event-stream")
            .post(requestBody(model, history, instructions, reasoning, toolNamespaces).toString().toRequestBody("application/json".toMediaType()))
            .build()

    // The managed Codex launcher must use these arguments and restart the process on token renewal.
    // No credential is written to a CLI config file or put in command-line arguments.
    val codexArgs = listOf(
        "app-server", "--listen", "stdio://",
        "-c", "model_provider=\"openai_chatgpt_plan\"",
        "-c", "model_providers.openai_chatgpt_plan.name=\"ChatGPT plan\"",
        "-c", "model_providers.openai_chatgpt_plan.base_url=\"https://api.openai.com/v1\"",
        "-c", "model_providers.openai_chatgpt_plan.env_key=\"ACCESS_TOKEN\"",
        "-c", "model_providers.openai_chatgpt_plan.wire_api=\"responses\"",
        "-c", "model_providers.openai_chatgpt_plan.requires_openai_auth=false",
        "-c", "model_providers.openai_chatgpt_plan.supports_websockets=false"
    )
}
