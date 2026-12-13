package ai.antigem.data.remote.services

import com.squareup.wire.GrpcClient
import exa.language_server_pb.GetAuthStatusRequest
import exa.language_server_pb.GetUserStatusRequest
import exa.language_server_pb.Metadata
import ai.antigem.data.local.RuntimeBridgeHooks
import ai.antigem.data.local.SharedHttpClient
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
 * Reuses a shared local-only OkHttp connection pool/dispatcher and decouples
 * Hub RPC reachability from account login completeness.
 */
object AgyHubPreviewVerification {
    private val baseClient: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    fun verify(endpoint: String, framedHeader: String, csrf: String, includeAccountIdentity: Boolean = true): RuntimeBridgeHooks.AgyAuthObservation {
        val hub = endpoint.toHttpUrl()
        require(hub.scheme == "http" && hub.host == "127.0.0.1" &&
            hub.username.isEmpty() && hub.password.isEmpty() &&
            hub.encodedPath == "/" && hub.query == null && hub.fragment == null)
        require(Regex("x-ag[0-9a-z]{12}_9qx").matches(framedHeader) && csrf.isNotBlank())
        val transport = baseClient.newBuilder()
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
        val client = GrpcLanguageServerServiceClient(
            GrpcClient.Builder().client(transport).baseUrl(hub.toString().trimEnd('/')).build()
        )
        // If GetAuthStatus RPC responds at all, the Hub RPC transport is READY.
        // Preserve tri-state login: true (signed in), false (signed out), null (auth_result absent/unknown).
        val auth = client.GetAuthStatus().executeBlocking(GetAuthStatusRequest()).auth_result
        val signedIn: Boolean? = auth?.has_valid_auth
        val identity = if (signedIn == true && includeAccountIdentity) {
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
        return RuntimeBridgeHooks.AgyAuthObservation(signedIn, identity)
    }
}
