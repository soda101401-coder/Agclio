package ai.antigem.data.remote.core

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.LocalServerManager
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Shared singleton OkHttpClient provider for gRPC-Web and Wire transport.
 * Configured with high multiplexing dispatcher, connection pooling, timeouts, and dynamic CSRF token evaluation.
 */
object AgyOkHttpClient {
    // how long a request waits for the hub's CSRF token when the hub is starting / just came up
    private const val CSRF_WAIT_MS = 10_000L

    // Compatibility callers select their current endpoint at call creation;
    // the base client retains shared resources, not the initial URL/protocol.
    fun forHub(hub: HttpUrl): OkHttpClient {
        val bridge = AuthPreferences.currentBridgeHttpUrl
        val framed = AuthPreferences.currentFramedHeader
        val edge = AuthPreferences.edgeHeader()
        val rustOwned = LocalServerManager.ownsAgyHub()
        val rpc = LocalServerManager.currentAgyHubRpcBinding()
        fun verify() {
            val selected = AuthPreferences.currentHubUrl.ifBlank { AuthPreferences.DEFAULT_HUB_URL }
            val normalized = (if (selected.contains("://")) selected else "http://$selected").trimEnd('/').toHttpUrl()
            if (hub != normalized || bridge != AuthPreferences.currentBridgeHttpUrl ||
                framed != AuthPreferences.currentFramedHeader || edge != AuthPreferences.edgeHeader() ||
                rustOwned != LocalServerManager.ownsAgyHub() ||
                (rustOwned && (rpc == null || !LocalServerManager.isCurrentAgyHubRpcBinding(rpc)))) {
                throw IOException("Hub connection changed")
            }
        }
        val builder = client.newBuilder()
            .protocols(if (hub.isHttps) listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1)
                else listOf(okhttp3.Protocol.H2_PRIOR_KNOWLEDGE))
        if (rustOwned) builder.proxy(java.net.Proxy.NO_PROXY)
        builder.interceptors().add(0, Interceptor { chain ->
            verify()
            val target = chain.request().url
            if (target.scheme != hub.scheme || target.host != hub.host || target.port != hub.port)
                throw IOException("Hub endpoint changed")
            val response = chain.proceed(chain.request())
            try { verify(); response } catch (failure: Exception) { response.close(); throw failure }
        })
        return builder.build()
    }

    val client: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 256
            maxRequestsPerHost = 256
        }
        val connectionPool = ConnectionPool(32, 5, TimeUnit.MINUTES)

        // A hub on this phone (or an http:// address) speaks HTTP/2 without TLS ("prior knowledge"). A hub behind
        // nginx/Apache on https:// negotiates HTTP/2 through TLS (ALPN) like any web server, so it needs the
        // normal protocol list. OkHttp does not allow mixing the two.
        val hubUrl0 = AuthPreferences.currentHubUrl
        val hubIsTls = hubUrl0.startsWith("https://", ignoreCase = true)
        val hubIsRemote = !AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(hubUrl0))

        val builder = OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(connectionPool)
            .protocols(
                if (hubIsTls) listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1)
                else listOf(okhttp3.Protocol.H2_PRIOR_KNOWLEDGE)
            )
            // keeps the long gRPC streams alive across NATs, proxies and mobile networks
            .pingInterval(if (hubIsRemote) 25 else 0, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // Indefinite read timeout for streaming
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false)

        builder.addInterceptor { chain ->
                val hubUrl = AuthPreferences.currentHubUrl
                if (LocalServerManager.ownsAgyHub()) {
                    val rpc = LocalServerManager.currentAgyHubRpcBinding()
                        ?: throw java.io.IOException("Rust Hub RPC not verified")
                    val request = chain.request()
                    if (request.url.scheme != "http" || request.url.host !in setOf("127.0.0.1", "localhost") ||
                        request.url.port != rpc.port || !LocalServerManager.isCurrentAgyHubRpcBinding(rpc)) {
                        throw java.io.IOException("Rust Hub binding changed")
                    }
                    val response = chain.proceed(request.newBuilder()
                        .header("User-Agent", "antiGem-Android-Native").header("X-Grpc-Web", "1")
                        .header(rpc.framedHeader, rpc.csrf).build())
                    if (!LocalServerManager.isCurrentAgyHubRpcBinding(rpc)) {
                        response.close()
                        throw java.io.IOException("Rust Hub binding changed")
                    }
                    return@addInterceptor response
                }
                var token = AgyCsrfManager.instance.token
                if (token.isBlank()) {
                    try {
                        val status = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                            ai.antigem.data.remote.AgyBridgeService.instance.fetchServerStatus(AuthPreferences.currentBridgeHttpUrl)
                        }
                        if (!status?.csrfToken.isNullOrBlank()) {
                            token = status.csrfToken
                        }
                    } catch (_: Exception) {}
                }
                if (token.isBlank()) {
                    // App launch: the hub is (nearly) up but its token has not arrived yet. Sending without it is
                    // always rejected (the CSRF errors shown at launch), so wait a moment for it instead. Not when
                    // the hub is down or failed: then the request fails right away as before.
                    val hubState = ai.antigem.data.remote.AgyBridgeService.instance.hubStatus.value.status
                    if (hubState == "starting" || hubState == "online" || hubState == "idle") {
                        token = try {
                            kotlinx.coroutines.runBlocking { AgyCsrfManager.instance.awaitToken(CSRF_WAIT_MS) }
                        } catch (_: Exception) { "" }
                    }
                }

                val requestBuilder = chain.request().newBuilder()
                    .header("User-Agent", "antiGem-Android-Native")
                    .header("X-Grpc-Web", "1")
                    .header(AuthPreferences.currentFramedHeader, token.ifBlank { "true" })
                AuthPreferences.edgeHeader()?.let { (n, v) -> requestBuilder.header(n, v) }
                val request = requestBuilder.build()

                val response = chain.proceed(request)

                // Check for CSRF expiry (HTTP 401/403 or gRPC status 16 UNAUTHENTICATED)
                val isCsrfError = response.code == 401 || response.code == 403 || response.header("grpc-status") == "16"
                if (isCsrfError) {
                    AgyCsrfManager.instance.notifyCsrfExpired(hubUrl, chain.request().url.encodedPath, usedToken = token)
                }

                response
            }
            .build()
    }
}
