package ai.antigem.data.remote.services

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.remote.AgyBridgeService
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.withContext
import ai.antigem.data.remote.core.AgyCsrfManager
import ai.antigem.data.remote.core.AgyOkHttpClient
import com.squareup.wire.GrpcClient
import exa.language_server_pb.GrpcLanguageServerServiceClient
import exa.language_server_pb.LanguageServerServiceClient

import com.squareup.wire.GrpcCall
import com.squareup.wire.GrpcException
import com.squareup.wire.GrpcStatus
import com.squareup.wire.GrpcStreamingCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import java.io.IOException

/**
 * Single shared typed entrypoint for Antigravity LanguageServerService gRPC APIs.
 * Connects to the active Hub URL using the shared OkHttpClient connection pool.
 */
val AgyLanguageService: LanguageServerServiceClient
    get() {
        val hub = boundHubEndpoint(AuthPreferences.currentHubUrl.ifBlank { AuthPreferences.DEFAULT_HUB_URL })
        return GrpcLanguageServerServiceClient(
            GrpcClient.Builder().client(AgyOkHttpClient.forHub(hub))
                .baseUrl(hub.toString().trimEnd('/')).build()
        )
    }

private fun boundHubEndpoint(value: String) =
    (if (value.contains("://")) value else "http://$value").trimEnd('/').toHttpUrl()

/** Bound unary RPCs target the selected Hub only, never an ACP process.
 * Bind URL, bridge status token and headers per operation. The remaining compatibility getter also binds its selected endpoint per call.
 */
internal suspend fun <T> withAgyHub(hubUrl: String, block: suspend (LanguageServerServiceClient) -> T): Result<T> =
    withAgyHubTimeout(hubUrl, 25, block = block)

suspend fun <T> withAgyHubAccount(hubUrl: String, block: suspend (LanguageServerServiceClient) -> T): Result<T> =
    withAgyHubTimeout(hubUrl, 25, strictAccount = true, block = block)

private class BoundAgyHub(
    val client: LanguageServerServiceClient,
    val verify: () -> Unit,
    val pool: okhttp3.ConnectionPool,
)

private suspend fun openBoundAgyHub(hubUrl: String, seconds: Long, strictAccount: Boolean): BoundAgyHub {
    val hub = boundHubEndpoint(hubUrl)
    require(hub.username.isEmpty() && hub.password.isEmpty() && hub.query == null && hub.fragment == null)
    val bridge = AuthPreferences.currentBridgeHttpUrl
    val framed = AuthPreferences.currentFramedHeader
    val edge = AuthPreferences.edgeHeader()
    val rustOwned = LocalServerManager.ownsAgyHub()
    val accountRevision = LocalServerManager.agyHubPreviewStatus.value.accountRevision
    val executionRevision = ai.antigem.data.remote.AgyAccounts.executionGeneration
    val rust = if (rustOwned) LocalServerManager.currentAgyHubRpcBinding()
        ?: error("Rust Hub RPC not verified") else null
    fun verify() {
        if (strictAccount) check(accountRevision == LocalServerManager.agyHubPreviewStatus.value.accountRevision &&
            executionRevision == ai.antigem.data.remote.AgyAccounts.executionGeneration) { "Hub account changed" }
        check(LocalServerManager.ownsAgyHub() == rustOwned &&
            (rust == null || LocalServerManager.isCurrentAgyHubRpcBinding(rust))) { "Hub ownership changed" }
        check(boundHubEndpoint(AuthPreferences.currentHubUrl) == hub &&
            AuthPreferences.currentBridgeHttpUrl == bridge &&
            AuthPreferences.currentFramedHeader == framed &&
            AuthPreferences.edgeHeader() == edge) { "Hub 连接已改变，请重新读取。" }
    }
    verify()
    val token = rust?.csrf ?: AgyBridgeService.instance.fetchServerStatus(bridge)
        ?.csrfToken?.takeIf { it.isNotBlank() } ?: error("无法确认当前 Hub 的认证状态。")
    verify()
    val builder = AgyOkHttpClient.client.newBuilder()
        .protocols(if (hub.isHttps) listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
            else listOf(Protocol.H2_PRIOR_KNOWLEDGE))
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(seconds, TimeUnit.SECONDS)
    if (rustOwned) builder.proxy(java.net.Proxy.NO_PROXY)
    val pool = okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS)
    builder.connectionPool(pool)
    builder.interceptors().clear()
    builder.addInterceptor { chain ->
        // OkHttp interceptors report transport failures as IOException, not unchecked
        // exceptions on its worker threads.
        fun verifyTransport() {
            try { verify() } catch (failure: Exception) { throw IOException("Hub binding changed", failure) }
        }
        verifyTransport()
        val request = chain.request()
        if (request.url.scheme != hub.scheme || request.url.host != hub.host ||
            request.url.port != hub.port) throw IOException("Hub RPC 目标不一致。")
        val bound = request.newBuilder().header("User-Agent", "antiGem-Android-Native")
            .header("X-Grpc-Web", "1").header(framed, token)
        edge?.let { (name, value) -> bound.header(name, value) }
        val response = chain.proceed(bound.build())
        try {
            verifyTransport()
            response
        } catch (failure: IOException) {
            response.close()
            throw failure
        }
    }
    val transport = builder.build()
    val client = GrpcLanguageServerServiceClient(GrpcClient.Builder().client(transport)
        .baseUrl(hub.toString().trimEnd('/')).build())
    return BoundAgyHub(client, ::verify, pool)
}

