package ai.antigem.data.remote.services

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.remote.AgyBridgeService
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.withContext
import ai.antigem.data.remote.core.AgyOkHttpClient
import com.squareup.wire.GrpcClient
import exa.language_server_pb.GrpcLanguageServerServiceClient
import exa.language_server_pb.LanguageServerServiceClient
import org.json.JSONObject
import java.util.Base64

import com.squareup.wire.GrpcStreamingCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flowOn
import java.io.IOException

private fun boundHubEndpoint(value: String) =
    (if (value.contains("://")) value else "http://$value").trimEnd('/').toHttpUrl()

/** Bound unary RPCs target the selected Hub only, never an ACP process.
 * Bind URL, bridge status token and headers per operation.
 */
internal suspend fun <T> withAgyHub(hubUrl: String, block: suspend (LanguageServerServiceClient) -> T): Result<T> =
    withAgyHubTimeout(hubUrl, 25, block = block)

suspend fun <T> withAgyHubAccount(hubUrl: String, block: suspend (LanguageServerServiceClient) -> T): Result<T> =
    withAgyHubTimeout(hubUrl, 25, strictAccount = true, block = block)

/** Transcribes WAV audio through the authenticated AGY Hub RPC without exposing Wire types to UI modules. */
suspend fun transcribeAgyHubAudio(hubUrl: String, wavBytes: ByteArray): Result<String> =
    withAgyHubJsonAccount(hubUrl) { client ->
        val request = JSONObject()
            .put("metadata", JSONObject())
            .put("audioData", Base64.getEncoder().encodeToString(wavBytes))
        client.unary("GetTranscription", request).protoString("transcribedText").trim()
    }

private data class AgyHubPoolSlot(
    val rustOwned: Boolean,
    val remoteOwned: Boolean,
    val runtimeId: String?,
    val jsonTransport: Boolean = false,
)

private data class AgyHubPoolKey(
    val hubUrl: String,
    val rustOwned: Boolean,
    val remoteOwned: Boolean,
    val runtimeId: String?,
    val hostGeneration: String?,
    val runtimeGeneration: Long?,
    val accountRevision: Long,
    val executionRevision: Long,
    val token: String,
    val framed: String,
    val edge: Pair<String, String>?,
    val jsonTransport: Boolean = false,
)

private val agyHubPoolLock = Any()
private val agyHubPools = HashMap<AgyHubPoolSlot, Pair<AgyHubPoolKey, okhttp3.ConnectionPool>>()

private fun acquireAgyHubPool(key: AgyHubPoolKey): okhttp3.ConnectionPool {
    val evicted = mutableListOf<okhttp3.ConnectionPool>()
    val pool = synchronized(agyHubPoolLock) {
        // Evict pools from a superseded ownership mode (local <-> remote).
        val iter = agyHubPools.entries.iterator()
        while (iter.hasNext()) {
            val (slot, entry) = iter.next()
            if (slot.rustOwned != key.rustOwned || slot.remoteOwned != key.remoteOwned) {
                evicted.add(entry.second)
                iter.remove()
            }
        }
        val slot = AgyHubPoolSlot(key.rustOwned, key.remoteOwned, key.runtimeId, key.jsonTransport)
        val existing = agyHubPools[slot]
        if (existing != null && existing.first == key) {
            existing.second
        } else {
            existing?.second?.let { evicted.add(it) }
            okhttp3.ConnectionPool(5, 5, TimeUnit.MINUTES).also { fresh ->
                agyHubPools[slot] = key to fresh
            }
        }
    }
    evicted.forEach { it.evictAll() }
    return pool
}

private fun evictAgyHubPool(key: AgyHubPoolKey) {
    val evicted = synchronized(agyHubPoolLock) {
        val slot = AgyHubPoolSlot(key.rustOwned, key.remoteOwned, key.runtimeId, key.jsonTransport)
        val existing = agyHubPools[slot]
        if (existing != null && existing.first == key) {
            agyHubPools.remove(slot)?.second
        } else null
    }
    evicted?.evictAll()
}

