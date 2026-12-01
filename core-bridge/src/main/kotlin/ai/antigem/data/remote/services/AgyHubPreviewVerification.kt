package ai.antigem.data.remote.services

import com.squareup.wire.GrpcClient
import exa.language_server_pb.GetAuthStatusRequest
import exa.language_server_pb.GetUserStatusRequest
import exa.language_server_pb.Metadata
import ai.antigem.data.local.RuntimeBridgeHooks
import java.security.MessageDigest
import java.util.Locale
import exa.language_server_pb.GrpcLanguageServerServiceClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Native read-only readiness probe for the explicitly selected Rust Hub.
 * Uses the same generated Wire service and transport headers as Hub RPCs,
 * but a fresh local-only connection and no shared CSRF or account cache.
 * A successful logged-out response is ready; a missing AuthResult is unknown.
 */
object AgyHubPreviewVerification {
    fun verify(endpoint: String, framedHeader: String, csrf: String, includeAccountIdentity: Boolean = true): RuntimeBridgeHooks.AgyAuthObservation? {
        val hub = endpoint.toHttpUrl()
        require(hub.scheme == "http" && hub.host == "127.0.0.1" &&
            hub.username.isEmpty() && hub.password.isEmpty() &&
            hub.encodedPath == "/" && hub.query == null && hub.fragment == null)
        require(Regex("x-ag[0-9a-z]{12}_9qx").matches(framedHeader) && csrf.isNotBlank())
        val transport = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE))
            .followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(5, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request()
                check(request.url.scheme == hub.scheme && request.url.host == hub.host &&
                    request.url.port == hub.port)
                chain.proceed(request.newBuilder()
                    .header("User-Agent", "antiGem-Android-Native")
                    .header("X-Grpc-Web", "1")
                    .header(framedHeader, csrf)
                    .build())
            }.build()
        return try {
            val client = GrpcLanguageServerServiceClient(
                GrpcClient.Builder().client(transport).baseUrl(hub.toString().trimEnd('/')).build()
            )
            val auth = client.GetAuthStatus().executeBlocking(GetAuthStatusRequest()).auth_result ?: return null
            val identity = if (auth.has_valid_auth && includeAccountIdentity) {
                // Current account identity must come from the same native Hub,
                // not an ambient login file or selected UI account.
                runCatching {
                    val email = client.GetUserStatus().executeBlocking(GetUserStatusRequest(metadata = Metadata()))
                        .user_status?.email?.trim()?.lowercase(Locale.ROOT)
                        ?.takeIf { it.isNotBlank() && it != "null" }
                    email?.let { value ->
                        MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
                            .joinToString("") { "%02x".format(it.toInt() and 255) }
                    }
                }.getOrNull()
            } else null
            RuntimeBridgeHooks.AgyAuthObservation(auth.has_valid_auth, identity)
        } finally {
            transport.connectionPool.evictAll()
            transport.dispatcher.executorService.shutdown()
        }
    }
}