internal suspend fun <T> withAgyHubTimeout(hubUrl: String, seconds: Long,
    strictAccount: Boolean = false,
    block: suspend (LanguageServerServiceClient) -> T): Result<T> = withContext(Dispatchers.IO) {
    try {
        val bound = openBoundAgyHub(hubUrl, seconds, strictAccount)
        try {
            val result = block(bound.client)
            bound.verify()
            Result.success(result)
        } finally { bound.pool.evictAll() }
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (failure: Exception) { Result.failure(IllegalStateException("Hub 请求未获确认。", failure)) }
}

/** Read one native stream frame inside an already bound unary transaction.
 * The caller owns the binding and verifies it before any subsequent RPC. */
internal suspend fun <Req : Any, Resp : Any> GrpcStreamingCall<Req, Resp>.firstHubFrame(
    request: Req, timeoutMs: Long = 5000L,
): Resp? = kotlinx.coroutines.coroutineScope {
    val (requests, responses) = executeIn(this)
    try {
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            requests.send(request)
            requests.close()
            val result = responses.receiveCatching()
            result.exceptionOrNull()?.let { throw it }
            result.getOrNull()
        }
    } finally {
        requests.close()
        responses.cancel()
    }
}

/** A scoped server-stream. No automatic replay or reconnection; changes to
 * endpoint, account, or host generation cancel an otherwise idle stream. */
internal fun <Req : Any, Resp : Any> boundAgyHubStream(
    hubUrl: String, request: Req,
    onBinding: ((() -> Unit) -> Unit)? = null,
    open: (LanguageServerServiceClient) -> GrpcStreamingCall<Req, Resp>,
): Flow<Resp> = kotlinx.coroutines.flow.channelFlow {
    val bound = openBoundAgyHub(hubUrl, 0, strictAccount = true)
    try {
        bound.verify()
        onBinding?.invoke(bound.verify)
        val (requests, responses) = open(bound.client).executeIn(this)
        val guard = launch {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                kotlinx.coroutines.delay(500)
                bound.verify()
            }
        }
        try {
            requests.send(request)
            requests.close()
            for (response in responses) {
                bound.verify()
                send(response)
            }
        } finally {
            guard.cancel()
            requests.close()
            responses.cancel()
        }
    } finally { bound.pool.evictAll() }
}.buffer(0).flowOn(Dispatchers.IO)

/**
 * Domain error model for AGY Language Server gRPC calls.
 */
sealed class AgyRpcError(override val message: String, override val cause: Throwable? = null) : Exception(message, cause) {
    data class DaemonOffline(
        override val message: String = "AGY Hub is offline or unreachable.",
        override val cause: Throwable? = null
    ) : AgyRpcError(message, cause)

    data class Unauthenticated(
        override val message: String = "Session unauthenticated or CSRF validation failed."
    ) : AgyRpcError(message)

    data class ServerError(
        val status: GrpcStatus,
        override val message: String
    ) : AgyRpcError(message)

    data class Unknown(
        override val message: String,
        override val cause: Throwable? = null
    ) : AgyRpcError(message, cause)
}

/**
 * Executes a unary gRPC call safely, mapping network/gRPC failures into AgyRpcError.
 * Automatically handles CSRF expiry by invalidating and refreshing the cached token without retrying the request.
 */