internal fun evictAllAgyHubPools() {
    val pools = synchronized(agyHubPoolLock) {
        agyHubPools.values.map { it.second }
    }
    pools.forEach { it.evictAll() }
}

private class BoundAgyHubTransport(
    val transport: okhttp3.OkHttpClient,
    val baseUrl: String,
    val localBinding: LocalServerManager.AgyHubRpcBinding?,
    val verify: () -> Unit,
)

private class BoundAgyHub(
    val client: LanguageServerServiceClient,
    val localBinding: LocalServerManager.AgyHubRpcBinding?,
    val verify: () -> Unit,
)

private class BoundAgyHubJson(
    val client: AgyGrpcWebJsonClient,
    val localBinding: LocalServerManager.AgyHubRpcBinding?,
    val verify: () -> Unit,
)

/** Keep a multi-RPC chat submission on the same verified local Hub generation.
 * A default runtime selection is not permission to redirect a pending operation. */
class AgyHubPinnedOperation private constructor(
    internal val binding: LocalServerManager.AgyHubRpcBinding?,
    private val local: Boolean,
    private val strictAccount: Boolean,
    private val accountRevision: Long,
    private val executionRevision: Long,
    private val endpoint: String,
    private val bridge: String,
) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<AgyHubPinnedOperation> {
        fun capture(runtimeId: String? = null, strictAccount: Boolean = true): AgyHubPinnedOperation {
            val local = LocalServerManager.ownsAgyHub()
            val binding = if (local) checkNotNull(LocalServerManager.currentAgyHubRpcBinding(runtimeId)) {
                "AGY Hub 实例尚未确认。"
            } else null
            return AgyHubPinnedOperation(binding, local, strictAccount,
                binding?.let { LocalServerManager.agyHubAccountRevision(it.runtimeId) }
                    ?: LocalServerManager.agyHubPreviewStatus.value.accountRevision,
                ai.antigem.data.remote.AgyAccounts.executionGeneration,
                AuthPreferences.currentHubUrl, AuthPreferences.currentBridgeHttpUrl).also { it.verify() }
        }
    }

    val runtimeId: String? get() = binding?.runtimeId

    internal val workspaceBridgeScope = ai.antigem.data.local.RustPublicServices.sharedBridgeScope()

    fun verifyWorkspaceScope() {
        verify()
        check(ai.antigem.data.local.RustPublicServices.sharedBridgeScope() == workspaceBridgeScope) {
            "AGY 工作区所属配置或连接已切换。"
        }
    }

    fun verify() {
        check(local == LocalServerManager.ownsAgyHub() &&
            (if (binding != null) LocalServerManager.isCurrentAgyHubRpcBinding(binding) &&
                (!strictAccount || accountRevision == LocalServerManager.agyHubAccountRevision(binding.runtimeId))
             else (!strictAccount || (accountRevision == LocalServerManager.agyHubPreviewStatus.value.accountRevision &&
                executionRevision == ai.antigem.data.remote.AgyAccounts.executionGeneration)) &&
                endpoint == AuthPreferences.currentHubUrl && bridge == AuthPreferences.currentBridgeHttpUrl)) {
            "AGY Hub 实例或账号已变化，请重新连接原会话。"
        }
    }
}

