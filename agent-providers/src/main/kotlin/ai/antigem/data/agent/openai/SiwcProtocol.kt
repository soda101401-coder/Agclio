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

class SiwcException(val code: String) : Exception("SIWC: " + code)

data class SiwcModel(val slug: String, val displayName: String)
data class SiwcMessage(val role: String, val content: String)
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
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    fun randomValue(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also(random::nextBytes))

    fun challenge(verifier: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    fun authorize(clientId: String, hostId: String, redirect: String, state: String, nonce: String,
        verifier: String): String = (ISSUER + "/api/accounts/authorize").toHttpUrl().newBuilder().apply {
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
            if (!response.isSuccessful) throw SiwcException(errorCode(
                (data?.get("error") as? JsonObject)?.text("code")
                    ?: (data?.get("error") as? JsonPrimitive)?.contentOrNull
                    ?: "http_" + response.code))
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

    fun streamError(response: Response?): String {
        if (response == null) return "stream_interrupted"
        val data = runCatching { Json.parseToJsonElement(response.peekBody(64L * 1024).string()) as? JsonObject }.getOrNull()
        return errorCode((data?.get("error") as? JsonObject)?.text("code") ?: "http_" + response.code)
    }

    fun models(accessToken: String): List<SiwcModel> = parseModels(readJson(Request.Builder()
        .url(RESOURCE + "/models").header("Authorization", "Bearer " + accessToken).build()))

    internal fun parseModels(data: JsonObject): List<SiwcModel> {
        val entries = data["models"] as? JsonArray ?: throw SiwcException("invalid_model_catalog")
        return entries.mapNotNull { value ->
            val model = value as? JsonObject ?: return@mapNotNull null
            if (model.text("visibility") != "list") return@mapNotNull null
            val slug = model.text("slug")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            SiwcModel(slug, model.text("display_name") ?: slug)
        }.distinctBy { it.slug }
    }

    internal fun requestBody(model: String, history: List<SiwcMessage>, instructions: String?): JsonObject =
        buildJsonObject {
            require(model.isNotBlank() && history.isNotEmpty())
            put("model", model)
            put("store", false)
            put("stream", true)
            if (!instructions.isNullOrBlank()) put("instructions", instructions)
            put("input", buildJsonArray {
                history.forEach {
                    require(it.role in setOf("user", "assistant", "developer"))
                    add(buildJsonObject { put("role", it.role); put("content", it.content) })
                }
            })
        }

    fun responseRequest(token: String, model: String, history: List<SiwcMessage>, instructions: String?): Request =
        Request.Builder().url(RESOURCE + "/responses").header("Authorization", "Bearer " + token)
            .header("Accept", "text/event-stream")
            .post(requestBody(model, history, instructions).toString().toRequestBody("application/json".toMediaType()))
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