suspend fun <Req : Any, Resp : Any> GrpcCall<Req, Resp>.executeSafely(
    request: Req
): Result<Resp> {
    // the token this call goes out with: a rejection only drops the cached token if it is still this one
    val tokenAtStart = AgyCsrfManager.instance.token
    return try {
    val res = execute(request)
    Result.success(res)
} catch (e: CancellationException) {
    android.util.Log.w("AGY_RPC", "⚠️ [AgyLanguageService.executeSafely] RPC Cancelled: ${e.message}")
    throw e
} catch (e: GrpcException) {
    android.util.Log.e("AGY_RPC", "❌ [AgyLanguageService.executeSafely] GrpcException: status=${e.grpcStatus}, msg=${e.grpcMessage}", e)
    val isCsrfError = e.grpcStatus == GrpcStatus.UNAUTHENTICATED || e.grpcMessage?.contains("CSRF", ignoreCase = true) == true
    if (isCsrfError) {
        val hubUrl = AuthPreferences.currentHubUrl
        android.util.Log.w("AGY_RPC", "🔄 [AgyLanguageService.executeSafely] CSRF error detected on RPC. Invalidating token...")
        AgyCsrfManager.instance.notifyCsrfExpired(hubUrl, "executeSafely", usedToken = tokenAtStart)
    }
    val err = when {
        isCsrfError || e.grpcStatus == GrpcStatus.UNAUTHENTICATED -> AgyRpcError.Unauthenticated(e.grpcMessage ?: "Session unauthenticated or CSRF validation failed.")
        e.grpcStatus == GrpcStatus.UNAVAILABLE -> AgyRpcError.DaemonOffline("AGY Hub is offline or unreachable.", e)
        else -> AgyRpcError.ServerError(e.grpcStatus, e.grpcMessage ?: e.message ?: "gRPC 错误")
    }
    Result.failure(err)
} catch (e: IOException) {
    android.util.Log.e("AGY_RPC", "❌ [AgyLanguageService.executeSafely] IOException: ${e.message}", e)
    Result.failure(AgyRpcError.DaemonOffline("Failed to connect to AGY Hub: ${e.message}", e))
} catch (e: Throwable) {
    android.util.Log.e("AGY_RPC", "❌ [AgyLanguageService.executeSafely] Throwable: ${e.message}", e)
    Result.failure(AgyRpcError.Unknown(e.message ?: "未知错误", e))
}
}

/**
 * Executes a server-streaming gRPC call as a Kotlin Flow with automatic error mapping.
 * On CSRF / UNAUTHENTICATED error, invalidates CSRF token cache so immediate stream reconnects succeed.
 */
fun <Req : Any, Resp : Any> GrpcStreamingCall<Req, Resp>.asFlowSafely(
    request: Req
): Flow<Resp> = callbackFlow {
    val tokenAtStart = AgyCsrfManager.instance.token
    val (requestChannel, responseChannel) = executeIn(this)
    try {
        requestChannel.send(request)
        requestChannel.close()

        for (message in responseChannel) {
            send(message)
        }
        channel.close()
    } catch (e: CancellationException) {
        android.util.Log.d("CHAT_OPEN_DEBUG", "⚠️ [AgyLanguageService.asFlowSafely] Stream cancelled: ${e.message}")
        throw e
    } catch (e: GrpcException) {
        android.util.Log.e("CHAT_OPEN_DEBUG", "❌ [AgyLanguageService.asFlowSafely] GrpcException: status=${e.grpcStatus}, msg=${e.grpcMessage}", e)
        val isCsrfError = e.grpcStatus == GrpcStatus.UNAUTHENTICATED || e.grpcMessage?.contains("CSRF", ignoreCase = true) == true
        if (isCsrfError) {
            val hubUrl = AuthPreferences.currentHubUrl
            android.util.Log.w("CHAT_OPEN_DEBUG", "🔄 [AgyLanguageService.asFlowSafely] CSRF error on stream. Invalidating CSRF cache for $hubUrl...")
            AgyCsrfManager.instance.notifyCsrfExpired(hubUrl, "asFlowSafely", usedToken = tokenAtStart)
        }
        val err = when (e.grpcStatus) {
            GrpcStatus.UNAUTHENTICATED -> AgyRpcError.Unauthenticated(e.grpcMessage ?: "Unauthenticated")
            GrpcStatus.UNAVAILABLE -> AgyRpcError.DaemonOffline("AGY Hub is offline or unreachable.", e)
            else -> AgyRpcError.ServerError(e.grpcStatus, e.grpcMessage ?: e.message ?: "流错误")
        }
        channel.close(err)
    } catch (e: IOException) {
        android.util.Log.e("CHAT_OPEN_DEBUG", "❌ [AgyLanguageService.asFlowSafely] IOException: ${e.message}", e)
        channel.close(AgyRpcError.DaemonOffline("Stream connection broken: ${e.message}", e))
    } catch (e: Throwable) {
        android.util.Log.e("CHAT_OPEN_DEBUG", "❌ [AgyLanguageService.asFlowSafely] Throwable: ${e.message}", e)
        channel.close(AgyRpcError.Unknown(e.message ?: "流错误", e))
    } finally {
        responseChannel.cancel()
        requestChannel.close()
    }

    awaitClose {
        android.util.Log.d("CHAT_OPEN_DEBUG", "🔒 [AgyLanguageService.asFlowSafely] awaitClose invoked, cancelling channel.")
        responseChannel.cancel()
        requestChannel.close()
        cancel()
    }
}.flowOn(Dispatchers.IO)