private suspend fun openBoundAgyHubTransport(
    hubUrl: String,
    seconds: Long,
    strictAccount: Boolean,
    jsonTransport: Boolean,
    cascadeId: String? = null,
    createCloud: Boolean? = null,
): BoundAgyHubTransport {
    val operation = kotlinx.coroutines.currentCoroutineContext()[AgyHubPinnedOperation]
    operation?.verify()
    val bridge = AuthPreferences.currentBridgeHttpUrl
    val framed = AuthPreferences.currentFramedHeader
    val edge = AuthPreferences.edgeHeader()
    val rustOwned = LocalServerManager.ownsAgyHub()
    val remoteOwned = ai.antigem.data.remote.RemoteServerManager.usesManagedRustAgy()
    val rust = if (rustOwned) (operation?.binding ?: if (cascadeId != null)
        LocalServerManager.agyHubRpcBindingForCascade(cascadeId)
        else LocalServerManager.currentAgyHubRpcBinding()) ?: error("Rust Hub RPC not verified") else null
    val accountRevision = rust?.let { LocalServerManager.agyHubAccountRevision(it.runtimeId) }
        ?: LocalServerManager.agyHubPreviewStatus.value.accountRevision
    if (rust != null && cascadeId != null) LocalServerManager.requireAgyHubCascade(rust, cascadeId, createCloud)
    val hub = boundHubEndpoint(rust?.let { "http://127.0.0.1:${it.port}" } ?: hubUrl)
    require(hub.username.isEmpty() && hub.password.isEmpty() && hub.query == null && hub.fragment == null)
    val remote = if (remoteOwned) AgyBridgeService.instance.currentRemoteHubBinding()
        ?: error("Remote Rust Hub RPC not verified") else null
    val executionRevision = ai.antigem.data.remote.AgyAccounts.executionGeneration
    if (strictAccount && remote?.auth?.loggedIn == true)
        check(!remote.auth.accountIdentity.isNullOrBlank()) { "Remote Hub account identity not verified" }
    fun verify() {
        operation?.verify()
        check(ai.antigem.data.remote.RemoteServerManager.usesManagedRustAgy() == remoteOwned &&
            (remote == null || AgyBridgeService.instance.isCurrentRemoteHubBinding(remote, strictAccount))) {
            "Remote Hub ownership or account changed"
        }
        if (strictAccount) check(if (rust != null)
            accountRevision == LocalServerManager.agyHubAccountRevision(rust.runtimeId)
            else accountRevision == LocalServerManager.agyHubPreviewStatus.value.accountRevision &&
                executionRevision == ai.antigem.data.remote.AgyAccounts.executionGeneration) { "Hub account changed" }
        check(LocalServerManager.ownsAgyHub() == rustOwned &&
            (rust == null || LocalServerManager.isCurrentAgyHubRpcBinding(rust))) { "Hub ownership changed" }
        if (rust == null) check(boundHubEndpoint(AuthPreferences.currentHubUrl) == hub &&
            AuthPreferences.currentBridgeHttpUrl == bridge &&
            AuthPreferences.currentFramedHeader == framed &&
            AuthPreferences.edgeHeader() == edge) { "Hub 连接已改变，请重新读取。" }
    }
    verify()
    val token = rust?.csrf ?: remote?.csrf ?: AgyBridgeService.instance.fetchServerStatus(bridge)
        ?.csrfToken?.takeIf { it.isNotBlank() } ?: error("无法确认当前 Hub 的认证状态。")
    verify()
    val protocols = when {
        hub.isHttps -> listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
        jsonTransport -> listOf(Protocol.HTTP_1_1)
        else -> listOf(Protocol.H2_PRIOR_KNOWLEDGE)
    }
    val builder = AgyOkHttpClient.client.newBuilder()
        .protocols(protocols)
        .pingInterval(30, TimeUnit.SECONDS)
        .apply { if (seconds > 0) readTimeout(seconds, TimeUnit.SECONDS) }
        .callTimeout(seconds, TimeUnit.SECONDS)
    if (rustOwned || remoteOwned) builder.proxy(java.net.Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
    val poolKey = AgyHubPoolKey(
        hubUrl = hub.toString(),
        rustOwned = rustOwned,
        remoteOwned = remoteOwned,
        runtimeId = rust?.runtimeId,
        hostGeneration = rust?.hostGeneration,
        runtimeGeneration = rust?.generation ?: remote?.generation,
        accountRevision = accountRevision,
        executionRevision = executionRevision,
        token = token,
        framed = framed,
        edge = edge,
        jsonTransport = jsonTransport,
    )
    val pool = acquireAgyHubPool(poolKey)
    val verifyBinding: () -> Unit = {
        try {
            verify()
        } catch (failure: IllegalStateException) {
            evictAgyHubPool(poolKey)
            throw failure
        }
    }
    builder.connectionPool(pool)
    builder.addInterceptor { chain ->
        // OkHttp interceptors report transport failures as IOException, not unchecked
        // exceptions on its worker threads.
        fun verifyTransport() {
            try { verifyBinding() } catch (failure: Exception) { throw IOException("Hub binding changed", failure) }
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
    return BoundAgyHubTransport(transport, hub.toString().trimEnd('/'), rust, verifyBinding)
}

private suspend fun openBoundAgyHub(hubUrl: String, seconds: Long, strictAccount: Boolean,
    cascadeId: String? = null, createCloud: Boolean? = null): BoundAgyHub {
    val opened = openBoundAgyHubTransport(
        hubUrl = hubUrl,
        seconds = seconds,
        strictAccount = strictAccount,
        jsonTransport = false,
        cascadeId = cascadeId,
        createCloud = createCloud,
    )
    val client = GrpcLanguageServerServiceClient(GrpcClient.Builder().client(opened.transport)
        .baseUrl(opened.baseUrl).build())
    return BoundAgyHub(client, opened.localBinding, opened.verify)
}

private suspend fun openBoundAgyHubJson(hubUrl: String, seconds: Long, strictAccount: Boolean,
    cascadeId: String? = null, createCloud: Boolean? = null): BoundAgyHubJson {
    val opened = openBoundAgyHubTransport(
        hubUrl = hubUrl,
        seconds = seconds,
        strictAccount = strictAccount,
        jsonTransport = true,
        cascadeId = cascadeId,
        createCloud = createCloud,
    )
    return BoundAgyHubJson(AgyGrpcWebJsonClient(opened.transport, opened.baseUrl), opened.localBinding, opened.verify)
}

internal suspend fun <T> withAgyHubJson(hubUrl: String, block: suspend (AgyGrpcWebJsonClient) -> T): Result<T> =
    withAgyHubJsonTimeout(hubUrl, 25, block = block)

suspend fun <T> withAgyHubJsonAccount(hubUrl: String, block: suspend (AgyGrpcWebJsonClient) -> T): Result<T> =
    withAgyHubJsonTimeout(hubUrl, 25, strictAccount = true, block = block)

internal suspend fun <T> withAgyHubJsonTimeout(
    hubUrl: String,
    seconds: Long,
    strictAccount: Boolean = false,
    block: suspend (AgyGrpcWebJsonClient) -> T,
): Result<T> = withContext(Dispatchers.IO) {
    try {
        val bound = openBoundAgyHubJson(hubUrl, seconds, strictAccount)
        val result = block(bound.client)
        bound.verify()
        Result.success(result)
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (failure: Exception) { Result.failure(IllegalStateException("Hub 请求未获确认。", failure)) }
}

internal suspend fun <T> withAgyHubJsonCascade(
    hubUrl: String,
    cascadeId: String,
    createCloud: Boolean? = null,
    forkedId: ((T) -> String)? = null,
    block: suspend (AgyGrpcWebJsonClient) -> T,
): Result<T> = withContext(Dispatchers.IO) {
    try {
        val bound = openBoundAgyHubJson(hubUrl, 25, strictAccount = true, cascadeId = cascadeId, createCloud = createCloud)
        val result = block(bound.client)
        bound.verify()
        if (forkedId != null) bound.localBinding?.let {
            LocalServerManager.inheritAgyHubCascade(it, cascadeId, forkedId(result))
        }
        Result.success(result)
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (failure: Exception) { Result.failure(IllegalStateException(failure.message ?: "Hub 会话请求未获确认。", failure)) }
}

internal suspend fun <T> withAgyHubTimeout(hubUrl: String, seconds: Long,
    strictAccount: Boolean = false,
    block: suspend (LanguageServerServiceClient) -> T): Result<T> = withContext(Dispatchers.IO) {
    try {
        val bound = openBoundAgyHub(hubUrl, seconds, strictAccount)
        val result = block(bound.client)
        bound.verify()
        Result.success(result)
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (failure: Exception) { Result.failure(IllegalStateException("Hub 请求未获确认。", failure)) }
}

/** Session RPCs share the existing verified transport but check the durable
 * native owner before any operation; forks inherit it from the source. */
internal suspend fun <T> withAgyHubCascade(hubUrl: String, cascadeId: String,
    createCloud: Boolean? = null, forkedId: ((T) -> String)? = null,
    block: suspend (LanguageServerServiceClient) -> T): Result<T> = withContext(Dispatchers.IO) {
    try {
        val bound = openBoundAgyHub(hubUrl, 25, strictAccount = true, cascadeId = cascadeId, createCloud = createCloud)
        val result = block(bound.client)
        bound.verify()
        if (forkedId != null) bound.localBinding?.let {
            LocalServerManager.inheritAgyHubCascade(it, cascadeId, forkedId(result))
        }
        Result.success(result)
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (failure: Exception) { Result.failure(IllegalStateException(failure.message ?: "Hub 会话请求未获确认。", failure)) }
}

/** A scoped server-stream. No automatic replay or reconnection; changes to
 * endpoint, account, or host generation cancel an otherwise idle stream. */
internal fun <Req : Any, Resp : Any> boundAgyHubStream(
    hubUrl: String, request: Req,
    onBinding: ((() -> Unit) -> Unit)? = null,
    cascadeId: String? = null,
    onLocalBinding: ((LocalServerManager.AgyHubRpcBinding?) -> Unit)? = null,
    open: (LanguageServerServiceClient) -> GrpcStreamingCall<Req, Resp>,
): Flow<Resp> = kotlinx.coroutines.flow.channelFlow {
    val bound = openBoundAgyHub(hubUrl, 0, strictAccount = true, cascadeId = cascadeId)
    bound.verify()
    onBinding?.invoke(bound.verify)
    onLocalBinding?.invoke(bound.localBinding)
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
}.buffer(64).flowOn(Dispatchers.IO)

/** A scoped server-stream over framed gRPC-Web JSON (no generated protobuf stubs).
 * No automatic replay or reconnection; changes to endpoint, account, or host
 * generation cancel an otherwise idle stream immediately via `call.cancel()`. */
internal fun boundAgyHubJsonStream(
    hubUrl: String,
    method: String,
    request: JSONObject = JSONObject(),
    onBinding: ((() -> Unit) -> Unit)? = null,
    cascadeId: String? = null,
    onLocalBinding: ((LocalServerManager.AgyHubRpcBinding?) -> Unit)? = null,
): Flow<JSONObject> = kotlinx.coroutines.flow.channelFlow {
    val opened = openBoundAgyHubTransport(
        hubUrl = hubUrl,
        seconds = 0,
        strictAccount = true,
        jsonTransport = true,
        cascadeId = cascadeId,
    )
    opened.verify()
    onBinding?.invoke(opened.verify)
    onLocalBinding?.invoke(opened.localBinding)
    val call = opened.transport.newCall(AgyGrpcWebJson.buildRequest(opened.baseUrl, method, request))
    val cancelHandle = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion {
        call.cancel()
    }
    val guard = launch {
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            kotlinx.coroutines.delay(500)
            try {
                opened.verify()
            } catch (failure: Exception) {
                call.cancel()
                throw failure
            }
        }
    }
    try {
        call.execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("AGY $method HTTP ${response.code}")
            }
            val headerStatus = response.header("grpc-status")?.trim()?.toIntOrNull()
            val headerMessage = response.header("grpc-message")?.trim()?.takeIf { it.isNotEmpty() }
            val stream = response.body?.byteStream() ?: throw IOException("AGY $method empty stream body")
            AgyGrpcWebJson.decodeStream(stream, headerStatus, headerMessage, method) { frame ->
                opened.verify()
                send(frame)
            }
        }
    } finally {
        guard.cancel()
        cancelHandle?.dispose()
        call.cancel()
    }
}.buffer(64).flowOn(Dispatchers.IO)
